(ns assetman.platform.workers-test
  "Which queued/running rows count as cut off, with real other processes on the data dir."
  (:require [assetman.platform.backtests :as bt]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.ingest :as ingest]
            [assetman.platform.refresh :as refresh]
            [assetman.platform.screens :as screens]
            [assetman.platform.stub-engine :as stub]
            [assetman.platform.sweeps :as sweeps]
            [assetman.platform.test-util :refer [seeded-system with-temp-dirs]]
            [assetman.platform.walkforward :as wf]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc :as jdbc])
  (:import (java.lang ProcessBuilder$Redirect)
           (java.time Duration Instant)))

(use-fixtures :each with-temp-dirs)

(defn- with-other-process
  "Call f with the worker id of another JVM that has the system's catalog open, and a function
  that kills that JVM."
  [{:keys [data-dir]} f]
  (let [code (str "(do (require '[assetman.platform.catalog :as catalog]) "
                  "(catalog/open! " (pr-str (str data-dir "/catalog.sqlite")) ") "
                  "(println catalog/this-worker) "
                  "(read-line))") ; until it's killed, or we end
        p (.start (doto (ProcessBuilder. ^java.util.List
                         [(str (System/getProperty "java.home") "/bin/java") "-cp" (System/getProperty "java.class.path")
                          "clojure.main" "-e" code])
                    (.redirectError ProcessBuilder$Redirect/INHERIT)))
        kill! #(.waitFor (.destroyForcibly p))]
    (try (f (.readLine (io/reader (.getInputStream p))) kill!)
         (finally (kill!)))))

(defn- seen-as
  "The worker id as it would be with this pid@host: a container's next process has the same one,
  and another container has a host we don't know."
  [worker pid-host]
  (str/replace worker #"^[^#]+" pid-host))

(def ^:private our-pid-host (first (str/split catalog/this-worker #"#")))
(def ^:private our-host (second (str/split our-pid-host #"@")))

(defn- cut-off!
  "Make every finished run look as if `worker` was in the middle of it."
  [{:keys [catalog]} worker]
  (doseq [table ["backtests" "screens" "walk_forwards"]]
    (jdbc/execute! catalog [(str "UPDATE " table " SET status='running', worker=?") worker])))

(defn- workers [{:keys [catalog]}]
  (set (mapcat #(map (comp val first) (jdbc/execute! catalog [(str "SELECT worker FROM " %)]))
               ["backtests" "screens" "walk_forwards"])))

(def ^:private req {:strategy "ma_crossover" :symbols ["SPY"]})

(def ^:private kinds
  {"backtest" #(bt/submit! %1 req {:wait-ms %2})
   "sweep" #(sweeps/submit! %1 (assoc req :grid {:fast [5 10]}) {:wait-ms %2})
   "screen" #(screens/submit! %1 (assoc req :grid {:fast [5 10]}) {:wait-ms %2})
   "walk-forward" #(wf/submit! %1 (assoc req :grid {:fast [5 10]} :train "10d" :test "5d") {:wait-ms %2})})

(deftest cut-off-work-runs-again-and-live-work-does-not
  (doseq [[kind submit!] kinds]
    (testing kind
      (let [state (stub/new-state)
            sys (seeded-system state)
            executions #(+ (count (:calls @state)) (count (:screens @state)))
            outcome (juxt :id :status :metrics :cells :selection :best :passed :failed)
            done (submit! sys 20000)
            runs (executions)
            rows (count (bt/list-runs sys {}))]
        (is (= "done" (:status done)))
        (with-other-process sys
          (fn [worker kill!]
            (let [seen {"restarted container" (seen-as worker our-pid-host)
                        "replaced container" (seen-as worker "1@another-container")}]
              (doseq [[label worker] seen]
                (testing (str "live, though it looks like a " label)
                  (cut-off! sys worker)
                  (is (= "running" (:status (submit! sys 100))))
                  (is (= runs (executions)))
                  (is (= #{worker} (workers sys)) "it stays the other process's")))
              (kill!)
              (doseq [[label worker] seen]
                (testing label
                  (cut-off! sys worker)
                  (let [before (executions)]
                    (is (= (outcome done) (outcome (submit! sys 20000))))
                    (is (= runs (- (executions) before)) "everything ran once more")
                    (is (= rows (count (bt/list-runs sys {}))) "no new trials")))))))))))

(deftest an-ingest-cut-off-by-a-restart-does-not-block-the-refresh
  (let [{:keys [catalog] :as sys} (seeded-system)
        spy {:source "yahoo" :symbol "SPY" :interval "1d"}
        state #(let [s (first (filter (comp #{"SPY"} :symbol) (refresh/series-status sys (Instant/now))))]
                 ((juxt :in_progress :due) s))]
    (with-other-process sys
      (fn [worker kill!]
        (let [ids (vec (for [pid-host [our-pid-host "1@another-container"]]
                         (catalog/start-run! catalog spy {:worker (seen-as worker pid-host)})))
              statuses (fn [] (mapv #(:status (ingest/get-run sys %)) ids))]
          (is (= ["running" "running"] (statuses)))
          (is (= [true false] (state)))
          (kill!)
          (is (= ["interrupted" "interrupted"] (statuses)))
          (is (= [false true] (state))))))))

(deftest rows-from-before-slots
  (let [{:keys [catalog]} (seeded-system)
        claim! #(catalog/claim-backtest! catalog {:id %1 :spec (assoc req :source "yahoo" :interval "1d") :data {}
                                                  :engine-version "v1" :worker %2})
        again? #(:enqueue? (claim! % catalog/this-worker))
        age! (fn [id] (jdbc/execute! catalog ["UPDATE backtests SET last_requested_at=? WHERE id=?"
                                              (str (.minus (Instant/now) (Duration/ofDays 2))) id]))]
    (testing "on our host the pid tells, and our own is an earlier process's"
      (claim! "same-pid" our-pid-host)
      (claim! "dead" (str "999999999@" our-host))
      (claim! "live" (str (.pid (.get (.parent (java.lang.ProcessHandle/current)))) "@" our-host))
      (age! "live")
      (is (= [true true false] (mapv again? ["same-pid" "dead" "live"]))))
    (testing "elsewhere the row counts as running for a day, and asking again doesn't renew it"
      (claim! "elsewhere" "1@another-container")
      (let [asked (:last_requested_at (catalog/backtest catalog "elsewhere"))]
        (is (false? (again? "elsewhere")))
        (is (= [asked 2] ((juxt :last_requested_at :requests) (catalog/backtest catalog "elsewhere")))))
      (age! "elsewhere")
      (is (true? (again? "elsewhere")))
      (is (false? (again? "elsewhere")) "now it's ours"))
    (testing "an ingest without a worker goes by its age too"
      (is (false? (catalog/orphaned? {:status "running" :started_at (str (Instant/now))})))
      (is (true? (catalog/orphaned? {:status "running" :started_at "2024-01-01T00:00:00Z"}))))))
