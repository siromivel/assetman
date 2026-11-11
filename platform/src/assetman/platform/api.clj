(ns assetman.platform.api
  "HTTP API (JSON). OpenAPI spec at /openapi.json, interactive docs at /api-docs.

  Handlers are thin: all behavior lives in the service namespaces (backtests, etl,
  catalog) so the CLI and the MCP server share it."
  (:require [assetman.platform.backtests :as backtests]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.etl :as etl]
            [clojure.tools.logging :as log]
            [muuntaja.core :as m]
            [reitit.coercion.malli :as rcm]
            [reitit.openapi :as openapi]
            [reitit.ring :as ring]
            [reitit.ring.coercion :as coercion]
            [reitit.ring.middleware.exception :as exception]
            [reitit.ring.middleware.muuntaja :as muuntaja]
            [reitit.ring.middleware.parameters :as parameters]
            [reitit.swagger-ui :as swagger-ui]
            [ring.adapter.jetty :as jetty]))

;; ── schemas ─────────────────────────────────────────────────────────────────

(def Interval [:enum "1m" "5m" "15m" "1h" "4h" "1d" "1wk"])

(def BacktestRequest
  [:map
   [:strategy :string]
   [:symbols [:vector {:min 1} :string]]
   [:source {:optional true} :string]
   [:interval {:optional true} Interval]
   [:start {:optional true} [:maybe :string]]
   [:end {:optional true} [:maybe :string]]
   [:params {:optional true} [:map-of :keyword :any]]
   [:offline {:optional true} :boolean]
   [:wait {:optional true :description "Seconds to wait for completion (default 0)"}
    [:int {:min 0 :max 600}]]])

(def IngestRequest
  [:map
   [:source :string]
   [:symbols [:vector {:min 1} :string]]
   [:interval {:optional true} Interval]
   [:start {:optional true} [:maybe :string]]
   [:end {:optional true} [:maybe :string]]
   [:force {:optional true} :boolean]])

;; ── handlers ────────────────────────────────────────────────────────────────

(defn- ok [body] {:status 200 :body body})

(defn- run-view
  "Registry row → API shape (drops internal columns)."
  [row]
  (-> row
      (dissoc :worker)
      (assoc :links {:self (str "/api/backtests/" (:id row))})))

