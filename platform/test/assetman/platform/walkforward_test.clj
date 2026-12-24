(ns assetman.platform.walkforward-test
  (:require [assetman.platform.backtests :as bt]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.lockbox :as lockbox]
            [assetman.platform.stub-engine :as stub]
            [assetman.platform.test-util :refer [seeded-system with-temp-dirs]]
            [assetman.platform.sweeps :as sweeps]
            [assetman.platform.walkforward :as wf]
            [clojure.test :refer [deftest is testing use-fixtures]])
  (:import (java.time LocalDate)))

(use-fixtures :each with-temp-dirs)

(defn- bad-request [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo e
         (when (= :bad-request (:type (ex-data e))) (ex-message e)))))

(defn- d [s] (LocalDate/parse s))

(deftest windows
  (is (= "P3Y" (str (wf/parse-period "3y"))))
  (is (= "P18M" (str (wf/parse-period " 18m"))))
  (is (= "P14D" (str (wf/parse-period "2w"))))
  (doseq [bad ["3" "y" "0d" "3x" nil]] (is (bad-request #(wf/parse-period bad)) (pr-str bad)))
  (testing "rolling: fixed train length, tests tile the rest, a final train-only fold"
    (is (= [{:train ["2020-01-01" "2022-01-01"] :test ["2022-01-01" "2023-01-01"]}
            {:train ["2021-01-01" "2023-01-01"] :test ["2023-01-01" "2024-01-01"]}
            {:train ["2022-01-01" "2024-01-01"] :test ["2024-01-01" "2024-06-01"]}
            {:train ["2022-06-01" "2024-06-01"] :test nil}]
           (wf/folds (d "2020-01-01") (d "2024-06-01") (wf/parse-period "2y") (wf/parse-period "1y") false))))
  (testing "anchored trains from the start; a sliver of a last test window is dropped"
    (is (= [{:train ["2020-01-01" "2022-01-01"] :test ["2022-01-01" "2023-01-01"]}
            {:train ["2020-01-01" "2023-01-20"] :test nil}]
           (wf/folds (d "2020-01-01") (d "2023-01-20") (wf/parse-period "2y") (wf/parse-period "1y") true))))
  (is (bad-request #(wf/folds (d "2020-01-01") (d "2021-01-01") (wf/parse-period "1y") (wf/parse-period "1m") false))))

(deftest stitching-chains-folds
  (let [{:keys [equity metrics]}
        (wf/stitch [{:equity {:index ["a" "b"] :values [10000.0 11000.0] :benchmark [10000.0 10500.0]}
                     :metrics {:periods_per_year 252.0 :trades 1}}
                    {:equity {:index ["c" "d"] :values [10000.0 9000.0] :benchmark [10000.0 10000.0]}
                     :metrics {:periods_per_year 252.0 :trades 2}}]
                   10000)]
    (is (= ["a" "b" "c" "d"] (:index equity)))
    (is (= [10000.0 11000.0 11000.0 9900.0] (:values equity)))
    (is (= [10000.0 10500.0 10500.0 10500.0] (:benchmark equity)))
    (is (< (Math/abs (- -1.0 (:total_return_pct metrics))) 1e-9))
    (is (< (Math/abs (- 5.0 (:benchmark_return_pct metrics))) 1e-9))
    (is (< (Math/abs (- 10.0 (:max_drawdown_pct metrics))) 1e-9))
    (is (= 3 (:trades metrics)))
    (is (= 4 (:n_obs metrics)))
    (is (= {:beta nil :alpha_pct nil :alpha_t nil} (select-keys metrics [:beta :alpha_pct :alpha_t]))
        "too few bars for a t-statistic")))

(defn- series
  "Deterministic returns (y) and benchmark returns (x), heteroskedastic noise; the engine's
  test_api builds the same."
  [n]
  (let [xs (mapv #(+ (* 0.01 (Math/sin (* 0.7 %))) (* 0.004 (Math/cos (+ (* 1.3 %) 0.5)))) (range n))
        ys (mapv (fn [t x] (+ 0.0003 (* 0.6 x) (* 0.005 (Math/sin (* 2.1 t)) (+ 1 (* 0.5 (Math/sin (* 0.05 t)))))))
                 (range n) xs)]
    [ys xs]))

(defn- rel-close? [want got tol] (< (Math/abs (- (double want) (double got))) (* tol (Math/abs (double want)))))

(deftest alpha-against-the-benchmark-matches-statsmodels
  ;; statsmodels OLS(y, add_constant(x)).fit(cov_type="HAC", cov_kwds={"maxlags": 3 or 5,
  ;; "use_correction": False}) for these series; the engine's test_api checks the same numbers
  (doseq [[n beta alpha-pct alpha-t] [[40 0.5927157374777745 7.804177027348729 0.8203674124882043]
                                      [500 0.6016722923377951 7.503785889308603 32.8415787798484]]]
    (let [[ys xs] (series n)
          r (wf/vs-benchmark ys xs 252.0)]
      (is (rel-close? beta (:beta r) 1e-9) n)
      (is (rel-close? alpha-pct (:alpha_pct r) 1e-9) n)
      (is (rel-close? alpha-t (:alpha_t r) 1e-9) n)))
  (testing "stitched walk-forwards carry it, from the curve's and the benchmark's returns"
    (let [[ys xs] (series 500)
          curve #(vec (rest (reductions (fn [v r] (* v (+ 1.0 r))) 10000.0 %)))
          {:keys [metrics]} (wf/stitch [{:equity {:index (mapv str (range 500)) :values (curve ys) :benchmark (curve xs)}
                                         :metrics {:periods_per_year 252.0}}]
                                       10000)]
      (is (rel-close? 32.8415787798484 (:alpha_t metrics) 1e-6))
      (is (rel-close? 0.6016722923377951 (:beta metrics) 1e-6))))
  (testing "a series against itself has no t-statistic, only rounding"
    (let [[_ xs] (series 500)
          r (wf/vs-benchmark (mapv #(- (/ (* 3.7 (+ 1.0 %)) 3.7) 1.0) xs) xs 252.0)]
      (is (rel-close? 1.0 (:beta r) 1e-9))
      (is (nil? (:alpha_t r)))))
  (testing "a flat benchmark has no beta"
    (is (nil? (:beta (wf/vs-benchmark (first (series 100)) (repeat 100 0.0) 252.0))))))

(deftest stitched-vol-target-benchmark-and-closed-trades
  (let [[ys xs] (series 500)
        curve #(vec (rest (reductions (fn [v r] (* v (+ 1.0 r))) 10000.0 %)))
        fold (fn [from to statuses]
               {:equity {:index (mapv str (range from to))
                         :values (curve (subvec ys from to))
                         :benchmark (curve (repeat (- to from) 0.001))
                         :benchmark_vol_target (curve (subvec xs from to))}
                :metrics {:periods_per_year 252.0 :trades (count statuses)}
                :trades (mapv #(hash-map :status %) statuses)})
        folds [(fold 0 200 ["Closed" "Open"]) (fold 200 500 ["Open"])]
        {:keys [equity metrics]} (wf/stitch folds 10000)]
    (testing "chained over the folds, the same numbers as the whole series"
      (is (= 500 (count (:benchmark_vol_target equity))))
      (is (rel-close? 32.8415787798484 (:alpha_t_vol_target metrics) 1e-6))
      (is (rel-close? 7.503785889308603 (:alpha_pct_vol_target metrics) 1e-6))
      (is (rel-close? 0.6016722923377951 (:beta_vol_target metrics) 1e-6))
      (is (number? (:sharpe_vol_target metrics))))
    (testing "a position held across folds isn't an exit"
      (is (= 3 (:trades metrics)))
      (is (= 1 (:closed_trades metrics))))
    (testing "a fold from an engine without the benchmark: no number, rather than one for the rest"
      (let [{:keys [equity metrics]} (wf/stitch (update-in folds [0 :equity] dissoc :benchmark_vol_target) 10000)]
        (is (= [nil nil nil nil] (map metrics [:beta_vol_target :alpha_pct_vol_target :alpha_t_vol_target
                                               :sharpe_vol_target])))
        (is (nil? (:benchmark_vol_target equity)))
        (is (number? (:sharpe metrics)))))))

(deftest stitched-ratios-are-over-what-cash-earned
  (let [[ys xs] (series 500)
        curve (fn [rets] (vec (rest (reductions (fn [v r] (* v (+ 1.0 r))) 10000.0 rets))))
        rf 0.0002
        with-cash (fn [rets] (map #(- (* (+ 1.0 %) (+ 1.0 rf)) 1.0) rets))
        fold (fn [from to invested]
               {:equity {:index (mapv str (range from to))
                         :values (curve (with-cash (subvec ys from to)))
                         :benchmark (curve (with-cash (subvec xs from to)))
                         :benchmark_vol_target (curve (with-cash (subvec xs from to)))
                         :cash (curve (repeat (- to from) rf))}
                :metrics {:periods_per_year 252.0 :invested_pct invested}})
        folds [(fold 0 200 10.0) (fold 200 500 60.0)]
        {:keys [equity metrics]} (wf/stitch folds 10000)
        plain (:metrics (wf/stitch [{:equity {:index (:index equity) :values (curve ys) :benchmark (curve xs)}
                                     :metrics {:periods_per_year 252.0}}]
                                   10000))]
    (testing "the numbers of the returns over cash"
      (doseq [k [:sharpe :sortino :sr_period :alpha_t :alpha_pct :beta]]
        (is (rel-close? (k plain) (k metrics) 1e-6) k))
      (is (rel-close? 32.8415787798484 (:alpha_t_vol_target metrics) 1e-6)))
    (testing "returns are in money, interest included"
      (is (> (:total_return_pct metrics) (:total_return_pct plain)))
      (is (rel-close? (* 100 (- (Math/pow (+ 1 rf) 252) 1)) (:risk_free_pct metrics) 1e-9))
      (is (rel-close? 40.0 (:invested_pct metrics) 1e-9) "weighted by the folds' bars")
      (is (= 500 (count (:cash equity)))))
    (testing "all in cash: no ratio at all, not one made of rounding"
      (let [c (curve (repeat 300 rf))
            idle {:equity {:index (mapv str (range 300)) :values c :benchmark c :cash c}
                  :metrics {:periods_per_year 252.0}}
            m (:metrics (wf/stitch [idle idle] 10000))]
        (is (= [nil nil nil] (map m [:sharpe :sortino :alpha_t])))
        (is (rel-close? (:risk_free_pct m) (:annual_return_pct m) 1e-9))))
    (testing "one fold without the curve: none counts its interest as risk-free"
      (let [m (:metrics (wf/stitch (update-in folds [0 :equity] dissoc :cash) 10000))]
        (is (nil? (:risk_free_pct m)))
        (is (> (:sharpe m) (:sharpe metrics)))))))

(deftest stitched-sortino-counts-folds-without-trades
  ;; the second fold never traded, so its own Sortino is nil: the stitched one still
  ;; counts its flat days. 7.3833 is vectorbt's sortino_ratio for these five returns
  ;; (0, 2%, -0.98%, 0, 0) at 252 periods a year.
  (let [{:keys [metrics]}
        (wf/stitch [{:equity {:index ["a" "b" "c"] :values [10000.0 10200.0 10100.0]}
                     :metrics {:periods_per_year 252.0 :trades 2 :sortino 4.0}}
                    {:equity {:index ["d" "e"] :values [10000.0 10000.0]}
                     :metrics {:periods_per_year 252.0 :trades 0 :sortino nil}}]
                   10000)]
    (is (< (Math/abs (- 7.38326756930832 (:sortino metrics))) 1e-9))
    (testing "no losing bar: nil, not infinity"
      (is (nil? (:sortino (:metrics (wf/stitch [{:equity {:index ["a" "b"] :values [10000.0 10100.0]}
                                                 :metrics {:periods_per_year 252.0}}]
                                               10000))))))))

(def ^:private req {:strategy "ma_crossover" :symbols ["SPY"] :grid {:fast [5 10]} :train "10d" :test "5d"})

(deftest walk-forward-end-to-end
  (let [state (stub/new-state)
        sys (seeded-system state)
        r (wf/submit! sys req {:wait-ms 20000})]
    (is (= "done" (:status r)) (pr-str (:error r)))
    (is (= {:train "10d" :test "5d" :anchored false :select_by "sharpe"
            :start "2024-01-01" :end "2024-01-31" :grid [{:param "fast" :values [5 10]}]}
           (:config r)))
    (is (= [["2024-01-11" "2024-01-16"] ["2024-01-16" "2024-01-21"] ["2024-01-21" "2024-01-26"]
            ["2024-01-26" "2024-01-31"] nil]
           (map :test (:folds r))))
    (testing "every fold picked params on its train window and ran them on its test window"
      (doseq [f (butlast (:folds r))]
        (is (= "done" (:sweep_status f) (:test_status f)))
        (is (contains? #{5 10} (get-in f [:pick :params :fast])))
        (let [t (bt/get-run sys (:test_run f))]
          (is (true? (get-in t [:spec :walk_forward])))
          (is (= (str (first (:test f)) "T00:00:00") (get-in t [:spec :start])))
          (is (= (get-in f [:pick :params :fast]) (get-in t [:spec :params :fast]))))))
    (testing "the final fold is the current pick, with no test"
      (is (some? (:pick (last (:folds r)))))
      (is (nil? (:test_run (last (:folds r))))))
    (testing "folds are counted by outcome"
      (is (= {:folds 5 :test_folds 4 :positive 4 :negative 0 :flat 0 :no_trade 0 :no_pick 0 :unfinished 0}
             (:fold_counts r))))
    (testing "stitched out-of-sample result"
      (is (= 4 (count (get-in r [:equity :values]))) "stub runs have one bar each")
      (is (number? (get-in r [:metrics :total_return_pct])))
      (is (= 4 (get-in r [:metrics :n_obs])))
      (is (contains? r :selection) "nil here: flat stub curves have no Sharpe to deflate"))
    (testing "test runs aren't variants and have no selection report; train cells count on their own window only"
      (let [family {:strategy "ma_crossover" :symbols ["SPY"] :interval "1d" :source "yahoo"}]
        (is (= 10 (count (catalog/backtest-family-any-range (:catalog sys) family))))
        (doseq [{[t0 t1] :train :keys [test_run pick]} (:folds r)]
          (is (= 2 (count (catalog/backtest-family (:catalog sys) (assoc family
                                                                         :start (str t0 "T00:00:00")
                                                                         :end (str t1 "T00:00:00"))))))
          (is (= 2 (get-in (bt/get-run sys (:run pick)) [:selection :trials])))
          (when test_run
            (let [t (bt/get-run sys test_run)]
              (is (contains? t :selection))
              (is (nil? (:selection t))))))))
    (testing "resubmitting returns the same analysis without new runs"
      (let [n (count (:calls @state))]
        (is (= (:id r) (:id (wf/submit! sys req {:wait-ms 20000}))))
        (is (= n (count (:calls @state))))))
    (is (= [(:id r)] (map :id (wf/list-walk-forwards sys {}))))))

(deftest a-walk-forwards-metrics-are-computed-when-read
  ;; Walk-forwards that finished before Sortino was stitched (2026-12-16) stored metrics
  ;; without it; reading one recomputes them from its test runs, as the curve already was.
  (let [sys (seeded-system)
        r (wf/submit! sys req {:wait-ms 20000})
        _ (catalog/update-walk-forward! (:catalog sys) (:id r) {:metrics {:sharpe 99.0}})
        again (wf/get-walk-forward sys (:id r))]
    (is (= "done" (:status again)))
    (is (= (:metrics r) (:metrics again)) "the stored metrics aren't what's returned")
    (is (contains? (:metrics again) :sortino))
    (testing "a resubmit returns the same analysis, with the same metrics"
      (is (= (:metrics r) (:metrics (wf/submit! sys req {:wait-ms 20000})))))
    (testing "listings keep the stored metrics"
      (is (= {:sharpe 99.0} (:metrics (first (wf/list-walk-forwards sys {}))))))))

(deftest a-repeated-walk-forward-is-one-trial
  (let [state (stub/new-state)
        sys (seeded-system state)
        family #(catalog/walk-forward-family (:catalog sys) {:strategy "ma_crossover" :symbols ["SPY"]
                                                             :interval "1d" :source "yahoo"})
        a (wf/submit! sys req {:wait-ms 20000})]
    (swap! state assoc :version "v2")
    (let [b (wf/submit! sys req {:wait-ms 20000})]
      (is (not= (:id a) (:id b)) "a new engine, so a new analysis")
      (is (= [(:id b)] (map :id (family))) "the newest stands for both"))
    (wf/submit! sys (assoc req :grid {:fast [5 15]}) {:wait-ms 20000})
    (is (= 2 (count (family))) "another grid is another trial")))

(deftest walk-forwards-leave-full-range-sweeps-alone
  (let [sys (seeded-system)
        sweep {:strategy "ma_crossover" :symbols ["SPY"] :grid {:fast [5 10 15]}
               :start "2024-01-01" :end "2024-01-31"}
        sw (sweeps/submit! sys sweep {:wait-ms 20000})
        stats #(dissoc (:selection (:best %)) :trials_any_range)]
    (is (= 3 (get-in sw [:best :selection :trials])))
    (is (= "done" (:status (wf/submit! sys (assoc req :start "2024-01-01" :end "2024-01-31") {:wait-ms 20000}))))
    (let [again (sweeps/get-sweep sys (:id sw))]
      (is (= (stats sw) (stats again)) "same trials and dsr")
      (is (= 13 (get-in again [:best :selection :trials_any_range])) "3 cells + 5 train windows of 2"))))

(deftest fold-outcomes-add-up
  (let [fold (fn [ret trades] {:test ["a" "b"] :pick {:run "x"} :test_status "done"
                               :test_metrics {:total_return_pct ret :trades trades}})
        over (fn [ret yield] (-> (fold ret 1) (update :test_metrics assoc :annual_return_pct ret :risk_free_pct yield)))
        folds (concat (repeat 8 (fold 1.5 2)) (repeat 3 (fold -0.5 1))
                      [(over 4.0 1.0) (over 4.0 5.0)] ; the second made less than cash did
                      [(fold 0.0 0)
                       (fold 0.0 2)
                       {:test ["a" "b"] :pick nil}
                       {:test ["a" "b"]}
                       {:test ["a" "b"] :pick {:run "x"} :test_status "failed"}
                       {:test nil :pick {:run "x"}}])
        counts (wf/fold-counts folds)]
    (is (= {:folds 19 :test_folds 18 :positive 9 :negative 4 :flat 1 :no_trade 1 :no_pick 1 :unfinished 2} counts))
    (is (= (:test_folds counts) (reduce + (vals (dissoc counts :folds :test_folds)))))))

(deftest systems-do-not-share-drivers
  (let [latch (promise)
        a (seeded-system (doto (stub/new-state) (swap! assoc :latch latch)))
        b (seeded-system)]
    (try
      (let [wf-a (wf/submit! a req {})
            wf-b (wf/submit! b req {:wait-ms 10000})]
        (is (= (:id wf-a) (:id wf-b)))
        (is (= "done" (:status wf-b)) "runs although the other system's identical analysis is in flight"))
      (finally (deliver latch true)))
    (is (= "done" (:status (wf/submit! a req {:wait-ms 20000}))))))

(deftest walk-forward-respects-the-lockbox-and-validates
  (let [sys (seeded-system)]
    (lockbox/reserve! sys "2024-01-21" {})
    (let [r (wf/submit! sys req {:wait-ms 20000})]
      (is (= "2024-01-21" (get-in r [:config :end])))
      (is (= ["2024-01-16" "2024-01-21"] (:test (last (butlast (:folds r))))))
      (is (= "research" (get-in (bt/get-run sys (get-in (last (:folds r)) [:pick :run])) [:holdout :period]))
          "the current pick is a research run, ready to evaluate on the holdout"))
    (is (re-find #"too short" (bad-request #(wf/submit! sys (assoc req :train "1y") {}))))
    (is (re-find #"select_by" (bad-request #(wf/submit! sys (assoc req :select_by "luck") {}))))
    (is (re-find #"invalid window" (bad-request #(wf/submit! sys (assoc req :test "soon") {}))))
    (is (re-find #"fast=150: fast too large" (bad-request #(wf/submit! sys (assoc req :grid {:fast [150 200]}) {}))))))
