(ns assetman.platform.walkforward
  "Walk-forward analysis: re-tune on a past window, trade the next one, repeat.

  The research period is cut into consecutive test windows. Each gets a train
  window right before it (rolling: a fixed length; anchored: everything since the
  start). Per fold, the grid is swept on the train window (an ordinary sweep), the
  best cell is picked by `select_by`, and those params are run on the test window.
  The test windows, each traded with params chosen without seeing it, are stitched
  into one out-of-sample equity curve: the honest estimate of what re-tuning this
  strategy would have earned.

  A final, test-less fold trains on the most recent window: its pick is the
  configuration you'd trade now, and the one to evaluate on the lockbox.

  Everything is ordinary sweeps and backtests, so the analysis is deduplicated and
  resumable: submitting the same request again picks up where it stopped. Test
  runs are marked `walk_forward` so they don't count as variants tried (nothing
  was chosen on their data); the walk-forwards themselves do, against each other."
  (:require [assetman.platform.backtests :as backtests]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.jobs :as jobs]
            [assetman.platform.results :as results]
            [assetman.platform.selection :as selection]
            [assetman.platform.sweeps :as sweeps]
            [clojure.string :as str]
            [clojure.tools.logging :as log])
  (:import (java.time LocalDate Period)
           (java.util.concurrent ConcurrentHashMap)))

(defn- bad-request [msg data] (ex-info msg (assoc data :type :bad-request)))

