(ns assetman.platform.lockbox-test
  (:require [assetman.platform.backtests :as bt]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.lockbox :as lockbox]
            [assetman.platform.sweeps :as sweeps]
            [assetman.platform.test-util :refer [seeded-system with-temp-dirs]]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each with-temp-dirs)

(defn- bad-request [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo e
         (when (= :bad-request (:type (ex-data e))) (ex-message e)))))

(def ^:private req {:strategy "ma_crossover" :symbols ["SPY"]})
(def ^:private wait {:wait-ms 10000 :result? true})

(deftest research-end-keeps-whole-bars-before-the-lockbox
  (is (= "2024-01-20T00:00:00" (bt/research-end "2024-01-20T00:00:00" "1d")))
  (is (= "2024-01-20T00:00:00" (bt/research-end "2024-01-20T00:00:00" "1h")))
  (is (= "2024-01-14T00:00:00" (bt/research-end "2024-01-20T00:00:00" "1wk"))
      "a weekly bar keyed 2024-01-14 or later would still be open on the 20th"))

(deftest research-runs-stop-before-the-lockbox
  (let [sys (seeded-system)]
    (is (= {:lockbox nil :evaluations 0} (lockbox/status sys)))
    (lockbox/reserve! sys "2024-01-20" {:note "last 11 days"})
    (is (= "2024-01-20T00:00:00" (get-in (lockbox/status sys) [:lockbox :start])))
    (let [run (bt/submit! sys req wait)]
      (is (= "2024-01-20T00:00:00" (get-in run [:spec :end])) "a blank end becomes the lockbox start")
      (is (= "2024-01-19T00:00:00" (get-in run [:data :SPY :last_ts])) "no lockbox bar is read")
      (is (= {:period "research" :lockbox_start "2024-01-20T00:00:00" :overlaps false :evaluated []}
             (:holdout run))))
    (is (= "2024-01-10T00:00:00" (get-in (bt/submit! sys (assoc req :end "2024-01-10") wait) [:spec :end]))
        "an earlier end is kept")
    (is (re-find #"ends inside the lockbox" (bad-request #(bt/submit! sys (assoc req :end "2024-01-25") wait))))
    (is (re-find #"starts inside the lockbox" (bad-request #(bt/submit! sys (assoc req :start "2024-01-22") wait))))
    (testing "sweeps are clipped the same way"
      (let [sw (sweeps/submit! sys (assoc req :grid {:fast [5 10]}) {:wait-ms 10000})]
        (is (= "2024-01-20T00:00:00" (get-in sw [:spec :end])))
        (is (= "research" (get-in sw [:best :holdout :period])))))
    (testing "synthetic-data runs are exempt"
      (is (nil? (get-in (bt/submit! sys (assoc req :offline true) wait) [:spec :end]))))))

(deftest evaluating-on-the-holdout
  (let [sys (seeded-system)
        _ (lockbox/reserve! sys "2024-01-20" {})
        r1 (bt/submit! sys req wait)
        r2 (bt/submit! sys (assoc req :params {:fast 5}) wait)
        h1 (lockbox/evaluate! sys (:id r1) wait)]
    (is (= "done" (:status h1)))
    (is (true? (get-in h1 [:spec :holdout])))
    (is (= "2024-01-20T00:00:00" (get-in h1 [:spec :start])))
    (is (nil? (get-in h1 [:spec :end])))
    (is (= "2024-01-30T00:00:00" (get-in h1 [:data :SPY :last_ts])))
    (is (= {:period "holdout" :evaluation 1 :evaluations 1 :research_run (:id r1)}
           (select-keys (:holdout h1) [:period :evaluation :evaluations :research_run])))
    (is (= (:metrics r1) (get-in h1 [:holdout :research_metrics])))
    (is (nil? (:selection h1)) "a holdout run isn't a variant")
    (is (= [(:id h1)] (get-in (bt/get-run sys (:id r1)) [:holdout :evaluated])))
    (testing "re-evaluating the same run is the same evaluation"
      (is (= (:id h1) (:id (lockbox/evaluate! sys (:id r1) wait))))
      (is (= 1 (:evaluations (lockbox/status sys)))))
    (testing "a second candidate is evaluation 2, and the first now knows it has company"
      (let [h2 (lockbox/evaluate! sys (:id r2) wait)]
        (is (= [2 2] ((juxt :evaluation :evaluations) (:holdout h2))))
        (is (= [1 2] ((juxt :evaluation :evaluations) (:holdout (bt/get-run sys (:id h1))))))
        (is (= 2 (:evaluations (lockbox/status sys))))))
    (testing "holdout runs don't count as trials in the research family"
      (is (= 2 (count (catalog/backtest-family (:catalog sys) (:spec r1))))))
    (testing "what can't be evaluated"
      (is (re-find #"already a holdout" (bad-request #(lockbox/evaluate! sys (:id h1) wait))))
      (is (re-find #"no backtest" (bad-request #(lockbox/evaluate! sys "nope" wait))))
      (is (re-find #"synthetic" (bad-request #(lockbox/evaluate! sys (:id (bt/submit! sys (assoc req :offline true) wait))
                                                                  wait)))))))

(deftest reserving-over-seen-data-needs-force
  (let [sys (seeded-system)
        run (bt/submit! sys req wait)]
    (is (= "unprotected" (get-in run [:holdout :period])))
    (is (re-find #"1 finished run already read data from 2024-01-20"
                 (bad-request #(lockbox/reserve! sys "2024-01-20" {}))))
    (is (nil? (:lockbox (lockbox/status sys))))
    (testing "a date after everything read is fine"
      (is (= "2024-02-01T00:00:00" (get-in (lockbox/reserve! sys "2024-02-01" {}) [:lockbox :start]))))
    (testing "forcing records it, and the old run is marked as having read lockbox data"
      (let [st (lockbox/reserve! sys "2024-01-20" {:force true})]
        (is (= 1 (get-in st [:lockbox :forced_over_runs])))
        (is (= "2024-02-01T00:00:00" (get-in st [:lockbox :previous]))))
      (is (true? (get-in (bt/get-run sys (:id run)) [:holdout :overlaps])))
      (is (re-find #"read data inside the lockbox" (bad-request #(lockbox/evaluate! sys (:id run) wait)))))
    (testing "clearing"
      (is (nil? (:lockbox (lockbox/clear! sys))))
      (is (re-find #"no lockbox" (bad-request #(lockbox/evaluate! sys (:id run) wait)))))
    (is (bad-request #(lockbox/reserve! sys "someday" {})))))
