(ns assetman.platform.test-util
  (:require [assetman.platform.catalog :as catalog]
            [assetman.platform.store :as store]
            [assetman.platform.stub-engine :as stub]
            [assetman.platform.system :as system]
            [assetman.platform.walkforward :as walkforward]
            [clojure.java.io :as io]
            [clojure.tools.logging :as log]
            [jsonista.core :as json])
  (:import (java.time LocalDate)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.util.concurrent ExecutorService TimeUnit)))

(defn fixture [name] (json/read-value (slurp (io/resource (str "fixtures/" name)))))

;; what the running test has to clean up: atom of {:dirs [path] :systems [system]}
(def ^:private ^:dynamic *resources* nil)

(defn- register! [k v]
  (swap! *resources* update k conj v)
  v)

(defn- stop-executor! [label ^ExecutorService ex]
  (.shutdown ex)
  (when-not (.awaitTermination ex 10 TimeUnit/SECONDS)
    (log/warn (str label " still busy after the test; interrupting it"))
    (.shutdownNow ex)
    (when-not (.awaitTermination ex 5 TimeUnit/SECONDS)
      (log/warn (str label " ignored the interrupt; it may write to its data dir after it is deleted")))))

(defn- cleanup!
  "Run every step even if some throw, so one failure can't skip the rest (or replace
  the test's own exception)."
  [steps]
  (doseq [step steps]
    (try (step) (catch Throwable e (log/warn e "test cleanup failed")))))

(defn- stop-system!
  "Let a system's background work finish, so none of it writes to the data dir
  later. Walk-forwards first: they queue backtests on the executor."
  [{:keys [data-dir executor ingest-executor] :as sys}]
  (cleanup! [#(when-not (walkforward/await-drivers sys 10000)
                (log/warn (str "walk-forward still running after the test in " data-dir)))
             #(stop-executor! (str "backtest worker of " data-dir) executor)
             #(stop-executor! (str "ingest worker of " data-dir) ingest-executor)]))

(defn- delete-tree! [dir]
  (run! #(io/delete-file % true) (reverse (file-seq (io/file dir))))
  (when (.exists (io/file dir))
    (log/warn (str "could not delete " dir))))

(defn with-temp-dirs
  "Fixture (:each): afterwards stops the systems and deletes the temp dirs the test opened."
  [f]
  (binding [*resources* (atom {})]
    (try (f)
         (finally
           (let [{:keys [dirs systems]} @*resources*]
             (cleanup! (concat (map (fn [sys] #(stop-system! sys)) systems)
                               (map (fn [dir] #(delete-tree! dir)) dirs))))))))

(defn temp-dir
  "A fresh directory, deleted after the test (see with-temp-dirs)."
  []
  (when-not *resources*
    (throw (ex-info "no temp-dir cleanup here: add (use-fixtures :each with-temp-dirs) to the test ns" {})))
  (register! :dirs (str (Files/createTempDirectory "assetman-test" (make-array FileAttribute 0)))))

(defn open-system
  "system/open on a fresh temp dir; stopped after the test (see with-temp-dirs)."
  [opts]
  (register! :systems (system/open (assoc opts :data-dir (temp-dir)))))

(defn temp-system
  ([] (temp-system system/sources))
  ([sources] (open-system {:sources sources})))

(defn seeded-system
  "System with the stub engine (optionally over a given stub state) and 30 daily
  bars each of yahoo SPY and QQQ stored, 2024-01-01 through 2024-01-30."
  ([] (seeded-system (stub/new-state)))
  ([state]
  (let [sys (open-system {:engine (stub/stub state)})]
    (doseq [sym ["SPY" "QQQ"]
            :let [series {:source "yahoo" :symbol sym :interval "1d"}]]
      (store/write-bars! (:data-dir sys) series
                         (for [i (range 30)]
                           {:ts (.atStartOfDay (.plusDays (LocalDate/parse "2024-01-01") i))
                            :open 1.0 :high 1.0 :low 1.0 :close 1.0 :adj-close nil :volume 1.0}))
      (catalog/upsert-series! (:catalog sys) series (store/series-stats (:data-dir sys) series)))
    sys)))

(defn add-dead-letters!
  "Record `n` fetch-stage dead letters for `series` under a new ingest run; returns their ids."
  [{:keys [catalog]} series n]
  (let [run-id (catalog/start-run! catalog series)
        before (or (catalog/last-dead-letter-id catalog) 0)]
    (catalog/add-dead-letters! catalog run-id series
                               (repeat n {:stage :fetch :error "ExceptionInfo: HTTP 400"
                                          :payload {:request {:start "2024-01-01T00:00:00Z"
                                                              :end "2024-01-02T00:00:00Z"}}}))
    (vec (range (inc before) (inc (catalog/last-dead-letter-id catalog))))))
