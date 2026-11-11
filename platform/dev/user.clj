(ns user
  (:require [assetman.platform.engine :as engine]))

(comment
  (engine/strategies engine/default-engine)
  (-> (engine/run-backtest engine/default-engine
                           {:strategy "ma_crossover" :symbols ["SPY"] :offline true})
      :stats))
