(ns assetman.platform.api
  "HTTP server: JSON API under /api (OpenAPI spec at /openapi.json, interactive docs
  at /api-docs), the web UI (assetman.platform.web) and MCP over HTTP at /mcp.

  Handlers are thin: all behavior lives in the service namespaces (backtests, etl,
  catalog) so the CLI, web UI and MCP server share it."
  (:require [assetman.platform.backtests :as backtests]
            [assetman.platform.build :as build]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.etl :as etl]
            [assetman.platform.ingest :as ingest]
            [assetman.platform.jobs :as jobs]
            [assetman.platform.lockbox :as lockbox]
            [assetman.platform.mcp :as mcp]
            [assetman.platform.refresh :as refresh]
            [assetman.platform.schemas :refer [BacktestRequest IngestRequest LockboxRequest RunFilters
                                               ScreenRequest SweepRequest UniverseRequest
                                               WalkForwardRequest]]
            [assetman.platform.screens :as screens]
            [assetman.platform.sweeps :as sweeps]
            [assetman.platform.universes :as universes]
            [assetman.platform.walkforward :as walkforward]
            [assetman.platform.web :as web]
            [clojure.string :as str]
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

(defn- get-backtest [sys {{{:keys [id]} :path {:keys [result points]} :query} :parameters}]
  (if-let [run (backtests/get-run sys id {:result? (not= false result) :max-points points})]
    (ok (run-view run))
    {:status 404 :body {:error (str "no backtest " id)}}))

(def ^:private Wait
  [:wait {:optional true :description "Seconds to wait for completion (default 0)"} [:int {:min 0 :max 600}]])

