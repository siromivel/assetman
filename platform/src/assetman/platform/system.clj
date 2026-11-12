(ns assetman.platform.system
  "Wiring: data dir, catalog, registered sources, engine, backtest and ingest workers."
  (:require [assetman.platform.backtests :as backtests]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.engine :as engine]
            [assetman.platform.ingest :as ingest]
            [assetman.platform.sources.binance :as binance]
            [assetman.platform.sources.yahoo :as yahoo]
            [clojure.java.io :as io]))

(def sources
  "Registered data feeds, by source id. Add new feeds here."
  {"yahoo" (yahoo/->Yahoo)
   "binance" (binance/->Binance)})

(defn data-dir []
  (or (System/getenv "ASSETMAN_DATA_DIR") "data"))

(defn open
  ([] (open {}))
  ([{:keys [data-dir sources engine] :or {sources sources engine engine/default-engine}}]
   (let [dir (io/file (or data-dir (assetman.platform.system/data-dir)))]
     (.mkdirs dir)
     {:data-dir (.getCanonicalPath dir)
      :catalog (catalog/open! (io/file dir "catalog.sqlite"))
      :sources sources
      :engine engine
      :executor (backtests/executor)
      :ingest-executor (ingest/executor)})))
