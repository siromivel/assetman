(ns assetman.platform.engine-test
  "Integration: the real embedded Python engine."
  (:require [assetman.platform.engine :as engine]
            [clojure.test :refer [deftest is testing]]))

(deftest python-engine-round-trip
  (testing "offline MA crossover runs through libpython-clj -> vectorbt"
    (let [res (engine/run-backtest engine/default-engine
                                   {:strategy "ma_crossover" :symbols ["SYN"] :offline true
                                    :params {:fast 10 :slow 30}})]
      (is (= #{:spec :metrics :stats :equity :assets :trades :bias} (set (keys res))))
      (is (Double/isFinite (get-in res [:metrics :total_return_pct])))
      (is (= "Start" (:name (first (:stats res)))) "stats keep vectorbt's order")
      (is (= (count (get-in res [:equity :index])) (count (get-in res [:equity :values]))))
      (is (= 10 (get-in res [:spec :params :fast]))))))

(deftest describes-strategies
  (let [ma (first (filter #(= "ma_crossover" (:name %)) (engine/strategies engine/default-engine)))]
    (is (= {:name "fast" :type "integer" :default 20 :doc "fast moving-average window (bars)" :min 1}
           (first (filter #(= "fast" (:name %)) (:params ma)))))))

(deftest code-version
  (is (re-matches #"[0-9a-f]{16}" (engine/code-version engine/default-engine))))
