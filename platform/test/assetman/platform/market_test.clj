(ns assetman.platform.market-test
  (:require [assetman.platform.market :as m]
            [assetman.platform.source :as source]
            [assetman.platform.sources.yahoo :as yahoo]
            [clojure.test :refer [deftest is testing]])
  (:import (java.time Duration Instant)))

(defn- t [s] (Instant/parse s))
(def ^:private d30 (Duration/ofMinutes 30))
(def ^:private d2 (Duration/ofMinutes 2))
(def ^:private tokyo {:tz "Asia/Tokyo" :open "09:00" :close "15:30"})

(deftest us-session
  (testing "a daily bar counts once the close (16:00 New York) plus the delay has passed"
    ;; Thu 2026-11-12, EST: close 21:00Z, due 21:30Z
    (is (= (t "2026-11-12T21:00:00Z") (m/latest-close m/us-equities "1d" (t "2026-11-12T21:45:00Z") d30)))
    (is (= (t "2026-11-11T21:00:00Z") (m/latest-close m/us-equities "1d" (t "2026-11-12T21:15:00Z") d30)))
    (is (= (t "2026-11-12T21:30:00Z") (m/next-due m/us-equities "1d" (t "2026-11-12T21:15:00Z") d30))))
  (testing "daylight saving moves the UTC time: EDT close is 20:00Z"
    (is (= (t "2026-07-15T20:00:00Z") (m/latest-close m/us-equities "1d" (t "2026-07-15T20:45:00Z") d30))))
  (testing "weekends: Friday's close is the latest; Monday's is next"
    (is (= (t "2026-11-13T21:00:00Z") (m/latest-close m/us-equities "1d" (t "2026-11-15T12:00:00Z") d30)))
    (is (= (t "2026-11-16T21:30:00Z") (m/next-due m/us-equities "1d" (t "2026-11-14T03:00:00Z") d30))))
  (testing "hourly bars run from the open; the last one ends at the close"
    ;; 12:00 EST minus the 30 min delay = 11:30 local: the 10:30–11:30 bar (16:30Z) is the newest
    (is (= (t "2026-11-12T16:30:00Z") (m/latest-close m/us-equities "1h" (t "2026-11-12T17:00:00Z") d30)))
    (is (= (t "2026-11-12T21:00:00Z") (m/latest-close m/us-equities "1h" (t "2026-11-12T23:00:00Z") d30)))
    (is (= (t "2026-11-13T16:00:00Z") (m/next-due m/us-equities "1h" (t "2026-11-12T23:00:00Z") d30))))
  (testing "weekly bars complete at Friday's close"
    (is (= (t "2026-11-06T21:00:00Z") (m/latest-close m/us-equities "1wk" (t "2026-11-12T23:00:00Z") d30)))))

(deftest other-markets
  (testing "Tokyo closes 15:30 JST = 06:30Z"
    (is (= (t "2026-11-12T06:30:00Z") (m/latest-close tokyo "1d" (t "2026-11-12T07:05:00Z") d30)))
    (is (= (t "2026-11-11T06:30:00Z") (m/latest-close tokyo "1d" (t "2026-11-12T06:50:00Z") d30))))
  (testing "24/7: UTC bar boundaries"
    (is (= (t "2026-11-12T15:00:00Z") (m/latest-close m/always-open "1h" (t "2026-11-12T15:35:00Z") d2)))
    (is (= (t "2026-11-12T14:00:00Z") (m/latest-close m/always-open "1h" (t "2026-11-12T15:01:00Z") d2)))
    (is (= (t "2026-11-12T00:00:00Z") (m/latest-close m/always-open "1d" (t "2026-11-12T15:35:00Z") d2)))
    (is (= (t "2026-11-12T12:00:00Z") (m/latest-close m/always-open "4h" (t "2026-11-12T15:35:00Z") d2)))
    (is (= (t "2026-11-09T00:00:00Z") (m/latest-close m/always-open "1wk" (t "2026-11-12T15:35:00Z") d2)))
    (is (= (t "2026-11-12T16:02:00Z") (m/next-due m/always-open "1h" (t "2026-11-12T15:35:00Z") d2)))
    (is (= (t "2026-11-16T00:02:00Z") (m/next-due m/always-open "1wk" (t "2026-11-12T15:35:00Z") d2))))
  (is (= "Asia/Tokyo 09:00–15:30" (m/label tokyo)))
  (is (= "24/7 UTC" (m/label m/always-open))))

(deftest yahoo-market-hours
  (let [y (yahoo/->Yahoo)
        meta (fn [m] {"chart" {"result" [{"meta" m}]}})]
    (testing "from the chart metadata: exchange timezone and today's regular session"
      (is (= {:tz "Asia/Tokyo" :open "09:00" :close "15:30"}
             (source/market y "7203.T" (meta {"exchangeTimezoneName" "Asia/Tokyo" "instrumentType" "EQUITY"
                                               "currentTradingPeriod" {"regular" {"start" 1794528000
                                                                                  "end" 1794551400}}}))))
      (is (= m/us-equities
             (source/market y "SPY" (meta {"exchangeTimezoneName" "America/New_York"
                                           "currentTradingPeriod" {"regular" {"start" 1794493800
                                                                              "end" 1794517200}}}))))
      (is (= m/always-open (source/market y "BTC-USD" (meta {"instrumentType" "CRYPTOCURRENCY"})))))
    (testing "without a payload: a guess from the ticker"
      (is (= "Asia/Tokyo" (:tz (source/market y "7203.T" nil))))
      (is (= "Europe/London" (:tz (source/market y "VOD.L" nil))))
      (is (= m/us-equities (source/market y "SPY" nil)))
      (is (= m/always-open (source/market y "BTC-USD" nil)))
      (is (= m/always-open (source/market y "EURUSD=X" nil))))))
