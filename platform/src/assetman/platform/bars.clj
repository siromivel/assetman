(ns assetman.platform.bars
  "Canonical bar schema shared by every source, the store and the engine.

  A bar is a map:
    :ts         java.time.LocalDateTime, UTC bar-open time. For 1d/1wk bars it is
                the exchange-local session date at 00:00 (date semantics).
    :open :high :low :close :volume   finite doubles
    :adj-close  double or nil (split/dividend adjusted close, if the feed has one)"
  (:require [clojure.string :as str])
  (:import (java.time Duration Instant LocalDate LocalDateTime ZoneOffset)))

(def intervals
  "Canonical interval name -> nominal bar duration."
  {"1m"  (Duration/ofMinutes 1)
   "5m"  (Duration/ofMinutes 5)
   "15m" (Duration/ofMinutes 15)
   "1h"  (Duration/ofHours 1)
   "4h"  (Duration/ofHours 4)
   "1d"  (Duration/ofDays 1)
   "1wk" (Duration/ofDays 7)})

(defn duration ^Duration [interval]
  (or (intervals interval)
      (throw (ex-info (str "unknown interval " (pr-str interval)
                           "; expected one of " (str/join ", " (keys intervals)))
                      {:type :bad-request :interval interval}))))

(defn utc ^LocalDateTime [^Instant i] (LocalDateTime/ofInstant i ZoneOffset/UTC))
(defn ->instant ^Instant [^LocalDateTime t] (.toInstant t ZoneOffset/UTC))

(defn parse-instant
  "Accepts an Instant, an ISO date (2024-01-31) or an ISO instant (2024-01-31T00:00:00Z)."
  ^Instant [x]
  (cond
    (nil? x) nil
    (instance? Instant x) x
    (re-matches #"\d{4}-\d{2}-\d{2}" x) (.toInstant (.atStartOfDay (LocalDate/parse x)) ZoneOffset/UTC)
    :else (Instant/parse x)))

(defn- finite? [x] (and (number? x) (Double/isFinite (double x))))

(defn problems
  "Seq of human-readable problems with `bar`; empty when valid."
  [{:keys [ts open high low close adj-close volume]}]
  (let [prices [open high low close]
        tol    (fn [x] (* 1e-6 (Math/abs (double x))))]
    (cond-> []
      (not (instance? LocalDateTime ts))
      (conj "ts must be a LocalDateTime")

      (not-every? finite? prices)
      (conj "open/high/low/close must be finite numbers")

      (not (and (finite? volume) (>= volume 0)))
      (conj "volume must be a finite number >= 0")

      (and (some? adj-close) (not (finite? adj-close)))
      (conj "adj-close must be finite when present")

      (and (every? finite? prices)
           (or (< (+ high (tol high)) (max open close low))
               (> (- low (tol low)) (min open close high))))
      (conj "high/low inconsistent with open/close"))))

(defn validate!
  "Returns `bar` or throws ex-info with {:stage :validate}."
  [bar]
  (let [p (problems bar)]
    (when (seq p)
      (throw (ex-info (str/join "; " p) {:stage :validate})))
    bar))

(defn instant->date
  "UTC calendar date of an Instant."
  ^LocalDate [^Instant i]
  (LocalDate/ofInstant i ZoneOffset/UTC))
