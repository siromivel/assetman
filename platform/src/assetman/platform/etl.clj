(ns assetman.platform.etl
  "Extract → transform → load for market data.

  extract   source/fetch per window, with retry + exponential backoff
  transform source/record->bar (the per-feed serializer) + bars/validate!
  load      store/write-bars! (parquet merge), catalog series coverage

  Anything that fails is dead-lettered with enough payload to replay it:
  fetch failures keep the window request, parse/validate failures keep the raw
  record. `retry-dead-letters!` replays them with the current code. The exception
  is a feed saying the symbol doesn't exist (:unknown-symbol?): no replay can fix
  that, so the ingest stops and fails with the feed's message instead."
  (:require [assetman.platform.bars :as bars]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.source :as source]
            [assetman.platform.store :as store]
            [clojure.string :as str])
  (:import (java.time Instant)))

(def ^:private flush-threshold 50000)

;; ── helpers ─────────────────────────────────────────────────────────────────

(defn- retryable? [e]
  (if-let [d (ex-data e)] (boolean (:retryable? d)) true))

(defn with-retry [f {:keys [attempts base-ms] :or {attempts 4 base-ms 500}}]
  (loop [i 1]
    (let [r (try {:ok (f)}
                 (catch Exception e
                   (if (and (< i attempts) (retryable? e)) {:retry e} (throw e))))]
      (if (contains? r :ok)
        (:ok r)
        (do (Thread/sleep (long (* base-ms (bit-shift-left 1 (dec i)))))
            (recur (inc i)))))))

(defn- req->json [req] (-> req (update :start str) (update :end str)))

(defn canonical-symbol
  "Trimmed, upper-cased ticker: how series are keyed and backtests name them
  (Binance also rejects lower-case symbols)."
  [s]
  (some-> s str/trim str/upper-case))

(defn- json->req [m]
  {:source (get m "source") :symbol (canonical-symbol (get m "symbol")) :interval (get m "interval")
   :start (Instant/parse (get m "start")) :end (Instant/parse (get m "end"))})

(defn- letter [stage req e extra]
  {:stage stage
   :error (str (.getSimpleName (class e)) ": " (ex-message e))
   :payload (merge {:request (req->json req)} extra)})

(defn series-key
  "{:source :symbol :interval} of a request or series row."
  [req]
  (select-keys req [:source :symbol :interval]))

(defn get-source [{:keys [sources]} id interval]
  (let [src (or (get sources id)
                (throw (ex-info (str "unknown source " (pr-str id) "; have " (keys sources))
                             {:type :bad-request :source id})))]
    (bars/duration interval)
    (when-not ((source/supported-intervals src) interval)
      (throw (ex-info (str id " does not support interval " interval
                           "; supported: " (sort (source/supported-intervals src)))
                      {:type :bad-request})))
    src))

;; ── transform ───────────────────────────────────────────────────────────────

(defn- serialize [src req rec]
  (try {:bar (bars/validate! (source/record->bar src req rec))}
       (catch Exception e
         {:dead (letter (or (:stage (ex-data e)) :parse) req e {:record rec})})))

(defn- transform [src req payload]
  (let [recs (try (vec (source/records src req payload))
                  (catch Exception e {:dead [(letter :parse req e {:payload payload})]}))]
    (if (map? recs)
      (assoc recs :fetched 0 :bars [])
      (reduce (fn [acc rec]
                (let [{:keys [bar dead]} (serialize src req rec)]
                  (if bar (update acc :bars conj bar) (update acc :dead conj dead))))
              {:fetched (count recs) :bars [] :dead []}
              recs))))

(defn- market-of
  "The feed's trading hours for this instrument, read from a payload (nil if the
  source doesn't report them or the payload has none)."
  [src {:keys [symbol]} payload]
  (try (source/market src symbol payload) (catch Exception _ nil)))

