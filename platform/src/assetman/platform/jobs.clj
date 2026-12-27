(ns assetman.platform.jobs
  "Small helpers shared by the background workers (backtests, ingest, refresh)."
  (:import (java.util.concurrent ExecutorService Executors Future ScheduledExecutorService ThreadFactory TimeUnit
                                 TimeoutException)))

(def pending-statuses #{"queued" "running"})

(defn pending?
  "A job (backtest, ingest run, sweep cell…) that hasn't finished."
  [status]
  (contains? pending-statuses status))

(defn- daemon-factory ^ThreadFactory [thread-name]
  (reify ThreadFactory
    (newThread [_ r] (doto (Thread. ^Runnable r ^String thread-name) (.setDaemon true)))))

(defn executor
  "A single daemon worker thread."
  ^ExecutorService [thread-name]
  (Executors/newSingleThreadExecutor (daemon-factory thread-name)))

(defn scheduler
  "A single daemon scheduling thread."
  ^ScheduledExecutorService [thread-name]
  (Executors/newSingleThreadScheduledExecutor (daemon-factory thread-name)))

(defn await-all
  "Wait for the :future of each job, at most `wait-ms` in total (nil: don't wait)."
  [jobs wait-ms]
  (when wait-ms
    (let [deadline (+ (System/currentTimeMillis) (long wait-ms))]
      (doseq [{fut :future} jobs :when fut]
        (try (.get ^Future fut (max 0 (- deadline (System/currentTimeMillis))) TimeUnit/MILLISECONDS)
             (catch TimeoutException _ nil))))))

(defn await-ids
  "Wait until `in-progress?` is false of each id, at most `wait-ms` in total. For jobs known
  only by id, which another request or process may have started, so there may be no future."
  [in-progress? ids wait-ms]
  (let [deadline (+ (System/currentTimeMillis) (long wait-ms))]
    (loop [ids (seq ids)]
      (let [left (- deadline (System/currentTimeMillis))]
        (when (and ids (pos? left))
          (if (in-progress? (first ids))
            (do (Thread/sleep (long (min 300 left))) (recur ids))
            (recur (next ids))))))))
