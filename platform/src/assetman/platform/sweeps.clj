(ns assetman.platform.sweeps
  "Parameter sweeps: one base backtest request run over a grid of parameter values.

  Every grid cell is an ordinary backtest in the registry (deduplicated, cached,
  lockbox-clipped), so a sweep is cheap to repeat and every cell counts as a trial
  in the selection-bias statistics: the best cell's deflated Sharpe accounts for
  all the variants the sweep tried (near-copies of each other as one, see groups.clj). A sweep's id is the hash of its cells' run
  ids, so the same grid on new data or engine code is a new sweep.

  Grid: [{:param \"fast\" :values [5 10 20]} ...] (or a map param -> values); the
  first param varies slowest. Cells the strategy rejects (say fast >= slow) are
  kept as `skipped` with the reason, and don't count as trials; a sweep where
  every cell is rejected is an error. A best cell that traded at most once carries a
  `warning`: at most one position, so its numbers are mostly the asset's. Strings
  like \"5,10,20\" or \"10:50:10\" (inclusive range) can be turned into values with
  `parse-values`."
  (:require [assetman.platform.backtests :as backtests]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.jobs :as jobs]
            [assetman.platform.selection :as selection]
            [clojure.string :as str]))

(defn- bad-request [msg data] (ex-info msg (assoc data :type :bad-request)))

(def max-cells 500)

(defn- parse-scalar [^String s]
  (let [s (str/trim s)]
    (or (parse-long s) (parse-double s) ({"true" true "false" false} s) s)))

(defn- range-values [lo hi step]
  (let [[lo hi step :as xs] (map parse-scalar [lo hi step])]
    (when-not (every? number? xs)
      (throw (bad-request (str "range bounds must be numbers: " lo ":" hi ":" step) {})))
    (when-not (pos? step) (throw (bad-request "range step must be positive" {})))
    (when (> (/ (- hi lo) step) max-cells)
      (throw (bad-request (str "range " lo ":" hi ":" step " has too many values") {})))
    (if (every? integer? xs)
      (vec (range lo (inc hi) step))
      ;; decimal steps: count steps, round away float drift (0.1+0.2)
      (vec (for [i (range (inc (long (Math/floor (+ 1e-9 (/ (- hi lo) step))))))]
             (/ (Math/round (* 1e10 (+ lo (* i step)))) 1e10))))))

(defn parse-values
  "'5,10,20' → [5 10 20]; '10:50:10' → [10 20 30 40 50] (inclusive); mixes allowed:
  '5, 10:30:10' → [5 10 20 30]. Non-numbers stay strings (true/false are booleans)."
  [s]
  (let [vs (vec (distinct (mapcat (fn [tok]
                                    (let [parts (str/split tok #":")]
                                      (case (count parts)
                                        1 [(parse-scalar tok)]
                                        3 (apply range-values parts)
                                        (throw (bad-request (str "use lo:hi:step for a range, got " tok) {})))))
                                  (remove str/blank? (map str/trim (str/split (str s) #","))))))]
    (when (empty? vs) (throw (bad-request (str "no values in " (pr-str s)) {})))
    vs))

(defn parse-grid
  "'fast=5,10,20; slow=50:200:50' (or newlines) → [{:param \"fast\" :values [..]} ..]."
  [s]
  (vec (for [line (str/split (str s) #"[;\n]")
             :when (not (str/blank? line))
             :let [[k v] (str/split line #"=" 2)]]
         (do (when (or (str/blank? k) (nil? v))
               (throw (bad-request (str "write each swept param as name=values, got " (pr-str (str/trim line)))
                                   {})))
             {:param (str/trim k) :values (parse-values v)}))))

(defn normalize-grid
  "Grid as [{:param :values}] in order, validated."
  [grid]
  (let [g (if (map? grid)
            (for [[k vs] grid] {:param (if (keyword? k) (name k) (str k)) :values vs})
            (map #(update % :param (fn [p] (if (keyword? p) (name p) (str p)))) grid))
        g (vec (for [{:keys [param values]} g] {:param param :values (vec (distinct values))}))]
    (when (empty? g) (throw (bad-request "a sweep needs at least one swept param" {})))
    (when-let [dupes (seq (for [[p n] (frequencies (map :param g)) :when (> n 1)] p))]
      (throw (bad-request (str "param swept twice: " (str/join ", " dupes)) {})))
    (doseq [{:keys [param values]} g]
      (when (empty? values) (throw (bad-request (str "no values for " param) {})))
      (when-not (every? #(or (number? %) (string? %) (boolean? %)) values)
        (throw (bad-request (str "values for " param " must be numbers, strings or booleans") {}))))
    g))

(defn- combos [grid]
  (reduce (fn [acc {:keys [param values]}] (for [c acc v values] (assoc c param v))) [{}] grid))

(defn- cell-label [m] (str/join " " (for [[k v] m] (str k "=" v))))

(defn- one-position-warning
  "Set when the best cell made at most one trade: it held one position (often to the
  end), so its Sharpe is mostly the asset's over that stretch, not the rules' timing."
  [{{:keys [trades]} :metrics}]
  (when (and (number? trades) (<= trades 1))
    (str "the best cell made " trades " trade" (when (not= 1 trades) "s")
         ": at most one position, so its metrics are mostly the asset's over that stretch "
         "(close to buy_and_hold), not the rules' timing; check its trades before relying on it")))

(defn- summarize
  "Attach each cell's run status/metrics, counts, overall status and the best cell
  (highest Sharpe) with its selection and holdout reports, and a warning when it
  traded at most once."
  [{:keys [catalog] :as sys} sw]
  (let [rows (into {} (map (juxt :id identity))
                   (catalog/backtests-by-id catalog (vec (distinct (map :run (:cells sw))))))
        cells (mapv (fn [{:keys [run skipped] :as c}]
                      (if skipped
                        (assoc c :status "skipped" :error skipped)
                        (let [r (rows run)]
                          (assoc c :status (:status r "missing") :metrics (:metrics r) :error (:error r)))))
                    (:cells sw))
        counts (frequencies (map :status cells))
        ranked (filter #(number? (get-in % [:metrics :sharpe])) cells)
        best (when (seq ranked) (apply max-key #(double (get-in % [:metrics :sharpe])) ranked))]
    (assoc sw
           :cells cells
           :counts counts
           :status (cond (some counts jobs/pending-statuses) "running"
                         (zero? (counts "done" 0)) "failed"
                         :else "done")
           :best (when best
                   (let [row (rows (:run best))
                         warning (one-position-warning best)]
                     (cond-> (assoc best
                                    :selection (selection/for-run sys row)
                                    :holdout (backtests/holdout-report sys row))
                       warning (assoc :warning warning)))))))

(defn get-sweep [{:keys [catalog] :as sys} id]
  (some->> (catalog/sweep catalog id) (summarize sys)))

(defn await-sweep
  "Wait for the sweep's runs, at most `wait-ms` (see backtests/await-runs)."
  [{:keys [catalog] :as sys} id wait-ms]
  (backtests/await-runs sys (distinct (keep :run (:cells (catalog/sweep catalog id)))) wait-ms))

(defn list-sweeps [{:keys [catalog] :as sys} opts]
  (mapv #(dissoc (summarize sys %) :cells) (catalog/sweeps catalog opts)))

(defn identify-grid
  "Validate and identify every cell of `request` (a backtest request plus :grid) without
  running any: {:spec the fixed part :grid normalized :jobs [backtests/identify's, one per
  cell that would run] :cells [{:params swept :run id} or {:params swept :skipped why}]
  :twins {swept params of a skipped duplicate -> those of the cell it repeats}}."
  [sys {:keys [grid] :as request}]
  (let [grid (normalize-grid grid)
        cs (combos grid)
        _ (when (> (count cs) max-cells)
            (throw (bad-request (str "the grid has " (count cs) " cells; at most " max-cells) {})))
        base (dissoc request :grid)
        base-params (update-keys (or (:params base) {}) #(if (keyword? %) (name %) (str %)))
        attempts (mapv (fn [c]
                         (try {:job (backtests/identify sys (assoc base :params (merge base-params c)))}
                              (catch clojure.lang.ExceptionInfo e
                                (if (= :bad-request (:type (ex-data e)))
                                  {:combo c :skipped (ex-message e) :data (ex-data e)}
                                  (throw e)))))
                       cs)
        _ (when (empty? (keep :job attempts))
            (let [{:keys [combo skipped data]} (first attempts)]
              (throw (bad-request (str "every cell was rejected, e.g. " (cell-label combo) ": " skipped) data))))
        swept (mapv :param grid)
        ;; values as normalized (10.0 → 10 for an integer param), as requested
        shown (fn [job] (into (array-map) (for [p swept] [p (get-in job [:requested-params p])])))
        ;; cells that resolve to a run an earlier cell already has (e.g. a swept param
        ;; with no effect given the others) are skipped: one run, one trial
        attempts (first
                  (reduce (fn [[acc seen] {:keys [job] :as a}]
                            (if-let [first-job (and job (seen (:id job)))]
                              (let [moot (filter (:canonicalized job) swept)]
                                [(conj acc {:combo (shown job)
                                            :twin (shown first-job)
                                            :skipped (str "same backtest as " (cell-label (shown first-job))
                                                          (when (seq moot)
                                                            (str ": " (str/join ", " moot)
                                                                 " has no effect with these settings")))})
                                 seen])
                              [(conj acc a) (cond-> seen job (assoc (:id job) job))]))
                          [[] {}]
                          attempts))
        jobs (keep :job attempts)
        cells (mapv (fn [{:keys [job combo skipped]}]
                      (if job
                        {:params (shown job) :run (:id job)}
                        {:params (into (array-map) (for [p swept] [p (get combo p)])) :skipped skipped}))
                    attempts)
        ;; values in grid order
        grid (mapv (fn [p] {:param p :values (vec (distinct (map #(get-in % [:params p]) cells)))}) swept)
        spec (-> (:spec (first jobs)) (update :params #(apply dissoc % swept)))]
    {:spec spec :grid grid :jobs (vec jobs) :cells cells
     :twins (into {} (keep (fn [{:keys [combo twin]}] (when twin [combo twin]))) attempts)}))

(defn submit!
  "Run `request` (a backtest request plus :grid) over every grid cell. Validates
  and identifies all cells before queueing any. With :wait-ms, waits up to that
  long in total. Returns the sweep with per-cell status/metrics."
  [sys request {:keys [wait-ms]}]
  (let [{:keys [spec grid jobs cells]} (identify-grid sys request)
        id (backtests/content-id {:cells cells})]
    (catalog/put-sweep! (:catalog sys) {:id id :spec spec :grid grid :cells cells})
    (let [launched (mapv #(backtests/launch! sys %) (vals (into {} (map (juxt :id identity)) jobs)))]
      (backtests/await-all launched wait-ms))
    (get-sweep sys id)))
