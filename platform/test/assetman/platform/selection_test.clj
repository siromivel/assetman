(ns assetman.platform.selection-test
  (:require [assetman.platform.backtests :as bt]
            [assetman.platform.selection :as sel]
            [assetman.platform.stub-engine :as stub]
            [assetman.platform.test-util :refer [seeded-system with-temp-dirs]]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each with-temp-dirs)

(defn- close? [a b tol] (< (Math/abs (- (double a) (double b))) tol))

(deftest normal-distribution
  (is (close? 0.5 (sel/normal-cdf 0.0) 1e-7))
  (is (close? 0.975 (sel/normal-cdf 1.959964) 1e-6))
  (is (close? 1.959964 (sel/normal-inv 0.975) 1e-5))
  (is (close? -2.326348 (sel/normal-inv 0.01) 1e-5))
  (doseq [p [0.001 0.1 0.5 0.9 0.999]]
    (is (close? p (sel/normal-cdf (sel/normal-inv p)) 1e-6))))

(deftest probabilistic-and-deflated-sharpe
  (let [obs {:sr 0.05 :n 1000 :skew 0.0 :kurtosis 3.0}]
    (testing "PSR: SR 0.05/bar over 1000 bars is ~1.58 standard errors above 0"
      (is (close? 0.943 (sel/psr obs 0.0) 0.005)))
    (testing "fat tails and negative skew lower confidence"
      (is (< (sel/psr (assoc obs :skew -1.0 :kurtosis 10.0) 0.0) (sel/psr obs 0.0))))
    (testing "more trials raise the bar the observed Sharpe must clear"
      (let [one (sel/report {:sr_period 0.05 :n_obs 1000} [0.05])
            many (sel/report {:sr_period 0.05 :n_obs 1000} (map #(* 0.01 %) (range -5 6)))]
        (is (= 1 (:trials one)))
        (is (= (:psr one) (:dsr one)) "a single trial isn't deflated")
        (is (= 11 (:trials many)))
        (is (pos? (:expected_max_sharpe many)))
        (is (< (:dsr many) (:psr many)))))))

(deftest trials-come-from-the-registry
  (let [sys (seeded-system)
        run #(bt/submit! sys {:strategy "ma_crossover" :symbols ["SPY"] :params {:fast %}}
                         {:wait-ms 5000 :result? true})
        a (run 10)]
    (is (= 1 (get-in (bt/get-run sys (:id a)) [:selection :trials])))
    (run 20)
    (run 30)
    (testing "every parameter variant on the same data counts as a trial"
      (let [s (:selection (bt/get-run sys (:id a)))]
        (is (= 3 (:trials s)))
        (is (< (:dsr s) (:psr s)))))
    (testing "other tickers are a different family"
      (bt/submit! sys {:strategy "ma_crossover" :symbols ["QQQ"]} {:wait-ms 5000})
      (is (= 3 (get-in (bt/get-run sys (:id a)) [:selection :trials]))))))

(deftest all-strategies-counts-every-strategy-on-the-same-data
  (let [sys (seeded-system)
        run (fn [m] (bt/submit! sys (merge {:symbols ["SPY"]} m) {:wait-ms 5000}))
        a (run {:strategy "ma_crossover" :params {:fast 10}})]
    (run {:strategy "ma_crossover" :params {:fast 20}})
    (run {:strategy "gated" :params {:use_x true :x 7}})
    (run {:strategy "gated" :params {:use_x true :x 8}})
    (testing "not other tickers or dates"
      (run {:strategy "gated" :symbols ["QQQ"]})
      (run {:strategy "gated" :start "2024-01-01" :end "2024-01-20"}))
    (let [s (:selection (bt/get-run sys (:id a)))
          all (:all_strategies s)]
      (is (= 2 (:trials s)) "the strategy's own variants")
      (is (= 4 (:trials all)) "every strategy's variants on the same tickers and dates")
      (is (= {:counted "backtests" :dates "same" :start nil :end nil :strategies "all"} (:scope all)))
      (is (< (:dsr all) (:psr all))))))

(deftest families-are-per-date-range
  (let [sys (seeded-system)
        run (fn [m] (bt/submit! sys (merge {:strategy "ma_crossover" :symbols ["SPY"]} m) {:wait-ms 5000}))
        sel #(:selection (bt/get-run sys (:id %)))
        open (run {})
        a (run {:start "2024-01-01" :end "2024-01-20"})
        b (run {:start "2024-01-05" :end "2024-01-20"})
        open-end (run {:start "2024-01-01"})]
    (testing "different ranges have separate counts; null dates match only null"
      (doseq [r [open a b open-end]]
        (is (= 1 (:trials (sel r))))
        (is (= 4 (:trials_any_range (sel r))))))
    (testing "equivalent spellings of a date are the same range"
      (run {:start "2024-01-01T00:00:00Z" :end "2024-01-20" :params {:fast 10}})
      (is (= 2 (:trials (sel a))))
      (is (= 1 (:trials (sel b)) (:trials (sel open)) (:trials (sel open-end)))))
    (testing "the report says what it counted"
      (is (= {:counted "backtests" :dates "same" :start "2024-01-01T00:00:00" :end "2024-01-20T00:00:00"}
             (:scope (sel a))))
      (is (= {:counted "backtests" :dates "same" :start nil :end nil} (:scope (sel open)))))))

(deftest reruns-of-a-spec-are-one-trial
  (let [state (stub/new-state)
        sys (seeded-system state)
        run #(bt/submit! sys {:strategy "ma_crossover" :symbols ["SPY"] :params {:fast %}} {:wait-ms 5000})
        old (run 10)]
    (run 20)
    (let [before (:selection (bt/get-run sys (:id old)))]
      (is (= 2 (:trials before)))
      (swap! state assoc :version "v2")
      (let [rerun (run 10)]
        (is (not= (:id old) (:id rerun)))
        (doseq [r [old rerun]]
          (is (= before (:selection (bt/get-run sys (:id r))))))))))

(deftest synthetic-runs-are-a-separate-family
  (let [sys (seeded-system)
        run #(bt/submit! sys (merge {:strategy "ma_crossover" :symbols ["SPY"]} %) {:wait-ms 5000})
        real (run {})
        synthetic (run {:offline true})]
    (run {:offline true :params {:fast 10}})
    (is (= [1 1] ((juxt :trials :trials_any_range) (:selection (bt/get-run sys (:id real))))))
    (is (= [2 2] ((juxt :trials :trials_any_range) (:selection (bt/get-run sys (:id synthetic))))))))

(deftest walk-forward-report-scope
  (let [sys (seeded-system)
        wf {:strategy "ma_crossover" :symbols ["SPY"] :interval "1d" :source "yahoo" :spec {:offline false}}]
    (is (= {:counted "walk_forwards" :dates "any"}
           (:scope (sel/for-walk-forward (:catalog sys) wf {:sr_period 0.05 :n_obs 1000}))))
    (is (= {:counted "walk_forwards" :dates "any" :strategies "all"}
           (get-in (sel/for-walk-forward (:catalog sys) wf {:sr_period 0.05 :n_obs 1000}) [:all_strategies :scope])))
    (is (nil? (sel/for-walk-forward (:catalog sys) wf {:sr_period nil})))))
