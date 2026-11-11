(ns assetman.platform.api-test
  (:require [assetman.platform.api :as api]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.store :as store]
            [assetman.platform.stub-engine :as stub]
            [assetman.platform.system :as system]
            [assetman.platform.test-util :refer [temp-dir]]
            [clojure.test :refer [deftest is testing]]
            [jsonista.core :as json]
            [ring.mock.request :as mock])
  (:import (java.time LocalDate)))

(defn- app []
  (let [sys (system/open {:data-dir (temp-dir) :engine (stub/stub (stub/new-state))})
        series {:source "yahoo" :symbol "SPY" :interval "1d"}]
    (store/write-bars! (:data-dir sys) series
                       (for [i (range 30)]
                         {:ts (.atStartOfDay (.plusDays (LocalDate/parse "2024-01-01") i))
                          :open 1.0 :high 1.0 :low 1.0 :close 1.0 :adj-close nil :volume 1.0}))
    (catalog/upsert-series! (:catalog sys) series (store/series-stats (:data-dir sys) series))
    (api/handler sys)))

(defn- call [app req]
  (let [resp (app req)
        body (:body resp)
        text (if (string? body) body (some-> body slurp))]
    (assoc resp :json (some-> text not-empty (json/read-value json/keyword-keys-object-mapper)))))

(deftest backtest-lifecycle
  (let [app (app)
        submit #(call app (mock/json-body (mock/request :post "/api/backtests") %))
        a (submit {:strategy "ma_crossover" :symbols ["SPY"] :wait 5})
        b (submit {:strategy "ma_crossover" :symbols ["SPY"] :params {:fast 20} :wait 5})]
    (is (= 200 (:status a)))
    (is (= "done" (get-in a [:json :status])))
    (is (= 12.5 (get-in a [:json :result :metrics :total_return_pct])))
    (is (= (get-in a [:json :id]) (get-in b [:json :id])))
    (is (true? (get-in b [:json :cached?])))
    (testing "fetch by id, with and without the result"
      (let [link (get-in a [:json :links :self])]
        (is (= "Start" (get-in (call app (mock/request :get link)) [:json :result :stats 0 :name])))
        (is (nil? (get-in (call app (mock/request :get (str link "?result=false"))) [:json :result])))))
    (testing "listing is deduplicated"
      (let [runs (:json (call app (mock/request :get "/api/backtests?symbol=SPY")))]
        (is (= 1 (count runs)))
        (is (= 2 (:requests (first runs))))))))

(deftest errors
  (let [app (app)]
    (testing "schema violations → 400 with details"
      (let [r (call app (mock/json-body (mock/request :post "/api/backtests") {:symbols ["SPY"]}))]
        (is (= 400 (:status r)))
        (is (some? (get-in r [:json :humanized :strategy])))))
    (testing "domain validation → 400 with message"
      (let [r (call app (mock/json-body (mock/request :post "/api/backtests")
                                        {:strategy "ma_crossover" :symbols ["SPY"] :params {:bogus 1}}))]
        (is (= 400 (:status r)))
        (is (re-find #"unknown params" (get-in r [:json :error])))))
    (is (= 404 (:status (call app (mock/request :get "/api/backtests/doesnotexist")))))
    (is (= 404 (:status (call app (mock/request :get "/nope")))))))

(deftest discovery
  (let [app (app)]
    (is (= "ma_crossover" (get-in (call app (mock/request :get "/api/strategies")) [:json 0 :name])))
    (is (= 30 (get-in (call app (mock/request :get "/api/series")) [:json 0 :rows])))
    (let [spec (:json (call app (mock/request :get "/openapi.json")))]
      (is (contains? (:paths spec) (keyword "/api/backtests")))
      (is (contains? (:paths spec) (keyword "/api/backtests/{id}"))))))
