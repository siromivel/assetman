(ns assetman.platform.selection-test
  (:require [assetman.platform.backtests :as bt]
            [assetman.platform.selection :as sel]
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
