(ns assetman.platform.sources-test
  (:require [assetman.platform.bars :as bars]
            [assetman.platform.source :as source]
            [assetman.platform.sources.binance :as binance]
            [assetman.platform.sources.yahoo :as yahoo]
            [assetman.platform.test-util :refer [fixture]]
            [clojure.test :refer [deftest is testing]]
            [jsonista.core :as json])
  (:import (java.time Instant LocalDateTime)))

(defn- run-serializer [src req payload]
  (for [rec (source/records src req payload)]
    (try {:bar (bars/validate! (source/record->bar src req rec))}
         (catch Exception e {:error (ex-message e) :stage (:stage (ex-data e))}))))

(deftest yahoo-serializer
  (let [src (yahoo/->Yahoo)
        req {:symbol "SPY" :interval "1d"}
        [a b c] (run-serializer src req (fixture "yahoo_spy_1d.json"))]
    (testing "daily bars are keyed by exchange-local session date"
      ;; 1730122200 = 2024-10-28 13:30 UTC = 09:30 New York
      (is (= (LocalDateTime/parse "2024-10-28T00:00") (get-in a [:bar :ts])))
      (is (= 580.83 (get-in a [:bar :close])))
      (is (= 567.73 (get-in a [:bar :adj-close]))))
    (is (= 30174700.0 (get-in a [:bar :volume])))
    (is (:bar b))
    (testing "null OHLC values are rejected at parse stage"
      (is (= :parse (:stage c)))
      (is (re-find #"open" (:error c))))))

(deftest yahoo-intraday-uses-utc
  (let [src (yahoo/->Yahoo)
        rec {"t" 1730122200 "tz" "America/New_York" "open" 1 "high" 1 "low" 1 "close" 1 "volume" 0}]
    (is (= (LocalDateTime/parse "2024-10-28T13:30")
           (:ts (source/record->bar src {:interval "1h"} rec))))))

(deftest yahoo-weekly-in-progress-bar-updates-its-week
  ;; Monday 2026-11-02, Monday 2026-11-09, then the live bar stamped Wednesday 2026-11-11
  ;; (09:30 New York each). The live bar must replace the 11-09 week, not add a week.
  (let [ts [1793629800 1794234600 1794407400]
        payload {"chart" {"result" [{"meta" {"exchangeTimezoneName" "America/New_York"}
                                     "timestamp" ts
                                     "indicators" {"quote" [{"open" [10 20 30] "high" [10 20 30] "low" [10 20 30]
                                                             "close" [10 20 30] "volume" [1 1 1]}]
                                                   "adjclose" [{"adjclose" [10 20 30]}]}}]}}
        bars (map :bar (run-serializer (yahoo/->Yahoo) {:symbol "SPY" :interval "1wk"} payload))]
    (is (= [(LocalDateTime/parse "2026-11-02T00:00") (LocalDateTime/parse "2026-11-09T00:00")]
           (map :ts bars)))
    (is (= [10.0 30.0] (map :close bars)) "the latest data for the week wins")))

(deftest yahoo-api-error-is-not-retryable
  (let [e (try (source/records (yahoo/->Yahoo) {}
                               {"chart" {"result" nil "error" {"code" "Not Found" "description" "No data found"}}})
               nil
               (catch clojure.lang.ExceptionInfo e e))]
    (is (false? (:retryable? (ex-data e))))))

(deftest binance-serializer
  (let [src (binance/->Binance)
        [a _ c] (run-serializer src {:symbol "BTCUSDT" :interval "1d"} (fixture "binance_btcusdt_1d.json"))]
    (is (= (LocalDateTime/parse "2026-11-09T00:00") (get-in a [:bar :ts])))
    (is (= 75368.41 (get-in a [:bar :close])))
    (is (nil? (get-in a [:bar :adj-close])))
    (testing "high below low is a validation failure"
      (is (= :validate (:stage c))))))

(deftest records-survive-json-round-trip
  (testing "DLQ stores records as JSON; replay must parse them identically"
    (doseq [[src file] [[(yahoo/->Yahoo) "yahoo_spy_1d.json"] [(binance/->Binance) "binance_btcusdt_1d.json"]]
            :let [req {:interval "1d"}]
            rec (take 2 (source/records src req (fixture file)))]
      (is (= (source/record->bar src req rec)
             (source/record->bar src req (json/read-value (json/write-value-as-string rec))))))))

(deftest windows-respect-api-limits
  (let [start (Instant/parse "2024-01-01T00:00:00Z")
        end (Instant/parse "2024-03-01T00:00:00Z")
        ws (source/windows (binance/->Binance) {:interval "1h" :start start :end end})]
    (is (= 2 (count ws)))                        ; 1440h / 1000h per page
    (is (= start (:start (first ws))))
    (is (= end (:end (last ws))))
    (is (= (:end (first ws)) (:start (second ws))))))
