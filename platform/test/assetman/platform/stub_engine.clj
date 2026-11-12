(ns assetman.platform.stub-engine
  "Deterministic in-JVM Engine for registry/API tests: counts calls, can fail on demand."
  (:require [assetman.platform.engine :as engine]))

(def strategies
  [{:name "ma_crossover" :doc "stub"
    :params [{:name "fast" :type "integer" :default 20}
             {:name "slow" :type "integer" :default 50}
             {:name "fees" :type "number" :default 0.001}
             {:name "execution" :type "string" :default "next_open" :choices ["next_open" "close"]}]}])

(defn stub
  "state atom keys: :calls (vector of specs), :version, :fail? , :latch (promise to block on)"
  [state]
  (reify engine/Engine
    (run-backtest [_ spec]
      (swap! state update :calls conj spec)
      (some-> (:latch @state) deref)
      (when (:fail? @state) (throw (ex-info "engine blew up" {})))
      {:spec spec
       :metrics {:total_return_pct 12.5 :sharpe 1.1 :trades 3}
       :stats [{:name "Start" :value "2024-01-01"} {:name "Total Return [%]" :value 12.5}]
       :equity {:index ["2024-01-01T00:00:00"] :values [10000.0]}
       :trades []})
    (strategies [_] strategies)
    (code-version [_] (:version @state "v1"))))

(defn new-state [] (atom {:calls [] :version "v1"}))
