(ns assetman.platform.etl-test
  (:require [assetman.platform.bars :as bars]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.etl :as etl]
            [assetman.platform.source :as source]
            [assetman.platform.store :as store]
            [assetman.platform.test-util :refer [add-dead-letters! temp-system with-temp-dirs]]
            [clojure.test :refer [deftest is testing use-fixtures]])
  (:import (java.time Duration Instant)))

(use-fixtures :each with-temp-dirs)

(def ^:private day (Duration/ofDays 1))
(def ^:private t0 (Instant/parse "2024-01-01T00:00:00Z"))
(def ^:private no-wait {:attempts 2 :base-ms 1})

(defn fake-source
  "Daily bars, 5-day windows. `state` controls failures:
   :down-windows   set of window starts whose fetch throws (retryable)
   :bad-day        epoch-day of a record whose close is a string (parse error)
   :calls          atom counting fetches"
  [state]
  (reify source/Source
    (source-id [_] "fake")
    (supported-intervals [_] #{"1d"})
    (default-start [_ _] t0)
    (windows [_ req] (source/time-windows req (.multipliedBy day 5)))
    (fetch [_ {:keys [^Instant start ^Instant end]}]
      (swap! (:calls @state) inc)
      (when ((:down-windows @state) start)
        (throw (ex-info "503" {:retryable? true})))
      (vec (for [d (range (.toEpochDay (bars/instant->date start)) (.toEpochDay (bars/instant->date end)))]
             {"day" d "close" (if (= d (:bad-day @state)) "oops" (double d))})))
    (records [_ _ payload] payload)
    (record->bar [_ _ {:strs [day close]}]
      (let [c (double close)]
        {:ts (.atStartOfDay (java.time.LocalDate/ofEpochDay day))
         :open c :high c :low c :close c :volume 1.0 :adj-close nil}))))

(deftest plan-is-incremental
  (let [src (fake-source (atom {}))
        end (.plus t0 (.multipliedBy day 30))]
    (is (= [{:interval "1d" :start t0 :end end}]
           (etl/plan src nil {:interval "1d" :end end})))
    (testing "existing series → only the tail (2-bar overlap)"
      (is (= [{:interval "1d" :start (.plus t0 (.multipliedBy day 8)) :end end}]
             (etl/plan src {:first_ts "2024-01-01T00:00" :last_ts "2024-01-11T00:00"}
                       {:interval "1d" :end end}))))
    (testing "explicit earlier start → head gap + tail"
      (is (= 2 (count (etl/plan src {:first_ts "2024-01-05T00:00" :last_ts "2024-01-11T00:00"}
                                {:interval "1d" :start t0 :end end})))))))

(deftest ingest-dead-letters-and-replay
  (let [state (atom {:down-windows #{(.plus t0 (.multipliedBy day 5))}
                     :bad-day (+ 2 (.toEpochDay (bars/instant->date t0)))
                     :calls (atom 0)})
        sys (temp-system {"fake" (fake-source state)})
        series {:source "fake" :symbol "F" :interval "1d"}
        end (.plus t0 (.multipliedBy day 15))
        run (etl/ingest! sys (assoc series :end end) no-wait)]
    (testing "one window down, one bad record → partial run, both dead-lettered"
      (is (= "partial" (:status run)))
      (is (= 3 (:windows run)))
      (is (= 9 (:loaded run)))           ; 15 days - 5 (down window) - 1 (bad record)
      (is (= #{"fetch" "parse"} (set (map :stage (catalog/dead-letters (:catalog sys) {})))))
      (is (= 4 @(:calls @state)) "retryable fetch was retried once"))
    (testing "dead letters page by id"
      (let [c (:catalog sys)
            [a b] (map :id (catalog/dead-letters c {}))]
        (is (= b (catalog/last-dead-letter-id c)))
        (is (= [b] (map :id (catalog/dead-letters c {:after-id a}))))
        (is (= [a] (map :id (catalog/dead-letters c {:max-id a}))))))
    (testing "catalog tracks coverage"
      (is (= 9 (:rows (catalog/series (:catalog sys) series)))))
    (testing "replay while still broken → attempts recorded, nothing resolved; paging
              past letters that fail again terminates with each tried exactly once"
      (is (= {:resolved 0 :failed 2} (etl/retry-dead-letters! sys {} (assoc no-wait :page-size 1))))
      (is (every? #(= 1 (:attempts %)) (catalog/dead-letters (:catalog sys) {}))))
    (testing "after the feed recovers and the serializer is fixed, replay resolves everything"
      (swap! state assoc :down-windows #{} :bad-day nil)
      ;; the parse letter replays the stored record; simulate a serializer fix by
      ;; swapping the source for one that tolerates the stored value
      (let [fixed (reify source/Source
                    (source-id [_] "fake")
                    (supported-intervals [_] #{"1d"})
                    (default-start [_ _] t0)
                    (windows [_ req] (source/windows (fake-source state) req))
                    (fetch [_ req] (source/fetch (fake-source state) req))
                    (records [_ _ p] p)
                    (record->bar [_ req {:strs [day close] :as rec}]
                      (source/record->bar (fake-source state) req
                                          (assoc rec "close" (if (= "oops" close) (double day) close)))))
            sys (assoc sys :sources {"fake" fixed})]
        (is (= {:resolved 2 :failed 0} (etl/retry-dead-letters! sys {:limit 1} (assoc no-wait :page-size 1)))
            "drains the whole queue across pages; a caller's :limit doesn't cap it")
        (is (empty? (catalog/dead-letters (:catalog sys) {})))
        (is (= 15 (count (store/read-bars (:data-dir sys) series))))
        (is (= 15 (:rows (catalog/series (:catalog sys) series))))))))

(deftest non-retryable-fetch-fails-fast
  (let [calls (atom 0)
        src (reify source/Source
              (source-id [_] "x") (supported-intervals [_] #{"1d"}) (default-start [_ _] t0)
              (windows [_ req] [req])
              (fetch [_ _] (swap! calls inc) (throw (ex-info "400 bad symbol" {:retryable? false})))
              (records [_ _ p] p) (record->bar [_ _ r] r))
        sys (temp-system {"x" src})
        run (etl/ingest! sys {:source "x" :symbol "BAD" :interval "1d"
                              :end (.plus t0 day)} no-wait)]
    (is (= "failed" (:status run)))
    (is (= 1 @calls))))

(deftest unknown-symbol-stops-without-dead-letters
  (let [calls (atom 0)
        src (reify source/Source
              (source-id [_] "x") (supported-intervals [_] #{"1d"}) (default-start [_ _] t0)
              (windows [_ req] (source/time-windows req (.multipliedBy day 5)))
              (fetch [_ _]
                (swap! calls inc)
                (throw (ex-info "X has no symbol NOPE (Invalid symbol.)"
                                {:unknown-symbol? true :retryable? false})))
              (records [_ _ p] p) (record->bar [_ _ r] r))
        sys (temp-system {"x" src})
        run (etl/ingest! sys {:source "x" :symbol "NOPE" :interval "1d"
                              :end (.plus t0 (.multipliedBy day 30))} no-wait)]
    (is (= "failed" (:status run)))
    (is (:unknown-symbol? run))
    (is (= 1 @calls) "stops at the first of six windows")
    (is (= "X has no symbol NOPE (Invalid symbol.)" (:error run)))
    (is (zero? (:dead-lettered run)))
    (is (empty? (catalog/dead-letters (:catalog sys) {})))
    (is (= "X has no symbol NOPE (Invalid symbol.)"
           (:error (catalog/ingest-run (:catalog sys) (:run-id run))))
        "the run row carries the feed's message")))

(deftest failed-runs-report-their-first-error
  (let [state (atom {:down-windows #{t0} :calls (atom 0)})
        sys (temp-system {"fake" (fake-source state)})
        run (etl/ingest! sys {:source "fake" :symbol "F" :interval "1d" :end (.plus t0 day)} no-wait)]
    (is (= "failed" (:status run)))
    (is (= "ExceptionInfo: 503" (:error run)))
    (is (= 1 (:dead-lettered run)) "transient failures are still dead-lettered")))

(deftest discarding-dead-letters
  (let [sys (temp-system)
        c (:catalog sys)
        eem-4h (add-dead-letters! sys {:source "binance" :symbol "EEM" :interval "4h"} 3)
        eem-1d (add-dead-letters! sys {:source "binance" :symbol "EEM" :interval "1d"} 2)
        [spy] (add-dead-letters! sys {:source "yahoo" :symbol "SPY" :interval "1d"} 1)
        open-ids #(set (map :id (catalog/dead-letters c {})))]
    (testing "a filter or ids are required"
      (doseq [f [{} {:source nil :symbol ""} {:ids []} {:all? true}]]
        (is (= :bad-request (:type (ex-data (try (etl/discard-dead-letters! sys f) nil
                                                 (catch clojure.lang.ExceptionInfo e e)))))
            (pr-str f)))
      (is (= 6 (count (open-ids)))))
    (testing "by series; the symbol is canonicalized like everywhere else"
      (is (= {:discarded 3} (etl/discard-dead-letters! sys {:source "binance" :symbol " eem " :interval "4h"})))
      (is (= (set (conj eem-1d spy)) (open-ids))))
    (testing "by id; already-discarded letters aren't counted again"
      (is (= {:discarded 1} (etl/discard-dead-letters! sys {:ids [(first eem-1d) (first eem-4h)]})))
      (is (= #{(second eem-1d) spy} (open-ids))))
    (testing "discarded letters are kept on record (all?) but never replayed"
      (is (= 6 (count (catalog/dead-letters c {:all? true}))))
      (is (= 4 (count (filter :discarded_at (catalog/dead-letters c {:all? true})))))
      (is (= {:resolved 0 :failed 0}
             (etl/retry-dead-letters! (assoc sys :sources {}) {:source "binance" :interval "4h"} no-wait))
          "no open letters match, so nothing is replayed (an unknown source would throw)"))))

(deftest rejects-unsupported-interval
  (let [sys (temp-system)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not support interval"
                          (etl/ingest! sys {:source "yahoo" :symbol "SPY" :interval "4h"})))))
