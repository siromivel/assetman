(ns assetman.platform.sweeps-test
  (:require [assetman.platform.backtests :as bt]
            [assetman.platform.stub-engine :as stub]
            [assetman.platform.sweeps :as sweeps]
            [assetman.platform.test-util :refer [seeded-system with-temp-dirs]]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each with-temp-dirs)

(defn- bad-request? [f]
  (= :bad-request (:type (ex-data (try (f) nil (catch clojure.lang.ExceptionInfo e e))))))

(deftest parse-values-and-grids
  (is (= [5 10 20] (sweeps/parse-values "5, 10,20")))
  (is (= [10 20 30 40 50] (sweeps/parse-values "10:50:10")))
  (is (= [5 10 20 30] (sweeps/parse-values "5, 10:30:10, 10")))
  (is (= [0.1 0.2 0.3] (sweeps/parse-values "0.1:0.3:0.1")) "no float drift")
  (is (= ["sma" "ema" true] (sweeps/parse-values "sma,ema,true")))
  (is (= [{:param "fast" :values [5 10]} {:param "slow" :values [50 100 150]}]
         (sweeps/parse-grid "fast=5,10\nslow=50:150:50")))
  (is (= [{:param "fast" :values [5]}] (sweeps/parse-grid "fast=5;")))
  (doseq [bad ["fast" "=5" "fast=" "fast=1:2" "fast=5:1:0" "fast=a:b:1" "fast=0:100000:1"]]
    (is (bad-request? #(sweeps/parse-grid bad)) bad)))

(def ^:private req {:strategy "ma_crossover" :symbols ["SPY"]})

(deftest sweep-runs-every-cell-and-reports-the-best
  (let [state (stub/new-state)
        sys (seeded-system state)
        sw (sweeps/submit! sys (assoc req :grid {:fast [5 10 20] :slow [40 60]}) {:wait-ms 10000})]
    (is (= "done" (:status sw)))
    (is (= 6 (count (:cells sw))))
    (is (= [{:param "fast" :values [5 10 20]} {:param "slow" :values [40 60]}] (:grid sw)))
    (is (= [{:fast 5 :slow 40} {:fast 5 :slow 60} {:fast 10 :slow 40}]
           (take 3 (map :params (:cells sw))))
        "first param varies slowest")
    (is (= {"done" 6} (:counts sw)))
    (is (not (contains? (:params (:spec sw)) "fast")) "swept params aren't part of the fixed spec")
    (testing "every cell is a trial in the best cell's selection report"
      (is (= 6 (get-in sw [:best :selection :trials])))
      (is (number? (get-in sw [:best :selection :dsr]))))
    (testing "a best cell with several trades has no warning"
      (is (not (contains? (:best sw) :warning))))
    (testing "no lockbox: the best cell is flagged unprotected"
      (is (= "unprotected" (get-in sw [:best :holdout :period]))))
    (testing "re-submitting is the same sweep and runs nothing new"
      (let [calls (count (:calls @state))
            again (sweeps/submit! sys (assoc req :grid [{:param "fast" :values [5 10 20]}
                                                        {:param "slow" :values [40 60]}])
                                  {:wait-ms 10000})]
        (is (= (:id sw) (:id again)))
        (is (= calls (count (:calls @state))))))
    (testing "values are normalized (10.0 is the integer 10) so equal grids match"
      (is (= (:id sw) (:id (sweeps/submit! sys (assoc req :grid {:fast [5.0 10 20] :slow [40 60]})
                                           {:wait-ms 10000})))))
    (is (= [(:id sw)] (map :id (sweeps/list-sweeps sys {}))))
    (is (= 6 (count (bt/list-runs sys {}))))))

(deftest a-best-cell-that-traded-once-is-flagged
  (let [state (doto (stub/new-state) (swap! assoc :trades 1))
        sw (sweeps/submit! (seeded-system state) (assoc req :grid {:fast [5 10]}) {:wait-ms 10000})]
    (is (= "done" (:status sw)))
    (is (re-find #"made 1 trade: at most one position" (get-in sw [:best :warning])))
    (is (= 2 (get-in sw [:best :selection :trials])) "still the best cell, still counted")))

(deftest params-without-effect-share-a-run
  (let [state (stub/new-state)
        sys (seeded-system state)
        gated {:strategy "gated" :symbols ["SPY"]}]
    (testing "identity: x doesn't matter while use_x is off"
      (let [a (bt/identify sys (assoc gated :params {:x 1}))
            b (bt/identify sys (assoc gated :params {:x 2}))
            on (bt/identify sys (assoc gated :params {:x 1 :use_x true}))]
        (is (= (:id a) (:id b)))
        (is (= 5 (get-in a [:spec :params "x"])) "the run's spec carries the canonical value")
        (is (= 1 (get-in a [:requested-params "x"])))
        (is (= #{"x"} (:canonicalized a)))
        (is (not= (:id a) (:id on)))
        (is (= #{} (:canonicalized on)))))
    (testing "a sweep over a moot param runs once; the other cells are skipped"
      (let [sw (sweeps/submit! sys (assoc gated :grid {:use_x [false true] :x [1 2]}) {:wait-ms 10000})
            cells (:cells sw)]
        (is (= [{:use_x false :x 1} {:use_x false :x 2} {:use_x true :x 1} {:use_x true :x 2}]
               (map :params cells))
            "cells show the values as requested")
        (is (= {"done" 3 "skipped" 1} (:counts sw)))
        (is (= "same backtest as use_x=false x=1: x has no effect with these settings"
               (:error (second cells))))
        (is (= 3 (get-in sw [:best :selection :trials])) "the moot cell isn't an extra trial")))))

(deftest sweep-validation
  (let [sys (seeded-system)]
    (is (bad-request? #(sweeps/submit! sys (assoc req :grid {}) {})))
    (is (bad-request? #(sweeps/submit! sys (assoc req :grid {:nope [1 2]}) {})))
    (is (bad-request? #(sweeps/submit! sys (assoc req :grid {:fast (vec (range 1 30)) :slow (vec (range 1 30))}) {}))
        "too many cells")
    (testing "when every cell is rejected, the error names one and nothing is queued"
      (let [e (try (sweeps/submit! sys (assoc req :grid {:fast [150 200]}) {}) nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (re-find #"every cell was rejected, e.g. fast=150: fast too large" (ex-message e)))
        (is (empty? (bt/list-runs sys {})))))
    (testing "cells the strategy rejects are skipped with the reason, not run or counted"
      (let [sw (sweeps/submit! sys (assoc req :grid {:fast [5 200]}) {:wait-ms 10000})]
        (is (= "done" (:status sw)))
        (is (= {"done" 1 "skipped" 1} (:counts sw)))
        (is (= {:params {:fast 200} :skipped "fast too large" :status "skipped" :error "fast too large"}
               (second (:cells sw))))
        (is (= 1 (get-in sw [:best :selection :trials])))))))
