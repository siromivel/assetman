(ns assetman.platform.backtests
  "Backtest service + deduplicating run registry (shared by CLI, HTTP API, MCP).

  A run's id is a content hash of:
    - the normalized spec   (strategy defaults filled in, params typed, dates canonical)
    - a fingerprint of the exact bars it reads (store/fingerprint)
    - the engine's code version
  so an identical request returns the stored result, while new/revised data or
  changed engine code produce a new run. Results are stored once per id as
  gzipped JSON under <data-dir>/backtests/.

  Runs execute on a single background worker (the embedded Python engine holds the
  GIL anyway); callers can wait for completion or poll by id."
  (:require [assetman.platform.bars :as bars]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.engine :as engine]
            [assetman.platform.ingest :as ingest]
            [assetman.platform.jobs :as jobs]
            [assetman.platform.results :as results]
            [assetman.platform.selection :as selection]
            [assetman.platform.store :as store]
            [assetman.platform.universes :as universes]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            [clojure.walk :as walk]
            [jsonista.core :as json])
  (:import (java.security MessageDigest)
           (java.time.format DateTimeFormatter)
           (java.util.concurrent ConcurrentHashMap ExecutorService)))

(defn- bad-request [msg data] (ex-info msg (assoc data :type :bad-request)))

;; ── normalization + identity ────────────────────────────────────────────────

