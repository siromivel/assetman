(ns assetman.platform.groups-test
  (:require [assetman.platform.backtests :as bt]
            [assetman.platform.groups :as groups]
            [assetman.platform.selection :as selection]
            [assetman.platform.stub-engine :as stub]
            [assetman.platform.test-util :refer [fixture seeded-system with-temp-dirs]]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each with-temp-dirs)

(defn- curve
  "An equity curve from per-bar returns."
  [rets]
  (vec (reductions (fn [v r] (* v (+ 1.0 r))) 10000.0 rets)))

(defn- noise [seed n]
  (let [r (java.util.Random. seed)] (vec (repeatedly n #(* 0.01 (.nextGaussian r))))))

(defn- groups-of [& rets] (groups/count-groups (map #(groups/unit-returns {:values (curve %)}) rets)))

(deftest similar-trials-share-a-group
  (let [a (noise 1 500) b (noise 2 500)
        near (fn [xs seed] (mapv #(+ %1 (* 0.3 %2)) xs (noise seed 500)))]
    (is (= 1 (groups-of a)))
    (is (= 1 (groups-of a (near a 3) (mapv #(* 0.5 %) a))) "the size of the bet doesn't matter")
    (is (= 2 (groups-of a b)))
    (is (= 2 (groups-of a (near a 3) b (near b 4) (near a 5))))
    (is (= 2 (groups-of a (mapv - a))) "opposites aren't copies")))

(deftest groups-match-scipy
  ;; average linkage cut at a distance of 0.4 (1 - correlation), by scipy.cluster.hierarchy
  (doseq [{:strs [curves groups]} (fixture "trial_groups.json")]
    (is (= groups (groups/count-groups (map #(groups/unit-returns {:values %}) curves))))))

(deftest returns-are-over-cash
  (let [cash (curve (repeat 20 0.001))]
    (is (nil? (groups/unit-returns {:values (curve (repeat 20 0.0))})) "never moved")
    (is (nil? (groups/unit-returns {:values cash :cash cash})) "only earned interest")
    (is (nil? (groups/unit-returns {:values [10000.0]})))
    (is (nil? (groups/unit-returns nil)))
    (testing "a missing point is flat"
      (is (= (seq (groups/unit-returns {:values [100.0 100.0 101.0 99.0]}))
             (seq (groups/unit-returns {:values [100.0 nil 101.0 99.0]})))))))

(defn- grouped-system
  "A system whose runs with fast under 50 earn nearly the same, and the others each their own."
  []
  (let [state (stub/new-state)]
    (swap! state assoc :equity
           (fn [{:keys [params start]}]
             (let [fast (get params "fast")
                   rets (if (< fast 50) (mapv #(+ %1 (* 0.1 %2)) (noise 1 300) (noise fast 300)) (noise fast 300))]
               {:index (mapv #(str start "+" %) (range 301)) :values (curve rets)})))
    [(seeded-system state) state]))

(defn- submit! [sys m]
  (bt/submit! sys (merge {:strategy "ma_crossover" :symbols ["SPY"]} m) {:wait-ms 5000}))

(deftest deflated-by-groups
  (let [[sys] (grouped-system)
        ids (mapv #(:id (submit! sys {:params {:fast %}})) [10 11 12 13 60 70])
        s (:selection (bt/get-run sys (first ids)))]
    (is (= 6 (:trials s)))
    (is (= 3 (:trial_groups s)))
    (is (= 6 (get-in s [:all_strategies :trials])))
    (is (= 3 (get-in s [:all_strategies :trial_groups])))
    (testing "fewer groups than trials: less luck to allow for, but still some"
      (is (< (:dsr s) (:psr s)))
      (is (= (:expected_max_sharpe s)
             (selection/expected-max-sharpe 3 (:trial_sharpe_variance s)))))
    (testing "a new trial is counted at once"
      (submit! sys {:params {:fast 80}})
      (is (= [7 4] ((juxt :trials :trial_groups) (:selection (bt/get-run sys (first ids)))))))))

(deftest what-cant-be-compared-is-its-own-group
  (let [[{:keys [data-dir] :as sys} state] (grouped-system)
        ids (mapv #(:id (submit! sys {:params {:fast %}})) [10 11 12])]
    (testing "a result that's gone"
      (is (= 1 (groups/of-runs data-dir ids)))
      (is (= 2 (groups/of-runs data-dir (conj ids "00missing")))))
    (testing "other bars than most have"
      (let [equity (:equity @state)]
        (swap! state assoc :equity #(update (equity %) :index (fn [ix] (assoc ix 0 "revised"))))
        (submit! sys {:params {:fast 13}})
        (is (= [4 2] ((juxt :trials :trial_groups) (:selection (bt/get-run sys (first ids))))))))))
