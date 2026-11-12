(ns assetman.platform.lockbox
  "The lockbox: a holdout period kept away from research.

  Every bar from the lockbox start on is hidden from ordinary backtests and sweeps
  (their ranges are clipped to end before it). Once research has picked a
  configuration, `evaluate!` runs that one finished research run on the holdout:
  that is the out-of-sample test. Each evaluation is recorded, because the holdout
  only stays out-of-sample for the *first* look: if you evaluate several candidates
  and keep the best, the holdout has become one more in-sample period. Holdout runs
  report their ordinal so this stays visible.

  The start is a fixed date rather than a fraction of the data, so newly ingested
  bars land in the holdout instead of shifting the boundary. Moving the start
  earlier than data some run already read (or clearing and re-setting it) would
  call already-seen data a holdout; that needs `:force`, and is recorded."
  (:require [assetman.platform.backtests :as backtests]
            [assetman.platform.bars :as bars]
            [assetman.platform.catalog :as catalog])
  (:import (java.time Instant)
           (java.time.format DateTimeFormatter)))

(defn- bad-request [msg data] (ex-info msg (assoc data :type :bad-request)))

(def ^:private iso (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss"))

(defn- canonical-day
  "Lockbox starts are whole UTC days, so they line up with daily and intraday bars."
  [x]
  (try (.format iso (.atStartOfDay (.toLocalDate (bars/utc (bars/parse-instant x)))))
       (catch Exception _
         (throw (bad-request (str "invalid lockbox start " (pr-str x) "; use YYYY-MM-DD") {:value x})))))

(defn status
  "The lockbox setting plus how often its holdout has been evaluated."
  [{:keys [catalog] :as sys}]
  (let [lb (backtests/lockbox sys)
        evaluated (when lb
                    (->> (catalog/openings catalog)
                         (filter (fn [{:keys [data]}]
                                   (some #(and (map? %) (:last_ts %)
                                               (not (neg? (compare (:last_ts %) (:start lb)))))
                                         (vals data))))
                         (map :research_run) distinct count))]
    {:lockbox lb :evaluations (or evaluated 0)}))

(defn reserve!
  "Reserve [start, ∞) as the holdout. Refused (unless `force`) when finished runs
  already read bars from `start` on: that data has been seen, so it can't serve as
  an out-of-sample test. Returns the new status."
  [{:keys [catalog] :as sys} start {:keys [force note]}]
  (let [start (canonical-day start)
        current (backtests/lockbox sys)
        seen (when-not (= start (:start current)) (catalog/runs-reading-from catalog start))]
    (when (and (seq seen) (not force))
      (throw (bad-request (str (count seen) " finished run" (when (< 1 (count seen)) "s")
                               " already read data from " (subs start 0 10)
                               " on, so it isn't unseen. Pick a later start, or force it to accept "
                               "that the holdout is partly in-sample.")
                          {:runs (mapv :id (take 20 seen)) :count (count seen)})))
    (when-not (= start (:start current))
      (catalog/put-setting! catalog "lockbox"
                            {:start start :set_at (str (Instant/now)) :note note
                             :forced_over_runs (count seen) :previous (:start current)}))
    (status sys)))

(defn clear!
  "Remove the lockbox: all data becomes research data. Evaluations stay recorded."
  [{:keys [catalog] :as sys}]
  (catalog/put-setting! catalog "lockbox" nil)
  (status sys))

(defn evaluate!
  "Run a finished research run's exact configuration on the holdout and record the
  evaluation. Returns the holdout run (see backtests/submit! for opts)."
  [{:keys [catalog] :as sys} run-id opts]
  (let [{:keys [spec status]} (or (catalog/backtest catalog run-id)
                                  (throw (bad-request (str "no backtest " run-id) {})))
        lb (:start (or (backtests/lockbox sys)
                       (throw (bad-request "no lockbox is set; there is no holdout to evaluate on" {}))))]
    (cond
      (not= "done" status) (throw (bad-request "only a finished run can be evaluated on the holdout" {}))
      (:holdout spec) (throw (bad-request "this is already a holdout run" {}))
      (:offline spec) (throw (bad-request "synthetic-data runs have no holdout" {}))
      (or (nil? (:end spec)) (pos? (compare (:end spec) (backtests/research-end lb (:interval spec)))))
      (throw (bad-request (str "this run read data inside the lockbox (from " (subs lb 0 10)
                               "), so it can't be tested on it; re-run it (its range is clipped "
                               "automatically) and evaluate that run")
                          {})))
    (let [request (cond-> (dissoc spec :membership :start :end)
                    (:universe spec) (dissoc :symbols))
          run (backtests/submit! sys request (assoc opts :holdout? true))]
      (catalog/add-opening! catalog {:lockbox-start lb :research-run run-id :holdout-run (:id run)})
      (backtests/get-run sys (:id run) (select-keys opts [:result? :max-points])))))
