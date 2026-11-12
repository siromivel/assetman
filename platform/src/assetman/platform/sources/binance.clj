(ns assetman.platform.sources.binance
  "Binance spot klines via the public market-data endpoint (no API key, not geo-fenced)."
  (:require [assetman.platform.bars :as bars]
            [assetman.platform.http :as http]
            [assetman.platform.source :as source])
  (:import (java.time Duration Instant)))

(def ^:private url "https://data-api.binance.vision/api/v3/klines")
(def ^:private api-interval
  {"1m" "1m" "5m" "5m" "15m" "15m" "1h" "1h" "4h" "4h" "1d" "1d" "1wk" "1w"})
(def ^:private page-size 1000)

(defrecord Binance []
  source/MarketHours
  (market [_ _ _] {:tz "UTC" :always_open true})
  source/Source
  (source-id [_] "binance")
  (supported-intervals [_] (set (keys api-interval)))
  (default-start [_ interval]
    (if (#{"1m" "5m" "15m"} interval)
      (.minus (Instant/now) (Duration/ofDays 90))
      (Instant/parse "2017-08-01T00:00:00Z")))
  (windows [_ {:keys [interval] :as req}]
    (source/time-windows req (.multipliedBy (bars/duration interval) page-size)))
  (fetch [_ {:keys [symbol interval ^Instant start ^Instant end]}]
    (http/get-json url {"symbol" symbol
                        "interval" (api-interval interval)
                        "startTime" (.toEpochMilli start)
                        "endTime" (dec (.toEpochMilli end))
                        "limit" page-size}))
  (records [_ _req payload]
    (if (sequential? payload)
      payload
      (throw (ex-info "expected a JSON array of klines" {:stage :parse}))))
  (record->bar [_ _req [open-time o h l c v]]
    (let [num (fn [x] (if (string? x) (Double/parseDouble x) (double x)))]
      {:ts (bars/utc (Instant/ofEpochMilli (long open-time)))
       :open (num o) :high (num h) :low (num l) :close (num c) :volume (num v)
       :adj-close nil})))
