(ns assetman.platform.groups
  "How many different things a family of trials tried. Forty settings of one idea earn nearly
  the same returns, so luck didn't get forty chances with them: selection.clj deflates by the
  groups counted here, not by the trials.

  Trials start as a group each. The two groups whose trials' per-bar returns (over cash)
  correlate most, on average over their pairs, are merged, for as long as that average is at
  least `min-correlation` (average-linkage clustering).

  A trial that can't be compared is a group of its own, the strict choice: its result is gone,
  it never moved, or it covers other bars than most (its data was revised in between).

  min-correlation was picked on made-up price histories without an edge, before looking at what
  it does to any strategy that was really tried. Don't tune it on a result you'd like to pass."
  (:require [assetman.platform.results :as results])
  (:import (java.lang.ref SoftReference)
           (java.util.concurrent ConcurrentHashMap)))

(set! *warn-on-reflection* true)

(def ^:const min-correlation 0.6)

(defn unit-returns
  "An equity curve's per-bar returns over cash, centred and scaled to length 1, so that two
  curves' dot product is their correlation. nil for a curve that never moved. A missing point
  counts as flat; without a :cash curve (an engine from before it) cash earned nothing."
  ^floats [{:keys [values cash]}]
  (let [n (count values)
        worth (double-array n)
        rets (double-array (max 0 (dec n)))]
    (dotimes [i n]
      (let [v (nth values i) c (nth cash i nil)]
        (aset worth i (double (cond v (/ (double v) (double (or c 1.0)))
                                    (pos? i) (aget worth (dec i))
                                    :else Double/NaN)))))
    (dotimes [i (alength rets)]
      (let [a (aget worth i) b (aget worth (inc i))]
        (aset rets i (if (and (pos? a) (Double/isFinite b)) (- (/ b a) 1.0) 0.0))))
    (when (pos? (alength rets))
      (let [mean (/ (areduce rets i s 0.0 (+ s (aget rets i))) (alength rets))
            size (Math/sqrt (areduce rets i s 0.0 (let [d (- (aget rets i) mean)] (+ s (* d d)))))]
        (when (> size 1e-9)
          (let [out (float-array (alength rets))]
            (dotimes [i (alength out)] (aset out i (float (/ (- (aget rets i) mean) size))))
            out))))))

(defn- correlation ^double [^floats a ^floats b]
  (let [n (alength a)]
    (loop [i 0 s 0.0]
      (if (< i n) (recur (inc i) (+ s (* (aget a i) (aget b i)))) s))))

(defn- correlations
  "The symmetric matrix of the trials' correlations."
  ^objects [units]
  (let [units (vec units) n (count units)
        m (object-array (repeatedly n #(double-array n)))]
    ;; each task writes its own row; the other half is filled in after
    (dorun (pmap (fn [i] (let [^doubles row (aget m i) a (units i)]
                           (doseq [j (range (inc i) n)] (aset row (int j) (correlation a (units j))))))
                 (range n)))
    (dotimes [i n]
      (dotimes [j i] (aset ^doubles (aget m i) j (aget ^doubles (aget m j) i))))
    m))

(defn- closest
  "[i j correlation] of the two groups that correlate most, nil with fewer than two left."
  [^objects m ^longs sizes]
  (let [n (alength sizes)]
    (loop [i 0 bi -1 bj -1 best Double/NEGATIVE_INFINITY]
      (if (= i n)
        (when-not (neg? bi) [bi bj best])
        (if (zero? (aget sizes i))
          (recur (inc i) bi bj best)
          (let [^doubles row (aget m i)
                j (long (loop [j (inc i) at -1 c best]
                          (if (= j n) at
                              (if (and (pos? (aget sizes j)) (> (aget row j) c))
                                (recur (inc j) j (aget row j))
                                (recur (inc j) at c)))))]
            (if (neg? j) (recur (inc i) bi bj best) (recur (inc i) i j (aget row j)))))))))

(defn count-groups
  "The number of groups among trials given as unit-returns of the same bars."
  [units]
  (let [m (correlations units)
        n (alength m)
        sizes (long-array n 1)]
    (loop [groups n]
      (let [[i j c] (closest m sizes)]
        (if (and i (>= (double c) min-correlation))
          (let [i (int i) j (int j) a (aget sizes i) b (aget sizes j)
                ^doubles ri (aget m i) ^doubles rj (aget m j)]
            ;; the merged group's average over pairs, from the two groups' own averages
            (dotimes [k n]
              (let [v (/ (+ (* a (aget ri k)) (* b (aget rj k))) (+ a b))]
                (aset ri k v)
                (aset ^doubles (aget m k) i v)))
            (aset sizes i (+ a b))
            (aset sizes j 0)
            (recur (dec groups)))
          groups)))))

;; ── from the registry's runs ─────────────────────────────────────────────────

;; Run ids are content hashes, so what's kept for one never goes stale. By [data-dir id], as two
;; systems can have the same id. The JVM drops the curves when it runs short of memory.
(defonce ^:private curves (ConcurrentHashMap.))
(defonce ^:private counts (atom {}))
(def ^:private max-counts 500)

(defn- curve
  "{:bars (a hash of the run's timestamps) :unit unit-returns} of a stored run; :unit is nil if
  there's nothing to compare."
  [data-dir id]
  (let [k [data-dir id] ^SoftReference kept (.get ^ConcurrentHashMap curves k)]
    (or (some-> kept .get)
        (let [{:keys [index] :as equity} (:equity (results/read-result data-dir id))
              c {:bars (hash index) :unit (unit-returns equity)}]
          (.put ^ConcurrentHashMap curves k (SoftReference. c))
          c))))

(defn- count-runs [data-dir ids]
  (let [comparable (filter :unit (doall (pmap #(curve data-dir %) ids)))
        same-bars (when (seq comparable) (val (apply max-key (comp count val) (group-by :bars comparable))))]
    (+ (count-groups (map :unit same-bars))
       (- (count ids) (count same-bars)))))

(defn of-runs
  "The number of groups among finished runs, by id."
  [data-dir ids]
  (let [ids (set ids) k [data-dir ids]]
    (or (get @counts k)
        (let [n (count-runs data-dir ids)]
          (swap! counts #(assoc (if (< (count %) max-counts) % {}) k n))
          n))))
