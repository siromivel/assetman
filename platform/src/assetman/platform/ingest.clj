(ns assetman.platform.ingest
  "Background ingest: a queue in front of etl/ingest!.

  Ingests run one at a time on their own worker thread (network-bound, and one
  writer per process keeps feeds' rate limits and the store simple). Each request
  is recorded as an ingest run right away (status queued), so the UI, API and MCP
  can show progress; an identical request that's already queued or running is
  shared rather than fetched twice. Runs left queued/running by a process that
  died show as `interrupted`.

  `(:ingest-retry sys)` overrides the fetch retry policy ({:attempts :base-ms}).

  Everything that ingests goes through here: the ingest form/API/CLI, backtests
  auto-ingesting missing series, and the scheduled refresh (see refresh.clj)."
  (:require [assetman.platform.catalog :as catalog]
            [assetman.platform.etl :as etl]
            [assetman.platform.jobs :as jobs]
            [clojure.tools.logging :as log])
  (:import (java.util.concurrent ConcurrentHashMap ExecutorService Future)))

(defn executor ^ExecutorService [] (jobs/executor "ingest-worker"))

;; request key -> {:run-id :future}
(defonce ^:private in-flight (ConcurrentHashMap.))

(defn- request-key [data-dir {:keys [source symbol interval start end force?]}]
  [data-dir source symbol interval (some-> start str) (some-> end str) (boolean force?)])

(defn- execute! [{:keys [catalog] :as sys} req run-id]
  (try
    (etl/ingest! sys req (assoc (:ingest-retry sys) :run-id run-id))
    (catch Throwable e
      (log/warn e (str "ingest " (:source req) "/" (:interval req) "/" (:symbol req) " failed"))
      (catalog/finish-run! catalog run-id {:status "failed" :fetched 0 :loaded 0 :dead-lettered 0
                                           :error (or (ex-message e) (str (class e)))})
      (catalog/record-attempt! catalog req {:started-at (java.time.Instant/now) :status "failed"})
      {:status "failed" :error (ex-message e)})))

(defn enqueue!
  "Queue an ingest of one series (req as for etl/ingest!; :trigger labels the run:
  manual, backtest, refresh). Validates the source/interval first (throws
  :bad-request). The symbol is canonicalized (etl/canonical-symbol). Returns {:run-id :future :shared?}."
  [{:keys [catalog ^ExecutorService ingest-executor] :as sys} {:keys [source interval trigger] :as req}]
  (etl/get-source sys source interval)
  (let [req (update req :symbol etl/canonical-symbol)
        k (request-key (:data-dir sys) req)
        created (volatile! false)
        job (.computeIfAbsent ^ConcurrentHashMap in-flight k
                              (fn [_]
                                (vreset! created true)
                                (let [run-id (catalog/start-run! catalog req {:status "queued"
                                                                              :worker catalog/this-worker
                                                                              :trigger (or trigger "manual")})]
                                  {:run-id run-id
                                   :future (.submit ingest-executor
                                                    ^Callable (fn []
                                                                (try (execute! sys (dissoc req :trigger) run-id)
                                                                     (finally (.remove ^ConcurrentHashMap in-flight k)))))})))]
    (assoc job :shared? (not @created))))

(defn- view
  "Ingest run row for display: a queued/running run whose process died is interrupted."
  [row]
  (cond-> (dissoc row :worker)
    (catalog/orphaned? row) (assoc :status "interrupted")))

(defn get-run [{:keys [catalog]} id] (some-> (catalog/ingest-run catalog id) view))

(defn list-runs [{:keys [catalog]} opts] (mapv view (catalog/runs catalog opts)))

(defn submit!
  "Queue ingests of `symbols` and wait up to `wait-ms` for them. Takes an ingest
  request as the API/MCP/CLI/forms give it: {:source :symbols :interval (default
  1d) :start :end :force}. Returns the run rows."
  [sys {:keys [symbols interval force] :as req} {:keys [wait-ms]}]
  (let [base (-> (select-keys req [:source :start :end])
                 (assoc :interval (or (not-empty interval) "1d") :force? (boolean force)))
        queued (mapv #(enqueue! sys (assoc base :symbol %)) symbols)]
    (jobs/await-all queued wait-ms)
    (mapv #(get-run sys (:run-id %)) queued)))

(defn ingest-now!
  "Queue one series and wait for it; returns etl/ingest!'s summary."
  [sys req]
  (let [{:keys [future]} (enqueue! sys req)]
    (.get ^Future future)))
