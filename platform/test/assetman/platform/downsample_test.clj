(ns assetman.platform.downsample-test
  (:require [assetman.platform.backtests :as backtests]
            [clojure.test :refer [deftest is]]))

(deftest keeps-extremes-and-endpoints
  (let [n 10000
        values (vec (for [i (range n)] (cond (= i 4321) -50.0 (= i 777) 999.0 :else (double (mod i 7)))))
        eq {:index (vec (range n)) :values values :benchmark (vec (repeat n 1.0))
            :benchmark_vol_target (vec (repeat n 2.0))}
        out (backtests/downsample-equity eq 300)]
    (is (<= (count (:values out)) 301))
    (is (= n (:downsampled_from out)))
    (is (= (count (:index out)) (count (:values out)) (count (:benchmark out)) (count (:benchmark_vol_target out))))
    (is (= [0 (dec n)] [(first (:index out)) (peek (:index out))]))
    (is (some #{-50.0} (:values out)))
    (is (some #{999.0} (:values out)))
    (is (apply < (:index out)))
    (is (= eq (backtests/downsample-equity eq 20000)))
    (is (= eq (backtests/downsample-equity eq nil)))))
