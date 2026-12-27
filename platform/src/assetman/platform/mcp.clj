(ns assetman.platform.mcp
  "Model Context Protocol server: exposes the backtest registry and the data layer
  as MCP tools, so agents can list strategies, run and inspect backtests, and
  manage market data.

  Transports (both JSON-RPC 2.0, same `handle` function):
    - stdio:  `platform mcp`  (one JSON message per line; stdout carries only protocol)
    - HTTP:   POST /mcp on the `serve` process (Streamable HTTP, JSON responses, stateless)

  Tool handlers are thin wrappers over the same service functions as the HTTP API."
  (:require [assetman.platform.backtests :as backtests]
            [assetman.platform.build :as build]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.etl :as etl]
            [assetman.platform.ingest :as ingest]
            [assetman.platform.jobs :as jobs]
            [assetman.platform.refresh :as refresh]
            [assetman.platform.lockbox :as lockbox]
            [assetman.platform.schemas :as schemas]
            [assetman.platform.screens :as screens]
            [assetman.platform.sweeps :as sweeps]
            [assetman.platform.universes :as universes]
            [assetman.platform.walkforward :as walkforward]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            [jsonista.core :as json]
            [malli.core :as m]
            [malli.error :as me]
            [malli.json-schema :as mjs]
            [malli.transform :as mt]
            [malli.util :as mu])
  (:import (java.io BufferedReader Writer)))

(def server-info {:name "assetman" :title "assetman backtesting platform"
                  :version (build/full-version build/version build/commit)})

(def protocol-versions
  "Newest first; we answer with the client's version when we support it."
  ["2025-11-25" "2025-06-18" "2025-03-26" "2024-11-05"])

