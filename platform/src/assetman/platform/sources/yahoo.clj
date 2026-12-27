(ns assetman.platform.sources.yahoo
  "Yahoo Finance chart API: equities, ETFs, indices, FX, some crypto (e.g. BTC-USD)."
  (:require [assetman.platform.bars :as bars]
            [assetman.platform.http :as http]
            [assetman.platform.market :as market]
            [assetman.platform.source :as source]
            [clojure.string :as str])
  (:import (java.net URLEncoder)
           (java.time DayOfWeek Duration Instant LocalDate ZoneId ZoneOffset)
           (java.time.temporal TemporalAdjusters)))

(def ^:private base-url "https://query1.finance.yahoo.com/v8/finance/chart/")
(def ^:private api-interval {"1d" "1d" "1wk" "1wk" "1h" "60m"})

(defn- local-date ^LocalDate [t tz]
  (-> (Instant/ofEpochSecond (long t)) (.atZone (ZoneId/of (or tz "UTC"))) .toLocalDate))

(defn- week-start ^LocalDate [^LocalDate d]
  (.with d (TemporalAdjusters/previousOrSame DayOfWeek/MONDAY)))

(defn whole-weeks
  "A weekly request widened to whole Monday-to-Sunday weeks (never past now). Yahoo's
  weeks start on the weekday the request does: asked from a Saturday, it returns
  Saturday-to-Friday bars, and dating those by their Monday shows a strategy the
  prices of the week after."
  [{:keys [^Instant start ^Instant end] :as req} ^Instant now]
  (let [monday #(.toInstant (.atStartOfDay (week-start (bars/instant->date %))) ZoneOffset/UTC)
        week-end (if (= end (monday end)) end (monday (.plus end (Duration/ofDays 7))))]
    (assoc req :start (monday start) :end (if (.isAfter ^Instant week-end now) now week-end))))

(defn- check-mondays!
  "Weekly records must be dated Mondays, except the last, which can be the week in
  progress. Any other date means other weeks than ours, so nothing is kept."
  [recs]
  (when-let [odd (seq (for [{:strs [t tz]} (butlast recs)
                            :when t
                            :let [d (local-date t tz)]
                            :when (not= d (week-start d))]
                        d))]
    (throw (ex-info (str "weekly bars must be dated Mondays; " (count odd) " of " (count recs)
                         " aren't, e.g. " (first odd) " (" (.getDayOfWeek ^LocalDate (first odd)) ")")
                    {:stage :parse})))
  recs)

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

(defn fetch-error
  "Yahoo's 404 for an unknown (or delisted) symbol as an :unknown-symbol? error
  carrying its description; any other error unchanged."
  [symbol e]
  (let [{:keys [status json]} (ex-data e)
        err (get-in json ["chart" "error"])]
    (if (and (= 404 status) (= "Not Found" (get err "code")))
      (ex-info (str "Yahoo has no symbol " symbol " (" (get err "description" "Not Found") ")")
               (assoc (ex-data e) :unknown-symbol? true :retryable? false)
               e)
      e)))

(def ^:private suffix-markets
  "Regular sessions by ticker suffix, used until a fetch reports the exchange's own."
  {".T" {:tz "Asia/Tokyo" :open "09:00" :close "15:30"}
   ".L" {:tz "Europe/London" :open "08:00" :close "16:30"}
   ".HK" {:tz "Asia/Hong_Kong" :open "09:30" :close "16:00"}
   ".TO" {:tz "America/Toronto" :open "09:30" :close "16:00"}
   ".DE" {:tz "Europe/Berlin" :open "09:00" :close "17:30"}
   ".F" {:tz "Europe/Berlin" :open "08:00" :close "22:00"}
   ".PA" {:tz "Europe/Paris" :open "09:00" :close "17:30"}
   ".AS" {:tz "Europe/Amsterdam" :open "09:00" :close "17:30"}
   ".MI" {:tz "Europe/Rome" :open "09:00" :close "17:30"}
   ".MC" {:tz "Europe/Madrid" :open "09:00" :close "17:30"}
   ".SW" {:tz "Europe/Zurich" :open "09:00" :close "17:30"}
   ".AX" {:tz "Australia/Sydney" :open "10:00" :close "16:00"}
   ".SS" {:tz "Asia/Shanghai" :open "09:30" :close "15:00"}
   ".SZ" {:tz "Asia/Shanghai" :open "09:30" :close "15:00"}
   ".KS" {:tz "Asia/Seoul" :open "09:00" :close "15:30"}
   ".NS" {:tz "Asia/Kolkata" :open "09:15" :close "15:30"}
   ".BO" {:tz "Asia/Kolkata" :open "09:15" :close "15:30"}})

(defn- guess-market [^String symbol]
  (cond
    (re-find #"-USD[TC]?$" symbol) market/always-open          ; BTC-USD
    (str/ends-with? symbol "=X") market/always-open            ; FX: 24/5
    :else (or (some (fn [[sfx m]] (when (str/ends-with? symbol sfx) m)) suffix-markets)
              market/us-equities)))

(defn- hhmm [epoch tz]
  (let [t (.toLocalTime (.atZone (Instant/ofEpochSecond (long epoch)) (ZoneId/of tz)))]
    (format "%02d:%02d" (.getHour t) (.getMinute t))))

(defn- market-from-meta
  "The exchange's timezone and today's regular session, from the chart metadata."
  [payload]
  (let [meta (get-in payload ["chart" "result" 0 "meta"])
        tz (get meta "exchangeTimezoneName")
        {:strs [start end]} (get-in meta ["currentTradingPeriod" "regular"])]
    (cond
      (#{"CRYPTOCURRENCY" "CURRENCY"} (get meta "instrumentType")) market/always-open
      (and tz start end) {:tz tz :open (hhmm start tz) :close (hhmm end tz)})))

(defrecord Yahoo []
  source/MarketHours
  (market [_ symbol payload]
    (or (some-> payload market-from-meta) (guess-market symbol)))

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
  (fetch [_ {:keys [symbol interval] :as req}]
    (let [{:keys [^Instant start ^Instant end]} (if (= "1wk" interval) (whole-weeks req (Instant/now)) req)]
      (check-error!
       (try
         (http/get-json (str base-url (URLEncoder/encode ^String symbol "UTF-8"))
                        {"period1" (.getEpochSecond start)
                         "period2" (.getEpochSecond end)
                         "interval" (api-interval interval)
                         "events" "div,splits"
                         "includeAdjustedClose" "true"})
         (catch clojure.lang.ExceptionInfo e (throw (fetch-error symbol e)))))))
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
        (= "1wk" interval) (-> check-mondays! last-per-week))))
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
