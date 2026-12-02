(ns assetman.platform.api-test
  (:require [assetman.platform.api :as api]
            [assetman.platform.test-util :refer [add-dead-letters! seeded-system with-temp-dirs]]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [jsonista.core :as json]
            [ring.mock.request :as mock]))

(use-fixtures :each with-temp-dirs)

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
    (let [{:keys [status version commit]} (:json (call app (mock/request :get "/api/health")))]
      (is (= ["ok" "0.1.0"] [status version]))
      (is (seq commit)))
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

(deftest rebinding-hosts-refused
  (let [sys (seeded-system)
        get-as (fn [app host & [origin]]
                 (:status (app (cond-> (mock/header (mock/request :get "/api/strategies") "host" host)
                                 origin (mock/header "origin" origin)))))
        app (api/handler sys)]
    (testing "a rebound domain is refused even when Origin matches Host"
      (is (= 403 (get-as app "evil.example:8080" "http://evil.example:8080")))
      (is (= 403 (:status (app (-> (mock/request :post "/mcp")
                                   (mock/header "host" "evil.example")
                                   (mock/header "origin" "http://evil.example")))))))
    (testing "loopback names and IP literals pass"
      (doseq [h ["localhost" "localhost:8080" "LOCALHOST" "app.localhost:8080" "127.0.0.1:8080"
                 "192.168.1.20:8080" "[::1]:8080"]]
        (is (= 200 (get-as app h)) h)))
    (testing "a domain that merely starts with an IP is still a domain"
      (is (= 403 (get-as app "127.0.0.1.evil.example"))))
    (testing "--allowed-host names pass"
      (let [app (api/handler sys {:allowed-hosts ["Assetman.Lan"]})]
        (is (= 200 (get-as app "assetman.lan:8080")))
        (is (= 403 (get-as app "evil.example")))))))

(deftest equity-downsampling
  (let [app (app)
        id (get-in (call app (mock/json-body (mock/request :post "/api/backtests")
                                             {:strategy "ma_crossover" :symbols ["SPY"] :wait 5}))
                   [:json :id])]
    (is (= 1 (count (get-in (call app (mock/request :get (str "/api/backtests/" id "?points=10")))
                            [:json :result :equity :values]))))))

(deftest sweeps-and-lockbox
  (let [app (app)
        post (fn [path body] (call app (mock/json-body (mock/request :post path) body)))
        put (fn [path body] (call app (mock/json-body (mock/request :put path) body)))]
    (testing "lockbox"
      (is (= {:lockbox nil :evaluations 0} (:json (call app (mock/request :get "/api/lockbox")))))
      (is (= 400 (:status (put "/api/lockbox" {:start "not a date"}))))
      (is (= "2024-01-20T00:00:00" (get-in (put "/api/lockbox" {:start "2024-01-20"}) [:json :lockbox :start]))))
    (let [sw (post "/api/sweeps" {:strategy "ma_crossover" :symbols ["SPY"] :grid {:fast [5 10]} :wait 10})
          id (get-in sw [:json :id])
          best (get-in sw [:json :best :run])]
      (is (= 200 (:status sw)))
      (is (= 2 (count (get-in sw [:json :cells]))))
      (is (= "2024-01-20T00:00:00" (get-in sw [:json :spec :end])))
      (is (= "research" (get-in sw [:json :best :holdout :period])))
      (is (= id (get-in (call app (mock/request :get (str "/api/sweeps/" id))) [:json :id])))
      (is (= [id] (map :id (:json (call app (mock/request :get "/api/sweeps"))))))
      (is (= 404 (:status (call app (mock/request :get "/api/sweeps/nope")))))
      (is (= 400 (:status (post "/api/sweeps" {:strategy "ma_crossover" :symbols ["SPY"] :grid {:nope [1]}}))))
      (testing "evaluate the best cell on the holdout"
        (let [h (post (str "/api/backtests/" best "/holdout") {:wait 10})]
          (is (= 200 (:status h)))
          (is (= 1 (get-in h [:json :holdout :evaluation])))
          (is (= 1 (get-in (call app (mock/request :get "/api/lockbox")) [:json :evaluations]))))))
    (is (nil? (get-in (call app (mock/request :delete "/api/lockbox")) [:json :lockbox])))))

(deftest walk-forward-api
  (let [app (app)
        r (call app (mock/json-body (mock/request :post "/api/walk-forwards")
                                    {:strategy "ma_crossover" :symbols ["SPY"] :grid {:fast [5 10]}
                                     :train "10d" :test "5d" :wait 30}))
        id (get-in r [:json :id])]
    (is (= 200 (:status r)))
    (is (= "done" (get-in r [:json :status])))
    (is (= 5 (count (get-in r [:json :folds]))))
    (is (= id (get-in (call app (mock/request :get (str "/api/walk-forwards/" id))) [:json :id])))
    (is (= [id] (map :id (:json (call app (mock/request :get "/api/walk-forwards"))))))
    (is (= 400 (:status (call app (mock/json-body (mock/request :post "/api/walk-forwards")
                                                  {:strategy "ma_crossover" :symbols ["SPY"] :grid {:fast [5]}
                                                   :train "soon" :test "5d"})))))))

(deftest discard-dead-letters
  (let [sys (seeded-system)
        app (api/handler sys)
        _ (add-dead-letters! sys {:source "binance" :symbol "EEM" :interval "1d"} 2)
        [spy] (add-dead-letters! sys {:source "yahoo" :symbol "SPY" :interval "1d"} 1)
        discard #(call app (mock/json-body (mock/request :post "/api/dead-letters/discard") %))]
    (is (= 400 (:status (discard {}))) "needs ids or a filter")
    (is (= {:discarded 2} (:json (discard {:source "binance" :symbol "EEM"}))))
    (is (= [spy] (map :id (:json (call app (mock/request :get "/api/dead-letters"))))))
    (is (= 3 (count (:json (call app (mock/request :get "/api/dead-letters?all=true"))))))))
