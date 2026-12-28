(ns assetman.platform.ingest-test
  (:require [assetman.platform.catalog :as catalog]
            [assetman.platform.etl-test :refer [fake-source]]
            [assetman.platform.ingest :as ingest]
            [assetman.platform.jobs :as jobs]
            [assetman.platform.refresh :as refresh]
            [assetman.platform.source :as source]
            [assetman.platform.store :as store]
            [assetman.platform.test-util :refer [temp-system with-temp-dirs]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc :as jdbc])
  (:import (java.time Duration Instant)))

(use-fixtures :each with-temp-dirs)

(defn- fake-system [state]
  (assoc (temp-system {"fake" (fake-source state)}) :ingest-retry {:attempts 2 :base-ms 1}))

(defn- new-state [] (atom {:down-windows #{} :calls (atom 0)}))

(def ^:private spy {:source "fake" :symbol "SPY" :interval "1d"})

(defn- bad-request? [f]
  (= :bad-request (:type (ex-data (try (f) nil (catch clojure.lang.ExceptionInfo e e))))))

(deftest queued-ingests-run-in-the-background
  (let [state (new-state)
        sys (fake-system state)
        gate (promise)]
    (swap! state assoc :gate gate)
    (testing "a blocked first job keeps the second queued, and an identical request is shared"
      (let [blocker (ingest/enqueue! sys (assoc spy :symbol "BLOCK" :end "2024-01-03"))
            ;; hold the worker: run a job that waits on the gate
            _ (.submit ^java.util.concurrent.ExecutorService (:ingest-executor sys) ^Callable (fn [] @gate))
            a (ingest/enqueue! sys spy)
            b (ingest/enqueue! sys spy)]
        (is (false? (:shared? a)))
        (is (true? (:shared? b)))
        (is (= (:run-id a) (:run-id b)))
        (jobs/await-all [blocker] 5000)
        (is (= "queued" (:status (ingest/get-run sys (:run-id a)))))
        (is (= "manual" (:trigger (ingest/get-run sys (:run-id a)))))
        (deliver gate true)
        (jobs/await-all [a] 20000)
        (let [r (ingest/get-run sys (:run-id a))]
          (is (= "ok" (:status r)))
          (is (pos? (:loaded r))))
        (is (some? (catalog/series (:catalog sys) spy)))))
    (testing "submit! waits and returns the run rows"
      (let [[r] (ingest/submit! sys {:source "fake" :interval "1d" :symbols ["QQQ"] :end "2024-02-01"}
                                {:wait-ms 20000})]
        (is (= ["QQQ" "ok"] [(:symbol r) (:status r)]))))
    (testing "symbols are trimmed and upper-cased, so ' qqq ' shares QQQ's series"
      (let [[r] (ingest/submit! sys {:source "fake" :interval "1d" :symbols [" qqq "] :end "2024-02-01"}
                                {:wait-ms 20000})]
        (is (= ["QQQ" "ok"] [(:symbol r) (:status r)]))))
    (is (bad-request? #(ingest/enqueue! sys (assoc spy :source "nope"))))
    (is (bad-request? #(ingest/enqueue! sys (assoc spy :interval "1h"))))))

(deftest runs-from-a-dead-process-are-interrupted
  (let [sys (fake-system (new-state))
        host (second (str/split catalog/this-worker #"[@#]"))
        id (catalog/start-run! (:catalog sys) spy {:status "running" :worker (str "999999999@" host)})]
    (is (= "interrupted" (:status (ingest/get-run sys id))))
    (is (= ["interrupted"] (map :status (ingest/list-runs sys {:active? true}))))))

(deftest refresh-follows-the-market-calendar-with-backoff
  (let [state (new-state)
        sys (fake-system state)]
    (is (= (Duration/ofMinutes 15) (refresh/gap "1m" 0)))
    (is (= (Duration/ofHours 1) (refresh/gap "1h" 0)))
    (is (= (Duration/ofHours 6) (refresh/gap "1d" 0)))
    (is (= (Duration/ofHours 12) (refresh/gap "1d" 1)))
    (is (= (Duration/ofDays 1) (refresh/gap "1d" 3)) "backoff caps at a day")
    ;; a backfill with an explicit end doesn't bring the series up to date
    (ingest/submit! sys {:source "fake" :interval "1d" :symbols ["SPY"] :end "2024-02-01"} {:wait-ms 20000})
    (let [[s] (refresh/series-status sys (Instant/now))]
      (is (= "24/7 UTC" (:market_label s)) "a feed without market hours is treated as 24/7")
      (is (and (:stale s) (:due s))))
    (testing "a refresh brings it up to date until the next bar closes"
      (let [[r] (refresh/refresh! sys {:wait-ms 30000})]
        (is (= "ok" (:status r)))
        (is (= "refresh" (:trigger (ingest/get-run sys (:id r))))))
      (let [now (Instant/now)
            [s] (refresh/series-status sys now)]
        (is (not (:stale s)))
        (is (not (:due s)))
        ;; next UTC midnight + the 2 min publish delay
        (is (= (str (.plus (.truncatedTo (.plus now (Duration/ofDays 1)) java.time.temporal.ChronoUnit/DAYS)
                           (Duration/ofMinutes 2)))
               (:next_at s)))
        (is (:due (first (refresh/series-status sys (.plus now (Duration/ofDays 1))))))))
    (testing "failures back off"
      (swap! state assoc :down-windows (constantly true))
      (refresh/refresh! sys {:all? true :wait-ms 20000})
      (refresh/refresh! sys {:all? true :wait-ms 20000})
      (let [now (Instant/now)
            ;; just after the next UTC midnight a new daily bar is out, so it's stale…
            midnight (.plus (.truncatedTo (.plus now (Duration/ofDays 1)) java.time.temporal.ChronoUnit/DAYS)
                            (Duration/ofMinutes 3))
            [s] (refresh/series-status sys midnight)
            retry-at (.plus (Instant/parse (:last_attempt s)) (Duration/ofDays 1))]
        (is (= 2 (:failures s)))
        (is (= "failed" (:last_status s)))
        (is (:stale s))
        ;; …but after two failures it waits 6 h × 2² = a day from the last attempt
        (is (not (:due s)))
        (is (= (str retry-at) (:next_at s)))
        (is (:due (first (refresh/series-status sys (.plus retry-at (Duration/ofMinutes 1))))))))
    (testing "paused series and a disabled scheduler queue nothing"
      (refresh/set-paused! sys spy true)
      (is (:paused (first (refresh/series-status sys (Instant/now)))))
      (is (empty? (refresh/refresh! sys {:all? true})))
      (refresh/set-paused! sys spy false)
      (refresh/set-enabled! sys false)
      (is (not (:due (first (refresh/series-status sys (.plus (Instant/now) (Duration/ofDays 2))))))))
    (is (bad-request? #(refresh/set-paused! sys (assoc spy :symbol "NOPE") true)))))

(deftest market-hours-are-stored-at-ingest-and-used
  (let [base (fake-source (new-state))
        tokyo {:tz "Asia/Tokyo" :open "09:00" :close "15:30"}
        src (reify
              source/Source
              (source-id [_] "fake")
              (supported-intervals [_] #{"1d"})
              (default-start [_ i] (source/default-start base i))
              (windows [_ r] (source/windows base r))
              (fetch [_ r] (source/fetch base r))
              (records [_ r p] (source/records base r p))
              (record->bar [_ r x] (source/record->bar base r x))
              source/MarketHours
              (market [_ _ payload] (when payload tokyo)))
        sys (assoc (temp-system {"fake" src}) :ingest-retry {:attempts 2 :base-ms 1})]
    (ingest/submit! sys {:source "fake" :interval "1d" :symbols ["7203"]} {:wait-ms 20000})
    (is (= tokyo (:market (catalog/series (:catalog sys) (assoc spy :symbol "7203")))))
    (let [[s] (refresh/series-status sys (Instant/now))]
      (is (= "Asia/Tokyo 09:00–15:30" (:market_label s)))
      (is (not (:stale s)))
      ;; due at a Tokyo close (06:30Z) + 30 min
      (is (re-find #"T07:00:00Z$" (:next_at s))))))

(deftest scheduler-ticks
  (let [sys (fake-system (new-state))]
    (ingest/submit! sys {:source "fake" :interval "1d" :symbols ["SPY"] :end "2024-02-01"} {:wait-ms 20000})
    ;; make the last attempt old enough to be due
    (jdbc/execute! (:catalog sys) ["UPDATE ingest_runs SET started_at='2024-01-01T00:00:00Z'"])
    (let [stop (refresh/start! sys {:period-ms 100})]
      (try
        (loop [n 0]
          (when (and (< n 150) (not-any? #(= "refresh" (:trigger %)) (ingest/list-runs sys {})))
            (Thread/sleep 100)
            (recur (inc n))))
        (is (some #(= "refresh" (:trigger %)) (ingest/list-runs sys {})))
        (finally (stop))))
    (is (pos? (:rows (catalog/series (:catalog sys) spy))))
    (is (seq (store/read-bars (:data-dir sys) spy)))))
