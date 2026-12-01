(ns assetman.platform.web-test
  (:require [assetman.platform.api :as api]
            [assetman.platform.test-util :refer [add-dead-letters! seeded-system with-temp-dirs]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [ring.mock.request :as mock]))

(use-fixtures :each with-temp-dirs)

(defn- body [resp] (let [b (:body resp)] (if (string? b) b (some-> b slurp))))

(defn- submit [app form]
  (app (-> (mock/request :post "/runs" form) (mock/header "host" "localhost"))))

(deftest backtest-flow
  (let [app (api/handler (seeded-system))]
    (testing "form lists strategies and their params"
      (let [r (app (mock/request :get "/"))]
        (is (= 200 (:status r)))
        (is (str/includes? (body r) "name=\"p.ma_crossover.fast\""))
        (is (str/includes? (body r) "<select id=\"f-ma_crossover-execution\" name=\"p.ma_crossover.execution\">"))
        (is (str/includes? (body r) "<option selected=\"selected\" value=\"ma_crossover\">"))))
    (testing "submitting redirects to the run, which renders results"
      (let [r (submit app {"strategy" "ma_crossover" "symbols" "SPY" "source" "yahoo" "interval" "1d"
                           "start" "" "end" "" "p.ma_crossover.fast" "10" "p.ma_crossover.slow" ""})
            loc (get-in r [:headers "Location"])]
        (is (= 303 (:status r)))
        (is (re-matches #"/runs/[0-9a-f]{24}" loc))
        (let [page (body (app (mock/request :get loc)))]
          (is (str/includes? page "12.50%"))
          (is (str/includes? page "id=\"equity-data\""))
          (is (str/includes? page "fast=10"))
          (testing "edit & re-run carries the params"
            (is (str/includes? page "p.ma_crossover.fast=10"))))
        (testing "runs list shows it once, even after resubmitting"
          (submit app {"strategy" "ma_crossover" "symbols" "SPY" "p.ma_crossover.fast" "10"})
          (let [page (body (app (mock/request :get "/runs")))]
            (is (= 1 (count (re-seq #"href=\"/runs/[0-9a-f]{24}\"><span class=\"badge" page))))))))
    (testing "invalid input re-renders the form with the error and the user's values"
      (let [r (submit app {"strategy" "ma_crossover" "symbols" "SPY" "p.ma_crossover.fast" "ten"})]
        (is (= 400 (:status r)))
        (is (str/includes? (body r) "must be integer"))
        (is (str/includes? (body r) "value=\"ten\""))))
    (testing "user input is escaped"
      (let [r (submit app {"strategy" "ma_crossover" "symbols" "<script>x</script>"
                           "source" "nope"})]
        (is (= 400 (:status r)))
        (is (not (str/includes? (body r) "<script>x</script>")))))
    (testing "portfolio entry: weights, rebalance, and per-ticker mode"
      (let [loc (get-in (submit app {"strategy" "ma_crossover" "symbols" "SPY=60, QQQ=40" "mode" "portfolio"
                                     "rebalance" "monthly" "source" "yahoo" "interval" "1d"})
                        [:headers "Location"])
            page (body (app (mock/request :get loc)))]
        (is (re-matches #"/runs/[0-9a-f]{24}" loc))
        (is (str/includes? page "QQQ 40% · SPY 60%"))
        (is (str/includes? page "rebalanced monthly")))
      (let [r (submit app {"strategy" "ma_crossover" "symbols" "SPY=60, QQQ" "mode" "portfolio"})]
        (is (= 400 (:status r)))
        (is (str/includes? (body r) "give every ticker a weight")))
      (let [r (submit app {"strategy" "ma_crossover" "symbols" "SPY, QQQ" "mode" "separate"})]
        (is (str/starts-with? (get-in r [:headers "Location"]) "/runs?ids="))))
    (testing "results show the bias checks"
      (let [loc (get-in (submit app {"strategy" "ma_crossover" "symbols" "QQQ"}) [:headers "Location"])
            page (body (app (mock/request :get loc)))]
        (is (str/includes? page "Bias checks"))
        (is (str/includes? page "No lookahead"))
        (is (str/includes? page "Hand-picked tickers"))
        (is (str/includes? page "variant"))))
    (testing "universes can be defined on the data page and picked on the form"
      (let [r (app (-> (mock/request :post "/data/universes" {"name" "pair" "members" "symbol,from,to\nSPY,,\nQQQ,2024-01-05,"})
                       (mock/header "host" "localhost")))]
        (is (= 303 (:status r))))
      (is (str/includes? (body (app (mock/request :get "/"))) "<option value=\"pair\">pair (2)</option>"))
      (let [loc (get-in (submit app {"strategy" "ma_crossover" "universe" "pair"}) [:headers "Location"])]
        (is (str/includes? (body (app (mock/request :get loc))) "Point-in-time universe"))))
    (is (= 404 (:status (app (mock/request :get "/runs/nope")))))
    (is (str/includes? (body (app (mock/request :get "/data"))) "SPY"))
    (is (= 200 (:status (app (mock/request :get "/static/app.js")))))))

(defn- post [app path form]
  (app (-> (mock/request :post path form) (mock/header "host" "localhost"))))

(deftest sweeps-and-lockbox-pages
  (let [app (api/handler (seeded-system))]
    (testing "the data page reserves a lockbox"
      (is (str/includes? (body (app (mock/request :get "/data"))) "No lockbox"))
      (is (= 303 (:status (post app "/data/lockbox" {"start" "2024-01-20" "note" "holdout"}))))
      (let [page (body (app (mock/request :get "/data")))]
        (is (str/includes? page "Data from <b>2024-01-20</b> on is the holdout"))
        (is (str/includes? page "Not evaluated yet"))))
    (testing "the form's sweep field runs a sweep and shows a heatmap"
      (let [r (submit app {"strategy" "ma_crossover" "symbols" "SPY" "grid" "fast=5,10\nslow=40:60:20"})
            loc (get-in r [:headers "Location"])]
        (is (re-matches #"/sweeps/[0-9a-f]{24}" loc))
        (let [page (loop [n 0]
                     (let [page (body (app (mock/request :get loc)))]
                       (if (and (str/includes? page "refresh") (< n 50))
                         (do (Thread/sleep 100) (recur (inc n)))
                         page)))]
          (is (str/includes? page "<table aria-label=\"Sharpe by fast and slow\" class=\"heatmap\">"))
          (is (str/includes? page "Best by Sharpe"))
          (is (str/includes? page "variants tried on these dates"))
          (is (str/includes? page "Evaluate on holdout"))
          (is (= 4 (count (re-seq #"data-tip=" page))))
          (testing "edit & re-run carries the grid"
            (is (str/includes? page "grid=fast%3D5%2C10%0Aslow%3D40%2C60"))))
        (is (str/includes? (body (app (mock/request :get "/sweeps"))) "fast (2) × slow (2)"))
        (is (str/includes? (body (app (mock/request :get (str loc "?metric=total_return_pct"))))
                           "Total return by fast and slow"))))
    (testing "a sweep can't also be per-ticker"
      (is (= 400 (:status (submit app {"strategy" "ma_crossover" "symbols" "SPY, QQQ" "mode" "separate"
                                       "grid" "fast=5,10"})))))
    (testing "a run page offers the holdout; evaluating shows research vs holdout"
      (let [loc (get-in (submit app {"strategy" "ma_crossover" "symbols" "QQQ"}) [:headers "Location"])
            page (body (app (mock/request :get loc)))]
        (is (str/includes? page "Holdout untouched"))
        (is (str/includes? page "data-confirm="))
        (let [h (post app (str loc "/holdout") {})
              hpage (body (app (mock/request :get (get-in h [:headers "Location"]))))]
          (is (= 303 (:status h)))
          (is (str/includes? hpage "Research vs holdout"))
          (is (str/includes? hpage "Out-of-sample"))
          (is (str/includes? hpage "class=\"tag\">holdout")))
        (is (str/includes? (body (app (mock/request :get loc))) "Evaluated on the holdout"))))
    (is (= 404 (:status (app (mock/request :get "/sweeps/nope")))))))

(deftest walk-forward-pages
  (let [app (api/handler (seeded-system))
        r (submit app {"strategy" "ma_crossover" "symbols" "SPY" "grid" "fast=5,10" "train" "10d" "test" "5d"})
        loc (get-in r [:headers "Location"])]
    (is (re-matches #"/walk-forwards/[0-9a-f]{24}" loc))
    (let [page (loop [n 0]
                 (let [page (body (app (mock/request :get loc)))]
                   (if (and (str/includes? page "http-equiv=\"refresh\"") (< n 100))
                     (do (Thread/sleep 100) (recur (inc n)))
                     page)))]
      (is (str/includes? page "Out-of-sample return"))
      (is (str/includes? page "Out-of-sample by construction"))
      (is (str/includes? page "Current pick"))
      (is (str/includes? page "id=\"equity-data\""))
      (is (= 5 (count (re-seq #"href=\"/sweeps/[0-9a-f]{24}\">2024" page))) "every train window links its sweep")
      (is (str/includes? page "train=10d")))
    (is (str/includes? (body (app (mock/request :get "/walk-forwards"))) "train 10d · test 5d"))
    (is (= 400 (:status (submit app {"strategy" "ma_crossover" "symbols" "SPY" "grid" "fast=5,10"
                                     "train" "1y" "test" "5d"}))))
    (is (= 404 (:status (app (mock/request :get "/walk-forwards/nope")))))))

(deftest dead-letters-can-be-discarded-from-the-data-page
  (let [sys (seeded-system)
        app (api/handler sys)
        [a] (add-dead-letters! sys {:source "binance" :symbol "EEM" :interval "4h"} 3)
        _ (add-dead-letters! sys {:source "yahoo" :symbol "SPY" :interval "1d"} 1)
        page #(body (app (mock/request :get "/data")))]
    (is (str/includes? (page) "(4 unresolved)"))
    (is (str/includes? (page) "Discard series"))
    (is (= 303 (:status (post app "/data/dead-letters/discard" {"id" (str a)}))))
    (is (str/includes? (page) "(3 unresolved)"))
    (is (= 303 (:status (post app "/data/dead-letters/discard"
                              {"source" "binance" "symbol" "EEM" "interval" "4h"}))))
    (is (str/includes? (page) "(1 unresolved)"))))
