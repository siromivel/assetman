(ns assetman.platform.catalog
  "SQLite catalog: ingest runs, series coverage and the dead-letter queue.
  SQLite (WAL) so the API server and CLI processes can use it concurrently."
  (:require [assetman.platform.jobs :as jobs]
            [clojure.string :as str]
            [jsonista.core :as json]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs])
  (:import (java.lang ProcessHandle)
           (java.time Instant)))

(def ^:private opts {:builder-fn rs/as-unqualified-lower-maps})

(def ^:private ddl
  ["PRAGMA journal_mode=WAL"
   "CREATE TABLE IF NOT EXISTS ingest_runs (
      id INTEGER PRIMARY KEY, source TEXT NOT NULL, symbol TEXT NOT NULL, interval TEXT NOT NULL,
      req_start TEXT, req_end TEXT, started_at TEXT NOT NULL, finished_at TEXT,
      status TEXT NOT NULL,            -- queued | running | ok | partial | failed
      fetched INTEGER DEFAULT 0, loaded INTEGER DEFAULT 0, dead_lettered INTEGER DEFAULT 0,
      error TEXT)"
   "CREATE TABLE IF NOT EXISTS series (
      source TEXT NOT NULL, symbol TEXT NOT NULL, interval TEXT NOT NULL,
      first_ts TEXT, last_ts TEXT, rows INTEGER, updated_at TEXT,
      PRIMARY KEY (source, symbol, interval))"
   "CREATE TABLE IF NOT EXISTS dead_letters (
      id INTEGER PRIMARY KEY, run_id INTEGER REFERENCES ingest_runs(id),
      source TEXT NOT NULL, symbol TEXT NOT NULL, interval TEXT NOT NULL,
      stage TEXT NOT NULL,             -- fetch | parse | validate | load
      error TEXT, payload TEXT,        -- JSON: {request, record?|payload?}
      created_at TEXT NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,
      last_attempt_at TEXT, resolved_at TEXT)"
   "CREATE INDEX IF NOT EXISTS dead_letters_open ON dead_letters (resolved_at, source, symbol)"
   ;; Backtest registry. id = content hash of (normalized spec, data fingerprint, engine
   ;; version), so identical requests share one row and one stored result.
   "CREATE TABLE IF NOT EXISTS backtests (
      id TEXT PRIMARY KEY, status TEXT NOT NULL,  -- queued | running | done | failed
      strategy TEXT NOT NULL, symbols TEXT NOT NULL, source TEXT, interval TEXT,
      spec TEXT NOT NULL, data TEXT, engine_version TEXT,
      metrics TEXT, error TEXT, result_bytes INTEGER,
      created_at TEXT NOT NULL, started_at TEXT, finished_at TEXT, duration_ms INTEGER,
      requests INTEGER NOT NULL DEFAULT 1, last_requested_at TEXT NOT NULL,
      worker TEXT)                               -- pid@host executing a queued/running run"
   "CREATE INDEX IF NOT EXISTS backtests_recent ON backtests (last_requested_at)"
   "CREATE INDEX IF NOT EXISTS backtests_family ON backtests (strategy, interval, symbols)"
   ;; Point-in-time universes: members with the dates they joined/left (JSON array of
   ;; {symbol, from, to}; to exclusive, null = still a member).
   "CREATE TABLE IF NOT EXISTS universes (
      name TEXT PRIMARY KEY, description TEXT, members TEXT NOT NULL,
      created_at TEXT NOT NULL, updated_at TEXT NOT NULL)"
   ;; Small JSON settings (the lockbox).
   "CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY, value TEXT, updated_at TEXT NOT NULL)"
   ;; Each time a research run was evaluated on the holdout ("opening the lockbox").
   "CREATE TABLE IF NOT EXISTS lockbox_openings (
      id INTEGER PRIMARY KEY, lockbox_start TEXT NOT NULL,
      research_run TEXT NOT NULL, holdout_run TEXT NOT NULL,
      opened_at TEXT NOT NULL, UNIQUE (research_run, holdout_run))"
   ;; Parameter sweeps: a grid of params over one base spec; each cell is a backtest.
   "CREATE TABLE IF NOT EXISTS sweeps (
      id TEXT PRIMARY KEY, strategy TEXT NOT NULL, symbols TEXT NOT NULL,
      source TEXT, interval TEXT, spec TEXT NOT NULL, grid TEXT NOT NULL,
      cells TEXT NOT NULL,             -- JSON [{params: {swept param: value}, run: backtest id}]
      created_at TEXT NOT NULL, requests INTEGER NOT NULL DEFAULT 1, last_requested_at TEXT NOT NULL)"
   "CREATE INDEX IF NOT EXISTS sweeps_recent ON sweeps (last_requested_at)"
   ;; Screens: a grid run on synthetic histories. Not backtests, so never trials.
   "CREATE TABLE IF NOT EXISTS screens (
      id TEXT PRIMARY KEY, strategy TEXT NOT NULL, symbols TEXT NOT NULL, source TEXT, interval TEXT,
      spec TEXT NOT NULL, grid TEXT NOT NULL,
      status TEXT NOT NULL,            -- queued | running | done | failed
      result TEXT, error TEXT, worker TEXT,
      created_at TEXT NOT NULL, finished_at TEXT, requests INTEGER NOT NULL DEFAULT 1,
      last_requested_at TEXT NOT NULL)"
   ;; Walk-forward analyses: per fold, a train-window sweep and a test run of its pick.
   "CREATE TABLE IF NOT EXISTS walk_forwards (
      id TEXT PRIMARY KEY, strategy TEXT NOT NULL, symbols TEXT NOT NULL, source TEXT, interval TEXT,
      spec TEXT NOT NULL, config TEXT NOT NULL,
      folds TEXT NOT NULL,             -- JSON [{train, test, sweep, pick?, test_run?}], last = current pick
      status TEXT NOT NULL,            -- running | done | failed
      metrics TEXT, error TEXT, worker TEXT,
      created_at TEXT NOT NULL, finished_at TEXT, requests INTEGER NOT NULL DEFAULT 1,
      last_requested_at TEXT NOT NULL)"])

