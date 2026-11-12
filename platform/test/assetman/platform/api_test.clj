(ns assetman.platform.api-test
  (:require [assetman.platform.api :as api]
            [assetman.platform.test-util :refer [seeded-system]]
            [clojure.test :refer [deftest is testing]]
            [jsonista.core :as json]
            [ring.mock.request :as mock]))

(defn- app [] (api/handler (seeded-system)))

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

(deftest cross-origin-writes-refused
  (let [app (app)
        post #(-> (mock/json-body (mock/request :post "/api/backtests")
                                  {:strategy "ma_crossover" :symbols ["SPY"] :wait 5})
                  (mock/header "host" "127.0.0.1:8080")
                  (mock/header "origin" %))]
    (is (= 403 (:status (app (post "https://evil.example")))))
    (is (= 200 (:status (app (post "http://127.0.0.1:8080")))))
    (is (= 200 (:status (app (post "http://localhost:3000")))))
    (testing "reads from other origins are fine (the browser blocks reading the response)"
      (is (= 200 (:status (app (-> (mock/request :get "/api/strategies")
                                   (mock/header "origin" "https://evil.example")))))))))

(deftest equity-downsampling
  (let [app (app)
        id (get-in (call app (mock/json-body (mock/request :post "/api/backtests")
                                             {:strategy "ma_crossover" :symbols ["SPY"] :wait 5}))
                   [:json :id])]
    (is (= 1 (count (get-in (call app (mock/request :get (str "/api/backtests/" id "?points=10")))
                            [:json :result :equity :values]))))))