(defn- submit-backtest [sys {{body :body} :parameters}]
  (let [wait (:wait body 0)
        run (backtests/submit! sys (dissoc body :wait) {:wait-ms (* 1000 wait) :result? (pos? wait)})]
    {:status (if (#{"done" "failed"} (:status run)) 200 202)
     :body (run-view run)}))

(defn- get-backtest [sys {{{:keys [id]} :path {:keys [result]} :query} :parameters}]
  (if-let [run (backtests/get-run sys id {:result? (not= false result)})]
    (ok (run-view run))
    {:status 404 :body {:error (str "no backtest " id)}}))

(defn routes [{:keys [catalog] :as sys}]
  [["/openapi.json"
    {:get {:no-doc true
           :openapi {:info {:title "assetman API" :version "0.1.0"
                            :description "Backtesting and market-data platform."}}
           :handler (openapi/create-openapi-handler)}}]
   ["/api"
    ["/health" {:get {:summary "Liveness" :handler (fn [_] (ok {:status "ok"}))}}]

    ["/strategies"
     {:get {:summary "Strategies the engine can run, with parameter defaults"
            :tags #{"backtests"}
            :handler (fn [_] (ok (backtests/strategies sys)))}}]

    ["/backtests"
     {:get {:summary "Past runs (deduplicated), most recently requested first"
            :tags #{"backtests"}
            :parameters {:query [:map
                                 [:strategy {:optional true} :string]
                                 [:symbol {:optional true} :string]
                                 [:status {:optional true} [:enum "queued" "running" "done" "failed"]]
                                 [:limit {:optional true} [:int {:min 1 :max 500}]]]}
            :handler (fn [{{q :query} :parameters}] (ok (mapv run-view (backtests/list-runs sys q))))}
      :post {:summary "Run a backtest (returns the existing run if an identical one exists)"
             :description "202 while queued/running; poll the returned link. Pass `wait` to block."
             :tags #{"backtests"}
             :parameters {:body BacktestRequest}
             :handler (partial submit-backtest sys)}}]

    ["/backtests/:id"
     {:get {:summary "One run, including its result when done"
            :tags #{"backtests"}
            :parameters {:path [:map [:id :string]]
                         :query [:map [:result {:optional true :description "include result (default true)"}
                                       :boolean]]}
            :handler (partial get-backtest sys)}}]

    ["/series"
     {:get {:summary "Stored market-data series and their coverage"
            :tags #{"data"}
            :handler (fn [_] (ok (catalog/all-series catalog)))}}]

    ["/ingest"
     {:post {:summary "Fetch and store bars (incremental)"
             :tags #{"data"}
             :parameters {:body IngestRequest}
             :handler (fn [{{{:keys [symbols force] :as b} :body} :parameters}]
                        (ok (mapv #(etl/ingest! sys (-> (select-keys b [:source :interval :start :end])
                                                        (update :interval (fnil identity "1d"))
                                                        (assoc :symbol % :force? (boolean force))))
                                  symbols)))}}]

    ["/ingest/runs"
     {:get {:summary "Recent ingest runs"
            :tags #{"data"}
            :parameters {:query [:map [:limit {:optional true} [:int {:min 1 :max 500}]]]}
            :handler (fn [{{q :query} :parameters}] (ok (catalog/runs catalog q)))}}]

    ["/dead-letters"
     {:get {:summary "Dead-letter queue (unresolved unless all=true)"
            :tags #{"data"}
            :parameters {:query [:map
                                 [:all {:optional true} :boolean]
                                 [:source {:optional true} :string]
                                 [:symbol {:optional true} :string]
                                 [:limit {:optional true} [:int {:min 1 :max 1000}]]]}
            :handler (fn [{{{:keys [all] :as q} :query} :parameters}]
                       (ok (catalog/dead-letters catalog (assoc q :all? all))))}}]

    ["/dead-letters/retry"
     {:post {:summary "Replay dead letters through the current code"
             :tags #{"data"}
             :parameters {:body [:map [:ids {:optional true} [:vector :int]]
                                 [:source {:optional true} :string]]}
             :handler (fn [{{b :body} :parameters}] (ok (etl/retry-dead-letters! sys b)))}}]]])

;; ── app ─────────────────────────────────────────────────────────────────────

(defn- status-handler [status]
  (fn [e _req] {:status status :body (merge {:error (ex-message e)}
                                            (dissoc (ex-data e) :type))}))

(def ^:private exception-middleware
  (exception/create-exception-middleware
   (merge exception/default-handlers
          {:bad-request (status-handler 400)
           ::exception/default (fn [e req]
                                 (log/error e "unhandled error" (:uri req))
                                 {:status 500 :body {:error (or (ex-message e) (str (class e)))}})})))

(defn handler [sys]
  (ring/ring-handler
   (ring/router
    (routes sys)
    {:data {:coercion (rcm/create {:error-keys #{:humanized :in}})
            :muuntaja m/instance
            :middleware [openapi/openapi-feature
                         parameters/parameters-middleware
                         muuntaja/format-negotiate-middleware
                         muuntaja/format-response-middleware
                         exception-middleware
                         muuntaja/format-request-middleware
                         coercion/coerce-response-middleware
                         coercion/coerce-request-middleware]}})
   (ring/routes
    (swagger-ui/create-swagger-ui-handler {:path "/api-docs" :url "/openapi.json"})
    (ring/redirect-trailing-slash-handler)
    (ring/create-default-handler
     {:not-found (constantly {:status 404 :headers {"Content-Type" "application/json"}
                              :body "{\"error\":\"not found\"}"})}))))

(defn start!
  "Start Jetty. Returns the server (call .stop on it)."
  [sys {:keys [port host join?] :or {port 8080 host "127.0.0.1" join? false}}]
  (log/info "warming up engine…")
  (backtests/strategies sys)
  (log/info (str "assetman API on http://" host ":" port "  (docs: /api-docs)"))
  (jetty/run-jetty (handler sys) {:port port :host host :join? join?}))
