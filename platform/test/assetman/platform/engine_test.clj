(ns assetman.platform.engine-test
  (:require [assetman.platform.engine :as engine]
            [clojure.test :refer [deftest is testing]]))

(deftest python-engine-round-trip
  (testing "offline MA crossover runs through libpython-clj -> vectorbt"
    (let [res (engine/run-backtest engine/default-engine
                                   {:strategy "ma_crossover"
                                    :symbols ["SYN"]
                                    :offline true
                                    :params {:fast 10 :slow 30}})
          total (get-in res [:stats "Total Return [%]"])]
      (is (= #{:spec :stats :equity} (set (keys res))))
      (is (double? total))
      (is (Double/isFinite total))
      (is (pos? (count (get-in res [:equity :values]))))
      (is (= (count (get-in res [:equity :index]))
             (count (get-in res [:equity :values])))))))

(deftest lists-strategies
  (is (some #{"ma_crossover"} (engine/strategies engine/default-engine))))
