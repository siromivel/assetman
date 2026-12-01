(ns assetman.platform.refresh
  "Scheduled refresh: keep stored series current.

  Bars stay in UTC; *when* to fetch follows each series' market (market.clj): the
  exchange's hours as the feed reported them at the last ingest (Yahoo: from the
  chart metadata; Binance: 24/7 UTC), or a guess from the ticker until then. A
  series is *stale* once a bar has closed (plus a short delay for the feed to
  publish it: 30 min for exchanges, 2 min for 24/7) since its last successful
  fetch up to the present. So US daily bars refresh at 16:30 New York time,
  Tokyo's at 16:00 JST, crypto's just after each UTC boundary, and a partial bar
  stored mid-session is completed after the close.

  After a failed attempt the series waits a *gap*: the bar interval clamped to
  15 min – 6 h, doubled for each consecutive failure (up to a day), so a feed
  outage isn't hammered. Holidays aren't modelled: the fetch finds nothing new.

  The scheduler runs inside `platform serve` (checks every minute); `platform
  refresh` does one pass, for cron. Settings (catalog key \"refresh\"):
  {:enabled bool (default true) :paused [{:source :symbol :interval}]
   :delay_minutes n (exchanges' publish delay, default 30)}.

  With a lockbox, refreshed bars land in the holdout; research runs end before
  it, so their ids (and cached results) don't change."
  (:require [assetman.platform.bars :as bars]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.etl :as etl]
            [assetman.platform.ingest :as ingest]
            [assetman.platform.jobs :as jobs]
            [assetman.platform.market :as market]
            [assetman.platform.source :as source]
            [clojure.tools.logging :as log])
  (:import (java.time Duration Instant)
           (java.util.concurrent ScheduledExecutorService TimeUnit)))

(def min-gap (Duration/ofMinutes 15))
(def max-gap (Duration/ofHours 6))
(def max-backoff (Duration/ofDays 1))

(defn settings [{:keys [catalog]}]
  (merge {:enabled true :paused []} (catalog/setting catalog "refresh")))

(defn gap
  "Minimum time between attempts for an interval after `failures` failed tries in a row."
  ^Duration [interval failures]
  (let [^Duration d (bars/duration interval)
        base (cond (neg? (compare d min-gap)) min-gap (pos? (compare d max-gap)) max-gap :else d)
        backed (.multipliedBy base (bit-shift-left 1 (min 4 (or failures 0))))]
    (if (pos? (compare backed max-backoff)) max-backoff backed)))

(defn market-for
  "The series' trading hours: as reported at its last ingest, else the source's
  guess from the ticker, else 24/7 UTC."
  [{:keys [sources]} {:keys [source symbol market]}]
  (or market
      (some-> (get sources source) (source/market symbol nil))
      market/always-open))

(defn- latest [^Instant a ^Instant b] (if (.isAfter a b) a b))

(defn series-status
  "Every stored series with its refresh state: :market :expected_close (the newest
  bar close that should be in by now) :stale :paused :in_progress :last_attempt
  :last_success :failures :next_at :due."
  [{:keys [catalog] :as sys} ^Instant now]
  (let [{:keys [enabled paused delay_minutes]} (settings sys)
        paused (set (map etl/series-key paused))
        active (into #{} (comp (filter #(not (catalog/orphaned? %)))
                               (map (juxt :source :symbol :interval)))
                     (catalog/runs catalog {:active? true :limit 1000}))]
    (vec (for [{:keys [source symbol interval last_ts last_attempt_at last_status failures refreshed_at] :as s}
               (catalog/all-series catalog)
               :let [k [source symbol interval]
                     m (market-for sys s)
                     delay (market/delay-for m delay_minutes)
                     close (market/latest-close m interval now delay)
                     stale (boolean (or (nil? refreshed_at)
                                        (and close (.isBefore (Instant/parse refreshed_at) close))))
                     retry-at (when (and last_attempt_at (= "failed" last_status))
                                (.plus (Instant/parse last_attempt_at) (gap interval failures)))
                     next-at (cond (not stale) (market/next-due m interval now delay)
                                   retry-at (latest retry-at now)
                                   :else now)
                     p (contains? paused (etl/series-key s))
                     busy (contains? active k)]]
           (assoc (etl/series-key s)
                  :last_ts last_ts :rows (:rows s)
                  :market m :market_label (market/label m)
                  :expected_close (some-> close str)
                  :last_attempt last_attempt_at :last_success refreshed_at
                  :last_status last_status :failures (or failures 0)
                  :stale stale :paused p :in_progress busy
                  :next_at (str next-at)
                  :due (boolean (and enabled (not p) (not busy) stale
                                     (or (nil? retry-at) (not (.isBefore now ^Instant retry-at))))))))))

