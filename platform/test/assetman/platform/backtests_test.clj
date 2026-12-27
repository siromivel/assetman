(ns assetman.platform.backtests-test
  (:require [assetman.platform.backtests :as bt]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.source :as source]
            [assetman.platform.store :as store]
            [assetman.platform.stub-engine :as stub]
            [assetman.platform.system :as system]
            [assetman.platform.test-util :refer [open-system with-temp-dirs]]
            [clojure.test :refer [deftest is testing use-fixtures]])
  (:import (java.time LocalDate)))

(use-fixtures :each with-temp-dirs)

(def ^:private series {:source "yahoo" :symbol "SPY" :interval "1d"})

(defn- bars [from-day n close]
  (for [i (range n)]
    {:ts (.atStartOfDay (.plusDays (LocalDate/parse from-day) i))
     :open close :high close :low close :close close :adj-close nil :volume 1.0}))

(defn- sys-with-data [state]
  (let [sys (open-system {:engine (stub/stub state)})]
    (store/write-bars! (:data-dir sys) series (bars "2024-01-01" 60 100.0))
    ;; register coverage the way ingest would
    (catalog/upsert-series! (:catalog sys) series
                            (store/series-stats (:data-dir sys) series))
    sys))

(def ^:private req {:strategy "ma_crossover" :symbols ["SPY"]})
(def ^:private wait {:wait-ms 5000 :result? true})

(deftest normalize-fills-defaults-and-canonicalizes
  (let [sys {:engine (stub/stub (stub/new-state)) :sources system/sources}]
    (is (= {:strategy "ma_crossover" :symbols ["SPY"] :source "yahoo" :interval "1d"
            :start "2024-01-01T00:00:00" :end nil :offline false
            :weights {"SPY" 1.0} :rebalance nil :missing_data "error"
            :params {"fast" 10 "slow" 50 "fees" 0.001 "execution" "next_open"}}
           (bt/normalize sys (assoc req :start "2024-01-01" :params {:fast 10.0}))))
    (testing "explicit defaults and implicit defaults are the same run"
      (is (= (bt/normalize sys req)
             (bt/normalize sys (assoc req :params {:fast 20 :slow 50 :fees 0.001 :execution "next_open"})))))
    (testing "invalid requests are 400s"
      (doseq [bad [(assoc req :strategy "nope")
                   (assoc req :params {:fsat 1})
                   (assoc req :params {:fast 1.5})
                   (assoc req :symbols [])
                   (assoc req :symbols ["SPY" "spy"])
                   (assoc req :symbols ["SPY" "nope:BTC"])
                   (assoc req :symbols ["A" "B"] :weights {:A 1})
                   (assoc req :symbols ["A" "B"] :weights {:A 1 :B 0})
                   (assoc req :symbols ["A" "B"] :weights {:A 1 :B 1 :C 1})
                   (assoc req :rebalance "hourly")
                   (assoc req :params {:execution "tomorrow"})
                   (assoc req :interval "7m")
                   (assoc req :start "last tuesday")]]
        (is (= :bad-request (:type (ex-data (try (bt/normalize sys bad) nil
                                                 (catch clojure.lang.ExceptionInfo e e)))))
            (pr-str bad))))))