(def instructions
  "Backtest trading strategies on stored market data (equities via yahoo, crypto via binance).
Typical flow: list_strategies → run_backtest → get_backtest for stats/trades. Runs are
deduplicated: an identical request (same normalized spec, same data, same engine code)
returns the stored result instantly. Missing market data is ingested automatically on
first use; use list_series to see what is stored.

To tune parameters use run_sweep (a grid of values; every cell counts as a trial in the
deflated Sharpe). run_walk_forward tells you whether re-tuning that way holds up out of
sample: it re-picks params on each train window and trades the next window with them. If a lockbox is set (get_lockbox), research runs stop before it; when
you have settled on one configuration, evaluate_holdout tests it out of sample. Only the
first holdout evaluation is clean, so evaluate once, at the end, not to pick between
candidates.")

;; ── tools ───────────────────────────────────────────────────────────────────

(defn- input-schema
  "JSON Schema for a tool's input. It carries the malli schema it was made from as metadata,
  so calls are validated against exactly what tools/list advertises (see validate-args)."
  [malli-schema]
  (with-meta (mjs/transform malli-schema) {::schema malli-schema}))

(defn- run-summary
  "Registry row → compact, agent-friendly map (no equity curve, no trades)."
  [run]
  (-> run
      (dissoc :worker :data)
      (update :result #(some-> % (select-keys [:metrics :stats :assets :bias])))
      (cond-> (nil? (:result run)) (dissoc :result))))

(defn- run-row
  "Registry row → one row of a run list: the parts of its spec that tell runs apart."
  [{:keys [spec] :as run}]
  (-> run
      (dissoc :worker :data :spec)
      (assoc :start (:start spec) :end (:end spec) :params (:params spec)
             :walk_forward (boolean (:walk_forward spec))
             :holdout (boolean (:holdout spec))
             :offline (boolean (:offline spec)))))

(defn- symbols-arg [{:keys [symbol symbols]}]
  (vec (or (not-empty symbols) (when symbol [symbol]))))

(def ^:private symbol-shorthand
  [:map [:symbol {:optional true} [:string {:description "Shorthand for symbols: [symbol]"}]]])

(defn- with-symbols
  "`symbol` -> `symbols`, as run_backtest does, for tools whose services only know `symbols`."
  [args]
  (cond-> (dissoc args :symbol) (:symbol args) (assoc :symbols (symbols-arg args))))

(def ^:private poll-wait
  "wait_seconds of the get_* tools, for a run that may be unfinished."
  [:wait_seconds {:optional true
                  :description (str "If it's unfinished, wait up to this long for it to finish, then return "
                                    "it as it is (default 0). One long wait is cheaper than many polls. Returns early, "
                                    "still queued/running, if a restart cut the run off")}
   [:int {:min 0 :max 600}]])

(defn- with-poll-tool
  "Name the tool to poll in a run_* tool's reply when the run is unfinished."
  [run tool]
  (cond-> run (jobs/pending? (:status run)) (assoc :poll_tool tool)))

(defn tools
  "Tool definitions: MCP metadata + :handler (fn [sys args] -> JSON-able value)."
  []
  [{:name "list_strategies"
    :title "List strategies"
    :description "Strategies the engine can run, with their parameters, types and defaults."
    :inputSchema (input-schema [:map])
    :annotations {:readOnlyHint true}
    :handler (fn [sys _] {:strategies (backtests/strategies sys)})}

   {:name "run_backtest"
    :title "Run backtest"
    :description (str "Run a strategy over one ticker or a portfolio of tickers (shared cash, optional "
                      "weights and periodic rebalancing) and return headline metrics, the stats table "
                      "a per-asset breakdown, bias checks (lookahead, warmup, coverage, survivorship) and "
                      "a selection report (deflated Sharpe over every variant of the strategy tried on this "
                      "data and these exact dates, and in all_strategies over every strategy's variants; "
                      "trials_any_range counts the variants over all dates). trials counts every variant; "
                      "trial_groups, which the deflated Sharpe uses, counts variants whose returns move "
                      "together (correlated 0.6 or more on average) once. Idle cash earns the 3-month "
                      "T-bill yield, and Sharpe, Sortino, beta and alpha are on the returns over it. "
                      "metrics.annual_return_pct is the return per year with that interest, risk_free_pct the "
                      "yield per year, and invested_pct the average share of the money in the market. A stored "
                      "result without risk_free_pct is from before this (cash earned 0): run it again. "
                      "DSR tests the Sharpe against zero: metrics.beta, alpha_pct and alpha_t compare the run with buy & hold of the "
                      "same tickers (alpha_t is the t-statistic of its excess return, Newey-West). "
                      "beta_vol_target, alpha_pct_vol_target and alpha_t_vol_target do the same against "
                      "buy & hold with volatility targeting (the run's own target_vol, or 15% when it has "
                      "none) and the run's costs, and sharpe_vol_target is that benchmark's Sharpe: the "
                      "harder test, since volatility targeting alone can beat plain buy & hold. "
                      "metrics.trades includes a position still open at the end; closed_trades doesn't. "
                      "Use `universe` for point-in-time membership. "
                      "Returns the stored result if an identical run "
                      "exists. If the run doesn't finish within wait_seconds, the status is "
                      "queued/running and poll_tool names the tool to poll with the returned id (get_backtest).")
    :inputSchema (input-schema
                  (-> schemas/BacktestRequest
                      (mu/optional-keys [:symbols])
                      (mu/merge [:map
                                 [:symbol {:optional true} [:string {:description "Shorthand for symbols: [symbol]"}]]
                                 [:wait_seconds {:optional true :description "How long to wait (default 120)"}
                                  [:int {:min 0 :max 600}]]])))
    :annotations {:readOnlyHint false :destructiveHint false :idempotentHint true :openWorldHint true}
    :handler (fn [sys {:keys [wait_seconds] :as args}]
               (let [req (-> args
                             (dissoc :wait_seconds :symbol)
                             (assoc :symbols (symbols-arg args)))]
                 (-> (backtests/submit! sys req {:wait-ms (* 1000 (or wait_seconds 120)) :result? true})
                     run-summary
                     (with-poll-tool "get_backtest"))))}

   {:name "get_backtest"
    :title "Get backtest"
    :description (str "One run by id: status, spec, metrics and stats. Optionally the trades "
                      "(most recent first, limited) and a thinned equity curve.")
    :inputSchema (input-schema
                  [:map
                   [:id :string]
                   poll-wait
                   [:trades {:optional true :description "Include up to this many trades (default 0)"}
                    [:int {:min 0 :max 5000}]]
                   [:equity_points {:optional true
                                    :description "Include the equity + buy&hold curve thinned to ~N points (default 0)"}
                    [:int {:min 0 :max 5000}]]])
    :annotations {:readOnlyHint true}
    :handler (fn [sys {:keys [id trades equity_points wait_seconds]}]
               (backtests/await-runs sys [id] (* 1000 (or wait_seconds 0)))
               (let [run (backtests/get-run sys id {:result? true
                                                    :max-points (when (pos? (or equity_points 0))
                                                                  equity_points)})]
                 (when-not run
                   (throw (ex-info (str "no backtest " id) {:type :bad-request})))
                 (cond-> (run-summary run)
                   (and (:result run) (pos? (or trades 0)))
                   (assoc-in [:result :trades] (vec (take trades (rseq (vec (get-in run [:result :trades]))))))
                   (and (:result run) (pos? (or equity_points 0)))
                   (assoc-in [:result :equity] (get-in run [:result :equity])))))}

   {:name "list_backtests"
    :title "List backtests"
    :description (str "Past runs (deduplicated), newest first, with dates, params, headline metrics and the "
                      "walk_forward / holdout / offline flags (such runs aren't trials of ordinary ones). "
                      "When next_cursor is set there are more: pass it as `cursor` with the same filters.")
    :inputSchema (input-schema
                  (mu/merge schemas/RunFilters
                            [:map [:cursor {:optional true :description "next_cursor of the previous page"}
                                   :string]]))
    :annotations {:readOnlyHint true}
    :handler (fn [sys args] (update (backtests/page-runs sys args) :runs (partial mapv run-row)))}

   {:name "run_sweep"
    :title "Run parameter sweep"
    :description (str "Run a backtest request over every combination of `grid` values (at most 500 cells; "
                      "each is an ordinary deduplicated backtest). Returns per-cell metrics and the best "
                      "cell by Sharpe with its deflated Sharpe, which accounts for every cell tried "
                      "(selection.all_strategies: and for every other strategy's runs on the same data), "
                      "cells with similar returns as one (selection.trial_groups of selection.trials). "
                      "counts.done is how many distinct backtests ran (the grid's effective size): cells the "
                      "strategy rejects, or that are the same backtest as an earlier cell (a swept param "
                      "with no effect given the others), are counts.skipped, with the reason as the cell's "
                      "error, and aren't trials. The best cell has a warning when it traded at most once. "
                      "If not finished within wait_seconds, poll get_sweep (named in poll_tool) with the id.")
    :inputSchema (input-schema
                  (-> schemas/SweepRequest
                      (mu/merge symbol-shorthand)
                      (mu/merge [:map [:wait_seconds {:optional true :description "How long to wait (default 300)"}
                                       [:int {:min 0 :max 600}]]])))
    :annotations {:readOnlyHint false :destructiveHint false :idempotentHint true :openWorldHint true}
    :handler (fn [sys {:keys [wait_seconds] :as args}]
               (-> (sweeps/submit! sys (with-symbols (dissoc args :wait_seconds)) {:wait-ms (* 1000 (or wait_seconds 300))})
                   (with-poll-tool "get_sweep")))}

   {:name "get_sweep"
    :title "Get sweep"
    :description "A sweep by id: every cell's params, status and metrics, and the best cell."
    :inputSchema (input-schema [:map [:id :string] poll-wait])
    :annotations {:readOnlyHint true}
    :handler (fn [sys {:keys [id wait_seconds]}]
               (sweeps/await-sweep sys id (* 1000 (or wait_seconds 0)))
               (or (sweeps/get-sweep sys id)
                   (throw (ex-info (str "no sweep " id) {:type :bad-request}))))}

   {:name "run_screen"
    :title "Screen a grid on synthetic data"
    :description (str "Before a sweep: run the same request on synthetic histories made from the ticker's own "
                      "bars, and learn which settings are worth a run on real data. Never counts as a trial "
                      "for the deflated Sharpe; every sweep cell does. A setting passes if, on noise "
                      "(the real moves shuffled, directions random), it closes at least min_trades_per_year "
                      "trades a year and rarely shows alpha, and if it finds at least one strong pattern planted "
                      "in the noise: a trend, a dip that recovers in days (dip) or in weeks (slow_dip). "
                      "passing_grid is a grid whose every setting passed (null if none did): sweep that. "
                      "cells has each setting's numbers and why it failed. skipped counts the combinations "
                      "the strategy rejects, which aren't run; skipped_cells says why. Passing isn't evidence of an edge. "
                      "One ticker, at most 60 settings; a few minutes. If not finished within wait_seconds, "
                      "poll get_screen (named in poll_tool) with the id.")
    :inputSchema (input-schema
                  (-> schemas/ScreenRequest
                      (mu/merge symbol-shorthand)
                      (mu/merge [:map [:wait_seconds {:optional true :description "How long to wait (default 300)"}
                                       [:int {:min 0 :max 600}]]])))
    :annotations {:readOnlyHint false :destructiveHint false :idempotentHint true :openWorldHint true}
    :handler (fn [sys {:keys [wait_seconds] :as args}]
               (-> (screens/submit! sys (with-symbols (dissoc args :wait_seconds)) {:wait-ms (* 1000 (or wait_seconds 300))})
                   (with-poll-tool "get_screen")))}

   {:name "get_screen"
    :title "Get screen"
    :description "A screen by id: status, the grid that passed, every setting's numbers, and the combinations skipped."
    :inputSchema (input-schema [:map [:id :string] poll-wait])
    :annotations {:readOnlyHint true}
    :handler (fn [sys {:keys [id wait_seconds]}]
               (screens/await-screen sys id (* 1000 (or wait_seconds 0)))
               (or (screens/get-screen sys id)
                   (throw (ex-info (str "no screen " id) {:type :bad-request}))))}

   {:name "run_walk_forward"
    :title "Run walk-forward analysis"
    :description (str "Per fold: sweep `grid` on a train window, pick the best cell by select_by, run it on "
                      "the next test window. Returns the stitched out-of-sample metrics, in-sample vs "
                      "out-of-sample Sharpe, fold_counts (test folds by outcome, positive when they beat "
                      "T-bills; quote these rather than counting folds), each fold's pick and the current pick (last fold, trained on the "
                      "latest window). Its selection report counts walk-forwards, not backtests (see scope). "
                      "metrics.alpha_t is the out-of-sample excess return's t-statistic against buy & hold "
                      "(Newey-West), with beta and alpha_pct (annualized); alpha_t_vol_target, "
                      "beta_vol_target and alpha_pct_vol_target are against volatility-targeted buy & hold "
                      "with the run's costs. Sharpe, Sortino, beta and alpha are on the returns over T-bills, "
                      "which idle cash earns (annual_return_pct, risk_free_pct and invested_pct as in "
                      "run_backtest). metrics.closed_trades counts the exits; metrics.trades also "
                      "counts a position held across test windows once per window. "
                      "If not finished within wait_seconds, poll get_walk_forward (named in poll_tool) with the id.")
    :inputSchema (input-schema
                  (mu/merge (mu/merge schemas/WalkForwardRequest symbol-shorthand)
                            [:map [:wait_seconds {:optional true :description "How long to wait (default 300)"}
                                   [:int {:min 0 :max 600}]]]))
    :annotations {:readOnlyHint false :destructiveHint false :idempotentHint true :openWorldHint true}
    :handler (fn [sys {:keys [wait_seconds] :as args}]
               (-> (walkforward/submit! sys (with-symbols (dissoc args :wait_seconds)) {:wait-ms (* 1000 (or wait_seconds 300))})
                   (dissoc :equity)
                   (with-poll-tool "get_walk_forward")))}

   {:name "get_walk_forward"
    :title "Get walk-forward"
    :description "A walk-forward analysis by id: status, folds and picks, out-of-sample metrics."
    :inputSchema (input-schema [:map [:id :string]
                                poll-wait
                                [:equity_points {:optional true
                                                 :description "Include the stitched equity curve thinned to ~N points"}
                                 [:int {:min 0 :max 5000}]]])
    :annotations {:readOnlyHint true}
    :handler (fn [sys {:keys [id equity_points wait_seconds]}]
               (walkforward/await-walk-forward sys id (* 1000 (or wait_seconds 0)))
               (let [r (or (walkforward/get-walk-forward sys id {:max-points (when (pos? (or equity_points 0))
                                                                                equity_points)})
                           (throw (ex-info (str "no walk-forward " id) {:type :bad-request})))]
                 (cond-> r (not (pos? (or equity_points 0))) (dissoc :equity))))}

   {:name "get_lockbox"
    :title "Get lockbox"
    :description (str "The holdout period reserved from research (bars from its start on are hidden from "
                      "backtests and sweeps) and how many configurations have been evaluated on it.")
    :inputSchema (input-schema [:map])
    :annotations {:readOnlyHint true}
    :handler (fn [sys _] (lockbox/status sys))}

   {:name "evaluate_holdout"
    :title "Evaluate on holdout"
    :description (str "Test one finished research run's exact configuration on the lockbox period: the "
                      "out-of-sample check. Recorded; only the first evaluation of a holdout is clean, so "
                      "call this once for the configuration you have committed to, not to compare candidates.")
    :inputSchema (input-schema [:map [:id [:string {:description "Research run id"}]]
                                [:wait_seconds {:optional true} [:int {:min 0 :max 600}]]])
    :annotations {:readOnlyHint false :destructiveHint false :idempotentHint true}
    :handler (fn [sys {:keys [id wait_seconds]}]
               (run-summary (lockbox/evaluate! sys id {:wait-ms (* 1000 (or wait_seconds 120)) :result? true})))}

   {:name "list_universes"
    :title "List universes"
    :description "Point-in-time universes: named ticker sets with membership dates."
    :inputSchema (input-schema [:map])
    :annotations {:readOnlyHint true}
    :handler (fn [sys _] {:universes (universes/list-universes sys)})}

   {:name "get_universe"
    :title "Get universe"
    :description "A universe's members and the dates each was a member."
    :inputSchema (input-schema [:map [:name :string]])
    :annotations {:readOnlyHint true}
    :handler (fn [sys {:keys [name]}]
               (or (universes/get-universe sys name)
                   (throw (ex-info (str "no universe " name) {:type :bad-request}))))}

   {:name "set_universe"
    :title "Create or replace a universe"
    :description (str "Define a point-in-time universe. Include members that later left (with `to`), "
                      "or backtests on it will carry survivorship bias.")
    :inputSchema (input-schema (mu/merge [:map [:name :string]] schemas/UniverseRequest))
    :annotations {:readOnlyHint false :destructiveHint true :idempotentHint true}
    :handler (fn [sys args] (universes/put! sys args))}

   {:name "list_series"
    :title "List stored data"
    :description (str "Market-data series stored locally (source, symbol, interval), their coverage and "
                      "refresh state (stale, paused, last attempt, next attempt).")
    :inputSchema (input-schema [:map])
    :annotations {:readOnlyHint true}
    :handler (fn [sys _] (let [{:keys [series enabled]} (refresh/status sys)]
                           {:series series :scheduled_refresh enabled}))}

   {:name "ingest"
    :title "Ingest market data"
    :description (str "Fetch bars from an external feed into the local store (incremental: only "
                      "missing ranges are fetched). Sources: yahoo (1d 1wk 1h), binance "
                      "(1m 5m 15m 1h 4h 1d 1wk). Runs on the background ingest worker; returns the runs, "
                      "queued/running if not done within wait_seconds.")
    :inputSchema (input-schema (mu/merge schemas/IngestRequest
                                         [:map [:wait_seconds {:optional true :description "default 120"}
                                                [:int {:min 0 :max 600}]]]))
    :annotations {:readOnlyHint false :destructiveHint false :idempotentHint true :openWorldHint true}
    :handler (fn [sys {:keys [wait_seconds] :as args}]
               {:runs (ingest/submit! sys args {:wait-ms (* 1000 (or wait_seconds 120))})})}

   {:name "refresh_data"
    :title "Refresh stored data"
    :description (str "Bring stored series up to date. Without `all`, only series that are stale and not "
                      "recently attempted (the server also does this every minute when the scheduled "
                      "refresh is on). Returns the queued runs; check list_series for coverage.")
    :inputSchema (input-schema [:map
                                [:all {:optional true :description "every stored series, not just due ones"}
                                 :boolean]
                                [:wait_seconds {:optional true :description "default 120"} [:int {:min 0 :max 600}]]])
    :annotations {:readOnlyHint false :destructiveHint false :idempotentHint true :openWorldHint true}
    :handler (fn [sys {:keys [all wait_seconds]}]
               {:runs (refresh/refresh! sys {:all? all :wait-ms (* 1000 (or wait_seconds 120))})})}

   {:name "list_dead_letters"
    :title "List dead letters"
    :description "Ingest failures (fetch errors, unparseable/invalid records) awaiting replay."
    :inputSchema (input-schema [:map
                                [:source {:optional true} :string]
                                [:symbol {:optional true} :string]
                                [:limit {:optional true} [:int {:min 1 :max 1000}]]])
    :annotations {:readOnlyHint true}
    :handler (fn [{:keys [catalog]} args] {:dead_letters (catalog/dead-letters catalog args)})}

   {:name "retry_dead_letters"
    :title "Retry dead letters"
    :description "Replay dead letters through the current code (optionally only some ids or one source)."
    :inputSchema (input-schema [:map
                                [:ids {:optional true} [:vector :int]]
                                [:source {:optional true} :string]])
    :annotations {:readOnlyHint false :destructiveHint false :openWorldHint true}
    :handler (fn [sys args] (etl/retry-dead-letters! sys args))}

   {:name "discard_dead_letters"
    :title "Discard dead letters"
    :description (str "Discard dead letters that no replay will fix, e.g. every letter for a symbol "
                      "the feed doesn't list. They stay on record but are no longer listed or retried. "
                      "Give ids or at least one of source/symbol/interval.")
    :inputSchema (input-schema [:map
                                [:ids {:optional true} [:vector :int]]
                                [:source {:optional true} :string]
                                [:symbol {:optional true} :string]
                                [:interval {:optional true} :string]])
    :annotations {:readOnlyHint false :destructiveHint true :idempotentHint true :openWorldHint false}
    :handler (fn [sys args] (etl/discard-dead-letters! sys args))}])

(def ^:private tools-by-name (delay (into {} (map (juxt :name identity)) (tools))))

(defn- tool-result [value error?]
  (let [text (json/write-value-as-string value)]
    (cond-> {:content [{:type "text" :text text}] :isError (boolean error?)}
      (map? value) (assoc :structuredContent value))))

;; ── argument validation ─────────────────────────────────────────────────────
;; Agents (local models especially) send arguments that don't match the schema: numbers as
;; strings, objects as JSON-encoded strings, strategy params at the top level. Without this,
;; handlers ignored unknown keys silently and crashed on wrong types with errors like
;; "java.lang.Character cannot be cast to clojure.lang.Associative".

(defn- json-text?
  "A string that looks like JSON-encoded structure, e.g. \"{\\\"fast\\\": [5]}\"."
  [v]
  (and (string? v) (boolean (re-find #"^\s*[\[{]" v))))

(defn- invalid-args-message [tool-name schema args explanation]
  (let [errors (me/humanize explanation)
        problems (when (map? errors) errors)
        unknown (sort (for [[k v] problems :when (and (sequential? v) (some #{"disallowed key"} v))] (name k)))
        encoded (sort (for [[k _] problems :when (json-text? (get args k))] (name k)))]
    (str "invalid arguments for " tool-name ": " (json/write-value-as-string errors) "."
         (when (seq unknown)
           (str " Unknown argument(s): " (str/join ", " unknown) "."
                (when (mu/get schema :params)
                  " Strategy and portfolio params (e.g. fast, slow) go inside `params`: {\"params\": {\"fast\": 10}}.")))
         (when (seq encoded)
           (str " " (str/join ", " encoded) " was sent as a string containing JSON; send it as a JSON "
                "object or array instead, e.g. {\"grid\": {\"fast\": [5, 10]}}.")))))

(defn- validate-args
  "Coerce a call's arguments to the tool's schema (numeric and boolean strings) and check
  them, with unknown keys rejected. Returns [args nil] or [nil message].

  A tool with no parameters ignores whatever it's sent instead: nothing can be lost, and
  local models often invent arguments for such tools. Rejecting them sent the
  market-research agent into a 25-call loop (its run 3, trace 290beb98)."
  [{:keys [name inputSchema]} args]
  (if-let [schema (::schema (meta inputSchema))]
    (if (empty? (m/entries schema))
      [{} nil]
      (let [closed (mu/closed-schema schema)
            decoded (m/decode closed args mt/string-transformer)]
        (if-let [explanation (m/explain closed decoded)]
          [nil (invalid-args-message name closed decoded explanation)]
          [decoded nil])))
    [args nil]))

(defn- call-handler [sys name handler args]
  (try
    (tool-result (handler sys args) false)
    (catch clojure.lang.ExceptionInfo e
      (if (= :bad-request (:type (ex-data e)))
        (tool-result {:error (ex-message e)} true)
        (do (log/error e "MCP tool failed" name)
            (tool-result {:error (ex-message e)} true))))
    (catch Exception e
      (log/error e "MCP tool failed" name)
      (tool-result {:error (or (ex-message e) (str (class e)))} true))))

(defn- call-tool [sys {:keys [name arguments]}]
  (if-let [{:keys [handler] :as tool} (@tools-by-name name)]
    (let [[args problem] (validate-args tool (or arguments {}))]
      (if problem
        (tool-result {:error problem} true)
        (call-handler sys name handler args)))
    (throw (ex-info (str "unknown tool " name) {:rpc-code -32602}))))

;; ── JSON-RPC ────────────────────────────────────────────────────────────────

(defn- negotiate [requested]
  (if (some #{requested} protocol-versions) requested (first protocol-versions)))

(defn- dispatch [sys method params]
  (case method
    "initialize" {:protocolVersion (negotiate (:protocolVersion params))
                  :capabilities {:tools {:listChanged false}}
                  :serverInfo server-info
                  :instructions instructions}
    "ping" {}
    "tools/list" {:tools (mapv #(dissoc % :handler) (tools))}
    "tools/call" (call-tool sys params)
    (throw (ex-info (str "method not found: " method) {:rpc-code -32601}))))

(defn handle
  "Handle one decoded JSON-RPC message (keyword keys). Returns the response map, or
  nil for notifications and responses (which get no reply)."
  [sys {:keys [jsonrpc id method params] :as msg}]
  (cond
    (not (map? msg))
    {:jsonrpc "2.0" :id nil :error {:code -32600 :message "invalid request"}}

    (nil? method) nil                                    ; a response to us: ignore

    (not (contains? msg :id)) nil                        ; notification (initialized, cancelled…)

    (not= "2.0" jsonrpc)
    {:jsonrpc "2.0" :id id :error {:code -32600 :message "jsonrpc must be \"2.0\""}}

    :else
    (try {:jsonrpc "2.0" :id id :result (dispatch sys method params)}
         (catch clojure.lang.ExceptionInfo e
           (if-let [code (:rpc-code (ex-data e))]
             {:jsonrpc "2.0" :id id :error {:code code :message (ex-message e)}}
             (do (log/error e "MCP request failed" method)
                 {:jsonrpc "2.0" :id id :error {:code -32603 :message (ex-message e)}})))
         (catch Exception e
           (log/error e "MCP request failed" method)
           {:jsonrpc "2.0" :id id :error {:code -32603 :message (or (ex-message e) (str (class e)))}}))))

(defn- decode [^String line]
  (try (json/read-value line json/keyword-keys-object-mapper)
       (catch Exception _ ::parse-error)))

(def ^:private parse-error {:jsonrpc "2.0" :id nil :error {:code -32700 :message "parse error"}})

;; ── transports ──────────────────────────────────────────────────────────────

(defn serve-stdio!
  "Read newline-delimited JSON-RPC from `in`, write responses to `out`. Requests run
  concurrently (a long backtest doesn't block ping/listing); writes are serialized.
  Returns when `in` closes."
  [sys ^BufferedReader in ^Writer out]
  (let [write! (fn [resp]
                 (when resp
                   (locking out
                     (.write out (str (json/write-value-as-string resp) "\n"))
                     (.flush out))))
        pending (atom [])]
    (loop []
      (when-let [line (.readLine in)]
        (when-not (str/blank? line)
          (let [msg (decode line)]
            (if (= ::parse-error msg)
              (write! parse-error)
              (swap! pending conj (future (write! (handle sys msg)))))))
        (recur)))
    (run! deref @pending)))

(defn http-handler
  "Ring handler for POST /mcp (Streamable HTTP transport, stateless, JSON responses).
  Expects muuntaja-decoded :body-params."
  [sys]
  (fn [{:keys [body-params]}]
    (cond
      (nil? body-params) {:status 400 :body parse-error}
      (sequential? body-params) {:status 400 :body {:jsonrpc "2.0" :id nil
                                                    :error {:code -32600 :message "batches are not supported"}}}
      :else (if-let [resp (handle sys body-params)]
              {:status 200 :body resp}
              {:status 202 :body nil}))))