(defn status [sys]
  (assoc (settings sys) :series (series-status sys (Instant/now))))

(defn refresh!
  "Queue every due series (or, with `all?`, every stored series that isn't paused
  or already being ingested). With `wait-ms`, waits that long and returns the runs'
  outcomes; otherwise returns them as queued."
  [sys {:keys [all? wait-ms]}]
  (let [todo (filter (if all? #(and (not (:paused %)) (not (:in_progress %))) :due)
                     (series-status sys (Instant/now)))
        queued (mapv #(assoc (ingest/enqueue! sys (assoc (etl/series-key %) :trigger "refresh"))
                             :series (etl/series-key %))
                     todo)]
    (if wait-ms
      (do (jobs/await-all queued wait-ms)
          (mapv #(merge (:series %) (select-keys (ingest/get-run sys (:run-id %))
                                                 [:id :status :fetched :loaded :error]))
                queued))
      (mapv #(assoc (:series %) :id (:run-id %) :status "queued") queued))))

(defn- update-settings! [{:keys [catalog] :as sys} f]
  (let [s (f (settings sys))]
    (catalog/put-setting! catalog "refresh" s)
    s))

(defn set-enabled! [sys enabled?]
  (update-settings! sys #(assoc % :enabled (boolean enabled?))))

(defn set-delay!
  "Minutes to wait after an exchange session closes before fetching its bars (nil:
  the default, 30)."
  [sys minutes]
  (when (and (some? minutes) (not (and (integer? minutes) (<= 0 minutes 1440))))
    (throw (ex-info "delay must be a whole number of minutes, 0–1440" {:type :bad-request})))
  (update-settings! sys #(if (some? minutes) (assoc % :delay_minutes minutes) (dissoc % :delay_minutes))))

(defn set-paused!
  "Pause or resume the scheduled refresh of one stored series."
  [{:keys [catalog] :as sys} series paused?]
  (let [k (etl/series-key series)]
    (when-not (catalog/series catalog k)
      (throw (ex-info (str "no stored series " (:source k) "/" (:interval k) "/" (:symbol k))
                      {:type :bad-request})))
    (update-settings! sys (fn [st] (update st :paused
                                           (fn [ps] (let [ps (vec (remove #(= k (etl/series-key %)) ps))]
                                                      (if paused? (conj ps k) ps))))))))

;; ── scheduler ───────────────────────────────────────────────────────────────

(defn start!
  "Check for due series every `period-ms` (default a minute) while the refresh
  setting is enabled. Returns a function that stops the scheduler, letting a check
  in progress finish (at most 10 s; returns whether it did)."
  ([sys] (start! sys {}))
  ([sys {:keys [period-ms] :or {period-ms 60000}}]
   (let [ex ^ScheduledExecutorService (jobs/scheduler "refresh-scheduler")
         tick (fn []
                (try
                  ;; due series exclude everything while the refresh is turned off
                  (when-let [queued (seq (refresh! sys {}))]
                    (log/info (str "refresh: queued " (count queued) " series")))
                  (catch Throwable e (log/warn e "refresh tick failed"))))]
     (.scheduleWithFixedDelay ex ^Runnable tick 5000 (long period-ms) TimeUnit/MILLISECONDS)
     (fn []
       (.shutdown ex)
       (.awaitTermination ex 10 TimeUnit/SECONDS)))))
