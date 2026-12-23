(ns assetman.platform.screens-test
  (:require [assetman.platform.backtests :as bt]
            [assetman.platform.engine :as engine]
            [assetman.platform.lockbox :as lockbox]
            [assetman.platform.screens :as screens]
            [assetman.platform.stub-engine :as stub]
            [assetman.platform.sweeps :as sweeps]
            [assetman.platform.test-util :refer [seeded-system with-temp-dirs]]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each with-temp-dirs)

(def ^:private req {:strategy "ma_crossover" :symbols ["SPY"]})

(defn- bad-request [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo e
         (when (= :bad-request (:type (ex-data e))) (ex-message e)))))

(deftest a-screen-runs-the-grid-and-registers-no-trials
  (let [state (stub/new-state)
        sys (seeded-system state)
        request (assoc req :params {:slow 60} :grid {:fast [5 10]} :min_trades_per_year 3)
        s (screens/submit! sys request {:wait-ms 10000})
        spec (first (:screens @state))]
    (is (= "done" (:status s)))
    (is (= [1 1 {:fast [5]}] ((juxt :passed :failed :passing_grid) s)))
    (is (= [{:param "fast" :values [5 10]}] (:grid s)))
    (testing "the engine gets every setting's full params"
      (is (= [{"fast" 5} {"fast" 10}] (map :swept (:cells spec))))
      (is (= [[5 60] [10 60]] (map (fn [c] (map (:params c) ["fast" "slow"])) (:cells spec))))
      (is (= {"fast" [5 10]} (:grid spec)))
      (is (= 3 (:min_trades_per_year spec))))
    (testing "nothing is registered as a backtest, so a later sweep counts only its own cells"
      (is (empty? (bt/list-runs sys {})))
      (is (empty? (:calls @state)))
      (is (= 2 (get-in (sweeps/submit! sys (dissoc request :min_trades_per_year) {:wait-ms 10000})
                       [:best :selection :trials]))))
    (testing "the same request is the same screen; another rule isn't"
      (is (= (:id s) (:id (screens/submit! sys request {:wait-ms 10000}))))
      (is (= 1 (count (:screens @state))))
      (is (not= (:id s) (:id (screens/submit! sys (dissoc request :min_trades_per_year) {:wait-ms 10000})))))
    (is (= (:id s) (:id (screens/get-screen sys (:id s)))))
    (is (nil? (screens/get-screen sys "nope")))))

(deftest duplicates-are-screened-and-rejected-settings-are-harmless
  (let [state (stub/new-state)
        sys (seeded-system state)]
    (let [s (screens/submit! sys (assoc req :grid {:fast [5 200]}) {:wait-ms 10000})]
      (is (= [1 [{:fast 200}]] [(:skipped s) (map :params (:skipped_cells s))]))
      (is (every? (comp not-empty :error) (:skipped_cells s)) "each with the strategy's reason")
      (is (= s (assoc (screens/get-screen sys (:id s)) :requests (:requests s))) "and they're stored"))
    (is (= [{"fast" 5}] (map :swept (:cells (first (:screens @state))))))
    (is (= [{"fast" 200}] (:harmless (first (:screens @state)))) "the strategy rejects it: a sweep skips it")
    (is (= [0 []] ((juxt :skipped :skipped_cells)
                   (screens/submit! sys {:strategy "gated" :symbols ["SPY"] :grid {:use_x [false true] :x [1 2]}}
                                    {:wait-ms 10000})))
        "a duplicate is screened, not skipped")
    (let [{:keys [cells harmless]} (second (:screens @state))]
      (is (= 4 (count cells)) "x=2 repeats x=1 while use_x is off: it passes or fails with it")
      (is (= (:params (first cells)) (:params (second cells))))
      (is (empty? harmless)))))

(deftest a-screen-stops-before-the-lockbox
  (let [state (stub/new-state)
        sys (seeded-system state)]
    (lockbox/reserve! sys "2024-01-20" {})
    (screens/submit! sys (assoc req :grid {:fast [5]}) {:wait-ms 10000})
    (is (= "2024-01-20T00:00:00" (:end (first (:screens @state)))))
    (is (re-find #"inside the lockbox"
                 (bad-request #(screens/submit! sys (assoc req :grid {:fast [5]} :end "2024-01-25") {}))))))

(deftest screen-validation-and-failure
  (let [state (stub/new-state)
        sys (seeded-system state)]
    (is (re-find #"one ticker" (bad-request #(screens/submit! sys (assoc req :symbols ["SPY" "QQQ"] :grid {:fast [5]}) {}))))
    (is (re-find #"one ticker" (bad-request #(screens/submit! sys {:strategy "ma_crossover" :universe "u" :grid {:fast [5]}} {}))))
    (is (re-find #"at most 60" (bad-request #(screens/submit! sys (assoc req :grid {:fast (vec (range 1 62))}) {}))))
    (testing "a failed screen says why, and runs again when asked again"
      (swap! state assoc :fail? true)
      (let [s (screens/submit! sys (assoc req :grid {:fast [5]}) {:wait-ms 10000})]
        (is (= ["failed" "engine blew up"] ((juxt :status :error) s)))
        (swap! state assoc :fail? false)
        (is (= "done" (:status (screens/submit! sys (assoc req :grid {:fast [5]}) {:wait-ms 10000}))))))))

(deftest the-real-engine-screens
  (let [cell (fn [f] {:swept {"fast" f} :params {"fast" f "slow" 30}})
        r (engine/screen engine/default-engine
                         {:strategy "ma_crossover" :symbols ["SYN"] :offline true :interval "1d"
                          :grid {"fast" [5 10]} :cells [(cell 5) (cell 10)] :harmless []
                          :min_trades_per_year nil :histories {"noise" 2 "trend" 2 "dip" 2 "slow_dip" 2}})]
    (is (= 2 (+ (:passed r) (:failed r)) (count (:cells r))))
    (is (= #{:params :trades_per_year :noise_alpha :found :passed :failed} (set (keys (first (:cells r))))))
    (is (= {:fast 5} (:params (first (:cells r)))))
    (is (= 2.0 (get-in r [:rules :min_trades_per_year])))))