(defn- sweep-view [sw]
  (-> sw
      (assoc :links {:self (str "/api/sweeps/" (:id sw))})
      (update :cells (fn [cs] (some->> cs (mapv #(assoc % :links {:run (str "/api/backtests/" (:run %))})))))
      (cond-> (nil? (:cells sw)) (dissoc :cells))))

(defn routes [{:keys [catalog] :as sys}]
  [["/openapi.json"
    {:get {:no-doc true
           :openapi {:info {:title "assetman API" :version build/version
                            :description "Backtesting and market-data platform."}}
           :handler (openapi/create-openapi-handler)}}]
   ["/api"
    ["/health" {:get {:summary "Liveness, and the version and git commit that is running"
                     :handler (fn [_] (ok (assoc build/info :status "ok")))}}]

    ["/strategies"
     {:get {:summary "Strategies the engine can run, with parameter defaults"
            :tags #{"backtests"}
            :handler (fn [_] (ok (backtests/strategies sys)))}}]

    ["/backtests"
     {:get {:summary "Past runs (deduplicated), most recently requested first"
            :tags #{"backtests"}
            :parameters {:query RunFilters}
            :handler (fn [{{q :query} :parameters}] (ok (mapv run-view (backtests/list-runs sys q))))}
      :post {:summary "Run a backtest (returns the existing run if an identical one exists)"
             :description "202 while queued/running; poll the returned link. Pass `wait` to block."
             :tags #{"backtests"}
             :parameters {:body (conj BacktestRequest Wait)}
             :handler (partial submit-backtest sys)}}]

    ["/backtests/:id"
     {:get {:summary "One run, including its result when done"
            :tags #{"backtests"}
            :parameters {:path [:map [:id :string]]
                         :query [:map
                                 [:result {:optional true :description "include result (default true)"}
                                  :boolean]
                                 [:points {:optional true
                                           :description "thin the equity curve to about this many points"}
                                  [:int {:min 10}]]]}
            :handler (partial get-backtest sys)}}]

    ["/backtests/:id/holdout"
     {:post {:summary "Evaluate a finished research run on the lockbox (holdout)"
             :description (str "Runs the same configuration on the holdout period and records the evaluation. "
                               "Only the first evaluation of a holdout is a clean out-of-sample test; the "
                               "result's holdout.evaluation says which one this was.")
             :tags #{"lockbox"}
             :parameters {:path [:map [:id :string]] :body [:map Wait]}
             :handler (fn [{{{:keys [id]} :path {:keys [wait]} :body} :parameters}]
                        (let [run (lockbox/evaluate! sys id {:wait-ms (* 1000 (or wait 0)) :result? (pos? (or wait 0))})]
                          {:status (if (#{"done" "failed"} (:status run)) 200 202) :body (run-view run)}))}}]

    ["/sweeps"
     {:get {:summary "Parameter sweeps, most recently requested first"
            :tags #{"sweeps"}
            :parameters {:query [:map [:limit {:optional true} [:int {:min 1 :max 500}]]]}
            :handler (fn [{{q :query} :parameters}] (ok (mapv sweep-view (sweeps/list-sweeps sys q))))}
      :post {:summary "Run a backtest over a grid of parameter values"
             :description (str "Each cell is an ordinary (deduplicated) backtest. The response "
                               "marks the best cell by Sharpe with its deflated Sharpe, which "
                               "accounts for every cell tried. 202 while cells are pending.")
             :tags #{"sweeps"}
             :parameters {:body (conj SweepRequest Wait)}
             :handler (fn [{{body :body} :parameters}]
                        (let [sw (sweeps/submit! sys (dissoc body :wait) {:wait-ms (* 1000 (:wait body 0))})]
                          {:status (if (= "running" (:status sw)) 202 200) :body (sweep-view sw)}))}}]

    ["/sweeps/:id"
     {:get {:summary "One sweep with every cell's status and metrics"
            :tags #{"sweeps"}
            :parameters {:path [:map [:id :string]]}
            :handler (fn [{{{:keys [id]} :path} :parameters}]
                       (if-let [sw (sweeps/get-sweep sys id)]
                         (ok (sweep-view sw))
                         {:status 404 :body {:error (str "no sweep " id)}}))}}]

    ["/screens"
     {:post {:summary "Run a grid on synthetic histories, to drop settings before a sweep"
             :description (str "Histories are made from the ticker's own bars; nothing counts as a trial. "
                               "`passing_grid` is a grid whose every setting passed. 202 while running.")
             :tags #{"screens"}
             :parameters {:body (conj ScreenRequest Wait)}
             :handler (fn [{{body :body} :parameters}]
                        (let [s (screens/submit! sys (dissoc body :wait) {:wait-ms (* 1000 (:wait body 0))})]
                          {:status (if (#{"done" "failed"} (:status s)) 200 202)
                           :body (assoc s :links {:self (str "/api/screens/" (:id s))})}))}}]

    ["/screens/:id"
     {:get {:summary "One screen: status, passing grid, and every setting's numbers"
            :tags #{"screens"}
            :parameters {:path [:map [:id :string]]}
            :handler (fn [{{{:keys [id]} :path} :parameters}]
                       (if-let [s (screens/get-screen sys id)]
                         (ok s)
                         {:status 404 :body {:error (str "no screen " id)}}))}}]

    ["/walk-forwards"
     {:get {:summary "Walk-forward analyses, most recently requested first"
            :tags #{"walk-forward"}
            :parameters {:query [:map [:limit {:optional true} [:int {:min 1 :max 500}]]]}
            :handler (fn [{{q :query} :parameters}]
                       (ok (mapv #(assoc % :links {:self (str "/api/walk-forwards/" (:id %))})
                                 (walkforward/list-walk-forwards sys q))))}
      :post {:summary "Walk-forward analysis: re-tune on each train window, trade the next test window"
             :description (str "Per fold, sweeps `grid` on the train window, picks the best cell by `select_by` "
                               "and runs it on the following test window. The test windows are stitched into "
                               "one out-of-sample result. The last fold (no test) is the current pick. 202 while "
                               "running; poll the link. Submitting the same request again resumes it.")
             :tags #{"walk-forward"}
             :parameters {:body (conj WalkForwardRequest Wait)}
             :handler (fn [{{body :body} :parameters}]
                        (let [r (walkforward/submit! sys (dissoc body :wait) {:wait-ms (* 1000 (:wait body 0))})]
                          {:status (if (= "running" (:status r)) 202 200)
                           :body (assoc r :links {:self (str "/api/walk-forwards/" (:id r))})}))}}]

    ["/walk-forwards/:id"
     {:get {:summary "One walk-forward: folds, picks, out-of-sample metrics and equity"
            :tags #{"walk-forward"}
            :parameters {:path [:map [:id :string]]
                         :query [:map [:points {:optional true :description "thin the equity curve"}
                                       [:int {:min 10}]]]}
            :handler (fn [{{{:keys [id]} :path {:keys [points]} :query} :parameters}]
                       (if-let [r (walkforward/get-walk-forward sys id {:max-points points})]
                         (ok r)
                         {:status 404 :body {:error (str "no walk-forward " id)}}))}}]

    ["/lockbox"
     {:get {:summary "The holdout period reserved from research, and how often it was evaluated"
            :tags #{"lockbox"}
            :handler (fn [_] (ok (lockbox/status sys)))}
      :put {:summary "Reserve data from a date on as the holdout"
            :description "Refused if finished runs already read that data, unless force is set."
            :tags #{"lockbox"}
            :parameters {:body LockboxRequest}
            :handler (fn [{{{:keys [start] :as b} :body} :parameters}]
                       (ok (lockbox/reserve! sys start b)))}
      :delete {:summary "Remove the lockbox (all data becomes research data)"
               :tags #{"lockbox"}
               :handler (fn [_] (ok (lockbox/clear! sys)))}}]

    ["/universes"
     {:get {:summary "Point-in-time universes (names, member counts)"
            :tags #{"universes"}
            :handler (fn [_] (ok (universes/list-universes sys)))}}]

    ["/universes/:name"
     {:parameters {:path [:map [:name :string]]}
      :get {:summary "One universe with its members and their membership dates"
            :tags #{"universes"}
            :handler (fn [{{{:keys [name]} :path} :parameters}]
                       (if-let [u (universes/get-universe sys name)]
                         (ok u)
                         {:status 404 :body {:error (str "no universe " name)}}))}
      :put {:summary "Create or replace a universe"
            :description "Members: [{symbol, from?, to?}], to exclusive, null = still a member."
            :tags #{"universes"}
            :parameters {:body UniverseRequest}
            :handler (fn [{{{:keys [name]} :path b :body} :parameters}]
                       (ok (universes/put! sys (assoc b :name name))))}
      :delete {:summary "Delete a universe (runs that used it keep their stored membership)"
               :tags #{"universes"}
               :handler (fn [{{{:keys [name]} :path} :parameters}]
                          (if (universes/delete! sys name)
                            {:status 204 :body nil}
                            {:status 404 :body {:error (str "no universe " name)}}))}}]

    ["/series"
     {:get {:summary "Stored market-data series and their coverage"
            :tags #{"data"}
            :handler (fn [_] (ok (catalog/all-series catalog)))}}]

    ["/ingest"
     {:post {:summary "Fetch and store bars (incremental), in the background"
             :description (str "Queues one ingest per symbol on the ingest worker and returns the runs: 202 "
                               "while any is queued/running (poll /api/ingest/runs/{id}), 200 when all "
                               "finished within `wait` seconds.")
             :tags #{"data"}
             :parameters {:body (conj IngestRequest Wait)}
             :handler (fn [{{{:keys [wait] :as b} :body} :parameters}]
                        (let [runs (ingest/submit! sys b {:wait-ms (* 1000 (or wait 0))})]
                          {:status (if (some (comp jobs/pending? :status) runs) 202 200)
                           :body runs}))}}]

    ["/ingest/runs"
     {:get {:summary "Ingest runs, newest first (queued, running, finished, interrupted)"
            :tags #{"data"}
            :parameters {:query [:map
                                 [:limit {:optional true} [:int {:min 1 :max 500}]]
                                 [:active {:optional true :description "only queued/running"} :boolean]]}
            :handler (fn [{{{:keys [active] :as q} :query} :parameters}]
                       (ok (ingest/list-runs sys (assoc q :active? active))))}}]

    ["/ingest/runs/:id"
     {:get {:summary "One ingest run"
            :tags #{"data"}
            :parameters {:path [:map [:id :int]]}
            :handler (fn [{{{:keys [id]} :path} :parameters}]
                       (if-let [r (ingest/get-run sys id)]
                         (ok r)
                         {:status 404 :body {:error (str "no ingest run " id)}}))}}]

    ["/refresh"
     {:get {:summary "Scheduled refresh: settings and every stored series' state (stale, due, next attempt)"
            :tags #{"data"}
            :handler (fn [_] (ok (refresh/status sys)))}
      :put {:summary "Turn the scheduled refresh on or off; set the exchanges' publish delay"
            :description "delay_minutes: wait after a session closes before fetching (default 30; null resets)."
            :tags #{"data"}
            :parameters {:body [:map
                                [:enabled {:optional true} :boolean]
                                [:delay_minutes {:optional true} [:maybe [:int {:min 0 :max 1440}]]]]}
            :handler (fn [{{b :body} :parameters}]
                       (when (contains? b :enabled) (refresh/set-enabled! sys (:enabled b)))
                       (when (contains? b :delay_minutes) (refresh/set-delay! sys (:delay_minutes b)))
                       (ok (refresh/settings sys)))}
      :post {:summary "Refresh now: queue due series (or all with all=true)"
             :tags #{"data"}
             :parameters {:body [:map [:all {:optional true} :boolean] Wait]}
             :handler (fn [{{{:keys [all wait]} :body} :parameters}]
                        (ok (refresh/refresh! sys {:all? all :wait-ms (* 1000 (or wait 0))})))}}]

    ["/refresh/paused"
     {:put {:summary "Pause or resume the scheduled refresh of one series"
            :tags #{"data"}
            :parameters {:body [:map [:source :string] [:symbol :string] [:interval :string] [:paused :boolean]]}
            :handler (fn [{{{:keys [paused] :as b} :body} :parameters}]
                       (ok (refresh/set-paused! sys b paused)))}}]

    ["/dead-letters"
     {:get {:summary "Dead-letter queue (open unless all=true, which adds resolved and discarded)"
            :tags #{"data"}
            :parameters {:query [:map
                                 [:all {:optional true} :boolean]
                                 [:source {:optional true} :string]
                                 [:symbol {:optional true} :string]
                                 [:interval {:optional true} :string]
                                 [:limit {:optional true} [:int {:min 1 :max 1000}]]]}
            :handler (fn [{{{:keys [all] :as q} :query} :parameters}]
                       (ok (catalog/dead-letters catalog (assoc q :all? all))))}}]

    ["/dead-letters/retry"
     {:post {:summary "Replay dead letters through the current code"
             :tags #{"data"}
             :parameters {:body [:map [:ids {:optional true} [:vector :int]]
                                 [:source {:optional true} :string]]}
             :handler (fn [{{b :body} :parameters}] (ok (etl/retry-dead-letters! sys b)))}}]

    ["/dead-letters/discard"
     {:post {:summary "Discard dead letters no replay will fix (e.g. a symbol the feed doesn't list); needs ids or a filter"
             :tags #{"data"}
             :parameters {:body [:map [:ids {:optional true} [:vector :int]]
                                 [:source {:optional true} :string]
                                 [:symbol {:optional true} :string]
                                 [:interval {:optional true} :string]]}
             :handler (fn [{{b :body} :parameters}] (ok (etl/discard-dead-letters! sys b)))}}]]

   ["/mcp" {:no-doc true
            :post {:handler (mcp/http-handler sys)}
            :get {:handler (fn [_] {:status 405 :headers {"Allow" "POST"} :body {:error "use POST"}})}}]])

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

(defn- local-host? [host]
  (contains? #{"localhost" "127.0.0.1" "[::1]" "::1"} host))

(defn- origin-host [origin]
  (try (.getHost (java.net.URI. origin)) (catch Exception _ nil)))

(defn- request-host
  "Host header without its port: \"localhost\", \"10.0.0.5\", \"[::1]\"."
  [req]
  (some-> (get-in req [:headers "host"]) str/lower-case (str/replace #":\d+$" "")))

(defn- trusted-host?
  "True for names a DNS-rebinding page can't put in the Host header: loopback
  names and IP literals (a rebinding page's Host is always its own domain name)."
  [allowed host]
  (or (nil? host)
      (local-host? host)
      (str/ends-with? host ".localhost")
      (some? (re-matches #"\d{1,3}(\.\d{1,3}){3}" host))
      (str/starts-with? host "[")
      (contains? allowed host)))

(defn wrap-host-check
  "Refuse every request whose Host header names a domain we weren't told to
  serve. Without auth this is what stops DNS rebinding: evil.example re-resolves
  to 127.0.0.1, so its page's requests reach us with Origin and Host both
  evil.example, which the Origin check alone lets through. Requests by IP or
  localhost always pass; serve under other names with --allowed-host."
  [handler allowed-hosts]
  (let [allowed (into #{} (map str/lower-case) allowed-hosts)]
    (fn [req]
      (let [host (request-host req)]
        (if (trusted-host? allowed host)
          (handler req)
          {:status 403 :headers {"Content-Type" "application/json"}
           :body (str "{\"error\":\"host not allowed: " (str/replace host #"[^a-z0-9.\-]" "")
                      " (start the server with --allowed-host to serve under this name)\"}")})))))

(defn wrap-origin-check
  "Reject state-changing requests (and all MCP traffic) whose Origin is a foreign
  site: the server has no auth, so this stops other web pages from driving it
  through the browser (CSRF). Same-origin and localhost pass; requests without an
  Origin (curl, MCP clients, the CLI) pass. DNS rebinding is wrap-host-check's job."
  [handler]
  (fn [{:keys [request-method headers uri] :as req}]
    (let [origin (get headers "origin")
          host (some-> (get headers "host") (str/replace #":\d+$" ""))]
      (if (and origin
               (or (not (#{:get :head :options} request-method)) (str/starts-with? uri "/mcp"))
               (let [oh (origin-host origin)]
                 (not (or (local-host? oh) (= oh host)))))
        {:status 403 :headers {"Content-Type" "application/json"}
         :body "{\"error\":\"cross-origin request refused\"}"}
        (handler req)))))

(defn- app-handler [sys]
  (wrap-origin-check
   (ring/ring-handler
   (ring/router
    (into (routes sys) (web/routes sys))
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
    (ring/create-resource-handler {:path "/static" :root "public"})
    (swagger-ui/create-swagger-ui-handler {:path "/api-docs" :url "/openapi.json"})
    (ring/redirect-trailing-slash-handler)
    (ring/create-default-handler
     {:not-found (constantly {:status 404 :headers {"Content-Type" "application/json"}
                              :body "{\"error\":\"not found\"}"})})))))

(defn handler
  "The Ring app. `allowed-hosts`: extra Host names to serve under besides
  localhost and IP addresses (see wrap-host-check)."
  ([sys] (handler sys nil))
  ([sys {:keys [allowed-hosts]}]
   (wrap-host-check (app-handler sys) allowed-hosts)))

(defn start!
  "Start Jetty and (unless `refresh?` is false) the scheduled data refresh.
  Returns the server (call .stop on it)."
  [sys {:keys [port host join? refresh? allowed-hosts]
        :or {port 8080 host "127.0.0.1" join? false refresh? true}}]
  (log/info "warming up engine…")
  (backtests/strategies sys)
  (when refresh?
    (log/info "scheduled data refresh on (checks every minute; turn off on the Data page or with --no-refresh)")
    (refresh/start! sys))
  (log/info (str "assetman on http://" host ":" port "  (UI: /  API docs: /api-docs  MCP: /mcp)"))
  (jetty/run-jetty (handler sys {:allowed-hosts (cons host allowed-hosts)})
                   {:port port :host host :join? join?}))
