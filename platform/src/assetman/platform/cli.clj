(ns assetman.platform.cli
  (:require [assetman.platform.api :as api]
            [assetman.platform.backtests :as backtests]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.engine :as engine]
            [assetman.platform.etl :as etl]
            [assetman.platform.mcp :as mcp]
            [assetman.platform.system :as system]
            [assetman.platform.universes :as universes]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [clojure.tools.cli :as cli])
  (:import (java.io BufferedReader InputStreamReader OutputStreamWriter PrintStream)
           (java.nio.charset StandardCharsets))
  (:gen-class))

(def ^:private usage-text
  "Usage: platform <command> [args] [options]

Commands:
  serve                       start the web UI + HTTP API + MCP-over-HTTP (docs at /api-docs)
  mcp                         MCP server on stdio (for Claude Code, Claude Desktop, …)
  ingest SOURCE SYMBOL...     fetch + store bars (incremental)
  series                      list stored series
  ingest-runs                 recent ingest runs
  dlq [list|retry] [ID...]    inspect / replay the dead-letter queue
  strategies                  strategies and their parameters
  backtest STRATEGY SYMBOL... run a backtest; several tickers form one portfolio
                              (deduplicated; auto-ingests missing data); or --universe NAME
  universe [list|show|set|delete] [NAME] [FILE.csv]
                              point-in-time universes (CSV: symbol,from,to)
  backtests [ID]              list past backtests, or show one

Sources: yahoo (1d 1wk 1h), binance (1m 5m 15m 1h 4h 1d 1wk)
Run `platform <command> --help` for options.")

(def ^:private series-opts
  [["-i" "--interval INTERVAL" "Bar interval" :default "1d"]
   [nil "--start DATE" "Start (ISO date or instant)"]
   [nil "--end DATE" "End (ISO date or instant)"]])

(def ^:private command-opts
  {"ingest" (conj series-opts [nil "--force" "Re-fetch the full range instead of only gaps"])
   "serve" [["-p" "--port PORT" "Port" :default 8080 :parse-fn parse-long]
            [nil "--host HOST" "Bind address" :default "127.0.0.1"]]
   "series" []
   "mcp" []
   "universe" [["-d" "--description TEXT" "Description (set)"]]
   "strategies" []
   "ingest-runs" [["-n" "--limit N" "How many" :default 20 :parse-fn parse-long]]
   "backtests" [["-n" "--limit N" "How many" :default 20 :parse-fn parse-long]
                [nil "--strategy NAME" "Filter by strategy"]
                [nil "--symbol SYMBOL" "Filter by symbol"]]
   "dlq" [[nil "--all" "Include resolved letters"]
          ["-s" "--source SOURCE" "Filter by source"]]
   "backtest" (into series-opts
                    [["-s" "--source SOURCE" "Data source" :default "yahoo"]
                     ["-p" "--param KEY=VALUE" "Strategy/portfolio param (repeatable)"
                      :multi true :default {}
                      :update-fn (fn [m kv] (let [[k v] (str/split kv #"=" 2)]
                                              (assoc m (keyword k) (or (parse-long v) (parse-double v)
                                                                       ({"true" true "false" false} v) v))))]
                     ["-w" "--weight TICKER=WEIGHT" "Portfolio weight (repeatable; default equal)"
                      :multi true :default {}
                      :update-fn (fn [m kv] (let [[k v] (str/split kv #"=" 2)]
                                              (assoc m k (or (some-> v parse-double) v))))]
                     [nil "--rebalance PERIOD" "weekly | monthly | quarterly | yearly (default never)"]
                     ["-u" "--universe NAME" "Point-in-time universe instead of SYMBOLs"]
                     [nil "--missing-data POLICY" "error (default) | exclude tickers without data"]
                     [nil "--offline" "Use synthetic prices (no data store)"]])})

(defn- table [ks rows]
  (if (seq rows) (pp/print-table ks rows) (println "(none)")))

(defn- ingest [sys [source & symbols] {:keys [interval start end force]}]
  (when (or (nil? source) (empty? symbols))
    (throw (ex-info "usage: ingest SOURCE SYMBOL... [--interval 1d]" {:usage true})))
  (let [results (doall (for [sym symbols]
                         (etl/ingest! sys {:source source :symbol sym :interval interval
                                           :start start :end end :force? (boolean force)})))]
    (table [:source :symbol :interval :status :windows :fetched :loaded :dead-lettered] results)
    (if (some #(= "failed" (:status %)) results) 1 0)))

(defn- dlq [sys [sub & ids] {:keys [all source]}]
  (let [filters {:ids (seq (map parse-long ids)) :all? all :source source}]
    (case (or sub "list")
      "list" (do (table [:id :source :symbol :interval :stage :attempts :resolved_at :error]
                        (map #(update % :error (fn [e] (some-> e (subs 0 (min 80 (count e))))))
                             (catalog/dead-letters (:catalog sys) filters)))
                 0)
      "retry" (do (println (etl/retry-dead-letters! sys filters)) 0)
      (throw (ex-info (str "unknown dlq subcommand " sub) {:usage true})))))

(defn- print-stats [stats]
  (pp/print-table [:name :value] stats))

(defn- run-summary [{:keys [id status metrics requests] :as run}]
  (merge {:id id :status status :requests requests
          :strategy (:strategy run) :symbols (str/join "," (:symbols run))
          :interval (:interval run) :last_requested_at (:last_requested_at run)}
         (select-keys metrics [:total_return_pct :sharpe :max_drawdown_pct :trades])))

(defn- print-assets [assets]
  (when (< 1 (count assets))
    (println)
    (pp/print-table [:symbol :weight :trades :pnl :contribution_pct :exposure_pct :buy_hold_return_pct]
                    (for [a assets]
                      (-> a
                          (update :weight #(format "%.1f%%" (* 100 (double %))))
                          (update :pnl #(format "%.2f" (double %)))
                          (update :contribution_pct #(format "%.2f" (double %)))
                          (update :exposure_pct #(format "%.1f" (double %)))
                          (update :buy_hold_return_pct #(format "%.2f" (double %))))))))

(defn- print-bias [{:keys [bias]} selection]
  (let [{:keys [lookahead warmup coverage survivorship]} bias]
    (println)
    (println (str "lookahead check: " (if (:passed lookahead) "passed" "FAILED")
                  " (" (count (:checkpoints lookahead)) " checkpoints)"))
    (doseq [{:keys [ticker series needed available]} (filter :short warmup)]
      (println (str "warmup short: " ticker " " series " has " available " of " needed " bars before start")))
    (doseq [{:keys [ticker last]} (filter :ends_early coverage)]
      (println (str "data ends early: " ticker " (last bar " last "; position closed there)")))
    (when (seq (:excluded_missing_data survivorship))
      (println (str "excluded, no data: " (str/join ", " (:excluded_missing_data survivorship)))))
    (some->> (:note survivorship) (println "survivorship:"))
    (when-let [{:keys [trials psr dsr]} selection]
      (println (format "selection: %d variant(s) tried on this data; P(Sharpe>0)=%.2f, deflated=%.2f"
                       trials (double (or psr 0)) (double (or dsr 0)))))))

(defn- universe-cmd [sys [sub uname file] {:keys [description]}]
  (case (or sub "list")
    "list" (do (table [:name :tickers :current :description :updated_at] (universes/list-universes sys)) 0)
    "show" (if-let [u (universes/get-universe sys uname)]
             (do (println (:name u) "—" (or (:description u) ""))
                 (table [:symbol :from :to] (:members u)) 0)
             (do (println "no universe" uname) 1))
    "set" (do (when-not (and uname file)
                (throw (ex-info "usage: universe set NAME FILE.csv [-d DESCRIPTION]" {:usage true})))
              (let [u (universes/put! sys {:name uname :description description
                                           :members (universes/parse-csv (slurp file))})]
                (println (str "universe " (:name u) ": " (count (:members u)) " membership rows"))
                0))
    "delete" (if (universes/delete! sys uname) 0 (do (println "no universe" uname) 1))
    (throw (ex-info (str "unknown universe subcommand " sub) {:usage true}))))

(defn- backtest [sys [strategy & symbols]
                 {:keys [source interval start end param weight rebalance offline universe missing-data]}]
  (when-not (and strategy (or (seq symbols) universe))
    (throw (ex-info (str "usage: backtest STRATEGY SYMBOL... [--source yahoo --interval 1d -p fast=10 "
                         "-w SPY=60 -w TLT=40 --rebalance monthly]")
                    {:usage true})))
  (let [run (backtests/submit! sys {:strategy strategy :symbols (vec symbols) :source source
                                    :interval interval :start start :end end
                                    :weights weight :rebalance rebalance
                                    :universe universe :missing_data missing-data
                                    :params param :offline (boolean offline)}
                               {:wait-ms (* 60 60 1000) :result? true})]
    (println (str "run " (:id run) (when (:cached? run) " (cached)")))
    (if (= "done" (:status run))
      (do (print-stats (get-in run [:result :stats]))
          (print-assets (get-in run [:result :assets]))
          (print-bias (:result run) (:selection run))
          0)
      (do (println (str "status: " (:status run) " " (:error run))) 1))))

(defn- show-backtests [sys [id] opts]
  (if id
    (if-let [run (backtests/get-run sys id {:result? true})]
      (do (pp/pprint (dissoc run :result :worker))
          (some-> run :result :stats print-stats)
          (some-> run :result :assets print-assets)
          0)
      (do (println "no such backtest" id) 1))
    (do (table [:id :status :strategy :symbols :interval :total_return_pct :sharpe :max_drawdown_pct
                :trades :requests :last_requested_at]
               (map run-summary (backtests/list-runs sys opts)))
        0)))

(defn- strategies [sys]
  (doseq [{:keys [name doc params]} (backtests/strategies sys)]
    (println (str name " — " doc))
    (table [:name :type :default] params)
    (println))
  0)

(defn- mcp-stdio
  "Serve MCP on stdin/stdout. Everything else that would print to stdout (Clojure,
  Java, the embedded Python) is redirected to stderr first."
  [sys]
  (let [stdout (OutputStreamWriter. System/out StandardCharsets/UTF_8)
        stdin (BufferedReader. (InputStreamReader. System/in StandardCharsets/UTF_8))]
    (System/setOut (PrintStream. System/err true "UTF-8"))
    (alter-var-root #'*out* (constantly (OutputStreamWriter. System/err StandardCharsets/UTF_8)))
    (engine/redirect-python-stdout!)
    (mcp/serve-stdio! sys stdin stdout)
    0))

(defn run
  "CLI entry point returning an exit code (REPL-friendly; -main exits with it)."
  [& args]
  (let [[cmd & more] args
        spec (get command-opts cmd)]
    (if (or (nil? spec) (#{"-h" "--help"} cmd))
      (do (println usage-text) (if (nil? cmd) 1 0))
      (let [{:keys [options arguments errors summary]}
            (cli/parse-opts more (conj spec ["-h" "--help"]))]
        (cond
          (:help options) (do (println (str "platform " cmd " [options]\n\n" summary)) 0)
          errors (do (binding [*out* *err*] (println (str/join \newline errors))) 1)
          :else
          (try
            (let [sys (system/open)]
              (case cmd
                "ingest" (ingest sys arguments options)
                "serve" (do (api/start! sys (assoc options :join? true)) 0)
                "mcp" (binding [*out* *err*] (mcp-stdio sys))
                "universe" (universe-cmd sys arguments options)
                "series" (do (table [:source :symbol :interval :first_ts :last_ts :rows :updated_at]
                                    (catalog/all-series (:catalog sys))) 0)
                "strategies" (strategies sys)
                "backtests" (show-backtests sys arguments options)
                "ingest-runs" (do (table [:id :source :symbol :interval :status :fetched :loaded :dead_lettered :started_at]
                                  (catalog/runs (:catalog sys) options)) 0)
                "dlq" (dlq sys arguments options)
                "backtest" (backtest sys arguments options)))
            (catch clojure.lang.ExceptionInfo e
              (binding [*out* *err*]
                (println (ex-message e))
                (when-let [extra (not-empty (dissoc (ex-data e) :type :usage))]
                  (println (pr-str extra))))
              1)))))))

(defn -main [& args]
  (let [code (apply run args)]
    (shutdown-agents)
    (System/exit code)))
