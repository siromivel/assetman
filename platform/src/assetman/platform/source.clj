(ns assetman.platform.source
  "The extension point for data feeds.

  Adding a feed = implementing `Source` (see sources/yahoo.clj, sources/binance.clj)
  and registering it in assetman.platform.system/sources. The pipeline (etl.clj)
  handles retries, batching, storage and the dead-letter queue.

  A request is {:symbol str :interval str :start Instant :end Instant}, end-exclusive."
  (:import (java.time Duration Instant)))

(defprotocol Source
  (source-id [src] "Stable id used in storage paths and the catalog, e.g. \"yahoo\".")
  (supported-intervals [src] "Set of canonical intervals (see bars/intervals).")
  (default-start [src interval] "Instant to backfill from when no start is given.")
  (windows [src req] "Split a request into sub-requests the API can serve in one call.")
  (fetch [src req]
    "Perform one API call for a window and return the decoded payload. Throw ex-info on
    failure; set {:retryable? true} for transient errors (429/5xx). Non-ex-info
    exceptions (I/O, timeouts) are treated as retryable. When the feed says the
    symbol doesn't exist, set {:unknown-symbol? true} (and say so in the message):
    the ingest stops there instead of dead-lettering every window.")
  (records [src req payload]
    "Split a payload into raw records. Records must be plain JSON data (string keys,
    vectors, numbers, strings) because they are stored verbatim in the DLQ.")
  (record->bar [src req record]
    "The per-feed serializer: one raw record -> canonical bar (see bars ns). Throw on
    malformed input; the record is dead-lettered and can be replayed after a fix."))

(defprotocol MarketHours
  "Optional: when the feed's instruments trade, for refresh scheduling (see market.clj)."
  (market [src symbol payload]
    "{:tz :open :close} for a session market (Mon–Fri, exchange-local times) or
    {:tz \"UTC\" :always_open true}. `payload` is a fetched payload when one is at
    hand (read the exchange's hours from it); nil means guess from the symbol.
    Sources that don't implement it report nil (unknown)."))

(extend-protocol MarketHours
  Object
  (market [_ _ _] nil))

(defn time-windows
  "Chop [start, end) into consecutive windows of at most `step`."
  [{:keys [^Instant start ^Instant end] :as req} ^Duration step]
  (->> (iterate #(.plus ^Instant % step) start)
       (take-while #(.isBefore ^Instant % end))
       (mapv (fn [^Instant s]
               (let [e (.plus s step)]
                 (assoc req :start s :end (if (.isAfter e end) end e)))))))
