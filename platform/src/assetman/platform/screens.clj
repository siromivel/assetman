(ns assetman.platform.screens
  "Screens: a sweep's grid run on synthetic histories first (the engine's `screen`), to drop
  settings that could never show an edge before they cost a trial on real data.

  Nothing here is a backtest in the registry, so a screen is never a trial in anyone's
  selection report. It reads the bars a sweep of the same request would (clipped before the
  lockbox), and only their move sizes, not their order. A screen's id is the hash of its
  cells' run ids and its rule, so it goes stale with the data and the engine, as sweeps do."
  (:require [assetman.platform.backtests :as backtests]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.engine :as engine]
            [assetman.platform.jobs :as jobs]
            [assetman.platform.sweeps :as sweeps]
            [clojure.tools.logging :as log])
  (:import (java.util.concurrent ConcurrentHashMap ExecutorService)))

(defn- bad-request [msg data] (ex-info msg (assoc data :type :bad-request)))

(def max-cells "A cell runs on about 100 histories, so far fewer than a sweep's." 60)

;; [data-dir screen-id] -> future, as for backtests
(defonce ^:private running (ConcurrentHashMap.))

(defn get-screen
  "The screen by id: its request (:spec, :grid), :status (queued | running | done | failed)
  and, when done, the engine's result merged in."
  [{:keys [catalog]} id]
  (when-let [{:keys [result] :as row} (catalog/screen catalog id)]
    (merge (dissoc row :result :worker) result)))

(defn await-screen
  "Wait for the screen, at most `wait-ms` (see backtests/await-runs)."
  [{:keys [catalog data-dir]} id wait-ms]
  (jobs/await-ids #(catalog/in-progress? (catalog/screen catalog %)
                                         (.containsKey ^ConcurrentHashMap running [data-dir %]))
                  [id] wait-ms))

(defn- execute! [{:keys [engine catalog data-dir]} id engine-spec rejected]
  (catalog/screen-started! catalog id)
  (try
    (catalog/screen-finished! catalog id {:status "done"
                                          :result (merge (engine/screen engine (assoc engine-spec :data_dir data-dir))
                                                         rejected)})
    (catch Throwable e
      (log/warn (str "screen " id " failed: " (or (:traceback (ex-data e)) (ex-message e))))
      (catalog/screen-finished! catalog id {:status "failed" :error (or (ex-message e) (str (class e)))}))))

(defn- enqueue! [{:keys [^ExecutorService executor data-dir] :as sys} id engine-spec rejected]
  (.computeIfAbsent ^ConcurrentHashMap running [data-dir id]
                    (fn [k] (.submit executor ^Callable (fn []
                                                          (try (execute! sys id engine-spec rejected)
                                                               (finally (.remove ^ConcurrentHashMap running k))))))))

(defn submit!
  "Screen `request` (a sweep request for one ticker, plus :min_trades_per_year). An identical
  finished screen is returned as it is. With :wait-ms, waits up to that long. Combinations the
  strategy rejects aren't run: the result has how many (:skipped) and why (:skipped_cells)."
  [{:keys [catalog data-dir] :as sys} {:keys [min_trades_per_year universe] :as request} {:keys [wait-ms]}]
  (when (or (not-empty universe) (not= 1 (count (:symbols request))))
    (throw (bad-request "a screen takes one ticker: its histories are made from that ticker's bars" {})))
  (let [{:keys [spec grid jobs cells twins]} (sweeps/identify-grid sys (dissoc request :min_trades_per_year))
        _ (when (> (count jobs) max-cells)
            (throw (bad-request (str "the grid has " (count jobs) " settings to screen; at most " max-cells) {})))
        params (into {} (map (juxt :id #(get-in % [:spec :params]))) jobs)
        id (backtests/content-id {:screen (mapv :id jobs) :grid grid :min_trades_per_year min_trades_per_year})
        ;; A duplicate goes the way of the cell it repeats, so it's run too: its setting is the
        ;; same. A combination the strategy rejects is skipped by a sweep, so it does no harm.
        runs (for [{:keys [run] swept :params} cells
                   :let [run (or run (some (fn [c] (when (= (:params c) (twins swept)) (:run c))) cells))]
                   :when run]
               {:swept swept :params (params run)})
        rejected (vec (for [{:keys [skipped params]} cells
                            :when (and skipped (not (twins params)))]
                        {:params params :error skipped}))
        engine-spec (assoc (dissoc spec :params)
                           :grid (into (array-map) (map (juxt :param :values)) grid)
                           :cells (vec runs)
                           :harmless (mapv :params rejected)
                           :min_trades_per_year min_trades_per_year)
        {:keys [enqueue?]} (catalog/claim-screen! catalog {:id id :spec spec :grid grid
                                                           :worker catalog/this-worker})
        fut (if enqueue?
              (enqueue! sys id engine-spec {:skipped (count rejected) :skipped_cells rejected})
              (.get ^ConcurrentHashMap running [data-dir id]))]
    (jobs/await-all [{:future fut}] wait-ms)
    (get-screen sys id)))
