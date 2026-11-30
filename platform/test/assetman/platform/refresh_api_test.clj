(ns assetman.platform.refresh-api-test
  "Ingest queue + scheduled refresh through the HTTP API, web UI and MCP (fake feed)."
  (:require [assetman.platform.api :as api]
            [assetman.platform.etl-test :refer [fake-source]]
            [assetman.platform.mcp :as mcp]
            [assetman.platform.test-util :refer [temp-system with-temp-dirs]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [jsonista.core :as json]
            [ring.mock.request :as mock]))

(use-fixtures :each with-temp-dirs)

(defn- fake-system []
  (assoc (temp-system {"fake" (fake-source (atom {:down-windows #{} :calls (atom 0)}))})
         :ingest-retry {:attempts 2 :base-ms 1}))

(defn- call [app req]
  (let [resp (app (mock/header req "host" "localhost"))
        body (:body resp)
        text (if (string? body) body (some-> body slurp))]
    (assoc resp :text text
           :json (when (and text (str/starts-with? (str/trim text) "{") (not (str/includes? text "<html")))
                   (json/read-value text json/keyword-keys-object-mapper))
           :jsonv (when (and text (str/starts-with? (str/trim text) "["))
                    (json/read-value text json/keyword-keys-object-mapper)))))

(deftest api-ingest-and-refresh
  (let [app (api/handler (fake-system))
        r (call app (mock/json-body (mock/request :post "/api/ingest")
                                    {:source "fake" :symbols ["SPY"] :end "2024-03-01" :wait 20}))]
    (is (= 200 (:status r)))
    (is (= ["ok"] (map :status (:jsonv r))))
    (let [id (:id (first (:jsonv r)))]
      (is (= "SPY" (:symbol (:json (call app (mock/request :get (str "/api/ingest/runs/" id))))))))
    (is (= 1 (count (:jsonv (call app (mock/request :get "/api/ingest/runs"))))))
    (is (empty? (:jsonv (call app (mock/request :get "/api/ingest/runs?active=true")))))
    (let [st (:json (call app (mock/request :get "/api/refresh")))]
      (is (true? (:enabled st)))
      (is (= [{:symbol "SPY" :stale true}] (map #(select-keys % [:symbol :stale]) (:series st)))))
    (is (false? (:enabled (:json (call app (mock/json-body (mock/request :put "/api/refresh") {:enabled false}))))))
    (testing "the exchanges' publish delay is settable and resettable"
      (is (= 45 (:delay_minutes (:json (call app (mock/json-body (mock/request :put "/api/refresh")
                                                                 {:delay_minutes 45}))))))
      (is (nil? (:delay_minutes (:json (call app (mock/json-body (mock/request :put "/api/refresh")
                                                                 {:delay_minutes nil}))))))
      (is (= 400 (:status (call app (mock/json-body (mock/request :put "/api/refresh") {:delay_minutes -5}))))))
    (is (= [{:source "fake" :symbol "SPY" :interval "1d"}]
           (:paused (:json (call app (mock/json-body (mock/request :put "/api/refresh/paused")
                                                     {:source "fake" :symbol "SPY" :interval "1d" :paused true}))))))
    (is (= 400 (:status (call app (mock/json-body (mock/request :put "/api/refresh/paused")
                                                  {:source "fake" :symbol "NOPE" :interval "1d" :paused true})))))
    (call app (mock/json-body (mock/request :put "/api/refresh/paused")
                              {:source "fake" :symbol "SPY" :interval "1d" :paused false}))
    (testing "refresh now (all) brings it up to date"
      (let [runs (:jsonv (call app (mock/json-body (mock/request :post "/api/refresh") {:all true :wait 30})))]
        (is (= [["SPY" "ok"]] (map (juxt :symbol :status) runs)))))
    (is (= 400 (:status (call app (mock/json-body (mock/request :post "/api/ingest")
                                                  {:source "nope" :symbols ["SPY"]})))))))

(deftest web-ingest-and-refresh
  (let [app (api/handler (fake-system))
        r (call app (mock/request :post "/data/ingest" {"source" "fake" "interval" "1d" "symbols" "SPY"}))]
    (is (= 303 (:status r)))
    (is (= "/data#jobs" (get-in r [:headers "Location"])))
    (let [page (loop [n 0]
                 (let [page (:text (call app (mock/request :get "/data")))]
                   (if (and (str/includes? page "http-equiv=\"refresh\"") (< n 200))
                     (do (Thread/sleep 100) (recur (inc n)))
                     page)))]
      (is (str/includes? page "Ingest jobs"))
      (is (str/includes? page "fake/1d/SPY"))
      (is (str/includes? page "Scheduled refresh is on"))
      (is (str/includes? page ">Pause</button>")))
    (is (= 303 (:status (call app (mock/request :post "/data/refresh/paused"
                                                {"source" "fake" "symbol" "SPY" "interval" "1d" "paused" "true"})))))
    (let [page (:text (call app (mock/request :get "/data")))]
      (is (str/includes? page ">Resume</button>"))
      (is (str/includes? page "paused")))
    (call app (mock/request :post "/data/refresh/enabled" {"enabled" "false"}))
    (is (str/includes? (:text (call app (mock/request :get "/data"))) "Scheduled refresh is off"))
    (is (= 303 (:status (call app (mock/request :post "/data/refresh")))))))

(deftest mcp-refresh-tools
  (let [sys (fake-system)
        tool (fn [n args] (:structuredContent (#'mcp/call-tool sys {:name n :arguments args})))]
    (is (= ["ok"] (map :status (:runs (tool "ingest" {:source "fake" :symbols ["SPY"] :end "2024-03-01"})))))
    (let [ls (tool "list_series" {})]
      (is (true? (:scheduled_refresh ls)))
      (is (= [true] (map :stale (:series ls)))))
    (is (= ["ok"] (map :status (:runs (tool "refresh_data" {:all true})))))))
