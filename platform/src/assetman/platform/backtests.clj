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
            [assetman.platform.etl :as etl]
            [assetman.platform.store :as store]
            [clojure.java.io :as io]
            [clojure.walk :as walk]
            [jsonista.core :as json])
  (:import (java.io File)
           (java.nio.file Files StandardCopyOption)
           (java.security MessageDigest)
           (java.time.format DateTimeFormatter)
           (java.util.concurrent ConcurrentHashMap ExecutorService Executors Future ThreadFactory TimeUnit
                                 TimeoutException)
           (java.util.zip GZIPInputStream GZIPOutputStream)))

(defn- bad-request [msg data] (ex-info msg (assoc data :type :bad-request)))

;; ── normalization + identity ────────────────────────────────────────────────

(def ^:private iso (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss"))

(defn- canonical-time [x]
  (when (some? x)
    (try (.format iso (bars/utc (bars/parse-instant x)))
         (catch Exception _
           (throw (bad-request (str "invalid date " (pr-str x) "; use YYYY-MM-DD or an ISO instant")
                               {:value x}))))))

(defn- coerce-param [strategy {:keys [name type]} v]
  (let [fail #(throw (bad-request (str "param " name " of " strategy " must be " type ", got " (pr-str v))
                                  {:param name}))]
    (case type
      "integer" (cond (integer? v) (long v)
                      (and (number? v) (== v (Math/rint (double v)))) (long v)
                      :else (fail))
      "number" (if (number? v) (double v) (fail))
      "boolean" (if (boolean? v) v (fail))
      (if (string? v) v (fail)))))

