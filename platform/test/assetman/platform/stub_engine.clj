(ns assetman.platform.stub-engine
  "Deterministic in-JVM Engine for registry/API tests: counts calls, can fail on demand."
  (:require [assetman.platform.engine :as engine]
            [clojure.string :as str]))

(def strategies
  [{:name "ma_crossover" :kind "signal" :doc "stub"
    :params [{:name "fast" :type "integer" :default 20 :min 1}
             {:name "slow" :type "integer" :default 50}
             {:name "fees" :type "number" :default 0.001}
             {:name "execution" :type "string" :default "next_open" :choices ["next_open" "close"]}]}
   {:name "rotation" :kind "allocation" :doc "stub allocation strategy"
    :params [{:name "top_n" :type "integer" :default 2 :min 1}]}
   {:name "gated" :kind "signal" :doc "stub: x only matters when use_x is on"
    :params [{:name "use_x" :type "boolean" :default false}
             {:name "x" :type "integer" :default 5}]}])

(defn- stub-canonical
  "Like a strategy's canonical_params: `gated` ignores x unless use_x is on."
  [{:keys [strategy params]}]
  (if (and (= strategy "gated") (not (get params "use_x")) (not= 5 (get params "x")))
    {:x 5}
    {}))

(defn stub-plan
  "Like the engine's plan: one base series per ticker, from the requested start."
  [{:keys [symbols source interval start end] :as spec}]
  (when (some-> (get-in spec [:params "fast"]) (> 100))
    (throw (ex-info "fast too large" {:type :engine-error :python-type "ValueError"})))
  {:series (vec (for [t symbols
                      :let [[a b] (str/split t #":" 2)]]
                  {:alias "base" :ticker t :source (if b a source) :symbol (or b a) :interval interval
                   :first (or start "1900-01-01T00:00:00")
                   :last (some-> end java.time.LocalDateTime/parse (.minusSeconds 1) str)
                   :missing false}))
   :canonical_params (stub-canonical spec)})

(defn stub
  "state atom keys: :calls (vector of specs), :version, :fail? , :latch (promise to block on),
  :trades (every run's trade count, default 3), :equity (fn of the spec, a run's equity curve),
  :weekly (runs also read each ticker's weekly bars)"
  [state]
  (reify engine/Engine
    (run-backtest [_ spec]
      (swap! state update :calls conj spec)
      (some-> (:latch @state) deref)
      (when (:fail? @state) (throw (ex-info "engine blew up" {})))
      {:spec spec
       :metrics {:total_return_pct 12.5 :sharpe 1.1 :trades (:trades @state 3)
                 ;; vary the per-bar Sharpe with params so trial variance is non-zero
                 :sr_period (+ 0.05 (* 0.001 (or (get-in spec [:params "fast"]) 0)))
                 :skew 0.0 :kurtosis 3.0 :n_obs 1000}
       :bias {:lookahead {:passed true :checkpoints ["a" "b" "c" "d"]}
              :warmup [] :coverage []
              :survivorship {:point_in_time_universe (boolean (:membership spec))
                             :excluded_missing_data []
                             :note (when-not (:membership spec) "hand-picked")}}
       :stats [{:name "Start" :value "2024-01-01"} {:name "Total Return [%]" :value 12.5}]
       :equity (if-let [f (:equity @state)] (f spec) {:index ["2024-01-01T00:00:00"] :values [10000.0]})
       :trades []})
    (strategies [_] strategies)
    (screen [_ spec]
      (swap! state update :screens (fnil conj []) spec)
      (when (:fail? @state) (throw (ex-info "engine blew up" {})))
      ;; settings with fast under 10 pass
      (let [cells (for [{:keys [swept]} (:cells spec)]
                    {:params swept :passed (< (get swept "fast" 0) 10) :failed []})]
        {:passed (count (filter :passed cells)) :failed (count (remove :passed cells))
         :passing_grid {"fast" (vec (keep #(when (:passed %) (get-in % [:params "fast"])) cells))}
         :cells (vec cells)}))
    (plan [_ spec]
      (let [{:keys [series] :as p} (stub-plan spec)]
        (cond-> p
          (:weekly @state) (assoc :series (into series (map #(assoc % :alias "trend" :interval "1wk") series))))))
    (code-version [_] (:version @state "v1"))))

(defn new-state [] (atom {:calls [] :version "v1"}))