(defn process-window
  "Fetch + transform one window. Never throws; failures come back in :dead."
  [src req opts]
  (let [fetched (try {:payload (with-retry #(source/fetch src req) opts)}
                     (catch Exception e {:dead [(letter :fetch req e {})]
                                         :unknown-symbol (when (:unknown-symbol? (ex-data e)) e)}))]
    (if (:dead fetched)
      {:fetched 0 :bars [] :dead (:dead fetched) :fetch-failed? true
       :unknown-symbol (:unknown-symbol fetched)}
      (assoc (transform src req (:payload fetched)) :market (market-of src req (:payload fetched))))))

;; ── planning ────────────────────────────────────────────────────────────────

(defn plan
  "Requests needed to bring a series up to date given what's stored.
  Re-fetches a 2-bar overlap at the tail so in-progress bars get completed."
  [src existing {:keys [interval start end force?] :as req}]
  (let [end (or end (Instant/now))
        req (assoc req :end end)]
    (if (or force? (nil? existing))
      (let [start (or start (source/default-start src interval))]
        (if (.isBefore ^Instant start end) [(assoc req :start start)] []))
      (let [first-ts (bars/->instant (java.time.LocalDateTime/parse (:first_ts existing)))
            last-ts (bars/->instant (java.time.LocalDateTime/parse (:last_ts existing)))
            tail (.minus last-ts (.multipliedBy (bars/duration interval) 2))
            tail-start (if (and start (.isAfter ^Instant start tail)) start tail)]
        (cond-> []
          (and start (.isBefore ^Instant start first-ts))
          (conj (assoc req :start start :end first-ts))
          (.isBefore tail-start end)
          (conj (assoc req :start tail-start)))))))

;; ── load ────────────────────────────────────────────────────────────────────

(defn- refresh-series! [{:keys [data-dir catalog]} series]
  (when-let [stats (store/series-stats data-dir series)]
    (catalog/upsert-series! catalog series stats)))

(defn ingest!
  "Ingest one series. req: {:source :symbol :interval :start? :end? :force?}
  (:start/:end accept Instants or ISO strings). Returns the run summary.
  opts: retry settings (:attempts :base-ms), :run-id to continue a queued run
  (see assetman.platform.ingest), :trigger to label a new one."
  ([sys req] (ingest! sys req {}))
  ([{:keys [data-dir catalog] :as sys} req {:keys [run-id trigger] :as retry-opts}]
   (let [started-at (Instant/now)
         req (-> req (update :start bars/parse-instant) (update :end bars/parse-instant))
         src (get-source sys (:source req) (:interval req))
         series (series-key req)
         reqs (plan src (catalog/series catalog series) req)
         run-id (if run-id
                  (do (catalog/run-started! catalog run-id) run-id)
                  (catalog/start-run! catalog req {:trigger trigger}))
         windows (mapcat #(source/windows src %) reqs)
         flush! (fn [acc] (update acc :loaded + (store/write-bars! data-dir series (:pending acc))))
         acc (reduce (fn [acc w]
                       (let [r (process-window src w retry-opts)]
                         (if-let [e (:unknown-symbol r)]
                           ;; every other window would fail the same way: stop, no letters
                           (reduced (-> acc (update :windows inc) (update :fetch-failures inc)
                                        (assoc :unknown-symbol e)))
                           (let [acc (-> acc
                                         (update :windows inc)
                                         (update :fetch-failures + (if (:fetch-failed? r) 1 0))
                                         (update :fetched + (:fetched r))
                                         (update :pending into (:bars r))
                                         (update :dead into (:dead r))
                                         ;; the latest payload's hours win (sessions do change)
                                         (cond-> (:market r) (assoc :market (:market r))))]
                             (if (>= (count (:pending acc)) flush-threshold)
                               (assoc (flush! acc) :pending [])
                               acc)))))
                     {:windows 0 :fetch-failures 0 :fetched 0 :loaded 0 :pending [] :dead []}
                     windows)
         acc (try (flush! acc)
                  (catch Exception e
                    (assoc acc :dead (conj (:dead acc) (letter :load (first reqs) e {})) :load-error e)))
         status (cond
                  (:unknown-symbol acc) "failed"
                  (and (pos? (:windows acc)) (= (:windows acc) (:fetch-failures acc))) "failed"
                  (:load-error acc) "failed"
                  (seq (:dead acc)) "partial"
                  :else "ok")
         error (cond
                 (:unknown-symbol acc) (ex-message (:unknown-symbol acc))
                 (:load-error acc) (ex-message (:load-error acc))
                 (= "failed" status) (some :error (:dead acc)))
         summary (cond-> {:run-id run-id :status status :windows (:windows acc)
                          :fetched (:fetched acc) :loaded (:loaded acc)
                          :dead-lettered (count (:dead acc))}
                   error (assoc :error error)
                   (:unknown-symbol acc) (assoc :unknown-symbol? true))]
     (catalog/add-dead-letters! catalog run-id series (:dead acc))
     (refresh-series! sys series)
     (when (:market acc) (catalog/set-series-market! catalog series (:market acc)))
     (catalog/record-attempt! catalog series
                              {:started-at started-at :status status
                               ;; fetched up to now (not a backfill that stops earlier)
                               :current? (or (nil? (:end req)) (not (.isBefore ^Instant (:end req) started-at)))})
     (catalog/finish-run! catalog run-id summary)
     (merge series summary))))

(defn- replay-letter!
  "Replay one dead letter; returns :resolved or :failed."
  [{:keys [data-dir catalog] :as sys} retry-opts {:keys [id stage payload] :as dl}]
  (let [req (json->req (assoc (get payload "request")
                              "source" (:source dl) "symbol" (:symbol dl) "interval" (:interval dl)))
        src (get-source sys (:source req) (:interval req))
        series (series-key req)
        result (case stage
                 "fetch" (process-window src req retry-opts)
                 "load" (process-window src req retry-opts)
                 ("parse" "validate")
                 (if (contains? payload "record")
                   (let [{:keys [bar dead]} (serialize src req (get payload "record"))]
                     {:bars (if bar [bar] []) :dead (if dead [dead] [])})
                   (transform src req (get payload "payload"))))
        ;; the letter is fixed if the step it failed at now succeeds; record-level
        ;; failures discovered while replaying a whole window become new letters.
        own-failure (case stage
                      ("fetch" "load") (when (:fetch-failed? result) (first (:dead result)))
                      (when (and (empty? (:bars result)) (seq (:dead result))) (first (:dead result))))]
    (if own-failure
      (do (catalog/attempt-failed! catalog id (:error own-failure))
          :failed)
      (do (store/write-bars! data-dir series (:bars result))
          (catalog/add-dead-letters! catalog (:run_id dl) series (:dead result))
          (catalog/resolve! catalog id)
          (refresh-series! sys series)
          :resolved))))

(defn retry-dead-letters!
  "Replay every unresolved dead letter matching `filters` (see catalog/dead-letters;
  :limit is ignored) with the current source code, a page at a time until the queue
  is drained. Letters that fail again are skipped by an id cursor, and letters
  created by this replay (records rejected while re-fetching a window) wait for
  the next retry. retry-opts: fetch retry policy, plus :page-size (default 100).
  Returns {:resolved n :failed n}."
  ([sys filters] (retry-dead-letters! sys filters {}))
  ([{:keys [catalog] :as sys} filters {:keys [page-size] :or {page-size 100} :as retry-opts}]
   (let [filters (-> filters (dissoc :limit) (assoc :max-id (catalog/last-dead-letter-id catalog)
                                                    :limit page-size))
         retry-opts (dissoc retry-opts :page-size)]
     (loop [after-id nil acc {:resolved 0 :failed 0}]
       (let [page (catalog/dead-letters catalog (cond-> filters after-id (assoc :after-id after-id)))
             acc (reduce #(update %1 (replay-letter! sys retry-opts %2) inc) acc page)]
         (if (< (count page) page-size)
           acc
           (recur (:id (peek page)) acc)))))))

(defn discard-dead-letters!
  "Discard the open letters matching `filters` (:ids :source :symbol :interval), for
  failures no replay will fix, such as a symbol the feed doesn't list. They stay in
  the catalog (catalog/dead-letters with :all?) but are no longer listed or
  replayed. At least one filter is required, so nothing discards the whole queue by
  accident. Returns {:discarded n}."
  [{:keys [catalog]} filters]
  (let [filters (select-keys filters [:ids :source :symbol :interval])
        filters (cond-> filters (:symbol filters) (update :symbol canonical-symbol))]
    (when-not (some seq (vals filters))
      (throw (ex-info "say which letters to discard: ids, or a source/symbol/interval"
                      {:type :bad-request})))
    {:discarded (catalog/discard! catalog filters)}))
