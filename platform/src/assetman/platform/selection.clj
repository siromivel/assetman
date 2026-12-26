(ns assetman.platform.selection
  "Selection-bias statistics: how much a Sharpe ratio can be trusted given how many
  variants were tried on the same data.

  - Probabilistic Sharpe Ratio (PSR): probability that the true Sharpe exceeds a
    benchmark SR*, given sample length, skew and kurtosis of returns
    (Bailey & López de Prado, 2012).
  - Deflated Sharpe Ratio (DSR): PSR against the Sharpe you'd expect from the best of
    N unskilled trials, using the variance of Sharpe ratios across the trials
    actually run (Bailey & López de Prado, 2014). The formula takes the N trials for
    independent. A run's trials are mostly near-copies of each other, so N is the number
    of groups of trials that move together (:trial_groups, see groups.clj).

  Sharpe ratios here are per bar (not annualized), as the formulas require, and over what
  cash earned (the T-bill yield, see the engine's cash.py). A run's
  trials are the registry's finished runs of the same strategy on the same tickers,
  interval, source and dates: every parameter set or weighting you tried over that
  range, each counted once however often it was rerun (:trials). A report's :scope says what
  was counted; for runs :trials_any_range counts the variants over all dates (not
  used in the deflation), so trying many ranges stays visible.

  :all_strategies repeats the report with every strategy's variants on the same data
  as trials. Choosing the best of several strategies is a selection among all their
  variants, so when more than one strategy was tried, that's the deflation to trust.
  DSR tests the Sharpe against zero (cash), not against holding the asset: for that, see a
  run's alpha_t (its excess return over its benchmark exposure)."
  (:require [assetman.platform.catalog :as catalog]
            [assetman.platform.groups :as groups]))

(def ^:private euler-gamma 0.5772156649015329)

(defn normal-cdf
  "Standard normal CDF (Abramowitz & Stegun 7.1.26 erf; |error| < 1.5e-7)."
  ^double [^double x]
  (let [z (/ (Math/abs x) (Math/sqrt 2.0))
        t (/ 1.0 (+ 1.0 (* 0.3275911 z)))
        poly (* t (+ 0.254829592 (* t (+ -0.284496736 (* t (+ 1.421413741 (* t (+ -1.453152027 (* t 1.061405429)))))))))
        erf (- 1.0 (* poly (Math/exp (- (* z z)))))]
    (* 0.5 (+ 1.0 (if (neg? x) (- erf) erf)))))

(defn normal-inv
  "Inverse standard normal CDF (Acklam's rational approximation; rel. error < 1.2e-9)."
  ^double [^double p]
  (let [a [-3.969683028665376e+01 2.209460984245205e+02 -2.759285104469687e+02
           1.383577518672690e+02 -3.066479806614716e+01 2.506628277459239e+00]
        b [-5.447609879822406e+01 1.615858368580409e+02 -1.556989798598866e+02
           6.680131188771972e+01 -1.328068155288572e+01]
        c [-7.784894002430293e-03 -3.223964580411365e-01 -2.400758277161838e+00
           -2.549732539343734e+00 4.374664141464968e+00 2.938163982698783e+00]
        d [7.784695709041462e-03 3.224671290700398e-01 2.445134137142996e+00
           3.754408661907416e+00]
        horner (fn [cs x] (reduce #(+ (* %1 x) %2) 0.0 cs))
        lo 0.02425]
    (cond
      (<= p 0.0) Double/NEGATIVE_INFINITY
      (>= p 1.0) Double/POSITIVE_INFINITY
      (< p lo) (let [q (Math/sqrt (* -2 (Math/log p)))]
                 (/ (horner c q) (+ (* (horner d q) q) 1.0)))
      (> p (- 1 lo)) (let [q (Math/sqrt (* -2 (Math/log (- 1 p))))]
                       (- (/ (horner c q) (+ (* (horner d q) q) 1.0))))
      :else (let [q (- p 0.5) r (* q q)]
              (/ (* (horner a r) q) (+ (* (horner b r) r) 1.0))))))

(defn psr
  "P(true per-bar Sharpe > sr*) given an observed per-bar Sharpe `sr` over `n` bars
  with return skewness and (non-excess) kurtosis."
  [{:keys [sr n skew kurtosis]} sr*]
  (when (and sr n (> n 1))
    (let [skew (or skew 0.0) kurt (or kurtosis 3.0)
          denom (- 1.0 (* skew sr) (- (* (/ (- kurt 1.0) 4.0) sr sr)))]
      (when (pos? denom)
        (normal-cdf (/ (* (- sr sr*) (Math/sqrt (dec n))) (Math/sqrt denom)))))))

(defn expected-max-sharpe
  "Expected maximum per-bar Sharpe among `n` unskilled trials whose Sharpe ratios have
  variance `variance` (0 for a single trial)."
  [n variance]
  (if (or (< n 2) (not (pos? variance)))
    0.0
    (* (Math/sqrt variance)
       (+ (* (- 1 euler-gamma) (normal-inv (- 1.0 (/ 1.0 n))))
          (* euler-gamma (normal-inv (- 1.0 (/ 1.0 (* n Math/E)))))))))

(defn- variance [xs]
  (let [n (count xs)]
    (if (< n 2)
      0.0
      (let [m (/ (reduce + xs) n)]
        (/ (reduce + (map #(let [d (- % m)] (* d d)) xs)) (dec n))))))

(defn report
  "Selection-bias report for a run given its metrics and the per-bar Sharpe ratios of
  every trial in its family (including itself). `n-groups`: how many groups of similar
  trials those are, to deflate by; every trial counts without it."
  ([metrics trial-srs] (report metrics trial-srs nil))
  ([{:keys [sr_period n_obs skew kurtosis]} trial-srs n-groups]
   (when sr_period
     (let [srs (vec (keep identity trial-srs))
           n (max 1 (count srs))
           v (variance srs)
           sr0 (expected-max-sharpe (or n-groups n) v)
           obs {:sr sr_period :n n_obs :skew skew :kurtosis kurtosis}]
       (cond-> {:trials n
                :trial_sharpe_variance v
                :expected_max_sharpe sr0
                :psr (psr obs 0.0)
                :dsr (psr obs sr0)}
         n-groups (assoc :trial_groups n-groups))))))

(defn for-run
  "Selection report for a finished research run's registry row, over the variants
  tried on the same dates. Nil if its metrics predate the return moments, and for
  holdout evaluations and walk-forward test runs: their params were chosen without
  seeing their data, so there is nothing to deflate."
  [{catalog-ds :catalog :keys [data-dir]} {:keys [id spec metrics]}]
  (when (and (:sr_period metrics) (not (:holdout spec)) (not (:walk_forward spec)))
    (let [sr #(get-in % [:metrics :sr_period])
          ;; the run stands for its own spec, even when a newer rerun exists
          others #(remove (fn [r] (= spec (:spec r))) %)
          scope {:counted "backtests" :dates "same" :start (:start spec) :end (:end spec)}
          trials (fn [family]
                   (let [rows (filter sr (others family))]
                     (report metrics (cons (:sr_period metrics) (map sr rows))
                             (groups/of-runs data-dir (cons id (map :id rows))))))]
      (assoc (trials (catalog/backtest-family catalog-ds spec))
             :trials_any_range (count (keep sr (catalog/backtest-family-any-range catalog-ds spec)))
             :scope scope
             :all_strategies (assoc (trials (catalog/backtest-family-all-strategies catalog-ds spec))
                                    :scope (assoc scope :strategies "all"))))))

(defn for-walk-forward
  "Selection report for a finished walk-forward's stitched `metrics`: its trials are
  walk-forwards (not backtests), of the same strategy on the same tickers, interval
  and source over any dates. Each counts: over different dates they can't be grouped."
  [catalog-ds wf metrics]
  (let [trials #(report metrics (map (fn [w] (get-in w [:metrics :sr_period])) (catalog/walk-forward-family catalog-ds %)))]
    (some-> (trials wf)
            (assoc :scope {:counted "walk_forwards" :dates "any"}
                   :all_strategies (assoc (trials (assoc wf :strategy nil))
                                          :scope {:counted "walk_forwards" :dates "any" :strategies "all"})))))