(defn- now [] (str (Instant/now)))

(def ^:private migrations
  "Columns added after a table was first shipped: [table column ddl]."
  [["ingest_runs" "worker" "ALTER TABLE ingest_runs ADD COLUMN worker TEXT"]
   ["ingest_runs" "trigger" "ALTER TABLE ingest_runs ADD COLUMN trigger TEXT"]
   ;; JSON trading hours reported by the feed (see market.clj), for refresh scheduling
   ["series" "market" "ALTER TABLE series ADD COLUMN market TEXT"]
   ;; refresh state, written when an ingest finishes (see record-attempt!)
   ["series" "last_attempt_at" "ALTER TABLE series ADD COLUMN last_attempt_at TEXT"]
   ["series" "last_status" "ALTER TABLE series ADD COLUMN last_status TEXT"]
   ["series" "failures" "ALTER TABLE series ADD COLUMN failures INTEGER NOT NULL DEFAULT 0"]
   ["series" "refreshed_at" "ALTER TABLE series ADD COLUMN refreshed_at TEXT"]
   ;; set by discard!: a letter nobody will replay (e.g. a symbol the feed doesn't list)
   ["dead_letters" "discarded_at" "ALTER TABLE dead_letters ADD COLUMN discarded_at TEXT"]])

(defn- migrate! [ds]
  (doseq [[table ms] (group-by first migrations)
          :let [cols (set (map :name (jdbc/execute! ds [(str "PRAGMA table_info(" table ")")] opts)))]
          [_ column ddl] ms
          :when (not (cols column))]
    (jdbc/execute! ds [ddl])))

(defn open! [path]
  (let [ds (jdbc/get-datasource {:dbtype "sqlite" :dbname (str path) :busy_timeout 5000
                                    ;; take the write lock at BEGIN: a read-then-write transaction
                                    ;; can't be upgraded once another connection has written (WAL)
                                    :transaction_mode "IMMEDIATE"})]
    (doseq [stmt ddl] (jdbc/execute! ds [stmt]))
    (migrate! ds)
    (jdbc/execute! ds ["CREATE INDEX IF NOT EXISTS ingest_runs_active ON ingest_runs (id)
                        WHERE status IN ('queued', 'running')"])
    ds))

(defn start-run!
  "Insert an ingest run (status running unless given, e.g. queued). Returns its id."
  ([ds req] (start-run! ds req {}))
  ([ds {:keys [source symbol interval start end]} {:keys [status worker trigger] :or {status "running"}}]
   (:id (jdbc/execute-one! ds ["INSERT INTO ingest_runs (source, symbol, interval, req_start, req_end, started_at,
                                  status, worker, trigger)
                                VALUES (?,?,?,?,?,?,?,?,?) RETURNING id"
                               source symbol interval (some-> start str) (some-> end str) (now)
                               status worker trigger] opts))))

(defn run-started! [ds run-id]
  (jdbc/execute! ds ["UPDATE ingest_runs SET status='running', started_at=? WHERE id=?" (now) run-id]))

(defn ingest-run [ds id]
  (jdbc/execute-one! ds ["SELECT * FROM ingest_runs WHERE id=?" id] opts))

(defn finish-run! [ds run-id {:keys [status fetched loaded dead-lettered error]}]
  (jdbc/execute! ds ["UPDATE ingest_runs SET finished_at=?, status=?, fetched=?, loaded=?, dead_lettered=?, error=?
                      WHERE id=?" (now) status fetched loaded dead-lettered error run-id]))

(defn runs
  "Ingest runs, newest first. :active? limits to queued/running ones."
  [ds {:keys [limit active?] :or {limit 20}}]
  (jdbc/execute! ds [(str "SELECT * FROM ingest_runs"
                          (when active? " WHERE status IN ('queued','running')")
                          " ORDER BY id DESC LIMIT ?") limit] opts))

(defn- decode-series [row]
  (some-> row (update :market #(some-> % (json/read-value json/keyword-keys-object-mapper)))))

(defn series [ds {:keys [source symbol interval]}]
  (decode-series (jdbc/execute-one! ds ["SELECT * FROM series WHERE source=? AND symbol=? AND interval=?"
                                        source symbol interval] opts)))

(defn all-series [ds]
  (mapv decode-series (jdbc/execute! ds ["SELECT * FROM series ORDER BY source, symbol, interval"] opts)))

(defn record-attempt!
  "Note an ingest attempt on the series row: its status, the consecutive-failure
  count, and (when it fetched through the present and didn't fail) `refreshed_at`,
  the moment the series was last known current. No-op for a series never stored."
  [ds {:keys [source symbol interval]} {:keys [started-at status current?]}]
  (let [ok? (not= "failed" status)
        ts (str started-at)]
    (jdbc/execute! ds ["UPDATE series SET last_attempt_at=?, last_status=?,
                          failures = CASE WHEN ? THEN 0 ELSE failures + 1 END,
                          refreshed_at = CASE WHEN ? THEN ? ELSE refreshed_at END
                        WHERE source=? AND symbol=? AND interval=?"
                       ts status ok? (and ok? (boolean current?)) ts source symbol interval])))

(defn set-series-market! [ds {:keys [source symbol interval]} market]
  (jdbc/execute! ds ["UPDATE series SET market=? WHERE source=? AND symbol=? AND interval=?"
                     (json/write-value-as-string market) source symbol interval]))

(defn upsert-series! [ds {:keys [source symbol interval]} {:keys [first_ts last_ts rows]}]
  (jdbc/execute! ds ["INSERT INTO series (source, symbol, interval, first_ts, last_ts, rows, updated_at)
                      VALUES (?,?,?,?,?,?,?)
                      ON CONFLICT (source, symbol, interval) DO UPDATE SET
                        first_ts=excluded.first_ts, last_ts=excluded.last_ts,
                        rows=excluded.rows, updated_at=excluded.updated_at"
                     source symbol interval first_ts last_ts rows (now)]))

(defn add-dead-letters! [ds run-id {:keys [source symbol interval]} letters]
  (when (seq letters)
    (jdbc/with-transaction [tx ds]
      (doseq [{:keys [stage error payload]} letters]
        (jdbc/execute! tx ["INSERT INTO dead_letters (run_id, source, symbol, interval, stage, error, payload, created_at)
                            VALUES (?,?,?,?,?,?,?,?)"
                           run-id source symbol interval (name stage) error
                           (json/write-value-as-string payload) (now)])))))

(defn- letter-clauses
  "WHERE clauses [sql & args] for dead-letter filters (see dead-letters)."
  [{:keys [ids source symbol interval stage all? after-id max-id]}]
  (cond-> []
    (not all?) (conj ["resolved_at IS NULL AND discarded_at IS NULL"])
    after-id (conj ["id > ?" after-id])
    max-id (conj ["id <= ?" max-id])
    (seq ids) (conj (into [(str "id IN (" (str/join "," (repeat (count ids) "?")) ")")] ids))
    source (conj ["source = ?" source])
    symbol (conj ["symbol = ?" symbol])
    interval (conj ["interval = ?" interval])
    stage (conj ["stage = ?" (name stage)])))

(defn- where [clauses]
  (when (seq clauses) (str " WHERE " (str/join " AND " (map first clauses)))))

(defn dead-letters
  "Open letters (neither resolved nor discarded) by default, oldest first. Filters:
  :ids :source :symbol :interval :stage :all? (include resolved and discarded)
  :limit, and :after-id / :max-id (id > after, id <= max) for paging."
  [ds {:keys [limit] :or {limit 100} :as filters}]
  (let [clauses (letter-clauses filters)]
    (->> (jdbc/execute! ds (into [(str "SELECT * FROM dead_letters" (where clauses) " ORDER BY id LIMIT ?")]
                                 (concat (mapcat rest clauses) [limit])) opts)
         (mapv #(update % :payload json/read-value)))))

(defn discard!
  "Mark the open letters matching `filters` (as for dead-letters, minus :all?) as
  discarded: kept for the record, but no longer listed or replayed. Returns how
  many were discarded."
  [ds filters]
  (let [clauses (letter-clauses (dissoc filters :all? :limit))]
    (or (:next.jdbc/update-count
         (jdbc/execute-one! ds (into [(str "UPDATE dead_letters SET discarded_at=?" (where clauses))]
                                     (cons (now) (mapcat rest clauses)))))
        0)))

(defn last-dead-letter-id
  "Highest dead-letter id so far (nil when there are none)."
  [ds]
  (:max_id (jdbc/execute-one! ds ["SELECT MAX(id) AS max_id FROM dead_letters"] opts)))

(defn attempt-failed! [ds id error]
  (jdbc/execute! ds ["UPDATE dead_letters SET attempts=attempts+1, last_attempt_at=?, error=? WHERE id=?"
                     (now) error id]))

(defn resolve! [ds id]
  (jdbc/execute! ds ["UPDATE dead_letters SET attempts=attempts+1, last_attempt_at=?, resolved_at=? WHERE id=?"
                     (now) (now) id]))

;; ── backtest registry ───────────────────────────────────────────────────────

(def ^:private json-cols [:symbols :spec :data :metrics])

(defn- decode-backtest [row]
  (when row
    (reduce (fn [r k] (update r k #(some-> % (json/read-value json/keyword-keys-object-mapper))))
            row json-cols)))

(defn backtest [ds id]
  (decode-backtest (jdbc/execute-one! ds ["SELECT * FROM backtests WHERE id=?" id] opts)))

(defn- backtest-clauses
  "WHERE clauses [sql & args] for backtest filters (see backtests)."
  [{:keys [strategy symbol status start end] :as filters}]
  (cond-> []
    strategy (conj ["strategy = ?" strategy])
    symbol (conj ["EXISTS (SELECT 1 FROM json_each(symbols) WHERE value = ? OR value LIKE ('%:' || ?))"
                  symbol symbol])
    status (conj ["status = ?" status])
    (contains? filters :start) (conj ["json_extract(spec, '$.start') IS ?" start])
    (contains? filters :end) (conj ["json_extract(spec, '$.end') IS ?" end])))

(defn backtests
  "Most recently requested first. Filters: :strategy :symbol (matches portfolios
  containing it, with or without a source prefix) :status :limit, and :start / :end
  (the spec's exact dates; nil matches runs without one)."
  [ds {:keys [limit] :or {limit 50} :as filters}]
  (let [clauses (backtest-clauses filters)]
    (mapv decode-backtest
          (jdbc/execute! ds (into [(str "SELECT * FROM backtests" (where clauses)
                                        " ORDER BY last_requested_at DESC LIMIT ?")]
                                  (concat (mapcat rest clauses) [limit])) opts))))

(defn backtests-page
  "Newest created first, an order that repeated requests don't change, so it can be
  paged. Filters as for backtests, plus :after [created_at id] of the previous page's
  last row."
  [ds {:keys [limit after] :or {limit 50} :as filters}]
  (let [clauses (cond-> (backtest-clauses filters)
                  after (conj (into ["(created_at, id) < (?, ?)"] after)))]
    (mapv decode-backtest
          (jdbc/execute! ds (into [(str "SELECT * FROM backtests" (where clauses)
                                        " ORDER BY created_at DESC, id DESC LIMIT ?")]
                                  (concat (mapcat rest clauses) [limit])) opts))))

;; $.offline is absent or false for runs on stored data
(def ^:private offline-matches "COALESCE(json_extract(spec, '$.offline'), 0) = ?")

(defn- family-rows
  "Finished research runs of the same strategy (any strategy when :strategy is nil),
  tickers, interval, source and kind of data (stored or synthetic), one per distinct
  spec, matching `extra` ([sql & args]) too. Repeats of a spec (after a data refresh or
  an engine change) are one variant: the newest stands for it."
  [ds {:keys [strategy symbols interval source offline]} [extra & args]]
  (->> (jdbc/execute! ds (-> [(str "SELECT id, metrics, spec FROM backtests
                                    WHERE " (when strategy "strategy=? AND ")
                                   "symbols=? AND interval=? AND source=? AND status='done'
                                      AND json_extract(spec, '$.holdout') IS NULL
                                      AND json_extract(spec, '$.walk_forward') IS NULL
                                      AND " offline-matches extra
                                   " ORDER BY created_at, id")]
                             (into (when strategy [strategy]))
                             (into [(json/write-value-as-string symbols) interval source (if offline 1 0)])
                             (into args))
                      opts)
       (map decode-backtest)
       (into {} (map (juxt :spec identity)))
       vals
       vec))

(defn backtest-family
  "The variants tried over exactly these dates: finished research runs of the same
  strategy on the same tickers, interval, source and [start, end) (any params or
  weights), one per distinct spec. Dates are compared as normalized in specs, and a
  null (open) date matches only null. For selection-bias stats; holdout evaluations
  and walk-forward test runs (chosen without seeing their data) aren't variants, and
  synthetic-data runs and runs on stored data are never in the same family."
  [ds {:keys [start end] :as spec}]
  (family-rows ds spec [" AND json_extract(spec, '$.start') IS ? AND json_extract(spec, '$.end') IS ?"
                        start end]))

(defn backtest-family-any-range
  "Like backtest-family, over any dates (each range a variant was tried on counts)."
  [ds spec]
  (family-rows ds spec [""]))

(defn backtest-family-all-strategies
  "Like backtest-family, for every strategy: the variants of any strategy tried on the
  same tickers, interval, source and dates. Picking the best of several strategies is a
  selection among all their variants."
  [ds spec]
  (backtest-family ds (assoc spec :strategy nil)))

;; Runs by id (any order; missing ids are skipped).
(defn backtests-by-id [ds ids]
  (if (empty? ids)
    []
    (mapv decode-backtest
          (jdbc/execute! ds (into [(str "SELECT * FROM backtests WHERE id IN ("
                                        (str/join "," (repeat (count ids) "?")) ")")]
                                  ids) opts))))

(defn runs-reading-from
  "Finished runs that read any bar at or after `ts` (per their data fingerprint)."
  [ds ts]
  (->> (jdbc/execute! ds ["SELECT id, spec, data FROM backtests WHERE status='done'"] opts)
       (map decode-backtest)
       (filterv (fn [{:keys [data]}]
                  (some #(and (map? %) (:last_ts %) (not (neg? (compare (:last_ts %) ts))))
                        (vals data))))))

;; ── settings + lockbox ───────────────────────────────────────────────────────

(defn setting [ds k]
  (some-> (jdbc/execute-one! ds ["SELECT value FROM settings WHERE key=?" k] opts)
          :value (json/read-value json/keyword-keys-object-mapper)))

(defn put-setting! [ds k v]
  (if (nil? v)
    (jdbc/execute! ds ["DELETE FROM settings WHERE key=?" k])
    (jdbc/execute! ds ["INSERT INTO settings (key, value, updated_at) VALUES (?,?,?)
                        ON CONFLICT(key) DO UPDATE SET value=excluded.value, updated_at=excluded.updated_at"
                       k (json/write-value-as-string v) (now)])))

(defn add-opening!
  "Record a holdout evaluation (idempotent per research/holdout run pair)."
  [ds {:keys [lockbox-start research-run holdout-run]}]
  (jdbc/execute! ds ["INSERT INTO lockbox_openings (lockbox_start, research_run, holdout_run, opened_at)
                      VALUES (?,?,?,?) ON CONFLICT (research_run, holdout_run) DO NOTHING"
                     lockbox-start research-run holdout-run (now)]))

(defn openings
  "Holdout evaluations, oldest first, with the holdout run's data fingerprint."
  [ds]
  (mapv #(update % :data (fn [d] (some-> d (json/read-value json/keyword-keys-object-mapper))))
        (jdbc/execute! ds ["SELECT o.*, b.data FROM lockbox_openings o
                            LEFT JOIN backtests b ON b.id = o.holdout_run ORDER BY o.id"] opts)))

;; ── sweeps ───────────────────────────────────────────────────────────────────

(defn- decode-sweep [row]
  (when row
    (reduce (fn [r k] (update r k #(json/read-value % json/keyword-keys-object-mapper)))
            row [:symbols :spec :grid :cells])))

(defn sweep [ds id]
  (decode-sweep (jdbc/execute-one! ds ["SELECT * FROM sweeps WHERE id=?" id] opts)))

(defn sweeps [ds {:keys [limit] :or {limit 50}}]
  (mapv decode-sweep (jdbc/execute! ds ["SELECT * FROM sweeps ORDER BY last_requested_at DESC LIMIT ?" limit]
                                    opts)))

(defn put-sweep!
  "Insert a sweep, or count another request for an identical one."
  [ds {:keys [id spec grid cells]}]
  (let [ts (now)]
    (jdbc/execute! ds ["INSERT INTO sweeps (id, strategy, symbols, source, interval, spec, grid, cells,
                          created_at, last_requested_at)
                        VALUES (?,?,?,?,?,?,?,?,?,?)
                        ON CONFLICT(id) DO UPDATE SET requests=requests+1, last_requested_at=excluded.last_requested_at"
                       id (:strategy spec) (json/write-value-as-string (:symbols spec)) (:source spec)
                       (:interval spec) (json/write-value-as-string spec) (json/write-value-as-string grid)
                       (json/write-value-as-string cells) ts ts])
    (sweep ds id)))

;; ── walk-forwards ────────────────────────────────────────────────────────────

(defn- decode-wf [row]
  (when row
    (reduce (fn [r k] (update r k #(some-> % (json/read-value json/keyword-keys-object-mapper))))
            row [:symbols :spec :config :folds :metrics])))

(defn walk-forward [ds id]
  (decode-wf (jdbc/execute-one! ds ["SELECT * FROM walk_forwards WHERE id=?" id] opts)))

(defn walk-forwards [ds {:keys [limit] :or {limit 50}}]
  (mapv decode-wf (jdbc/execute! ds ["SELECT * FROM walk_forwards ORDER BY last_requested_at DESC LIMIT ?"
                                     limit] opts)))

(defn walk-forward-family
  "Finished walk-forwards of the same strategy (any strategy when :strategy is nil) on
  the same tickers, interval, source and kind of data (stored or synthetic), over any
  dates. Repeats of one (after a data refresh or an engine change) count once: the newest
  stands for it."
  [ds {:keys [strategy symbols interval source spec]}]
  (->> (jdbc/execute! ds (-> [(str "SELECT id, metrics, spec, config FROM walk_forwards
                                    WHERE " (when strategy "strategy=? AND ")
                                   "symbols=? AND interval=? AND source=?
                                      AND status='done' AND " offline-matches
                                   " ORDER BY created_at, id")]
                             (into (when strategy [strategy]))
                             (into [(json/write-value-as-string symbols) interval source
                                    (if (:offline spec) 1 0)]))
                      opts)
       (map decode-wf)
       (into {} (map (juxt (juxt :spec :config) identity)))
       vals
       vec))

(defn put-walk-forward!
  "Insert a walk-forward (status running), or count another request for it."
  [ds {:keys [id spec config folds worker]}]
  (let [ts (now)]
    (jdbc/execute! ds ["INSERT INTO walk_forwards (id, strategy, symbols, source, interval, spec, config, folds,
                          status, worker, created_at, last_requested_at)
                        VALUES (?,?,?,?,?,?,?,?, 'running', ?,?,?)
                        ON CONFLICT(id) DO UPDATE SET requests=requests+1, last_requested_at=excluded.last_requested_at"
                       id (:strategy spec) (json/write-value-as-string (:symbols spec)) (:source spec)
                       (:interval spec) (json/write-value-as-string spec) (json/write-value-as-string config)
                       (json/write-value-as-string folds) worker ts ts])
    (walk-forward ds id)))

(defn update-walk-forward!
  "Set any of :folds :status :metrics :error :worker (finished_at when status is final)."
  [ds id {:keys [folds status metrics error worker] :as m}]
  (let [sets (cond-> []
               (contains? m :folds) (conj ["folds=?" (json/write-value-as-string folds)])
               (contains? m :status) (conj ["status=?" status])
               (contains? m :metrics) (conj ["metrics=?" (some-> metrics json/write-value-as-string)])
               (contains? m :error) (conj ["error=?" error])
               (contains? m :worker) (conj ["worker=?" worker])
               (#{"done" "failed"} status) (conj ["finished_at=?" (now)]))]
    (when (seq sets)
      (jdbc/execute! ds (into [(str "UPDATE walk_forwards SET " (str/join ", " (map first sets)) " WHERE id=?")]
                              (concat (map second sets) [id]))))))

;; ── universes ────────────────────────────────────────────────────────────────

(defn- decode-universe [row]
  (some-> row (update :members #(json/read-value % json/keyword-keys-object-mapper))))

(defn universe [ds name]
  (decode-universe (jdbc/execute-one! ds ["SELECT * FROM universes WHERE name=?" name] opts)))

(defn universes [ds]
  (mapv decode-universe (jdbc/execute! ds ["SELECT * FROM universes ORDER BY name"] opts)))

(defn put-universe! [ds {:keys [name description members]}]
  (let [ts (now)]
    (jdbc/execute! ds ["INSERT INTO universes (name, description, members, created_at, updated_at)
                        VALUES (?,?,?,?,?)
                        ON CONFLICT(name) DO UPDATE SET description=excluded.description,
                          members=excluded.members, updated_at=excluded.updated_at"
                       name description (json/write-value-as-string members) ts ts])
    (universe ds name)))

(defn delete-universe! [ds name]
  (pos? (:next.jdbc/update-count (jdbc/execute-one! ds ["DELETE FROM universes WHERE name=?" name]))))

(def this-worker
  (str (.pid (ProcessHandle/current)) "@" (.getHostName (java.net.InetAddress/getLocalHost))))

(defn orphaned?
  "A queued/running run whose worker process on this host no longer exists (crashed
  CLI, restarted server). Runs owned by other hosts are left alone."
  [{:keys [status worker]}]
  (and (jobs/pending? status)
       (let [[pid host] (some-> worker (str/split #"@" 2))]
         (and (= host (second (str/split this-worker #"@" 2)))
              (not= worker this-worker)
              (not (.isPresent (ProcessHandle/of (parse-long pid))))))))

(defn in-progress?
  "Whether a queued/running row can still finish by itself. `here?` says whether this process
  has its job: a row with our own worker id but no job here is from before a restart (in a
  container the process gets the same pid again)."
  [{:keys [status worker] :as row} here?]
  (and (jobs/pending? status)
       (or here? (not (or (= worker this-worker) (orphaned? row))))))

(defn claim-backtest!
  "Register a request for run `id`. Inserts a queued row if new; re-queues a failed
  or orphaned run; otherwise just counts the request. Returns {:row .. :enqueue? bool}."
  [ds {:keys [id spec data engine-version worker]}]
  (jdbc/with-transaction [tx ds]
    (let [existing (backtest tx id)
          ts (now)]
      (cond
        (nil? existing)
        (do (jdbc/execute! tx ["INSERT INTO backtests (id, status, strategy, symbols, source, interval, spec, data,
                                engine_version, created_at, last_requested_at, worker)
                                VALUES (?, 'queued', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                               id (:strategy spec) (json/write-value-as-string (:symbols spec))
                               (:source spec) (:interval spec) (json/write-value-as-string spec)
                               (json/write-value-as-string data) engine-version ts ts worker])
            {:row (backtest tx id) :enqueue? true})

        (or (= "failed" (:status existing)) (orphaned? existing))
        (do (jdbc/execute! tx ["UPDATE backtests SET status='queued', error=NULL, requests=requests+1,
                                last_requested_at=?, worker=? WHERE id=?" ts worker id])
            {:row (backtest tx id) :enqueue? true})

        :else
        (do (jdbc/execute! tx ["UPDATE backtests SET requests=requests+1, last_requested_at=? WHERE id=?" ts id])
            {:row (backtest tx id) :enqueue? false})))))

(defn screen [ds id]
  (when-let [row (jdbc/execute-one! ds ["SELECT * FROM screens WHERE id=?" id] opts)]
    (reduce (fn [r k] (update r k #(some-> % (json/read-value json/keyword-keys-object-mapper))))
            row [:symbols :spec :grid :result])))

(defn claim-screen!
  "Register a request for screen `id`, as claim-backtest! does: {:row .. :enqueue? bool}."
  [ds {:keys [id spec grid worker]}]
  (jdbc/with-transaction [tx ds]
    (let [existing (screen tx id)
          ts (now)]
      (cond
        (nil? existing)
        (do (jdbc/execute! tx ["INSERT INTO screens (id, strategy, symbols, source, interval, spec, grid, status,
                                worker, created_at, last_requested_at)
                                VALUES (?, ?, ?, ?, ?, ?, ?, 'queued', ?, ?, ?)"
                               id (:strategy spec) (json/write-value-as-string (:symbols spec)) (:source spec)
                               (:interval spec) (json/write-value-as-string spec)
                               (json/write-value-as-string grid) worker ts ts])
            {:row (screen tx id) :enqueue? true})

        (or (= "failed" (:status existing)) (orphaned? existing))
        (do (jdbc/execute! tx ["UPDATE screens SET status='queued', error=NULL, requests=requests+1,
                                last_requested_at=?, worker=? WHERE id=?" ts worker id])
            {:row (screen tx id) :enqueue? true})

        :else
        (do (jdbc/execute! tx ["UPDATE screens SET requests=requests+1, last_requested_at=? WHERE id=?" ts id])
            {:row existing :enqueue? false})))))

(defn screen-started! [ds id]
  (jdbc/execute! ds ["UPDATE screens SET status='running' WHERE id=?" id]))

(defn screen-finished! [ds id {:keys [status result error]}]
  (jdbc/execute! ds ["UPDATE screens SET status=?, result=?, error=?, finished_at=? WHERE id=?"
                     status (some-> result json/write-value-as-string) error (now) id]))

(defn backtest-started! [ds id]
  (jdbc/execute! ds ["UPDATE backtests SET status='running', started_at=? WHERE id=?" (now) id]))

(defn backtest-finished! [ds id {:keys [status metrics error result-bytes duration-ms]}]
  (jdbc/execute! ds ["UPDATE backtests SET status=?, metrics=?, error=?, result_bytes=?, duration_ms=?,
                      finished_at=? WHERE id=?"
                     status (some-> metrics json/write-value-as-string) error result-bytes duration-ms
                     (now) id]))
