(ns assetman.platform.store
  "Parquet bar store. Layout (the engine reads the same paths, see engine data.py):

    <data-dir>/bars/<source>/<interval>/<encoded symbol>/<year>.parquet

  Columns: source, symbol, interval, ts (TIMESTAMP, UTC), open, high, low, close,
  adj_close, volume, ingested_at. Rows are unique per ts within a series; on
  overlap the most recently ingested row wins. Each year file is rewritten via a
  temp file + atomic rename, so readers never see a partial file."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs])
  (:import (java.io File)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files StandardCopyOption)
           (java.time LocalDateTime)
           (java.time.format DateTimeFormatter)
           (java.util UUID)
           (java.util.concurrent ConcurrentHashMap)))

(defn encode-segment
  "Path-safe symbol: keeps [A-Za-z0-9._-], percent-encodes UTF-8 bytes of the rest.
  A symbol of only dots (\".\", \"..\") is fully encoded so it can't name the
  current or parent directory. Must match engine/src/assetman/data.py:encode_segment."
  [^String s]
  (if (re-matches #"\.+" s)
    (str/join (repeat (count s) "%2E"))
    (apply str (for [b (.getBytes s StandardCharsets/UTF_8)
                     :let [c (char (bit-and b 0xff))]]
                 (if (or (<= (int \a) (int c) (int \z)) (<= (int \A) (int c) (int \Z))
                         (<= (int \0) (int c) (int \9)) (#{\. \_ \-} c))
                   c
                   (format "%%%02X" (bit-and b 0xff)))))))

(defn series-dir ^File [data-dir {:keys [source interval symbol]}]
  (io/file data-dir "bars" source interval (encode-segment symbol)))

(defn- sql-str [x] (str "'" (str/replace (str x) "'" "''") "'"))

(def ^:private ts-fmt (DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss"))

(defn- write-csv! [^File f rows]
  (with-open [w (io/writer f)]
    (doseq [{:keys [^LocalDateTime ts open high low close adj-close volume]} rows]
      (.write w (str (.format ts-fmt ts) "," open "," high "," low "," close ","
                     (if (some? adj-close) adj-close "") "," volume "\n")))))

(defonce ^:private locks (ConcurrentHashMap.))
(defn- lock-for [^File dir] (.computeIfAbsent locks (.getCanonicalPath dir) (fn [_] (Object.))))

(defn- with-file-lock
  "Run f holding an OS lock on <data-dir>/locks/<source>/<interval>/<symbol>.lock,
  so writers in other processes (a CLI ingest while the server refreshes) don't
  overwrite each other's year files. Callers also hold the in-process lock: one
  JVM can't take the same file lock twice."
  [data-dir {:keys [source interval symbol]} f]
  (let [lock-file (io/file data-dir "locks" source interval (str (encode-segment symbol) ".lock"))]
    (.mkdirs (.getParentFile lock-file))
    (with-open [ch (java.nio.channels.FileChannel/open
                    (.toPath lock-file)
                    (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/CREATE
                                                          java.nio.file.StandardOpenOption/WRITE]))]
      (let [l (.lock ch)]
        (try (f) (finally (.release l)))))))

(defn write-bars!
  "Merge `bars` into the series' year files. Returns number of input bars."
  [data-dir {:keys [source symbol interval] :as series} bars]
  (if (empty? bars)
    0
    (let [dir (series-dir data-dir series)
          tmp-dir (io/file data-dir "tmp")
          csv (io/file tmp-dir (str (UUID/randomUUID) ".csv"))
          lock (lock-for dir)]
      (.mkdirs dir)
      (.mkdirs tmp-dir)
      (locking lock
        (with-file-lock data-dir series (fn [] (try
          (write-csv! csv bars)
          (with-open [con (jdbc/get-connection "jdbc:duckdb:")]
            (jdbc/execute! con [(str "CREATE TEMP TABLE new_bars AS SELECT "
                                     (sql-str source) " AS source, "
                                     (sql-str symbol) " AS symbol, "
                                     (sql-str interval) " AS interval, "
                                     "ts, open, high, low, close, adj_close, volume, "
                                     "now()::TIMESTAMP AS ingested_at "
                                     "FROM read_csv(" (sql-str (.getPath csv)) ", header=false, "
                                     "columns={'ts':'TIMESTAMP','open':'DOUBLE','high':'DOUBLE',"
                                     "'low':'DOUBLE','close':'DOUBLE','adj_close':'DOUBLE',"
                                     "'volume':'DOUBLE'})")])
            (doseq [year (distinct (map #(.getYear ^LocalDateTime (:ts %)) bars))]
              (let [target (io/file dir (str year ".parquet"))
                    tmp (io/file dir (str "." year ".parquet." (UUID/randomUUID)))
                    existing (when (.exists target)
                               (str "SELECT * FROM read_parquet(" (sql-str (.getPath target)) ") UNION ALL BY NAME "))]
                (jdbc/execute! con [(str "COPY (SELECT * FROM (" existing
                                         "SELECT * FROM new_bars WHERE year(ts) = " year ") "
                                         "QUALIFY row_number() OVER (PARTITION BY ts ORDER BY ingested_at DESC) = 1 "
                                         "ORDER BY ts) TO " (sql-str (.getPath tmp))
                                         " (FORMAT parquet, COMPRESSION zstd)")])
                (Files/move (.toPath tmp) (.toPath target)
                            (into-array [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING])))))
          (finally (.delete csv))))))
      (count bars))))

(defn- parquet-files [data-dir series]
  (let [dir (series-dir data-dir series)]
    (when (.isDirectory dir)
      (seq (filter #(str/ends-with? (.getName ^File %) ".parquet")
                   (remove #(str/starts-with? (.getName ^File %) ".") (.listFiles dir)))))))

(defn series-stats
  "{:first_ts :last_ts :rows} for a stored series (ISO strings), or nil if none."
  [data-dir series]
  (let [files (parquet-files data-dir series)]
    (when files
      (with-open [con (jdbc/get-connection "jdbc:duckdb:")]
        (let [paths (str "[" (str/join "," (map #(sql-str (.getPath ^File %)) files)) "]")
              row (jdbc/execute-one! con [(str "SELECT strftime(min(ts), '%Y-%m-%dT%H:%M:%S') AS first_ts, "
                                               "strftime(max(ts), '%Y-%m-%dT%H:%M:%S') AS last_ts, "
                                               "count(*) AS n FROM read_parquet(" paths ")")])]
          {:first_ts (:first_ts row) :last_ts (:last_ts row) :rows (:n row)})))))

(defn fingerprint
  "Content fingerprint of the bars in [start, end) (ISO LocalDateTime strings or nil):
  {:rows :first_ts :last_ts :hash}, or nil when there are no rows. Order-independent
  hash over every column the engine reads, so any revision changes it."
  [data-dir series start end]
  (when-let [files (parquet-files data-dir series)]
    (with-open [con (jdbc/get-connection "jdbc:duckdb:")]
      (let [paths (str "[" (str/join "," (map #(sql-str (.getPath ^File %)) files)) "]")
            where (str/join " AND " (cond-> ["TRUE"]
                                      start (conj (str "ts >= " (sql-str start) "::TIMESTAMP"))
                                      end (conj (str "ts < " (sql-str end) "::TIMESTAMP"))))
            row (jdbc/execute-one!
                 con [(str "SELECT count(*) AS n, strftime(min(ts), '%Y-%m-%dT%H:%M:%S') AS first_ts, "
                           "strftime(max(ts), '%Y-%m-%dT%H:%M:%S') AS last_ts, "
                           "sum(hash(ts, open, high, low, close, adj_close, volume))::VARCHAR AS h "
                           "FROM read_parquet(" paths ") WHERE " where)]
                 {:builder-fn rs/as-unqualified-maps})]
        (when (pos? (:n row))
          {:rows (:n row) :first_ts (:first_ts row) :last_ts (:last_ts row) :hash (:h row)})))))

(defn week-agreement
  "Do a series' weekly bars hold the weeks they're dated? Each should close where the
  last daily bar of its Monday-to-Sunday week does. {:weeks n :matching m} over the
  weekly bars in [first-ts, last-ts] (nil: open) whose week the daily series covers;
  nil when either series isn't stored."
  [data-dir weekly daily first-ts last-ts]
  (let [paths (fn [series] (when-let [fs (parquet-files data-dir series)]
                             (str "read_parquet([" (str/join "," (map #(sql-str (.getPath ^File %)) fs)) "])")))
        w (paths weekly)
        d (paths daily)]
    (when (and w d)
      (with-open [con (jdbc/get-connection "jdbc:duckdb:")]
        (let [row (jdbc/execute-one!
                   con [(str "WITH d AS (SELECT date_trunc('week', ts)::TIMESTAMP AS wk, arg_max(close, ts) AS c "
                             "FROM " d " GROUP BY 1), "
                             ;; the daily series' last week may still be missing days
                             "span AS (SELECT min(wk) AS lo, max(wk) AS hi FROM d) "
                             "SELECT count(*) AS n, count(*) FILTER (abs(w.close / d.c - 1) <= 0.001) AS m "
                             "FROM " w " w CROSS JOIN span LEFT JOIN d ON d.wk = w.ts "
                             "WHERE w.ts > lo AND w.ts < hi"
                             (when first-ts (str " AND w.ts >= " (sql-str first-ts) "::TIMESTAMP"))
                             (when last-ts (str " AND w.ts <= " (sql-str last-ts) "::TIMESTAMP")))]
                   {:builder-fn rs/as-unqualified-maps})]
          {:weeks (:n row) :matching (:m row)})))))

(defn read-bars
  "Read a stored series back as canonical bars (mainly for tests and the REPL)."
  [data-dir series]
  (let [dir (series-dir data-dir series)]
    (if-not (.isDirectory dir)
      []
      (with-open [con (jdbc/get-connection "jdbc:duckdb:")]
        (mapv (fn [r] {:ts (LocalDateTime/parse (:ts r)) :open (:open r) :high (:high r) :low (:low r)
                       :close (:close r) :adj-close (:adj_close r) :volume (:volume r)})
              (jdbc/execute! con [(str "SELECT strftime(ts, '%Y-%m-%dT%H:%M:%S') AS ts, open, high, low, close, "
                                       "adj_close, volume FROM read_parquet("
                                       (sql-str (str (.getPath dir) "/*.parquet")) ") ORDER BY ts")]
                             {:builder-fn rs/as-unqualified-maps}))))))
