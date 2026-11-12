(ns assetman.platform.universes
  "Point-in-time universes: named sets of tickers with the dates each was a member.

  Backtesting a strategy on today's members of an index (or on tickers that are known
  to have done well) is survivorship/selection bias: the past didn't know which
  names would survive. A universe records membership as it was, so a backtest can
  only hold a ticker while it was actually a member, and includes the names that
  later dropped out.

  Members: [{:symbol \"AAPL\" :from \"1990-01-01\" :to nil}, ...]; `to` is exclusive
  and nil means still a member. A ticker may appear several times (left and rejoined).
  Prefix a source to mix feeds (binance:BTCUSDT)."
  (:require [assetman.platform.bars :as bars]
            [assetman.platform.catalog :as catalog]
            [clojure.string :as str])
  (:import (java.time.format DateTimeFormatter)))

(defn- bad-request [msg data] (ex-info msg (assoc data :type :bad-request)))

(def ^:private iso (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss"))

(defn canonical-ticker
  "Upper-case the ticker, lower-case any source prefix."
  [s]
  (let [[a b] (str/split (str/trim (str s)) #":" 2)]
    (if b (str (str/lower-case (str/trim a)) ":" (str/upper-case (str/trim b))) (str/upper-case a))))

(defn- canonical-date [x what]
  (when-not (or (nil? x) (and (string? x) (str/blank? x)))
    (try (.format iso (bars/utc (bars/parse-instant x)))
         (catch Exception _
           (throw (bad-request (str "invalid " what " date " (pr-str x)) {:value x}))))))

(defn normalize-members
  "Validate and canonicalize members; sorted by symbol then start."
  [members]
  (when (empty? members) (throw (bad-request "a universe needs at least one member" {})))
  (->> members
       (map (fn [m]
              (let [sym (canonical-ticker (or (:symbol m) (get m "symbol")))
                    from (canonical-date (or (:from m) (get m "from")) "from")
                    to (canonical-date (or (:to m) (get m "to")) "to")]
                (when (or (str/blank? sym) (str/ends-with? sym ":"))
                  (throw (bad-request (str "member without a ticker: " (pr-str m)) {})))
                (when (and from to (not (neg? (compare from to))))
                  (throw (bad-request (str sym ": from must be before to") {:member m})))
                {:symbol sym :from from :to to})))
       (sort-by (juxt :symbol #(or (:from %) "")))
       vec))

(defn parse-csv
  "symbol,from,to rows (header optional; from/to may be blank)."
  [text]
  (let [rows (->> (str/split-lines (str text))
                  (map str/trim)
                  (remove #(or (str/blank? %) (str/starts-with? % "#")))
                  (map #(mapv str/trim (str/split % #"," -1))))
        rows (if (= "symbol" (some-> rows first first str/lower-case)) (rest rows) rows)]
    (for [[sym from to] rows]
      {:symbol sym :from (not-empty from) :to (not-empty to)})))

(defn put!
  [{:keys [catalog]} {:keys [name description members]}]
  (when-not (and (string? name) (re-matches #"[A-Za-z0-9._-]{1,64}" name))
    (throw (bad-request "universe name must be 1-64 characters of letters, digits, . _ -" {:name name})))
  (catalog/put-universe! catalog {:name name :description description
                                  :members (normalize-members members)}))

(defn get-universe [{:keys [catalog]} name] (catalog/universe catalog name))

(defn list-universes [{:keys [catalog]}]
  (mapv #(-> % (dissoc :members)
             (assoc :tickers (count (distinct (map :symbol (:members %))))
                    :current (count (distinct (map :symbol (remove :to (:members %)))))))
        (catalog/universes catalog)))

(defn delete! [{:keys [catalog]} name] (catalog/delete-universe! catalog name))

(defn membership
  "{ticker [[from to] ...]} for a universe's members, in canonical order."
  [members]
  (into (sorted-map)
        (for [[sym ms] (group-by :symbol members)]
          [sym (vec (sort-by #(or (first %) "") (map (juxt :from :to) ms)))])))