(def max-folds 40)
(def max-total-cells 5000)
(def select-metrics #{"sharpe" "total_return_pct" "sortino"})

;; ── windows ─────────────────────────────────────────────────────────────────

(defn parse-period
  "'3y' '18m' '26w' '90d' → java.time.Period."
  ^Period [s]
  (let [[_ n unit] (re-matches #"\s*(\d+)\s*([ymwd])\s*" (str s))
        n (some-> n parse-long)]
    (when-not (and n (pos? n))
      (throw (bad-request (str "invalid window " (pr-str s) "; use e.g. 3y, 18m, 26w or 90d") {})))
    (case unit "y" (Period/ofYears n) "m" (Period/ofMonths n) "w" (Period/ofWeeks n) "d" (Period/ofDays n))))

(defn- days [^LocalDate a ^LocalDate b] (.between java.time.temporal.ChronoUnit/DAYS a b))

(defn folds
  "Train/test windows over [start, end) as ISO dates, plus a final train-only fold
  ending at `end`. The first test window starts once a full train window fits; the
  last may be short (kept if at least a quarter of `test`)."
  [^LocalDate start ^LocalDate end ^Period train ^Period test anchored?]
  (let [first-test (.plus start train)
        min-days (quot (days first-test (.plus first-test test)) 4)
        tests (->> (iterate #(.plus ^LocalDate % test) first-test)
                   (take-while #(.isBefore ^LocalDate % end))
                   (map (fn [^LocalDate t0] [t0 (let [t1 (.plus t0 test)] (if (.isAfter t1 end) end t1))]))
                   (filter (fn [[t0 t1]] (>= (days t0 t1) (max 1 min-days)))))
        train-for (fn [^LocalDate t0] [(if anchored? start (.minus t0 train)) t0])
        iso str]
    (when (empty? tests)
      (throw (bad-request (str "the range " start " → " end " is too short for a " train " train window "
                               "followed by a " test " test window")
                          {})))
    (conj (mapv (fn [[t0 t1]] {:train (mapv iso (train-for t0)) :test [(iso t0) (iso t1)]}) tests)
          {:train (mapv iso (train-for end)) :test nil})))

(defn- day ^LocalDate [ts] (LocalDate/parse (subs ts 0 10)))

(defn- research-range
  "[start end) the analysis covers: the request's range, else the stored data's,
  clipped to the lockbox. Identifies one cell first so missing data is ingested."
  [{:keys [catalog] :as sys} base first-cell]
  (let [{:keys [spec]} (try (backtests/identify sys (update base :params merge first-cell))
                            (catch clojure.lang.ExceptionInfo e
                              (if (= :bad-request (:type (ex-data e)))
                                (throw (bad-request (str (str/join " " (for [[k v] first-cell] (str k "=" v)))
                                                         ": " (ex-message e))
                                                    (ex-data e)))
                                (throw e))))
        series (for [t (:symbols spec)
                     :let [[src sym] (backtests/parse-symbol (:source spec) t)]]
                 (catalog/series catalog {:source src :symbol sym :interval (:interval spec)}))
        firsts (keep :first_ts series)
        lasts (keep :last_ts series)
        start (or (:start spec) (some->> (seq firsts) sort first))
        ;; no explicit end and no lockbox: through the last stored bar
        end (or (:end spec) (some-> (seq lasts) sort last day (.plusDays 1) str))]
    (when-not (and start end)
      (throw (bad-request "no stored data for these tickers" {})))
    [(day start) (day end) spec]))

;; ── stitching the test windows ──────────────────────────────────────────────

(defn- moments [rets]
  (let [n (count rets)]
    (when (> n 3)
      (let [m (/ (reduce + rets) n)
            d (map #(- % m) rets)
            m2 (/ (reduce + (map #(* % %) d)) n)
            m3 (/ (reduce + (map #(* % % %) d)) n)
            m4 (/ (reduce + (map #(* % % % %) d)) n)
            sd (Math/sqrt (/ (reduce + (map #(* % %) d)) (dec n)))]
        {:mean m :sd sd
         :skew (when (pos? m2) (/ m3 (Math/pow m2 1.5)))
         :kurtosis (when (pos? m2) (/ m4 (* m2 m2)))}))))

(defn- sortino
  "Annualized Sortino ratio, as vectorbt computes a single run's (target return 0): the
  mean return over the root mean square of the losses, counting every bar, times
  sqrt(ppy). Nil with fewer than two bars or no losing bar (vectorbt's infinity)."
  [rets ppy]
  (let [n (count rets)]
    (when (and ppy (> n 1))
      (let [down (Math/sqrt (/ (reduce + (map #(let [d (min % 0.0)] (* d d)) rets)) n))]
        (when (pos? down)
          (* (/ (reduce + rets) n down) (Math/sqrt ppy)))))))

(defn vs-benchmark
  "Per-bar returns regressed on the benchmark's: :beta, the intercept annualized in
  percent (:alpha_pct) and its t-statistic (:alpha_t) with Newey-West standard errors
  (Bartlett kernel, lag floor(4 (n/100)^(2/9)), no small-sample correction). The same
  formula as the engine's vs_benchmark for a single run; nil values with fewer than 30
  bars or a flat benchmark, and a nil :alpha_t when the two series are the same one."
  [rets bench-rets ppy]
  (let [pairs (filterv (fn [[y x]] (and (Double/isFinite y) (Double/isFinite x)))
                       (map (fn [y x] [(double y) (double x)]) rets bench-rets))
        n (count pairs)
        ys (mapv first pairs)
        xs (mapv second pairs)
        sx (reduce + xs)
        sxx (reduce + (map #(* % %) xs))
        det (- (* n sxx) (* sx sx))]
    (if (or (< n 30) (not (pos? det)))
      {:beta nil :alpha_pct nil :alpha_t nil}
      (let [sy (reduce + ys)
            sxy (reduce + (map * xs ys))
            beta (/ (- (* n sxy) (* sx sy)) det)
            alpha (/ (- sy (* beta sx)) n)
            u0 (mapv (fn [x y] (- y alpha (* beta x))) xs ys) ; residuals: the scores for the intercept
            u1 (mapv * u0 xs)                                   ; and for the slope
            lag-sum (fn [a b lag] (reduce + (map * (subvec a lag) b)))
            lags (long (Math/floor (* 4 (Math/pow (/ n 100.0) (/ 2.0 9)))))
            s (fn [a b] (reduce + (lag-sum a b 0)
                                (for [lag (range 1 (inc lags))]
                                  (* (- 1.0 (/ lag (inc lags))) (+ (lag-sum a b lag) (lag-sum b a lag))))))
            ;; first row of (X'X)^-1, X = [1 x]
            i0 (/ sxx det)
            i1 (/ (- sx) det)
            my (/ sy n)
            ;; what's left is rounding (the engine's SAME_SERIES)
            same? (<= (reduce + (map #(* % %) u0))
                      (* 1e-20 (reduce + (map #(let [d (- % my)] (* d d)) ys))))
            var-alpha (+ (* i0 i0 (s u0 u0)) (* 2 i0 i1 (s u0 u1)) (* i1 i1 (s u1 u1)))]
        {:beta beta
         :alpha_pct (when ppy (* 100 alpha ppy))
         :alpha_t (when (and (pos? var-alpha) (not same?)) (/ alpha (Math/sqrt var-alpha)))}))))

(defn- max-drawdown-pct [values]
  (second (reduce (fn [[peak dd] v] (let [peak (max peak v)] [peak (max dd (* 100 (- 1 (/ v peak))))]))
                  [##-Inf 0.0] values)))

(defn- chain
  "One curve from the folds' curves: each starts from the previous one's ending value.
  `n-bars`: the bars each fold should have (a missing point counts as flat)."
  [curves n-bars init]
  (reduce (fn [acc [curve n]]
            (let [s (/ (or (peek acc) init) init)]
              (into acc (map #(* s (double (or % init)))) (take n (concat curve (repeat nil))))))
          [] (map vector curves n-bars)))

(defn- returns [curve init]
  (mapv (fn [a b] (- (/ b a) 1.0)) (cons init curve) curve))

(defn- over-cash
  "A fold's result with its curves in units of its :cash curve (T-bills, what idle cash earned):
  their returns are the returns over cash. Per fold, so money that stayed in cash comes out as
  exactly flat."
  [result init]
  (let [cash (get-in result [:equity :cash])
        in-cash (fn [curve] (mapv (fn [v g] (when v (* init (/ (double v) (double g))))) curve cash))]
    (update result :equity #(reduce (fn [e k] (cond-> e (seq (k e)) (update k in-cash)))
                                    % [:values :benchmark :benchmark_vol_target]))))

(defn- per-year-pct
  "The yearly rate, in percent, at which 1 becomes `growth` in `n` bars."
  [growth n ppy]
  (when (and growth ppy (pos? growth) (pos? n))
    (* 100 (- (Math/pow growth (/ ppy n)) 1))))

(defn- vs-vol-target
  "The stitched run against its folds' volatility-targeted buy & hold: vs-benchmark's
  numbers, and that benchmark's own Sharpe. nil when a fold's result has no such curve
  (made before the engine had one): part of the period can't stand for all of it."
  [results rets curve init ppy]
  (let [known? (and (seq results) (every? #(seq (get-in % [:equity :benchmark_vol_target])) results))
        bench-rets (when known? (returns curve init))
        {:keys [beta alpha_pct alpha_t]} (when known? (vs-benchmark rets bench-rets ppy))
        {:keys [mean sd]} (when known? (moments bench-rets))]
    {:beta_vol_target beta :alpha_pct_vol_target alpha_pct :alpha_t_vol_target alpha_t
     :sharpe_vol_target (when (and sd (pos? sd) ppy) (* (/ mean sd) (Math/sqrt ppy)))}))

(defn stitch
  "Chain fold test results into one curve: each fold starts from the previous
  fold's ending value. `results`: [{:equity {:index :values :benchmark
  :benchmark_vol_target :cash} :metrics :trades}], in order. Returns {:equity :metrics}
  (metrics comparable to a single run's: Sharpe, Sortino, beta and alpha are on the returns
  over cash). Folds from an engine without a :cash curve count cash as earning nothing."
  [results init-cash]
  (let [init (double init-cash)
        index (into [] (mapcat #(get-in % [:equity :index])) results)
        n-bars (map #(count (get-in % [:equity :values])) results)
        curve (fn [rs k] (chain (map #(get-in % [:equity k]) rs) n-bars init))
        values (curve results :values)
        benchmark (curve results :benchmark)
        cash? (and (seq results) (every? #(seq (get-in % [:equity :cash])) results))
        cash (when cash? (curve results :cash))
        excess (if cash? (mapv #(over-cash % init) results) results)
        rets (returns (curve excess :values) init)
        bench-rets (returns (curve excess :benchmark) init)
        growth #(when (seq %) (/ (peek %) init))
        invested (when (and (seq results) (every? #(get-in % [:metrics :invested_pct]) results))
                   (/ (reduce + (map #(* %1 (get-in %2 [:metrics :invested_pct])) n-bars results))
                      (reduce + n-bars)))
        {:keys [mean sd skew kurtosis]} (moments rets)
        ppys (keep #(get-in % [:metrics :periods_per_year]) results)
        ppy (when (seq ppys) (/ (reduce + ppys) (count ppys)))
        sr (when (and sd (pos? sd)) (/ mean sd))]
    {:equity (cond-> {:index index :values values :benchmark benchmark}
               (every? #(seq (get-in % [:equity :benchmark_vol_target])) results)
               (assoc :benchmark_vol_target (curve results :benchmark_vol_target))
               cash? (assoc :cash cash))
     :metrics (merge
               {:total_return_pct (when (seq values) (* 100 (- (/ (peek values) init) 1)))
                :benchmark_return_pct (when (seq benchmark) (* 100 (- (/ (peek benchmark) init) 1)))
                :annual_return_pct (per-year-pct (growth values) (count values) ppy)
                :risk_free_pct (per-year-pct (growth cash) (count values) ppy)
                :invested_pct invested
                :max_drawdown_pct (when (seq values) (max-drawdown-pct values))
                :sharpe (when (and sr ppy) (* sr (Math/sqrt ppy)))
                ;; from the stitched returns, so folds that never traded count as flat days
                :sortino (sortino rets ppy)
                :trades (reduce + (keep #(get-in % [:metrics :trades]) results))
                ;; a position open at a fold's end is entered again by the next one, so :trades
                ;; counts it once per fold: these are the exits the strategy decided
                :closed_trades (count (filter #(= "Closed" (:status %)) (mapcat :trades results)))
                :periods_per_year ppy
                :sr_period sr :skew skew :kurtosis kurtosis :n_obs (count values)}
               ;; on the stitched benchmark's per-bar returns: bars spent in cash count as flat
               (vs-benchmark rets bench-rets ppy)
               (vs-vol-target results rets (curve excess :benchmark_vol_target) init ppy))}))

;; ── orchestration ───────────────────────────────────────────────────────────

(defn- init-cash [{:keys [spec]}]
  (double (or (get-in spec [:params :init_cash]) (get-in spec [:params "init_cash"]) 10000.0)))

(defn- pick
  "Best done cell of a finished sweep by `metric` (nil when none has it)."
  [sweep metric]
  (let [k (keyword metric)
        ranked (filter #(and (= "done" (:status %)) (number? (get-in % [:metrics k]))) (:cells sweep))]
    (when (seq ranked)
      (let [best (apply max-key #(double (get-in % [:metrics k])) ranked)]
        {:params (:params best) :run (:run best) :metrics (:metrics best)}))))

(defn- await-sweep [sys id]
  (loop []
    (let [sw (sweeps/get-sweep sys id)]
      (if (= "running" (:status sw)) (do (Thread/sleep 300) (recur)) sw))))

(defn- await-run [{:keys [catalog]} id]
  (loop []
    (let [r (catalog/backtest catalog id)]
      (if (jobs/pending? (:status r)) (do (Thread/sleep 300) (recur)) r))))

(defn- test-request [{:keys [spec]} {:keys [test]} chosen]
  (-> (cond-> (dissoc spec :membership :end) (:universe spec) (dissoc :symbols))
      (assoc :start (first test) :end (second test))
      (update :params #(merge (update-keys % name) (update-keys chosen name)))))

(defn- drive!
  "Pick each fold's params as its sweep finishes, run the test windows, then
  store the stitched metrics. Safe to re-run: everything it launches is deduplicated."
  [{:keys [catalog] :as sys} id]
  (let [{:keys [config] :as wf} (catalog/walk-forward catalog id)
        metric (:select_by config)
        folds (reduce (fn [done fold]
                        (let [sw (await-sweep sys (:sweep fold))
                              p (pick sw metric)
                              fold (assoc fold :pick p)
                              fold (if (and p (:test fold))
                                     (let [job (backtests/identify sys (test-request wf fold (:params p))
                                                                   {:walk-forward? true})]
                                       (backtests/launch! sys job)
                                       (assoc fold :test_run (:id job)))
                                     fold)
                              done (conj done fold)]
                          (catalog/update-walk-forward! catalog id {:folds (into done (drop (count done) (:folds wf)))})
                          done))
                      [] (:folds wf))
        tests (keep #(some->> (:test_run %) (await-run sys)) folds)]
    (if (and (seq tests) (every? #(= "done" (:status %)) tests))
      (let [results (mapv #(results/read-result (:data-dir sys) (:id %)) tests)]
        (catalog/update-walk-forward! catalog id {:status "done" :error nil
                                                  :metrics (:metrics (stitch results (init-cash wf)))}))
      (catalog/update-walk-forward! catalog id
                                    {:status "failed"
                                     :error (if (empty? tests)
                                              "no fold produced a pick (no cell had the selection metric)"
                                              (str (count (remove #(= "done" (:status %)) tests))
                                                   " test run(s) failed"))}))))

;; [data-dir walk-forward-id] -> future. Ids are content hashes, so two systems can have the same one.
(defonce ^:private drivers (ConcurrentHashMap.))

(defn- driver-key [{:keys [data-dir]} id] [data-dir id])

(defn- start-driver! [{:keys [catalog] :as sys} id]
  (.computeIfAbsent ^ConcurrentHashMap drivers (driver-key sys id)
                    (fn [k]
                      (catalog/update-walk-forward! catalog id {:status "running" :worker catalog/this-worker})
                      (future
                        (try (drive! sys id)
                             (catch Throwable e
                               (log/warn e (str "walk-forward " id " failed"))
                               (catalog/update-walk-forward! catalog id {:status "failed"
                                                                         :error (or (ex-message e) (str (class e)))}))
                             (finally (.remove ^ConcurrentHashMap drivers k)))))))

(defn await-drivers
  "Wait for the system's running walk-forwards to finish, at most `wait-ms` in
  total. Returns whether none is left running."
  [{:keys [data-dir]} wait-ms]
  (let [running (for [[[dir _] fut] drivers :when (= dir data-dir)] {:future fut})]
    (jobs/await-all running wait-ms)
    (every? #(future-done? (:future %)) running)))

(defn await-walk-forward
  "Wait for the analysis, at most `wait-ms` (see backtests/await-runs)."
  [{:keys [catalog] :as sys} id wait-ms]
  (jobs/await-ids #(catalog/in-progress? (catalog/walk-forward catalog %)
                                         (.containsKey ^ConcurrentHashMap drivers (driver-key sys %)))
                  [id] wait-ms))

;; ── fold summary ────────────────────────────────────────────────────────────

(defn- fold-outcome
  "What a fold's test window came to: :positive / :negative / :flat by its return over cash
  (interest alone isn't a win; the plain return from an engine without :risk_free_pct), :no_trade, :no_pick (no train cell had the selection metric, so nothing was
  tested) or :unfinished."
  [{:keys [pick test_status test_metrics] :as fold}]
  (let [{:keys [total_return_pct annual_return_pct risk_free_pct]} test_metrics
        ret (if (and annual_return_pct risk_free_pct) (- annual_return_pct risk_free_pct) total_return_pct)]
    (cond
      (and (contains? fold :pick) (nil? pick)) :no_pick
      (not= "done" test_status) :unfinished
      (some-> (:trades test_metrics) zero?) :no_trade
      (nil? ret) :unfinished
      (pos? ret) :positive
      (neg? ret) :negative
      :else :flat)))

(defn fold-counts
  "Counts over folds as returned by get-walk-forward. :folds includes the final
  train-only fold; the outcomes add up to :test_folds."
  [folds]
  (let [tests (filter :test folds)]
    (merge {:folds (count folds) :test_folds (count tests)
            :positive 0 :negative 0 :flat 0 :no_trade 0 :no_pick 0 :unfinished 0}
           (frequencies (map fold-outcome tests)))))

;; ── API ─────────────────────────────────────────────────────────────────────

(defn get-walk-forward
  "The analysis with per-fold sweep/test status and metrics, and :fold_counts (how
  many test windows were positive, negative, without trades, …); when done, the
  stitched out-of-sample curve (thinned to `max-points`), its :metrics and a
  selection report across the walk-forwards tried on this data. The metrics are
  computed from the test runs on every read, like the curve, not the ones stored
  when it finished, so an analysis from before a metric existed has it too
  (list-walk-forwards shows the stored ones). A running analysis whose driving
  process died reports status `interrupted` (submit it again to resume)."
  ([sys id] (get-walk-forward sys id {}))
  ([{:keys [catalog data-dir] :as sys} id {:keys [max-points]}]
   (when-let [wf (catalog/walk-forward catalog id)]
     (let [folds (mapv (fn [{:keys [sweep test_run] :as f}]
                         (let [sw (sweeps/get-sweep sys sweep)
                               t (some->> test_run (catalog/backtest catalog))]
                           (assoc f
                                  :sweep_status (:status sw)
                                  :sweep_counts (:counts sw)
                                  :test_status (:status t)
                                  :test_metrics (:metrics t))))
                       (:folds wf))
           status (if (and (= "running" (:status wf))
                           (not (.containsKey ^ConcurrentHashMap drivers (driver-key sys id)))
                           (catalog/orphaned? {:status "running" :worker (:worker wf)}))
                    "interrupted"
                    (:status wf))
           tests (filter #(= "done" (:test_status %)) folds)
           stitched (when (= "done" status)
                      (stitch (mapv #(results/read-result data-dir (:test_run %)) tests) (init-cash wf)))
           is-sharpes (keep #(get-in % [:pick :metrics :sharpe]) (filter :test folds))
           oos (:metrics stitched)]
       (cond-> (assoc (dissoc wf :worker) :folds folds :fold_counts (fold-counts folds) :status status)
         stitched
         (assoc :equity (cond-> (:equity stitched) max-points (backtests/downsample-equity max-points))
                :metrics oos
                :in_sample {:mean_sharpe (when (seq is-sharpes) (/ (reduce + is-sharpes) (count is-sharpes)))}
                :efficiency (let [m (when (seq is-sharpes) (/ (reduce + is-sharpes) (count is-sharpes)))]
                              (when (and m (pos? m) (:sharpe oos)) (/ (:sharpe oos) m)))
                :selection (selection/for-walk-forward catalog wf oos)))))))

(defn list-walk-forwards [{:keys [catalog]} opts]
  (mapv #(dissoc % :worker :folds) (catalog/walk-forwards catalog opts)))

(defn submit!
  "Walk-forward `request`: a sweep request (backtest request + :grid) plus
  :train and :test windows (\"3y\", \"6m\", …), optional :anchored and :select_by
  (sharpe | total_return_pct | sortino). Validates and queues every fold's sweep,
  then drives the rest in the background. With :wait-ms, waits that long for it."
  [{:keys [catalog] :as sys} {:keys [grid train test anchored select_by] :as request} {:keys [wait-ms]}]
  (let [select-by (or (not-empty select_by) "sharpe")
        _ (when-not (select-metrics select-by)
            (throw (bad-request (str "select_by must be one of " (str/join ", " (sort select-metrics))) {})))
        train-p (parse-period train)
        test-p (parse-period test)
        base (dissoc request :grid :train :test :anchored :select_by)
        first-cell (into {} (for [{:keys [param values]} (sweeps/normalize-grid grid)] [param (first values)]))
        [start end spec] (research-range sys (update base :params #(update-keys (or % {}) name)) first-cell)
        windows (folds start end train-p test-p (boolean anchored))
        cells (* (count windows) (reduce * (map (comp count :values) (sweeps/normalize-grid grid))))]
    (when (> (count windows) (inc max-folds))
      (throw (bad-request (str (dec (count windows)) " folds; at most " max-folds ". Use a longer test window.")
                          {})))
    (when (> cells max-total-cells)
      (throw (bad-request (str "that's " cells " backtests across all folds; at most " max-total-cells) {})))
    (let [fold-sweeps (mapv (fn [{[t0 t1] :train}]
                              (try (sweeps/submit! sys (assoc base :grid grid :start t0 :end t1) {})
                                   (catch clojure.lang.ExceptionInfo e
                                     (if (= :bad-request (:type (ex-data e)))
                                       (throw (bad-request (str "train window " t0 " → " t1 ": " (ex-message e))
                                                           (ex-data e)))
                                       (throw e)))))
                            windows)
          config {:train (str/trim (str train)) :test (str/trim (str test)) :anchored (boolean anchored)
                  :select_by select-by :start (str start) :end (str end)
                  :grid (:grid (first fold-sweeps))}
          folds* (mapv (fn [w sw] (assoc w :sweep (:id sw))) windows fold-sweeps)
          spec (-> spec (dissoc :start :end) (update :params #(apply dissoc % (map :param (:grid config)))))
          id (backtests/content-id {:config config :sweeps (mapv :sweep folds*)})
          existing (catalog/walk-forward catalog id)]
      (catalog/put-walk-forward! catalog {:id id :spec spec :config config :folds folds*
                                          :worker catalog/this-worker})
      (when-not (= "done" (:status existing))
        (start-driver! sys id))
      (when wait-ms
        (when-let [d (.get ^ConcurrentHashMap drivers (driver-key sys id))]
          (deref d wait-ms nil)))
      (get-walk-forward sys id))))
