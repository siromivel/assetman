(ns user
  (:require [assetman.platform.catalog :as catalog]
            [assetman.platform.engine :as engine]
            [assetman.platform.etl :as etl]
            [assetman.platform.store :as store]
            [assetman.platform.system :as system]))

(comment
  (def sys (system/open))

  (etl/ingest! sys {:source "yahoo" :symbol "SPY" :interval "1d"})
  (etl/ingest! sys {:source "binance" :symbol "BTCUSDT" :interval "4h" :start "2024-01-01"})
  (catalog/all-series (:catalog sys))
  (catalog/dead-letters (:catalog sys) {})
  (etl/retry-dead-letters! sys {})
  (take 3 (store/read-bars (:data-dir sys) {:source "yahoo" :symbol "SPY" :interval "1d"}))

  (-> (engine/run-backtest engine/default-engine
                           {:strategy "ma_crossover" :symbols ["SPY"] :data_dir (:data-dir sys)})
      :stats))

(comment
  ;; registry + API
  (require '[assetman.platform.backtests :as backtests] '[assetman.platform.api :as api])
  (def server (api/start! sys {:port 8080}))
  (.stop server)
  (backtests/submit! sys {:strategy "ma_crossover" :symbols ["SPY"] :params {:fast 10}}
                     {:wait-ms 60000 :result? true})
  (backtests/list-runs sys {:symbol "SPY"}))
