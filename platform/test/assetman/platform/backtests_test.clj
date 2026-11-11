(ns assetman.platform.backtests-test
  (:require [assetman.platform.backtests :as bt]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.store :as store]
            [assetman.platform.stub-engine :as stub]
            [assetman.platform.system :as system]
            [assetman.platform.test-util :refer [temp-dir]]
            [clojure.test :refer [deftest is testing]])
  (:import (java.time LocalDate)))

(def ^:private series {:source "yahoo" :symbol "SPY" :interval "1d"})

(defn- bars [from-day n close]
  (for [i (range n)]
    {:ts (.atStartOfDay (.plusDays (LocalDate/parse from-day) i))
     :open close :high close :low close :close close :adj-close nil :volume 1.0}))

(defn- sys-with-data [state]
  (let [sys (system/open {:data-dir (temp-dir) :engine (stub/stub state)})]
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
            :params {"fast" 10 "slow" 50 "fees" 0.001}}
           (bt/normalize sys (assoc req :start "2024-01-01" :params {:fast 10.0}))))
    (testing "explicit defaults and implicit defaults are the same run"
      (is (= (bt/normalize sys req)
             (bt/normalize sys (assoc req :params {:fast 20 :slow 50 :fees 0.001})))))
    (testing "invalid requests are 400s"
      (doseq [bad [(assoc req :strategy "nope")
                   (assoc req :params {:fsat 1})
                   (assoc req :params {:fast 1.5})
                   (assoc req :symbols ["A" "B"])
                   (assoc req :interval "7m")
                   (assoc req :start "last tuesday")]]
        (is (= :bad-request (:type (ex-data (try (bt/normalize sys bad) nil
                                                 (catch clojure.lang.ExceptionInfo e e)))))
            (pr-str bad))))))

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

(deftest no-data-in-range-is-a-bad-request
  (let [sys (sys-with-data (stub/new-state))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no yahoo/1d bars for SPY"
                          (bt/submit! sys (assoc req :start "2030-01-01") wait)))))
