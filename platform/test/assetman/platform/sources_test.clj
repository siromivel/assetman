(ns assetman.platform.sources-test
  (:require [assetman.platform.bars :as bars]
            [assetman.platform.http :as http]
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

(deftest yahoo-weekly-requests-cover-whole-weeks
  (let [t #(Instant/parse (str % "T00:00:00Z"))
        now (Instant/parse "2026-12-24T15:00:00Z")          ; a Thursday
        weeks (fn [start end] (map str ((juxt :start :end) (yahoo/whole-weeks {:start start :end end} now))))]
    (testing "Yahoo's weeks start on the request's weekday, so ask from a Monday"
      (is (= ["1999-12-27T00:00:00Z" "2024-01-01T00:00:00Z"] (weeks (t "2000-01-01") (t "2024-01-01")))
          "from a Saturday; an end on a Monday stays")
      (is (= ["2024-01-01T00:00:00Z" "2024-01-08T00:00:00Z"] (weeks (t "2024-01-01") (t "2024-01-03")))
          "a past end mid-week gets the whole week, not a part of it"))
    (testing "never past now"
      (is (= ["2026-12-07T00:00:00Z" "2026-12-24T15:00:00Z"] (weeks (t "2026-12-09") now)))
      (is (= ["2026-12-07T00:00:00Z" "2026-12-24T15:00:00Z"] (weeks (t "2026-12-07") (t "2027-02-02")))))
    (testing "only weekly requests are widened"
      (let [asked (atom [])]
        (with-redefs [http/get-json (fn [_ params] (swap! asked conj (get params "period1")) {})]
          (doseq [i ["1wk" "1d"]]
            (source/fetch (yahoo/->Yahoo) {:symbol "SPY" :interval i :start (t "2000-01-01") :end (t "2024-01-01")})))
        (is (= [(.getEpochSecond ^Instant (t "1999-12-27")) (.getEpochSecond ^Instant (t "2000-01-01"))] @asked))))))

(deftest yahoo-weekly-bars-of-other-weeks-are-refused
  ;; Saturdays 2020-03-07 and 03-14 (00:00 New York): Saturday-to-Friday weeks. Moved to their
  ;; Monday they'd be dated 03-02 and 03-09, a week before their prices.
  (let [payload (fn [ts] {"chart" {"result" [{"meta" {"exchangeTimezoneName" "America/New_York"}
                                              "timestamp" ts
                                              "indicators" {"quote" [(zipmap ["open" "high" "low" "close" "volume"]
                                                                             (repeat (vec (repeat (count ts) 1.0))))]}}]}})
        records #(source/records (yahoo/->Yahoo) {:symbol "XLK" :interval %1} (payload %2))
        sat [1583557200 1584158400 1584763200]
        e (try (records "1wk" sat) nil (catch clojure.lang.ExceptionInfo e e))]
    (is (= :parse (:stage (ex-data e))))
    (is (re-find #"dated Mondays; 2 of 3 aren't, e.g. 2020-03-07 \(SATURDAY\)" (str (ex-message e))))
    (is (= 3 (count (records "1d" sat))) "daily records aren't checked")
    (is (= 2 (count (records "1wk" [1583730000 1584331200])))
        "Mondays 03-09 and 03-16, just after the clocks changed")))

(deftest yahoo-api-error-is-not-retryable
  (let [e (try (source/records (yahoo/->Yahoo) {}
                               {"chart" {"result" nil "error" {"code" "Not Found" "description" "No data found"}}})
               nil
               (catch clojure.lang.ExceptionInfo e e))]
    (is (false? (:retryable? (ex-data e))))))

(deftest http-errors-carry-the-feeds-message
  (let [e (http/http-error 400 "https://x/klines" "{\"code\":-1121,\"msg\":\"Invalid symbol.\"}")]
    (is (= "HTTP 400 from https://x/klines: Invalid symbol." (ex-message e)))
    (is (= {"code" -1121 "msg" "Invalid symbol."} (:json (ex-data e))))
    (is (false? (:retryable? (ex-data e)))))
  (is (= "HTTP 502 from https://x" (ex-message (http/http-error 502 "https://x" "<html>bad gateway</html>"))))
  (is (:retryable? (ex-data (http/http-error 429 "https://x" "")))))

(deftest unknown-symbols-are-recognized
  (testing "binance: HTTP 400 code -1121"
    (let [e (binance/fetch-error "EEM" (http/http-error 400 "u" "{\"code\":-1121,\"msg\":\"Invalid symbol.\"}"))]
      (is (= "Binance has no symbol EEM (Invalid symbol.)" (ex-message e)))
      (is (:unknown-symbol? (ex-data e))))
    (let [other (http/http-error 400 "u" "{\"code\":-1100,\"msg\":\"Illegal characters\"}")]
      (is (identical? other (binance/fetch-error "EEM" other)) "other 400s are left alone")))
  (testing "yahoo: HTTP 404 Not Found"
    (let [body (json/write-value-as-string
                {"chart" {"result" nil "error" {"code" "Not Found"
                                                "description" "No data found, symbol may be delisted"}}})
          e (yahoo/fetch-error "NOPE" (http/http-error 404 "u" body))]
      (is (= "Yahoo has no symbol NOPE (No data found, symbol may be delisted)" (ex-message e)))
      (is (:unknown-symbol? (ex-data e))))
    (let [down (http/http-error 503 "u" "")]
      (is (identical? down (yahoo/fetch-error "SPY" down))))))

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