(def ^:private iso (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss"))

(defn- canonical-time [x]
  (when (some? x)
    (try (.format iso (bars/utc (bars/parse-instant x)))
         (catch Exception _
           (throw (bad-request (str "invalid date " (pr-str x) "; use YYYY-MM-DD or an ISO instant")
                               {:value x}))))))

(defn- coerce-param [strategy {:keys [name type choices min max]} v]
  (let [fail #(throw (bad-request (str "param " name " of " strategy " must be " type ", got " (pr-str v))
                                  {:param name}))
        v (case type
            "integer" (cond (integer? v) (long v)
                            (and (number? v) (== v (Math/rint (double v)))) (long v)
                            :else (fail))
            "number" (if (number? v) (double v) (fail))
            "boolean" (if (boolean? v) v (fail))
            (if (string? v) v (fail)))]
    (when (and (seq choices) (not (some #{v} choices)))
      (throw (bad-request (str "param " name " must be one of " (str/join ", " choices) ", got " (pr-str v))
                          {:param name :choices choices})))
    (when (and (some? min) (< v min))
      (throw (bad-request (str "param " name " must be >= " min ", got " v) {:param name})))
    (when (and (some? max) (> v max))
      (throw (bad-request (str "param " name " must be <= " max ", got " v) {:param name})))
    v))

(def rebalance-periods #{"weekly" "monthly" "quarterly" "yearly"})

(def max-symbols 100)

(defn- key->str [k] (if (keyword? k) (subs (str k) 1) (str k)))

(defn parse-symbol
  "'binance:BTCUSDT' -> [\"binance\" \"BTCUSDT\"]; 'SPY' -> [default-source \"SPY\"].
  Tickers are upper-cased."
  [default-source s]
  (let [[a b] (str/split (str/trim (str s)) #":" 2)]
    (if b [(str/trim a) (str/upper-case (str/trim b))] [default-source (str/upper-case a)])))

(defn- canonical-symbol
  "Drop the source prefix when it is the run's default source."
  [default-source s]
  (let [[src sym] (parse-symbol default-source s)]
    (when (str/blank? sym) (throw (bad-request (str "empty ticker in " (pr-str s)) {})))
    (if (= src default-source) sym (str src ":" sym))))

(defn- round12 [^double x] (/ (Math/round (* x 1e12)) 1e12))

(defn- normalize-weights
  "Symbol -> weight summing to 1 (equal by default), keyed by canonical symbol."
  [default-source symbols weights]
  (if (empty? weights)
    (into (sorted-map) (for [s symbols] [s (round12 (/ 1.0 (count symbols)))]))
    (let [w (into {} (for [[k v] weights] [(canonical-symbol default-source (key->str k)) v]))
          unknown (remove (set symbols) (keys w))
          missing (remove w symbols)]
      (when (or (seq unknown) (seq missing))
        (throw (bad-request (str "weights must cover exactly the tickers"
                                 (when (seq unknown) (str "; not in tickers: " (str/join ", " unknown)))
                                 (when (seq missing) (str "; no weight for: " (str/join ", " missing))))
                            {:unknown unknown :missing missing})))
      (when-let [bad (seq (remove #(and (number? %) (pos? (double %)) (Double/isFinite (double %))) (vals w)))]
        (throw (bad-request (str "weights must be positive numbers, got " (pr-str (vec bad))) {})))
      (let [total (reduce + (map double (vals w)))]
        (into (sorted-map) (for [[k v] w] [k (round12 (/ (double v) total))]))))))

(defn- resolve-universe
  "Universe name -> {:symbols :membership} with tickers canonical for `source`."
  [catalog source name]
  (let [u (or (catalog/universe catalog name)
              (throw (bad-request (str "unknown universe " (pr-str name)) {:universe name})))
        members (map #(update % :symbol (partial canonical-symbol source)) (:members u))]
    {:symbols (vec (distinct (map :symbol members)))
     :membership (universes/membership members)}))

(defn normalize
  "Validate a request and fill every default so equivalent requests are equal.
  Tickers are canonicalized (upper-cased, default-source prefix dropped) and sorted,
  so a portfolio's identity doesn't depend on the order its tickers were given in.
  A `universe` name resolves to its tickers plus point-in-time membership."
  [{:keys [engine sources catalog]}
   {:keys [strategy symbols universe source interval start end params offline weights rebalance missing_data]}]
  (let [desc (or (some #(when (= strategy (:name %)) %) (engine/strategies engine))
                 (throw (bad-request (str "unknown strategy " (pr-str strategy))
                                     {:available (mapv :name (engine/strategies engine))})))
        source (or source "yahoo")
        interval (or interval "1d")
        params (update-keys (or params {}) name)
        known (set (map :name (:params desc)))
        unknown (remove known (keys params))
        universe (not-empty universe)
        _ (when (and universe (seq symbols))
            (throw (bad-request "give either tickers or a universe, not both" {})))
        {:keys [membership] :as u} (when universe (resolve-universe catalog source universe))
        syms (if u (:symbols u) (mapv #(canonical-symbol source %) symbols))
        rebalance (not-empty rebalance)
        missing-data (or (not-empty missing_data) "error")
        allocation? (= "allocation" (:kind desc))]
    (when (seq unknown)
      (throw (bad-request (str "unknown params " (vec unknown) " for " strategy "; accepted: " (sort known))
                          {:unknown unknown})))
    (when (empty? syms) (throw (bad-request "at least one ticker is required" {})))
    (when (> (count syms) max-symbols)
      (throw (bad-request (str "at most " max-symbols " tickers per run") {:count (count syms)})))
    (when-let [dupes (seq (for [[s n] (frequencies syms) :when (> n 1)] s))]
      (throw (bad-request (str "duplicate tickers: " (str/join ", " dupes)) {:duplicates dupes})))
    (when (and rebalance (not (rebalance-periods rebalance)))
      (throw (bad-request (str "unknown rebalance " (pr-str rebalance) "; use one of " (sort rebalance-periods))
                          {})))
    (when-not (#{"error" "exclude"} missing-data)
      (throw (bad-request "missing_data must be error or exclude" {})))
    (when (and allocation? (seq weights))
      (throw (bad-request (str strategy " sets its own weights; omit weights") {})))
    (when-not offline
      (doseq [src (distinct (map #(first (parse-symbol source %)) syms))]
        (when-not (contains? sources src)
          (throw (bad-request (str "unknown source " (pr-str src)) {:available (keys sources)}))))
      (when-not (contains? bars/intervals interval)
        (throw (bad-request (str "unknown interval " (pr-str interval)) {:available (keys bars/intervals)}))))
    (let [syms (vec (sort syms))]
      (cond-> {:strategy strategy
               :symbols syms
               :source source
               :interval interval
               :start (canonical-time start)
               :end (canonical-time end)
               :offline (boolean offline)
               :weights (when-not allocation? (normalize-weights source syms weights))
               :rebalance rebalance
               :missing_data missing-data
               :params (into (sorted-map)
                             (for [p (:params desc)]
                               [(:name p) (coerce-param strategy p (get params (:name p) (:default p)))]))}
        universe (assoc :universe universe :membership membership)))))

(defn- canonical-json
  "JSON with map keys sorted at every level, for hashing."
  [x]
  (json/write-value-as-string
   (walk/postwalk #(if (map? %) (into (sorted-map) (update-keys % str)) %) x)))

(defn- sha256-hex [^String s]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" %) d))))

(defn- engine-call
  "Call the engine; its validation errors (bad params, lookahead in a plan, …) are 400s."
  [f]
  (try (f)
       (catch clojure.lang.ExceptionInfo e
         (if (and (= :engine-error (:type (ex-data e)))
                  (#{"ValueError" "LookaheadError" "FileNotFoundError" "KeyError" "TypeError"}
                   (:python-type (ex-data e))))
           (throw (bad-request (ex-message e) {:python-type (:python-type (ex-data e))}))
           (throw e)))))

(defn- ensure-series!
  "Ingest series the plan needs that were never stored. Returns true if any were."
  [{:keys [catalog] :as sys} {:keys [missing_data]} plan]
  (let [todo (distinct (for [{:keys [source symbol interval]} (:series plan)
                             :let [series {:source source :symbol symbol :interval interval}]
                             :when (not (catalog/series catalog series))]
                         series))]
    (doseq [{:keys [source symbol interval] :as series} todo]
      (let [r (ingest/ingest-now! sys (assoc series :trigger "backtest"))]
        (when (and (= "failed" (:status r)) (not= "exclude" missing_data))
          (throw (bad-request (str "could not ingest " source "/" interval "/" symbol
                                   (when-let [e (:error r)] (str ": " e))
                                   (if (:unknown-symbol? r)
                                     ". Check the ticker and source"
                                     "; see dead letters")
                                   " (or set missing_data=exclude)")
                              {:ingest r})))))
    (boolean (seq todo))))

(defn- plus-1s [^String ts] (str (.plusSeconds (java.time.LocalDateTime/parse ts) 1)))

;; [data-dir weekly-key weekly-hash daily-hash] of weekly bars that passed check-weeks!.
(defonce ^:private agreed-weeks (ConcurrentHashMap.))

(defn- check-weeks!
  "Refuse a run on weekly bars that don't close where their week's daily bars do.
  A weekly bar dated too early shows the strategy prices from its future, and the
  engine can't tell: it goes by the dates. One odd week (a feed's correction) or 5%
  of them is let through."
  [{:keys [data-dir]} {:keys [offline]} plan data]
  (when-not offline
    (let [base (into {} (for [s (:series plan) :when (and (= "base" (:alias s)) (= "1d" (:interval s)))]
                          [(:ticker s) s]))]
      (doseq [{:keys [ticker interval first last missing] :as s} (:series plan)
              :when (and (= "1wk" interval) (not= "base" (:alias s)) (not missing) first (base ticker))
              :let [series (select-keys s [:source :symbol :interval])
                    k [data-dir series (:hash (data (str ticker "@1wk"))) (:hash (data ticker))]]
              :when (not (.containsKey ^ConcurrentHashMap agreed-weeks k))]
        (let [{:keys [weeks matching] :or {weeks 0 matching 0}}
              (store/week-agreement data-dir series (assoc series :interval "1d") first last)]
          (when (> (- weeks matching) (max 1 (* 0.05 weeks)))
            (throw (bad-request (str "the weekly bars of " (:source s) "/" (:symbol s) " don't match its daily bars: "
                                     matching " of " weeks " weeks close where their last day does. They may be dated "
                                     "wrong, which would show the strategy future prices. Download them again: "
                                     "ingest " (:symbol s) " with interval 1wk and force")
                                {:series series :weeks weeks :matching matching})))
          (.put ^ConcurrentHashMap agreed-weeks k true))))))

(defn- data-fingerprint
  "Fingerprint of exactly the bars the run reads (per the engine's plan: warmup
  included, still-forming bars excluded), keyed ticker or ticker@interval."
  [{:keys [data-dir]} {:keys [offline start end] :as spec} plan]
  (if offline
    {:synthetic true}
    (into (sorted-map)
          (for [{:keys [alias ticker source symbol interval first last missing]} (:series plan)
                :let [k (if (= "base" alias) ticker (str ticker "@" interval))
                      series {:source source :symbol symbol :interval interval}]]
            [k (cond
                 missing (if (= "exclude" (:missing_data spec))
                           {:missing true}
                           (throw (bad-request (str "no stored " source "/" interval " bars for " symbol)
                                               {:series series})))
                 (nil? first) (throw (bad-request (str "no " source "/" interval " bars for " symbol
                                                       " in [" (or start "…") ", " (or end "…") ")")
                                                  {:series series}))
                 :else (or (store/fingerprint data-dir series first (some-> last plus-1s))
                           (throw (bad-request (str "no " source "/" interval " bars for " symbol)
                                               {:series series}))))]))))

(defn content-id
  "Short content hash of a JSON-able value (map key order doesn't matter)."
  [x]
  (subs (sha256-hex (canonical-json x)) 0 24))

;; ── lockbox ─────────────────────────────────────────────────────────────────

(defn lockbox
  "The reserved holdout: {:start \"YYYY-MM-DDT00:00:00\" :set_at ..}, or nil. Bars from
  `start` on are hidden from research runs; only an explicit holdout evaluation reads them."
  [{:keys [catalog]}]
  (catalog/setting catalog "lockbox"))

(defn research-end
  "Exclusive end for a research run so every bar it reads has *closed* by the lockbox
  start. Daily-or-longer bars are keyed by their first day, so a weekly bar that
  started before the lockbox but ends inside it is left out too."
  ^String [^String lockbox-start interval]
  (let [lb (java.time.LocalDateTime/parse lockbox-start)
        dur (bars/duration interval)
        day (java.time.Duration/ofDays 1)]
    (.format iso (if (pos? (compare dur day)) (.plus (.minus lb dur) day) lb))))

(defn- apply-lockbox
  "Research runs end before the lockbox; a holdout run covers exactly the lockbox
  (warmup may read earlier, research-period bars). Synthetic-data runs are exempt."
  [sys {:keys [start end interval offline] :as spec} holdout?]
  (let [lb (:start (lockbox sys))]
    (cond
      offline spec
      holdout? (if lb
                 (assoc spec :start lb :end nil :holdout true)
                 (throw (bad-request "no lockbox is set; there is no holdout to evaluate on" {})))
      (nil? lb) spec
      :else
      (let [limit (research-end lb interval)]
        (when (and start (not (neg? (compare start limit))))
          (throw (bad-request (str "the range starts inside the lockbox (data from " (subs lb 0 10)
                                   " on is the holdout); evaluate a finished research run on it instead")
                              {:lockbox lb})))
        (when (and end (pos? (compare end limit)))
          (throw (bad-request (str "the range ends inside the lockbox (data from " (subs lb 0 10)
                                   " on is the holdout); end on or before " (subs limit 0 10)
                                   " or leave end blank")
                              {:lockbox lb})))
        (assoc spec :end (or end limit))))))

(defn identify
  "Normalized spec + data fingerprint + engine version -> {:id :spec :data :engine-version
  :requested-params :canonicalized}.
  Asks the engine which bars the run reads (warmup, extra intervals), ingests any
  series never stored, then fingerprints those exact ranges. Research runs are
  clipped to before the lockbox; `holdout?` evaluates on it instead.
  `walk-forward?` marks a walk-forward test run (not a variant: its params were
  chosen on earlier data).
  The engine's plan also names params to rewrite before hashing (equivalent
  settings, or ones with no effect given the others, e.g. settings of an indicator
  the strategy isn't using), so requests that can only give the same result share
  a run. `:requested-params` keeps the params as asked; `:canonicalized` names the
  ones the engine rewrote."
  ([sys request] (identify sys request {}))
  ([{:keys [engine] :as sys} request {:keys [holdout? walk-forward?]}]
  (let [spec (cond-> (apply-lockbox sys (normalize sys request) holdout?)
               walk-forward? (assoc :walk_forward true))
        plan* #(engine-call (fn [] (engine/plan engine spec)))
        plan (let [p (plan*)] (if (and (not (:offline spec)) (ensure-series! sys spec p)) (plan*) p))
        canon (update-keys (:canonical_params plan) name)
        requested (:params spec)
        spec (cond-> spec (seq canon) (update :params merge canon))
        data (data-fingerprint sys spec plan)
        _ (check-weeks! sys spec plan data)
        version (engine/code-version engine)]
    {:id (content-id {:spec spec :data data :engine version})
     :spec spec :data data :engine-version version
     :requested-params requested
     :canonicalized (set (keys canon))})))

;; ── execution ───────────────────────────────────────────────────────────────

(defn executor ^ExecutorService [] (jobs/executor "backtest-worker"))

;; [data-dir run-id] -> future. Run ids are content hashes, so two systems can have the same one.
(defonce ^:private jobs (ConcurrentHashMap.))

(defn- job-key [{:keys [data-dir]} id] [data-dir id])

(defn- execute! [{:keys [engine catalog data-dir]} {:keys [id spec]}]
  (catalog/backtest-started! catalog id)
  (let [t0 (System/nanoTime)
        ms #(quot (- (System/nanoTime) t0) 1000000)]
    (try
      (let [result (engine/run-backtest engine (assoc spec :data_dir data-dir))
            bytes (results/write-result! data-dir id result)]
        (catalog/backtest-finished! catalog id {:status "done" :metrics (:metrics result)
                                                :result-bytes bytes :duration-ms (ms)}))
      (catch Throwable e
        (log/warn (str "backtest " id " failed: " (or (:traceback (ex-data e)) (ex-message e))))
        (catalog/backtest-finished! catalog id {:status "failed" :duration-ms (ms)
                                                :error (or (ex-message e) (str (class e)))})))))

(defn- enqueue! [{:keys [^ExecutorService executor] :as sys} job]
  (.computeIfAbsent ^ConcurrentHashMap jobs (job-key sys (:id job))
                    (fn [k] (.submit executor ^Callable (fn []
                                                          (try (execute! sys job)
                                                               (finally (.remove ^ConcurrentHashMap jobs k))))))))

(defn downsample-equity
  "Thin an equity curve to roughly `max-points` points for display: per bucket keep
  the first point and the strategy's min and max (so drawdowns and spikes survive),
  plus the last point. Adds :downsampled_from when it thins anything."
  [{:keys [index values benchmark benchmark_vol_target cash] :as equity} max-points]
  (let [values (vec values)
        n (count values)]
    (if (or (nil? max-points) (<= n (max 3 max-points)))
      equity
      (let [buckets (max 1 (quot max-points 3))
            size (/ n (double buckets))
            v #(or (nth values %) 0.0)
            keep (into (sorted-set (dec n))
                       (mapcat (fn [b]
                                 (let [lo (long (* b size))
                                       hi (min n (long (* (inc b) size)))
                                       idx (range lo hi)]
                                   (when (< lo hi) [lo (apply min-key v idx) (apply max-key v idx)]))))
                       (range buckets))
            pick (fn [xs] (let [xs (vec xs)] (mapv #(nth xs %) keep)))]
        (cond-> {:index (pick index) :values (pick values) :downsampled_from n}
          benchmark (assoc :benchmark (pick benchmark))
          benchmark_vol_target (assoc :benchmark_vol_target (pick benchmark_vol_target))
          cash (assoc :cash (pick cash)))))))

(defn- reads-from? [data ts]
  (some #(and (map? %) (:last_ts %) (not (neg? (compare (:last_ts %) ts)))) (vals data)))

(defn holdout-report
  "Where a run sits relative to the lockbox:
    research:    ended before the lockbox (:evaluated = holdout runs made from it);
                 :overlaps true when it read lockbox bars (made before the lockbox was set)
    unprotected: no lockbox is set, every bar is in-sample
    holdout:     an evaluation on the lockbox; :evaluation is its ordinal among the
                 distinct research runs evaluated on this holdout data (1 = the clean,
                 first look), :evaluations the total so far"
  [{:keys [catalog] :as sys} {:keys [id spec data]}]
  (when-not (:offline spec)
    (let [lb (:start (lockbox sys))
          opens (catalog/openings catalog)]
      (if (:holdout spec)
        (let [seen (->> opens (filter #(reads-from? (:data %) (:start spec)))
                        (map :research_run) distinct vec)
              research (some #(when (= id (:holdout_run %)) (:research_run %)) opens)
              rrow (some->> research (catalog/backtest catalog))]
          {:period "holdout" :lockbox_start (:start spec)
           :research_run research
           :research_metrics (:metrics rrow)
           :research_range (some-> rrow :spec (select-keys [:start :end]))
           :evaluation (some-> (.indexOf ^java.util.List seen research) (as-> i (when (>= i 0) (inc i))))
           :evaluations (count seen)})
        {:period (if lb "research" "unprotected")
         :lockbox_start lb
         :overlaps (boolean (and lb (reads-from? data lb)))
         :evaluated (vec (distinct (for [o opens :when (= id (:research_run o))] (:holdout_run o))))}))))

(defn get-run
  "Registry row, plus the stored result when `result?` and the run is done.
  `max-points` thins the equity curve (see downsample-equity). Done runs carry
  :selection, the selection-bias report over every variant tried on the same data and
  dates (nil for holdout and walk-forward test runs), and :holdout, the run's relation to the lockbox."
  ([sys id] (get-run sys id {}))
  ([{:keys [catalog data-dir] :as sys} id {:keys [result? max-points]}]
   (when-let [row (catalog/backtest catalog id)]
     (cond-> row
       (= "done" (:status row)) (assoc :selection (selection/for-run sys row)
                                       :holdout (holdout-report sys row))
       (and result? (= "done" (:status row)))
       (assoc :result (cond-> (results/read-result data-dir id)
                        max-points (update :equity downsample-equity max-points)))))))

(defn launch!
  "Register an identified job and queue it unless an identical run exists.
  Returns {:id :cached? :future} (future nil when nothing is pending here)."
  [sys job]
  (let [{:keys [row enqueue?]} (catalog/claim-backtest! (:catalog sys) (assoc job :worker catalog/this-worker))]
    {:id (:id job)
     :cached? (and (not enqueue?) (= "done" (:status row)))
     :future (if enqueue? (enqueue! sys job) (.get ^ConcurrentHashMap jobs (job-key sys (:id job))))}))

(defn await-all
  "Wait for launched jobs to finish, at most `wait-ms` in total."
  [launched wait-ms]
  (jobs/await-all launched wait-ms))

(defn await-runs
  "Wait for the runs with these ids, whoever started them, at most `wait-ms` in total.
  Starts nothing, and doesn't wait for a run that a restart left unfinished."
  [{:keys [catalog] :as sys} ids wait-ms]
  (jobs/await-ids #(catalog/in-progress? (catalog/backtest catalog %)
                                         (.containsKey ^ConcurrentHashMap jobs (job-key sys %)))
                  ids wait-ms))

(defn submit!
  "Request a backtest. Returns the registry row plus :cached? (true when an
  identical run already exists). With :wait-ms, blocks up to that long for it to
  finish. `holdout?` runs it on the lockbox instead (see lockbox/evaluate!).
  Throws ex-info {:type :bad-request} for invalid requests."
  [sys request {:keys [wait-ms result? max-points holdout?]}]
  (let [l (launch! sys (identify sys request {:holdout? holdout?}))]
    (await-all [l] wait-ms)
    (assoc (get-run sys (:id l) {:result? result? :max-points max-points})
           :cached? (:cached? l))))

(defn- date-filter
  "A run-list date as stored in specs; \"none\" selects runs without one."
  [x]
  (when-not (= "none" x) (canonical-time x)))

(defn- catalog-filters [filters]
  (cond-> filters
    (:symbol filters) (update :symbol #(second (parse-symbol nil %)))
    (some? (:start filters)) (update :start date-filter)
    (nil? (:start filters)) (dissoc :start)
    (some? (:end filters)) (update :end date-filter)
    (nil? (:end filters)) (dissoc :end)))

(defn list-runs
  "Registry rows, most recently requested first. :symbol matches the ticker in any
  source and any portfolio containing it; :start / :end match the run's exact dates
  (\"none\": runs without one)."
  [{:keys [catalog]} filters]
  (catalog/backtests catalog (catalog-filters filters)))

(defn- parse-cursor [s]
  (let [[created-at id :as parts] (str/split s #"~" -1)]
    (when-not (and (= 2 (count parts)) (not-any? str/blank? [created-at id]))
      (throw (bad-request (str "invalid cursor " (pr-str s) "; pass a next_cursor from an earlier page") {})))
    parts))

(defn page-runs
  "One page of registry rows, newest created first: {:runs [..] :next_cursor s}, with
  next_cursor nil on the last page. Filters as for list-runs, plus :limit (default 50)
  and :cursor (a previous page's next_cursor, with the same filters)."
  [{:keys [catalog]} {:keys [limit cursor] :or {limit 50} :as filters}]
  (let [rows (catalog/backtests-page catalog (cond-> (assoc (catalog-filters (dissoc filters :cursor))
                                                            :limit (inc limit))
                                               cursor (assoc :after (parse-cursor cursor))))
        page (vec (take limit rows))
        {:keys [created_at id]} (peek page)]
    {:runs page
     :next_cursor (when (> (count rows) limit) (str created_at "~" id))}))

(defn strategies [{:keys [engine]}]
  (engine/strategies engine))