(defn normalize
  "Validate a request and fill every default so equivalent requests are equal."
  [{:keys [engine sources]} {:keys [strategy symbols source interval start end params offline]}]
  (let [desc (or (some #(when (= strategy (:name %)) %) (engine/strategies engine))
                 (throw (bad-request (str "unknown strategy " (pr-str strategy))
                                     {:available (mapv :name (engine/strategies engine))})))
        source (or source "yahoo")
        interval (or interval "1d")
        params (update-keys (or params {}) name)
        known (set (map :name (:params desc)))
        unknown (remove known (keys params))]
    (when (seq unknown)
      (throw (bad-request (str "unknown params " (vec unknown) " for " strategy "; accepted: " (sort known))
                          {:unknown unknown})))
    (when-not (= 1 (count symbols))
      (throw (bad-request "exactly one symbol is supported for now" {:symbols symbols})))
    (when-not offline
      (when-not (contains? sources source)
        (throw (bad-request (str "unknown source " (pr-str source)) {:available (keys sources)})))
      (when-not (contains? bars/intervals interval)
        (throw (bad-request (str "unknown interval " (pr-str interval)) {:available (keys bars/intervals)}))))
    {:strategy strategy
     :symbols (vec symbols)
     :source source
     :interval interval
     :start (canonical-time start)
     :end (canonical-time end)
     :offline (boolean offline)
     :params (into (sorted-map)
                   (for [p (:params desc)]
                     [(:name p) (coerce-param strategy p (get params (:name p) (:default p)))]))}))

(defn- canonical-json
  "JSON with map keys sorted at every level, for hashing."
  [x]
  (json/write-value-as-string
   (walk/postwalk #(if (map? %) (into (sorted-map) (update-keys % str)) %) x)))

(defn- sha256-hex [^String s]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" %) d))))

(defn- data-fingerprint
  "Per-symbol fingerprint of the bars the run will read. Ingests a series first if
  it has never been stored."
  [{:keys [data-dir catalog] :as sys} {:keys [source interval start end symbols offline]}]
  (if offline
    {:synthetic true}
    (into (sorted-map)
          (for [sym symbols
                :let [series {:source source :symbol sym :interval interval}]]
            (do
              (when-not (catalog/series catalog series)
                (let [r (etl/ingest! sys series)]
                  (when (= "failed" (:status r))
                    (throw (bad-request (str "could not ingest " source "/" interval "/" sym
                                             "; see dead letters") {:ingest r})))))
              [sym (or (store/fingerprint data-dir series start end)
                       (throw (bad-request (str "no " source "/" interval " bars for " sym
                                                " in [" (or start "…") ", " (or end "…") ")")
                                           {:series series})))])))))

(defn identify
  "Normalized spec + data fingerprint + engine version -> {:id :spec :data :engine-version}."
  [{:keys [engine] :as sys} request]
  (let [spec (normalize sys request)
        data (data-fingerprint sys spec)
        version (engine/code-version engine)]
    {:id (subs (sha256-hex (canonical-json {:spec spec :data data :engine version})) 0 24)
     :spec spec :data data :engine-version version}))

;; ── result blobs ────────────────────────────────────────────────────────────

(defn- result-file ^File [data-dir id]
  (io/file data-dir "backtests" (subs id 0 2) (str id ".json.gz")))

(defn- write-result! [data-dir id result]
  (let [f (result-file data-dir id)
        tmp (io/file (.getParentFile f) (str "." (.getName f) ".tmp"))]
    (.mkdirs (.getParentFile f))
    (with-open [out (GZIPOutputStream. (io/output-stream tmp))]
      (json/write-value out result))
    (Files/move (.toPath tmp) (.toPath f) (into-array [StandardCopyOption/ATOMIC_MOVE
                                                       StandardCopyOption/REPLACE_EXISTING]))
    (.length f)))

(defn read-result [data-dir id]
  (let [f (result-file data-dir id)]
    (when (.exists f)
      (with-open [in (GZIPInputStream. (io/input-stream f))]
        (json/read-value in json/keyword-keys-object-mapper)))))

;; ── execution ───────────────────────────────────────────────────────────────

(defn executor ^ExecutorService []
  (Executors/newSingleThreadExecutor
   (reify ThreadFactory
     (newThread [_ r] (doto (Thread. ^Runnable r "backtest-worker") (.setDaemon true))))))

(defonce ^:private jobs (ConcurrentHashMap.))

(defn- execute! [{:keys [engine catalog data-dir]} {:keys [id spec]}]
  (catalog/backtest-started! catalog id)
  (let [t0 (System/nanoTime)
        ms #(quot (- (System/nanoTime) t0) 1000000)]
    (try
      (let [result (engine/run-backtest engine (assoc spec :data_dir data-dir))
            bytes (write-result! data-dir id result)]
        (catalog/backtest-finished! catalog id {:status "done" :metrics (:metrics result)
                                                :result-bytes bytes :duration-ms (ms)}))
      (catch Throwable e
        (catalog/backtest-finished! catalog id {:status "failed" :duration-ms (ms)
                                                :error (or (ex-message e) (str (class e)))})))))

(defn- enqueue! [{:keys [^ExecutorService executor] :as sys} job]
  (.computeIfAbsent ^ConcurrentHashMap jobs (:id job)
                    (fn [id] (.submit executor ^Callable (fn []
                                                           (try (execute! sys job)
                                                                (finally (.remove ^ConcurrentHashMap jobs id))))))))

(defn downsample-equity
  "Thin an equity curve to roughly `max-points` points for display: per bucket keep
  the first point and the strategy's min and max (so drawdowns and spikes survive),
  plus the last point. Adds :downsampled_from when it thins anything."
  [{:keys [index values benchmark] :as equity} max-points]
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
          benchmark (assoc :benchmark (pick benchmark)))))))

(defn get-run
  "Registry row, plus the stored result when `result?` and the run is done.
  `max-points` thins the equity curve (see downsample-equity)."
  ([sys id] (get-run sys id {}))
  ([{:keys [catalog data-dir]} id {:keys [result? max-points]}]
   (when-let [row (catalog/backtest catalog id)]
     (cond-> row
       (and result? (= "done" (:status row)))
       (assoc :result (cond-> (read-result data-dir id)
                        max-points (update :equity downsample-equity max-points)))))))

(defn submit!
  "Request a backtest. Returns the registry row plus :cached? (true when an
  identical run already exists). With :wait-ms, blocks up to that long for it to
  finish. Throws ex-info {:type :bad-request} for invalid requests."
  [sys request {:keys [wait-ms result? max-points]}]
  (let [job (identify sys request)
        {:keys [row enqueue?]} (catalog/claim-backtest! (:catalog sys) (assoc job :worker catalog/this-worker))
        fut (if enqueue? (enqueue! sys job) (.get ^ConcurrentHashMap jobs (:id job)))]
    (when (and wait-ms fut)
      (try (.get ^Future fut (long wait-ms) TimeUnit/MILLISECONDS)
           (catch TimeoutException _ nil)))
    (assoc (get-run sys (:id job) {:result? result? :max-points max-points})
           :cached? (and (not enqueue?) (= "done" (:status row))))))

(defn list-runs [{:keys [catalog]} filters]
  (catalog/backtests catalog filters))

(defn strategies [{:keys [engine]}]
  (engine/strategies engine))
