(ns assetman.platform.cli
  (:require [assetman.platform.api :as api]
            [assetman.platform.backtests :as backtests]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.engine :as engine]
            [assetman.platform.etl :as etl]
            [assetman.platform.ingest :as ingest-q]
            [assetman.platform.lockbox :as lockbox]
            [assetman.platform.mcp :as mcp]
            [assetman.platform.refresh :as refresh]
            [assetman.platform.sweeps :as sweeps]
            [assetman.platform.system :as system]
            [assetman.platform.walkforward :as walkforward]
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
                              and the scheduled data refresh (--no-refresh to skip)
  mcp                         MCP server on stdio (for Claude Code, Claude Desktop, …)
  ingest SOURCE SYMBOL...     fetch + store bars (incremental)
  series                      list stored series
  refresh [now|status|on|off|delay N|pause|resume] [SOURCE/INTERVAL/SYMBOL]
                              bring stale series up to date (now: once, e.g. from cron; --all)
  ingest-runs                 recent ingest runs
  dlq [list|retry|discard] [ID...]
                              inspect / replay / discard dead letters (filter with
                              --source/--symbol/--interval; discard needs ids or a filter)
  strategies                  strategies and their parameters
  backtest STRATEGY SYMBOL... run a backtest; several tickers form one portfolio
                              (deduplicated; auto-ingests missing data); or --universe NAME
  universe [list|show|set|delete] [NAME] [FILE.csv]
                              point-in-time universes (CSV: symbol,from,to)
  backtests [ID]              list past backtests, or show one
  sweep STRATEGY SYMBOL... -g fast=5,10,20 -g slow=50:200:50
                              backtest every combination of param values (lo:hi:step inclusive)
  sweeps [ID]                 list past sweeps, or show one
  walkforward STRATEGY SYMBOL... -g ... --train 3y --test 1y [--anchored]
                              re-tune on each train window, trade the next; out-of-sample result
  walkforwards [ID]           list past walk-forward analyses, or show one
  lockbox [show|set DATE|clear|evaluate RUN_ID]
                              holdout period hidden from research; evaluate a chosen run on it

Sources: yahoo (1d 1wk 1h), binance (1m 5m 15m 1h 4h 1d 1wk)
Run `platform <command> --help` for options.")

(def ^:private series-opts
  [["-i" "--interval INTERVAL" "Bar interval" :default "1d"]
   [nil "--start DATE" "Start (ISO date or instant)"]
   [nil "--end DATE" "End (ISO date or instant)"]])

(def ^:private command-opts
  {"ingest" (conj series-opts [nil "--force" "Re-fetch the full range instead of only gaps"])
   "serve" [["-p" "--port PORT" "Port" :default 8080 :parse-fn parse-long]
            [nil "--host HOST" "Bind address" :default "127.0.0.1"]
            [nil "--allowed-host NAME" "Also serve requests addressed to this host name (repeatable; localhost and IPs always work)"
             :id :allowed-hosts :multi true :default [] :update-fn conj]
            [nil "--no-refresh" "Don't run the scheduled data refresh in this process"]]
   "refresh" [[nil "--all" "now: every stored series, not just stale ones"]]
   "series" []
   "mcp" []
   "universe" [["-d" "--description TEXT" "Description (set)"]]
   "strategies" []
   "ingest-runs" [["-n" "--limit N" "How many" :default 20 :parse-fn parse-long]]
   "backtests" [["-n" "--limit N" "How many" :default 20 :parse-fn parse-long]
                [nil "--strategy NAME" "Filter by strategy"]
                [nil "--symbol SYMBOL" "Filter by symbol"]]
   "dlq" [[nil "--all" "list: include resolved and discarded letters"]
          ["-s" "--source SOURCE" "Filter by source"]
          [nil "--symbol SYMBOL" "Filter by symbol"]
          ["-i" "--interval INTERVAL" "Filter by interval"]]
   "lockbox" [[nil "--force" "set: accept that finished runs already read this data"]
              [nil "--note TEXT" "set: why this date"]]
   "sweeps" [["-n" "--limit N" "How many" :default 20 :parse-fn parse-long]]
   "walkforwards" [["-n" "--limit N" "How many" :default 20 :parse-fn parse-long]]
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

(def ^:private sweep-opts
  (conj (get command-opts "backtest")
        ["-g" "--grid PARAM=VALUES" "Swept param: 5,10,20 or lo:hi:step (repeatable; first varies slowest)"
         :multi true :default [] :update-fn conj]))

(def ^:private walkforward-opts
  (into sweep-opts
        [[nil "--train PERIOD" "Train window: 3y, 18m, 26w, 90d"]
         [nil "--test PERIOD" "Test window (and step between folds)"]
         [nil "--anchored" "Train from the start of the range each fold (expanding window)"]
         [nil "--select-by METRIC" "sharpe (default) | total_return_pct | sortino"]]))

(defn- table [ks rows]
  (if (seq rows) (pp/print-table ks rows) (println "(none)")))

(defn- ingest [sys [source & symbols] {:keys [interval start end force]}]
  (when (or (nil? source) (empty? symbols))
    (throw (ex-info "usage: ingest SOURCE SYMBOL... [--interval 1d]" {:usage true})))
  (let [results (ingest-q/submit! sys {:source source :symbols symbols :interval interval
                                       :start start :end end :force force}
                                  {:wait-ms (* 24 60 60 1000)})]
    (table [:id :source :symbol :interval :status :fetched :loaded :dead_lettered :error] results)
    (if (some #(= "failed" (:status %)) results) 1 0)))

(defn- dlq [sys [sub & ids] {:keys [all source symbol interval]}]
  (let [filters {:ids (seq (map parse-long ids)) :all? all :source source
                 :symbol (etl/canonical-symbol symbol) :interval interval}]
    (case (or sub "list")
      "list" (do (table [:id :source :symbol :interval :stage :attempts :resolved_at :error]
                        (map #(update % :error (fn [e] (some-> e (subs 0 (min 80 (count e))))))
                             (catalog/dead-letters (:catalog sys) filters)))
                 0)
      "retry" (do (println (etl/retry-dead-letters! sys filters)) 0)
      "discard" (do (println (etl/discard-dead-letters! sys filters)) 0)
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
  (let [{:keys [lookahead warmup coverage survivorship settle]} bias]
    (println)
    (println (str "lookahead check: " (if (:passed lookahead) "passed" "FAILED")
                  " (" (count (:checkpoints lookahead)) " checkpoints)"))
    (doseq [{:keys [ticker series needed available]} (filter :short warmup)]
      (println (str "warmup short: " ticker " " series " has " available " of " needed " bars before start")))
    (when (and (:path_dependent settle) (not (:settled settle)))
      (println "state may not have settled: positions at the start depend on history before the warmup"))
    (doseq [{:keys [ticker last]} (filter :ends_early coverage)]
      (println (str "data ends early: " ticker " (last bar " last "; position closed there)")))
    (when (seq (:excluded_missing_data survivorship))
      (println (str "excluded, no data: " (str/join ", " (:excluded_missing_data survivorship)))))
    (some->> (:note survivorship) (println "survivorship:"))
    (when-let [{:keys [trials trial_groups trials_any_range psr dsr]} selection]
      (println (format "selection: %d variant(s) in %d group(s) tried on these dates (%d on any); P(Sharpe>0)=%.2f, deflated=%.2f"
                       trials trial_groups trials_any_range (double (or psr 0)) (double (or dsr 0)))))))

(defn- parse-series [s]
  (let [[source interval symbol] (some-> s (str/split #"/" 3))]
    (when-not (and source interval symbol)
      (throw (ex-info (str "write a series as SOURCE/INTERVAL/SYMBOL, e.g. yahoo/1d/SPY; got " (pr-str s))
                      {:usage true})))
    {:source source :interval interval :symbol symbol}))

(defn- refresh-cmd [sys [sub arg] {:keys [all]}]
  (let [show (fn []
               (let [{:keys [enabled series]} (refresh/status sys)]
                 (println (str "scheduled refresh: " (if enabled "on" "off")
                               " (runs inside `platform serve`); exchange bars fetched "
                               (or (:delay_minutes (refresh/settings sys)) 30) " min after the close"))
                 (table [:source :interval :symbol :market_label :last_ts :stale :paused :last_status
                         :failures :next_at]
                        series)))]
    (case (or sub "status")
      "status" (do (show) 0)
      "now" (let [runs (refresh/refresh! sys {:all? all :wait-ms (* 24 60 60 1000)})]
              (if (empty? runs)
                (println "nothing due (use --all to refresh every series)")
                (table [:source :interval :symbol :status :fetched :loaded :error] runs))
              (if (some #(= "failed" (:status %)) runs) 1 0))
      "on" (do (refresh/set-enabled! sys true) (show) 0)
      "off" (do (refresh/set-enabled! sys false) (show) 0)
      "delay" (do (refresh/set-delay! sys (when-not (= "default" arg)
                                            (or (some-> arg parse-long)
                                                (throw (ex-info "usage: refresh delay MINUTES|default"
                                                                {:usage true})))))
                  (show) 0)
      "pause" (do (refresh/set-paused! sys (parse-series arg) true) (show) 0)
      "resume" (do (refresh/set-paused! sys (parse-series arg) false) (show) 0)
      (throw (ex-info (str "unknown refresh subcommand " sub) {:usage true})))))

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
          (case (get-in run [:holdout :period])
            "research" (println (str "holdout: the run stops before " (subs (get-in run [:spec :end]) 0 10)
                                     "; lockbox (from " (subs (get-in run [:holdout :lockbox_start]) 0 10)
                                     ") untouched"))
            "unprotected" (println "holdout: none reserved, every bar is in-sample (see `platform lockbox`)")
            nil)
          0)
      (do (println (str "status: " (:status run) " " (:error run))) 1))))

(defn- fmt [x] (cond (nil? x) "–" (integer? x) (str x) (number? x) (format "%.2f" (double x)) :else (str x)))

(defn- print-selection [{:keys [trials trial_groups trials_any_range psr dsr expected_max_sharpe trials-label]} ppy]
  (when trials
    (println (format "selection: %d %s(s)%s tried on %s; P(Sharpe>0)=%.2f, deflated=%.2f%s"
                     trials (or trials-label "variant")
                     (if trial_groups (format " in %d group(s)" trial_groups) "")
                     (if trials_any_range (str "these dates (" trials_any_range " on any)") "this data")
                     (double (or psr 0)) (double (or dsr 0))
                     (if (and expected_max_sharpe ppy)
                       (format " (best of %d lucky ones would show Sharpe ~%.2f)"
                               (or trial_groups trials) (* expected_max_sharpe (Math/sqrt ppy)))
                       "")))))

(defn- print-sweep [{:keys [id grid cells counts status best spec]}]
  (println (str "sweep " id " · " (:strategy spec) " " (str/join "," (:symbols spec)) " "
                (:interval spec) " · " status " " (pr-str counts)
                (when (:end spec) (str " · research data until " (subs (:end spec) 0 10)))))
  (let [ps (map :param grid)
        rows (sort-by #(- (or (get-in % [:metrics :sharpe]) ##-Inf)) cells)]
    (pp/print-table (concat (map keyword ps) [:sharpe :return_pct :max_dd_pct :trades :status :run])
                    (for [{:keys [params metrics status run]} rows]
                      (merge (update-keys params keyword)
                             {:sharpe (fmt (:sharpe metrics)) :return_pct (fmt (:total_return_pct metrics))
                              :max_dd_pct (fmt (:max_drawdown_pct metrics)) :trades (fmt (:trades metrics))
                              :status status :run (or run "")}))))
  (when best
    (println)
    (println (str "best by Sharpe: " (str/join " " (for [[k v] (:params best)] (str (name k) "=" v)))
                  " → Sharpe " (fmt (get-in best [:metrics :sharpe])) " (run " (:run best) ")"))
    (print-selection (:selection best) (get-in best [:metrics :periods_per_year]))
    (when (= "research" (get-in best [:holdout :period]))
      (println (str "holdout: `platform lockbox evaluate " (:run best) "` tests it out of sample "
                    "(do this once, for the configuration you commit to)")))))

(defn- sweep [sys [strategy & symbols]
              {:keys [grid source interval start end param weight rebalance offline universe missing-data]}]
  (when-not (and strategy (or (seq symbols) universe) (seq grid))
    (throw (ex-info "usage: sweep STRATEGY SYMBOL... -g fast=5,10,20 -g slow=50:200:50 [backtest options]"
                    {:usage true})))
  (let [sw (sweeps/submit! sys {:strategy strategy :symbols (vec symbols) :source source
                                :interval interval :start start :end end
                                :weights weight :rebalance rebalance
                                :universe universe :missing_data missing-data
                                :params param :offline (boolean offline)
                                :grid (sweeps/parse-grid (str/join ";" grid))}
                           {:wait-ms (* 6 60 60 1000)})]
    (print-sweep sw)
    (if (= "failed" (:status sw)) 1 0)))

(defn- show-sweeps [sys [id] opts]
  (if id
    (if-let [sw (sweeps/get-sweep sys id)]
      (do (print-sweep sw) 0)
      (do (println "no such sweep" id) 1))
    (do (table [:id :strategy :symbols :interval :cells :status :best_sharpe :last_requested_at]
               (for [{:keys [id strategy symbols interval counts status best last_requested_at]}
                     (sweeps/list-sweeps sys opts)]
                 {:id id :strategy strategy :symbols (str/join "," symbols) :interval interval
                  :cells (reduce + (vals counts)) :status status
                  :best_sharpe (fmt (get-in best [:metrics :sharpe])) :last_requested_at last_requested_at}))
        0)))

(defn- print-walk-forward [{:keys [id config folds status error metrics in_sample efficiency selection spec fold_counts]}]
  (println (str "walk-forward " id " · " (:strategy spec) " " (str/join "," (:symbols spec)) " " (:interval spec)
                " · train " (:train config) (when (:anchored config) " (anchored)") ", test " (:test config)
                ", pick by " (:select_by config) " · " (:start config) " → " (:end config) " · " status
                (when error (str " — " error))))
  (pp/print-table [:train :test :pick :is_sharpe :oos_sharpe :oos_return_pct :status]
                  (for [{:keys [train test pick test_metrics sweep_status test_status]} folds]
                    {:train (str/join " → " train) :test (if test (str/join " → " test) "(current pick)")
                     :pick (str/join " " (for [[k v] (:params pick)] (str (name k) "=" v)))
                     :is_sharpe (fmt (get-in pick [:metrics :sharpe]))
                     :oos_sharpe (fmt (:sharpe test_metrics)) :oos_return_pct (fmt (:total_return_pct test_metrics))
                     :status (or test_status sweep_status)}))
  (when fold_counts
    (println)
    (println (str (:folds fold_counts) " folds, " (:test_folds fold_counts) " with a test window: "
                  (str/join ", " (for [k [:positive :negative :flat :no_trade :no_pick :unfinished]
                                       :let [n (k fold_counts)]
                                       :when (or (pos? n) (#{:positive :negative} k))]
                                   (str n " " (str/replace (name k) "_" "-")))))))
  (when metrics
    (println)
    (println (str "out-of-sample: return " (fmt (:total_return_pct metrics)) "% (buy & hold "
                  (fmt (:benchmark_return_pct metrics)) "%), Sharpe " (fmt (:sharpe metrics))
                  ", max drawdown " (fmt (:max_drawdown_pct metrics)) "%"))
    (println (str "in-sample Sharpe of the picks (mean): " (fmt (:mean_sharpe in_sample))
                  (when efficiency (str "; out-of-sample keeps " (fmt (* 100 efficiency)) "% of it"))))
    (print-selection (assoc selection :trials-label "walk-forward") (:periods_per_year metrics))
    (when-let [run (get-in (last folds) [:pick :run])]
      (println (str "current pick: run " run " — `platform lockbox evaluate " run "` to test it on the holdout")))))

(defn- walk-forward [sys [strategy & symbols]
                     {:keys [grid train test anchored select-by source interval start end param weight rebalance
                             offline universe missing-data]}]
  (when-not (and strategy (or (seq symbols) universe) (seq grid) train test)
    (throw (ex-info "usage: walkforward STRATEGY SYMBOL... -g fast=5:50:5 --train 3y --test 1y [--anchored]"
                    {:usage true})))
  (let [r (walkforward/submit! sys {:strategy strategy :symbols (vec symbols) :source source
                                    :interval interval :start start :end end
                                    :weights weight :rebalance rebalance
                                    :universe universe :missing_data missing-data
                                    :params param :offline (boolean offline)
                                    :grid (sweeps/parse-grid (str/join ";" grid))
                                    :train train :test test :anchored (boolean anchored) :select_by select-by}
                               {:wait-ms (* 12 60 60 1000)})]
    (print-walk-forward r)
    (if (= "done" (:status r)) 0 1)))

(defn- show-walk-forwards [sys [id] opts]
  (if id
    (if-let [r (walkforward/get-walk-forward sys id)]
      (do (print-walk-forward r) 0)
      (do (println "no such walk-forward" id) 1))
    (do (table [:id :strategy :symbols :interval :train :test :status :oos_sharpe :oos_return_pct :last_requested_at]
               (for [{:keys [id strategy symbols interval config status metrics last_requested_at]}
                     (walkforward/list-walk-forwards sys opts)]
                 {:id id :strategy strategy :symbols (str/join "," symbols) :interval interval
                  :train (:train config) :test (:test config) :status status
                  :oos_sharpe (fmt (:sharpe metrics)) :oos_return_pct (fmt (:total_return_pct metrics))
                  :last_requested_at last_requested_at}))
        0)))

(defn- print-lockbox [{:keys [lockbox evaluations]}]
  (if-let [{:keys [start set_at note forced_over_runs]} lockbox]
    (do (println (str "lockbox: data from " (subs start 0 10) " on is the holdout (set " set_at ")"
                      (when note (str " — " note))))
        (when (pos? (or forced_over_runs 0))
          (println (str "  forced: " forced_over_runs " run(s) had already read this data")))
        (println (str "  evaluated " evaluations " time(s)"
                      (when (pos? evaluations) "; only the first evaluation was a clean out-of-sample test"))))
    (println "no lockbox: every bar is research data (set one with `platform lockbox set YYYY-MM-DD`)")))

(defn- lockbox-cmd [sys [sub arg] {:keys [force note]}]
  (case (or sub "show")
    "show" (do (print-lockbox (lockbox/status sys)) 0)
    "set" (do (when-not arg (throw (ex-info "usage: lockbox set YYYY-MM-DD [--force]" {:usage true})))
              (print-lockbox (lockbox/reserve! sys arg {:force force :note note})) 0)
    "clear" (do (print-lockbox (lockbox/clear! sys)) 0)
    "evaluate" (do (when-not arg (throw (ex-info "usage: lockbox evaluate RUN_ID" {:usage true})))
                   (let [run (lockbox/evaluate! sys arg {:wait-ms (* 60 60 1000) :result? true})
                         {:keys [evaluation evaluations research_metrics]} (:holdout run)]
                     (println (str "holdout run " (:id run) " · evaluation " evaluation " of " evaluations
                                   (when (and evaluation (> evaluation 1))
                                     " — not a clean out-of-sample test: earlier evaluations saw this data")))
                     (if (= "done" (:status run))
                       (do (pp/print-table [:metric :research :holdout]
                                           (for [[k label] [[:total_return_pct "total return %"]
                                                            [:benchmark_return_pct "buy & hold %"]
                                                            [:sharpe "sharpe"] [:max_drawdown_pct "max drawdown %"]
                                                            [:trades "trades"]]]
                                             {:metric label :research (fmt (get research_metrics k))
                                              :holdout (fmt (get-in run [:metrics k]))}))
                           0)
                       (do (println (str "status: " (:status run) " " (:error run))) 1))))
    (throw (ex-info (str "unknown lockbox subcommand " sub) {:usage true}))))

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
        spec (case cmd "sweep" sweep-opts "walkforward" walkforward-opts (get command-opts cmd))]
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
                "serve" (do (api/start! sys (assoc options :join? true :refresh? (not (:no-refresh options)))) 0)
                "refresh" (refresh-cmd sys arguments options)
                "mcp" (binding [*out* *err*] (mcp-stdio sys))
                "universe" (universe-cmd sys arguments options)
                "series" (do (table [:source :symbol :interval :first_ts :last_ts :rows :updated_at]
                                    (catalog/all-series (:catalog sys))) 0)
                "strategies" (strategies sys)
                "backtests" (show-backtests sys arguments options)
                "ingest-runs" (do (table [:id :source :symbol :interval :status :trigger :fetched :loaded
                                          :dead_lettered :started_at]
                                         (ingest-q/list-runs sys options)) 0)
                "dlq" (dlq sys arguments options)
                "backtest" (backtest sys arguments options)
                "sweep" (sweep sys arguments options)
                "sweeps" (show-sweeps sys arguments options)
                "walkforward" (walk-forward sys arguments options)
                "walkforwards" (show-walk-forwards sys arguments options)
                "lockbox" (lockbox-cmd sys arguments options)))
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
