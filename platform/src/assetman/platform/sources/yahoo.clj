(ns assetman.platform.sources.yahoo
  "Yahoo Finance chart API: equities, ETFs, indices, FX, some crypto (e.g. BTC-USD)."
  (:require [assetman.platform.bars :as bars]
            [assetman.platform.http :as http]
            [assetman.platform.source :as source])
  (:import (java.net URLEncoder)
           (java.time DayOfWeek Duration Instant LocalDate ZoneId)
           (java.time.temporal TemporalAdjusters)))

(def ^:private base-url "https://query1.finance.yahoo.com/v8/finance/chart/")
(def ^:private api-interval {"1d" "1d" "1wk" "1wk" "1h" "60m"})

(defn- local-date ^LocalDate [t tz]
  (-> (Instant/ofEpochSecond (long t)) (.atZone (ZoneId/of (or tz "UTC"))) .toLocalDate))

(defn- week-start ^LocalDate [^LocalDate d]
  (.with d (TemporalAdjusters/previousOrSame DayOfWeek/MONDAY)))

(defn- last-per-week
  "Yahoo appends the in-progress week as an extra bar stamped with the latest
  trading day (e.g. a Wednesday) next to that week's Monday bar. Keep only the
  last record of each week so it updates the week instead of adding a bar."
  [recs]
  (->> recs
       (partition-by #(when (get % "t") (week-start (local-date (get % "t") (get % "tz")))))
       (map last)))

(defn- check-error! [payload]
  (when-let [err (get-in payload ["chart" "error"])]
    (throw (ex-info (str "Yahoo error: " (get err "code") " " (get err "description"))
                    {:retryable? false :error err})))
  payload)

(defrecord Yahoo []
  source/Source
  (source-id [_] "yahoo")
  (supported-intervals [_] (set (keys api-interval)))
  (default-start [_ interval]
    ;; Yahoo only serves ~730 days of hourly data.
    (if (= "1h" interval)
      (.minus (Instant/now) (Duration/ofDays 729))
      (Instant/parse "2000-01-01T00:00:00Z")))
  (windows [_ {:keys [interval] :as req}]
    (source/time-windows req (if (= "1h" interval) (Duration/ofDays 180) (Duration/ofDays 36500))))
  (fetch [_ {:keys [symbol interval ^Instant start ^Instant end]}]
    (check-error!
     (http/get-json (str base-url (URLEncoder/encode ^String symbol "UTF-8"))
                    {"period1" (.getEpochSecond start)
                     "period2" (.getEpochSecond end)
                     "interval" (api-interval interval)
                     "events" "div,splits"
                     "includeAdjustedClose" "true"})))
  (records [_ {:keys [interval]} payload]
    (let [r   (get-in (check-error! payload) ["chart" "result" 0])
          tz  (get-in r ["meta" "exchangeTimezoneName"])
          q   (get-in r ["indicators" "quote" 0])
          adj (get-in r ["indicators" "adjclose" 0 "adjclose"])]
      (cond-> (map-indexed (fn [i t]
                             {"t" t "tz" tz
                              "open" (get-in q ["open" i]) "high" (get-in q ["high" i])
                              "low" (get-in q ["low" i]) "close" (get-in q ["close" i])
                              "volume" (get-in q ["volume" i]) "adjclose" (get adj i)})
                           (get r "timestamp"))
        (= "1wk" interval) last-per-week)))
  (record->bar [_ {:keys [interval]} rec]
    (let [missing (filterv #(nil? (get rec %)) ["t" "open" "high" "low" "close" "volume"])]
      (when (seq missing)
        (throw (ex-info (str "null fields: " missing) {:stage :parse})))
      (let [t (Instant/ofEpochSecond (long (get rec "t")))]
        {:ts (case interval
               "1wk" (.atStartOfDay (week-start (local-date (get rec "t") (get rec "tz"))))
               "1d" (.atStartOfDay (local-date (get rec "t") (get rec "tz")))
               (bars/utc t))
         :open (double (get rec "open"))
         :high (double (get rec "high"))
         :low (double (get rec "low"))
         :close (double (get rec "close"))
         :volume (double (get rec "volume"))
         :adj-close (some-> (get rec "adjclose") double)}))))
