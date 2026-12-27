(ns assetman.platform.mcp-test
  (:require [assetman.platform.api :as api]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.mcp :as mcp]
            [assetman.platform.stub-engine :as stub]
            [assetman.platform.test-util :refer [add-dead-letters! seeded-system with-temp-dirs]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [jsonista.core :as json]
            [ring.mock.request :as mock])
  (:import (java.io BufferedReader StringReader StringWriter)
           (java.util.concurrent ExecutorService)))

(use-fixtures :each with-temp-dirs)

(defn- rpc [sys id method params]
  (mcp/handle sys {:jsonrpc "2.0" :id id :method method :params params}))

(defn- call-tool [sys tool args]
  (:result (rpc sys 1 "tools/call" {:name tool :arguments args})))

(deftest protocol
  (let [sys (seeded-system)]
    (testing "initialize negotiates the version"
      (is (= "2025-06-18" (get-in (rpc sys 1 "initialize" {:protocolVersion "2025-06-18"}) [:result :protocolVersion])))
      (is (= (first mcp/protocol-versions)
             (get-in (rpc sys 1 "initialize" {:protocolVersion "1999-01-01"}) [:result :protocolVersion]))))
    (testing "the version names the build"
      (is (re-matches #"0\.1\.0\+([0-9a-f]{7,12}(-dirty)?|unknown)"
                      (get-in (rpc sys 1 "initialize" {}) [:result :serverInfo :version]))))
    (is (nil? (mcp/handle sys {:jsonrpc "2.0" :method "notifications/initialized"})))
    (is (= {} (:result (rpc sys 2 "ping" nil))))
    (is (= -32601 (get-in (rpc sys 3 "nope" nil) [:error :code])))
    (is (= -32602 (get-in (rpc sys 4 "tools/call" {:name "nope"}) [:error :code])))
    (testing "tool input schemas are JSON Schema objects"
      (let [tools (get-in (rpc sys 5 "tools/list" {}) [:result :tools])]
        (is (every? #(= "object" (get-in % [:inputSchema :type])) tools))
        (is (some #{"run_backtest"} (map :name tools)))
        (is (= ["strategy"] (map name (get-in (some #(when (= "run_backtest" (:name %)) %) tools)
                                    [:inputSchema :required]))))
        (is (not-any? :handler tools))))))

(deftest tools
  (let [sys (seeded-system)
        run (call-tool sys "run_backtest" {:strategy "ma_crossover" :symbol "SPY" :params {:fast 10}})
        id (get-in run [:structuredContent :id])]
    (is (false? (:isError run)))
    (is (= "done" (get-in run [:structuredContent :status])))
    (is (= 12.5 (get-in run [:structuredContent :result :metrics :total_return_pct])))
    (is (nil? (get-in run [:structuredContent :result :equity])))
    (is (= (get-in run [:structuredContent]) (json/read-value (get-in run [:content 0 :text])
                                                              json/keyword-keys-object-mapper)))
    (testing "get_backtest with extras"
      (let [r (:structuredContent (call-tool sys "get_backtest" {:id id :equity_points 50 :trades 5}))]
        (is (= [10000.0] (get-in r [:result :equity :values])))
        (is (= [] (get-in r [:result :trades])))))
    (is (= 1 (count (get-in (call-tool sys "list_backtests" {:symbol "SPY"}) [:structuredContent :runs]))))
    (is (= #{"SPY" "QQQ"} (set (map :symbol (get-in (call-tool sys "list_series" {}) [:structuredContent :series])))))
    (testing "domain errors are tool errors, not protocol errors"
      (let [r (call-tool sys "run_backtest" {:strategy "ma_crossover" :symbol "SPY" :params {:bogus 1}})]
        (is (true? (:isError r)))
        (is (str/includes? (get-in r [:content 0 :text]) "unknown params"))))))

(deftest listing-backtests
  (let [sys (seeded-system)
        run #(call-tool sys "run_backtest" (merge {:strategy "ma_crossover" :symbol "SPY"} %))
        page #(:structuredContent (call-tool sys "list_backtests" %))]
    (doseq [f [1 2 3 4 5]] (run {:params {:fast f} :start "2024-01-01" :end "2024-01-20"}))
    (run {:params {:fast 1}})
    (run {:params {:fast 1} :offline true})
    (testing "pages cover every run once, even when one is requested again in between"
      (let [p1 (page {:limit 3})
            _ (run {:params {:fast 1} :start "2024-01-01" :end "2024-01-20"})
            p2 (page {:limit 3 :cursor (:next_cursor p1)})
            p3 (page {:limit 3 :cursor (:next_cursor p2)})
            ids (mapcat #(map :id (:runs %)) [p1 p2 p3])]
        (is (= [3 3 1] (map (comp count :runs) [p1 p2 p3])))
        (is (nil? (:next_cursor p3)))
        (is (= 7 (count (distinct ids))))))
    (testing "an exactly full last page has no next cursor"
      (is (nil? (:next_cursor (page {:limit 7})))))
    (testing "date filters match the stored dates"
      (is (= 5 (count (:runs (page {:start "2024-01-01" :end "2024-01-20T00:00:00Z"})))))
      (is (= 2 (count (:runs (page {:start "none" :end "none"})))))
      (is (empty? (:runs (page {:start "2024-01-02"})))))
    (testing "rows carry what tells runs apart"
      (let [rows (:runs (page {:end "2024-01-20"}))]
        (is (= #{1 2 3 4 5} (set (map #(get-in % [:params :fast]) rows))))
        (is (= [["2024-01-01T00:00:00" "2024-01-20T00:00:00" false false false]]
               (distinct (map (juxt :start :end :walk_forward :holdout :offline) rows))))
        (is (= [true] (distinct (map :offline (take 1 (:runs (page {})))))))))
    (testing "bad cursors and dates are tool errors"
      (doseq [bad [{:cursor "nope"} {:cursor "a~"} {:start "someday"}]]
        (is (true? (:isError (call-tool sys "list_backtests" bad))) (pr-str bad))))))

(deftest stdio-transport
  (let [sys (seeded-system)
        in (str (json/write-value-as-string {:jsonrpc "2.0" :id 1 :method "initialize"
                                             :params {:protocolVersion "2025-11-25"}}) "\n"
                (json/write-value-as-string {:jsonrpc "2.0" :method "notifications/initialized"}) "\n"
                "{not json\n"
                (json/write-value-as-string {:jsonrpc "2.0" :id 2 :method "tools/list"}) "\n")
        out (StringWriter.)]
    (mcp/serve-stdio! sys (BufferedReader. (StringReader. in)) out)
    (let [msgs (map #(json/read-value % json/keyword-keys-object-mapper) (str/split-lines (str out)))]
      (is (= 3 (count msgs)))
      (is (= #{1 2 nil} (set (map :id msgs))))
      (is (some #(= -32700 (get-in % [:error :code])) msgs)))))

(deftest http-transport
  (let [app (api/handler (seeded-system))
        post (fn [msg] (app (mock/json-body (mock/request :post "/mcp") msg)))
        r (post {:jsonrpc "2.0" :id 7 :method "tools/list"})]
    (is (= 200 (:status r)))
    (is (= 7 (:id (json/read-value (slurp (:body r)) json/keyword-keys-object-mapper))))
    (is (= 202 (:status (post {:jsonrpc "2.0" :method "notifications/initialized"}))))
    (is (= 405 (:status (app (mock/request :get "/mcp")))))
    (is (= 403 (:status (app (-> (mock/json-body (mock/request :post "/mcp") {:jsonrpc "2.0" :id 1 :method "ping"})
                                 (mock/header "origin" "https://evil.example"))))))))

(deftest sweep-and-holdout-tools
  (let [sys (seeded-system)
        sw (:structuredContent (call-tool sys "run_sweep" {:strategy "ma_crossover" :symbols ["SPY"]
                                                           :grid {:fast [5 10]}}))]
    (is (= 2 (count (:cells sw))))
    (is (= (:id sw) (get-in (call-tool sys "get_sweep" {:id (:id sw)}) [:structuredContent :id])))
    (is (= {:lockbox nil :evaluations 0} (:structuredContent (call-tool sys "get_lockbox" {}))))
    (testing "no lockbox, nothing to evaluate on"
      (let [r (call-tool sys "evaluate_holdout" {:id (get-in sw [:best :run])})]
        (is (true? (:isError r)))
        (is (str/includes? (get-in r [:content 0 :text]) "no lockbox"))))))

(deftest screen-tools
  (let [sys (seeded-system)
        s (:structuredContent (call-tool sys "run_screen" {:strategy "ma_crossover" :symbol "SPY"
                                                           :grid {:fast [5 10]}}))]
    (is (= ["done" 1 {:fast [5]}] ((juxt :status :passed :passing_grid) s)))
    (is (= s (:structuredContent (call-tool sys "get_screen" {:id (:id s)}))))
    (is (true? (:isError (call-tool sys "get_screen" {:id "nope"}))))
    (is (true? (:isError (call-tool sys "run_screen" {:strategy "ma_crossover" :symbols ["SPY" "QQQ"]
                                                      :grid {:fast [5]}}))))))

(deftest walk-forward-tools
  (let [sys (seeded-system)
        r (:structuredContent (call-tool sys "run_walk_forward" {:strategy "ma_crossover" :symbols ["SPY"]
                                                                 :grid {:fast [5 10]} :train "10d" :test "5d"}))]
    (is (= "done" (:status r)))
    (is (nil? (:equity r)) "equity only on request")
    (is (= 4 (count (get-in (call-tool sys "get_walk_forward" {:id (:id r) :equity_points 100})
                            [:structuredContent :equity :values]))))))

;; what a promise or future gives, or ::waiting while there's nothing yet
(defn- within [ms ref] (deref ref ms ::waiting))

(deftest polling-unfinished-runs
  (doseq [[run-tool get-tool args] [["run_backtest" "get_backtest" {}]
                                    ["run_sweep" "get_sweep" {:grid {:fast [5 10]}}]
                                    ["run_screen" "get_screen" {:grid {:fast [5 10]}}]
                                    ["run_walk_forward" "get_walk_forward" {:grid {:fast [5 10]} :train "10d" :test "5d"}]]]
    (testing run-tool
      (let [state (stub/new-state)
            {:keys [^ExecutorService executor] :as sys} (seeded-system state)
            gate (promise)
            run #(call-tool sys run-tool (merge {:strategy "ma_crossover" :symbol "SPY" :wait_seconds %} args))
            poll #(call-tool sys get-tool (merge {:id %1} %2))]
        (try
          (.submit executor ^Callable (fn [] @gate)) ; hold the worker, so nothing finishes yet
          (let [{:keys [id status poll_tool]} (:structuredContent (run 0))
                unfinished? #(and (false? (:isError %)) (= status (get-in % [:structuredContent :status])))]
            (is (#{"queued" "running"} status))
            (is (= get-tool poll_tool))
            (is (unfinished? (poll id {})) "doesn't wait by default")
            (let [t0 (System/nanoTime)]
              (is (unfinished? (poll id {:wait_seconds 1})) "the current status at the deadline, not an error")
              (is (<= 1000 (quot (- (System/nanoTime) t0) 1000000))))
            (let [waiting (future (poll id {:wait_seconds 600}))]
              (is (= ::waiting (within 500 waiting)))
              (deliver gate true)
              (is (= [id "done"] ((juxt :id :status) (:structuredContent (within 30000 waiting))))))
            (let [calls (count (:calls @state))
                  again (:structuredContent (run 60))]
              (is (= [id "done"] ((juxt :id :status) again)))
              (is (not (contains? again :poll_tool)) "a finished result is unchanged")
              (is (= "done" (get-in (within 30000 (future (poll id {:wait_seconds 600}))) [:structuredContent :status])))
              (is (= calls (count (:calls @state))))))
          (finally (deliver gate true)))))))

(deftest waiting-for-runs-this-process-does-not-have
  (let [state (stub/new-state)
        {:keys [catalog] :as sys} (seeded-system state)
        [pid host] (str/split catalog/this-worker #"@" 2)
        spec {:strategy "ma_crossover" :symbols ["SPY"] :source "yahoo" :interval "1d" :params {}}
        claim! #(catalog/claim-backtest! catalog {:id %1 :spec spec :data {} :engine-version "v1" :worker %2})
        poll #(future (call-tool sys %1 {:id %2 :wait_seconds 600}))]
    (testing "an unknown id is an error at once"
      (doseq [tool ["get_backtest" "get_sweep" "get_screen" "get_walk_forward"]]
        (is (true? (:isError (within 10000 (poll tool "nope")))) tool)))
    (testing "a run that a restart left unfinished is returned as it is: nothing will finish it"
      (claim! "dead" (str "999999999@" host))
      (claim! "same-pid" catalog/this-worker)
      (doseq [id ["dead" "same-pid"]]
        (is (= "queued" (get-in (within 10000 (poll "get_backtest" id)) [:structuredContent :status])) id)))
    (testing "so is an interrupted walk-forward"
      (catalog/put-walk-forward! catalog {:id "wf" :spec spec :config {} :folds [] :worker (str "999999999@" host)})
      (is (= "interrupted" (get-in (within 10000 (poll "get_walk_forward" "wf")) [:structuredContent :status]))))
    (testing "a run in another process is waited for"
      (claim! "elsewhere" (str pid "@another-" host))
      (let [waiting (poll "get_backtest" "elsewhere")]
        (is (= ::waiting (within 500 waiting)))
        (catalog/backtest-finished! catalog "elsewhere" {:status "failed" :error "boom" :duration-ms 1})
        (is (= "failed" (get-in (within 30000 waiting) [:structuredContent :status])))))
    (is (empty? (:calls @state)) "waiting starts nothing")))

(deftest dead-letter-tools
  (let [sys (seeded-system)
        _ (add-dead-letters! sys {:source "binance" :symbol "EEM" :interval "1d"} 2)]
    (is (true? (:isError (call-tool sys "discard_dead_letters" {}))) "needs ids or a filter")
    (is (= {:discarded 2} (:structuredContent (call-tool sys "discard_dead_letters" {:symbol "EEM"}))))
    (is (empty? (get-in (call-tool sys "list_dead_letters" {}) [:structuredContent :dead_letters])))))

(deftest argument-validation
  ;; The mistakes the market-research agent made in its first runs (feedback items #2, #3).
  (let [sys (seeded-system)
        err #(get-in % [:structuredContent :error])]
    (testing "grid sent as a JSON-encoded string is rejected with a hint, not a ClassCastException"
      (let [r (call-tool sys "run_sweep" {:strategy "ma_crossover" :symbol "SPY"
                                          :grid "{\"fast\": [5, 10], \"slow\": [50]}"})]
        (is (true? (:isError r)))
        (is (str/includes? (err r) "invalid arguments for run_sweep"))
        (is (str/includes? (err r) "grid was sent as a string containing JSON"))
        (is (not (str/includes? (err r) "ClassCastException")))))
    (testing "strategy params at the top level are unknown arguments, not silently ignored"
      (let [r (call-tool sys "run_backtest" {:strategy "ma_crossover" :symbol "SPY" :fast 5 :slow 100})]
        (is (true? (:isError r)))
        (is (str/includes? (err r) "Unknown argument(s): fast, slow"))
        (is (str/includes? (err r) "go inside `params`"))))
    (testing "tools without parameters ignore made-up arguments (nothing can be lost)"
      (is (false? (:isError (call-tool sys "get_lockbox" {:symbols "[\"SPY\"]"}))))
      (is (false? (:isError (call-tool sys "list_strategies" {:name "ma_crossover"})))))
    (testing "numbers sent as strings are coerced"
      (let [r (call-tool sys "run_backtest" {:strategy "ma_crossover" :symbol "SPY"
                                             :params {:fast 10} :wait_seconds "30"})]
        (is (false? (:isError r)))
        (is (= "done" (get-in r [:structuredContent :status])))))
    (testing "grid is advertised as a plain object (no anyOf for the gateway to rewrite)"
      (let [tools (get-in (rpc sys 9 "tools/list" {}) [:result :tools])]
        (doseq [tool ["run_sweep" "run_walk_forward"]
                :let [grid (get-in (some #(when (= tool (:name %)) %) tools) [:inputSchema :properties :grid])]]
          (is (= "object" (:type grid)) tool)
          (is (not (contains? grid :anyOf)) tool))))
    (testing "the list form of grid is still accepted"
      (is (false? (:isError (call-tool sys "run_sweep" {:strategy "ma_crossover" :symbol "SPY" :wait_seconds 60
                                                         :grid [{:param "fast" :values [5 10]}]})))))
    (testing "a well-formed sweep still runs"
      (let [r (call-tool sys "run_sweep" {:strategy "ma_crossover" :symbol "SPY"
                                          :grid {:fast [5 10] :slow [50]} :wait_seconds 60})]
        (is (false? (:isError r)) (str (err r)))
        (is (= ["SPY"] (get-in r [:structuredContent :spec :symbols])) "symbol works as shorthand, as in run_backtest")))))
