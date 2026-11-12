(ns assetman.platform.market
  "Trading calendars for refresh scheduling. Bars are stored in UTC throughout;
  only *when* a new bar is expected depends on the market's local hours.

  A market is either
    {:tz \"America/New_York\" :open \"09:30\" :close \"16:00\"}   a session market, Mon–Fri
    {:tz \"UTC\" :always_open true}                              24/7 (crypto)
  Sessions are in the exchange's own timezone, so daylight saving is handled by
  the zone rules. Holidays aren't modelled: on one, a refresh just finds nothing
  new.

  Bar closes per interval:
    session, intraday   every interval from the open, plus the close (a short last bar)
    session, 1d         the close of each weekday
    session, 1wk        Friday's close
    24/7                every interval boundary in UTC (weeks start Monday 00:00 UTC)"
  (:require [assetman.platform.bars :as bars])
  (:import (java.time DayOfWeek Duration Instant LocalDate LocalTime ZoneId ZoneOffset ZonedDateTime)
           (java.time.temporal TemporalAdjusters)))

(def us-equities {:tz "America/New_York" :open "09:30" :close "16:00"})
(def always-open {:tz "UTC" :always_open true})

(def session-delay
  "After a session closes, give the feed this long to publish the final bar."
  (Duration/ofMinutes 30))
(def always-open-delay (Duration/ofMinutes 2))

(defn delay-for ^Duration [market session-minutes]
  (if (:always_open market)
    always-open-delay
    (if session-minutes (Duration/ofMinutes session-minutes) session-delay)))

(defn label
  "'24/7 UTC' or 'Asia/Tokyo 09:00–15:30'."
  [{:keys [tz open close always_open]}]
  (if always_open (str "24/7 " tz) (str tz " " open "–" close)))

(defn- weekday? [^LocalDate d]
  (not (#{DayOfWeek/SATURDAY DayOfWeek/SUNDAY} (.getDayOfWeek d))))

(defn- at ^Instant [^LocalDate d ^String hhmm ^ZoneId z]
  (.toInstant (ZonedDateTime/of d (LocalTime/parse hhmm) z)))

(defn- session-closes
  "Bar close instants on local date `d`, in order."
  [{:keys [open close]} ^ZoneId z ^LocalDate d interval]
  (let [^Duration dur (bars/duration interval)]
    (cond
      (not (weekday? d)) []
      (= "1wk" interval) (if (= DayOfWeek/FRIDAY (.getDayOfWeek d)) [(at d close z)] [])
      (not (neg? (compare dur (Duration/ofDays 1)))) [(at d close z)]
      :else (let [o (at d open z) c (at d close z)]
              (conj (vec (take-while #(.isBefore ^Instant % c) (rest (iterate #(.plus ^Instant % dur) o))))
                    c)))))

(defn- floor-utc
  "Start of the 24/7 bar containing t (its open = the previous bar's close)."
  ^Instant [^Instant t interval]
  (if (= "1wk" interval)
    (-> (.atZone t ZoneOffset/UTC) .toLocalDate
        (.with (TemporalAdjusters/previousOrSame DayOfWeek/MONDAY))
        (.atStartOfDay ZoneOffset/UTC) .toInstant)
    (let [s (.toSeconds (bars/duration interval))]
      (Instant/ofEpochSecond (* s (quot (.getEpochSecond t) s))))))

(defn- scan-closes
  "The first bar close from local day `t` onward (`step` +1) or backward (-1) that
  satisfies `ok?` (scans at most 15 days)."
  [market interval ^Instant t step ok?]
  (let [z (ZoneId/of (:tz market))
        today (.toLocalDate (.atZone t z))]
    (some (fn [d] (let [cs (session-closes market z d interval)]
                    (first (filter ok? (if (neg? step) (rseq cs) cs)))))
          (map #(.plusDays today (* step %)) (range 0 15)))))

(defn latest-close
  "When the newest bar that should be complete by `now` closed (a close only counts
  once close + `delay` ≤ now)."
  ^Instant [market interval ^Instant now ^Duration delay]
  (let [t (.minus now delay)]
    (if (:always_open market)
      (floor-utc t interval)
      (scan-closes market interval t -1 #(not (.isAfter ^Instant % t))))))

(defn next-due
  "The next time a new bar becomes due (its close + `delay`) after `now`."
  ^Instant [market interval ^Instant now ^Duration delay]
  (let [t (.minus now delay)]
    (.plus ^Instant (if (:always_open market)
                      (.plus (floor-utc t interval) (bars/duration interval))
                      (scan-closes market interval t 1 #(.isAfter ^Instant % t)))
           delay)))