(deftest normalize-portfolios
  (let [sys {:engine (stub/stub (stub/new-state)) :sources system/sources}
        n #(bt/normalize sys (merge req %))]
    (testing "tickers are canonical and order-independent"
      (let [a (n {:symbols ["qqq" "SPY" "binance:btcusdt" "yahoo:IWM"]})]
        (is (= ["IWM" "QQQ" "SPY" "binance:BTCUSDT"] (:symbols a)))
        (is (= a (n {:symbols ["binance:BTCUSDT" "IWM" "SPY" "QQQ"]})))
        (is (= {"IWM" 0.25 "QQQ" 0.25 "SPY" 0.25 "binance:BTCUSDT" 0.25} (:weights a)))))
    (testing "weights are normalized, so 60/40 and 0.6/0.4 are the same run"
      (is (= {"SPY" 0.6 "TLT" 0.4} (:weights (n {:symbols ["SPY" "TLT"] :weights {:SPY 60 :TLT 40}}))))
      (is (= (n {:symbols ["SPY" "TLT"] :weights {:SPY 60 :TLT 40}})
             (n {:symbols ["TLT" "SPY"] :weights {"tlt" 0.4 "SPY" 0.6}})))
      (is (= (n {:symbols ["SPY" "TLT"]}) (n {:symbols ["SPY" "TLT"] :weights {:SPY 2 :TLT 2}}))))
    (is (= "monthly" (:rebalance (n {:symbols ["SPY" "TLT"] :rebalance "monthly"}))))
    (is (nil? (:rebalance (n {:rebalance ""}))))))

(deftest portfolio-fingerprints-every-series
  (let [state (stub/new-state)
        sys (sys-with-data state)
        btc {:source "binance" :symbol "BTCUSDT" :interval "1d"}]
    (store/write-bars! (:data-dir sys) btc (bars "2024-01-01" 60 50000.0))
    (catalog/upsert-series! (:catalog sys) btc (store/series-stats (:data-dir sys) btc))
    (let [run (bt/submit! sys (assoc req :symbols ["SPY" "binance:BTCUSDT"] :weights {:SPY 3 "binance:BTCUSDT" 1})
                          wait)
          spec (-> @state :calls first)]
      (is (= "done" (:status run)))
      (is (= #{:SPY :binance:BTCUSDT} (set (keys (:data run)))))
      (is (= ["SPY" "binance:BTCUSDT"] (:symbols spec)))
      (is (= {"SPY" 0.75 "binance:BTCUSDT" 0.25} (:weights spec)))
      (testing "filtering by a ticker finds portfolios containing it, under any source"
        (is (= [(:id run)] (map :id (bt/list-runs sys {:symbol "btcusdt"}))))
        (is (= [(:id run)] (map :id (bt/list-runs sys {:symbol "SPY"}))))))))

(deftest identical-requests-are-deduplicated
  (let [state (stub/new-state)
        sys (sys-with-data state)
        a (bt/submit! sys req wait)
        b (bt/submit! sys (assoc req :params {:fast 20}) wait)]
    (is (= "done" (:status a)))
    (is (false? (:cached? a)))
    (is (= (:id a) (:id b)))
    (is (true? (:cached? b)))
    (is (= 1 (count (:calls @state))) "engine ran once")
    (is (= 2 (:requests (bt/get-run sys (:id a)))))
    (is (= 12.5 (get-in b [:result :metrics :total_return_pct])) "result served from the stored blob")
    (is (= 1 (count (bt/list-runs sys {}))))))

(deftest identity-tracks-params-data-and-engine-version
  (let [state (stub/new-state)
        sys (sys-with-data state)
        id #(:id (bt/submit! sys % wait))
        base (id req)]
    (is (not= base (id (assoc req :params {:fast 10}))) "different params")
    (is (not= base (id (assoc req :start "2024-02-01"))) "different range")
    (testing "a revised bar inside the range changes the fingerprint"
      (store/write-bars! (:data-dir sys) series (bars "2024-01-10" 1 101.0))
      (is (not= base (id req))))
    (testing "new bars outside an explicit range don't"
      (let [bounded (assoc req :end "2024-01-05")
            before (id bounded)]
        (store/write-bars! (:data-dir sys) series (bars "2024-03-01" 5 100.0))
        (is (= before (id bounded)))))
    (testing "engine code changes invalidate"
      (let [before (id req)]
        (swap! state assoc :version "v2")
        (is (not= before (id req)))))))

(deftest failed-runs-are-retried-on-resubmit
  (let [state (stub/new-state)
        sys (sys-with-data state)
        _ (swap! state assoc :fail? true)
        a (bt/submit! sys req wait)]
    (is (= "failed" (:status a)))
    (is (re-find #"blew up" (:error a)))
    (swap! state assoc :fail? false)
    (let [b (bt/submit! sys req wait)]
      (is (= (:id a) (:id b)))
      (is (= "done" (:status b)))
      (is (= 2 (count (:calls @state)))))))

(deftest concurrent-identical-requests-run-once
  (let [latch (promise)
        state (doto (stub/new-state) (swap! assoc :latch latch))
        sys (sys-with-data state)
        first-run (bt/submit! sys req {})                ; returns while queued/running
        second-run (bt/submit! sys req {})]
    (is (#{"queued" "running"} (:status first-run)))
    (is (= (:id first-run) (:id second-run)))
    (deliver latch true)
    (is (= "done" (:status (bt/submit! sys req wait))))
    (is (= 1 (count (:calls @state))))))

(deftest systems-do-not-share-jobs
  (let [latch (promise)
        state-a (doto (stub/new-state) (swap! assoc :latch latch))
        state-b (stub/new-state)
        a (sys-with-data state-a)
        b (sys-with-data state-b)]
    (try
      (let [run-a (bt/submit! a req {})
            run-b (bt/submit! b req wait)]
        (is (= (:id run-a) (:id run-b)))
        (is (= "done" (:status run-b)) "runs although the other system's identical run is in flight")
        (is (= 1 (count (:calls @state-b)))))
      (finally (deliver latch true)))
    (is (= "done" (:status (bt/submit! a req wait))))))

(deftest no-data-in-range-is-a-bad-request
  (let [sys (sys-with-data (stub/new-state))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no yahoo/1d bars for SPY"
                          (bt/submit! sys (assoc req :start "2030-01-01") wait)))))

(deftest unknown-symbols-fail-the-backtest-clearly
  (let [src (reify source/Source
              (source-id [_] "x") (supported-intervals [_] #{"1d"})
              (default-start [_ _] (java.time.Instant/parse "2024-01-01T00:00:00Z"))
              (windows [_ req] [req])
              (fetch [_ {:keys [symbol]}]
                (throw (ex-info (str "X has no symbol " symbol " (Invalid symbol.)")
                                {:unknown-symbol? true :retryable? false})))
              (records [_ _ p] p) (record->bar [_ _ r] r))
        sys (open-system {:engine (stub/stub (stub/new-state)) :sources {"x" src}})
        e (try (bt/identify sys {:strategy "ma_crossover" :symbols ["EEM"] :source "x"}) nil
               (catch clojure.lang.ExceptionInfo e e))]
    (is (= :bad-request (:type (ex-data e))))
    (is (= (str "could not ingest x/1d/EEM: X has no symbol EEM (Invalid symbol.). "
                "Check the ticker and source (or set missing_data=exclude)")
           (ex-message e)))
    (is (empty? (catalog/dead-letters (:catalog sys) {})))))

(deftest weekly-bars-that-hold-other-weeks-are-refused
  (let [state (stub/new-state)
        sys (open-system {:engine (stub/stub state)})
        weekly (assoc series :interval "1wk")
        monday (LocalDate/parse "2024-01-01")
        write! (fn [s bs]
                 (store/write-bars! (:data-dir sys) s bs)
                 (catalog/upsert-series! (:catalog sys) s (store/series-stats (:data-dir sys) s)))
        bar (fn [^LocalDate d c] {:ts (.atStartOfDay d) :open c :high c :low c :close c :adj-close nil :volume 1.0})
        sunday-close #(+ 106.0 (* 7 %))
        write-weeks! (fn [shift] (write! weekly (for [w (range 20)]
                                                  (bar (.plusWeeks monday w) (sunday-close (+ w shift))))))
        submit #(try (bt/submit! sys req wait) (catch clojure.lang.ExceptionInfo e e))]
    (write! series (for [d (range 140)] (bar (.plusDays monday d) (+ 100.0 d))))
    (testing "without weekly bars in its plan, a run isn't checked"
      (write-weeks! 1)
      (is (= "done" (:status (submit)))))
    (swap! state assoc :weekly true)
    (testing "bars dated a week early would show the strategy its future"
      (let [e (submit)]
        (is (= :bad-request (:type (ex-data e))))
        (is (= [18 0] ((juxt :weeks :matching) (ex-data e))))
        (is (re-find #"weekly bars of yahoo/SPY don't match its daily bars: 0 of 18" (str (ex-message e))))
        (is (= 1 (count (:calls @state))) "nothing ran")))
    (testing "downloading them again is enough"
      (Thread/sleep 5) ; distinct ingested_at
      (write-weeks! 0)
      (is (= "done" (:status (submit)))))
    (testing "one odd week is let through, two in 18 aren't"
      (Thread/sleep 5)
      (write! weekly [(bar (.plusWeeks monday 5) 1.0)])
      (is (= "done" (:status (submit))))
      (Thread/sleep 5)
      (write! weekly [(bar (.plusWeeks monday 6) 1.0)])
      (is (= :bad-request (:type (ex-data (submit))))))))
