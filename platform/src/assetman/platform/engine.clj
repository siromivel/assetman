(ns assetman.platform.engine
  "Bridge to the backtesting engine.

  The platform only talks to engines through the `Engine` protocol, whose single
  contract is `run-backtest`: a plain spec map in, a plain result map out. The
  default implementation embeds the Python/vectorbt engine via libpython-clj; an
  out-of-process (HTTP/Arrow) or Go/Rust engine can be swapped in later."
  (:require [clojure.walk :as walk]
            [libpython-clj2.python :as py]))

(defprotocol Engine
  (run-backtest [engine spec]
    "Run one backtest. `spec` keys: :strategy :symbols :start :end :params :offline.
    Returns {:spec .. :stats .. :equity {:index [..] :values [..]}}.")
  (strategies [engine] "Names of the strategies this engine can run."))

(defn- python-executable []
  (or (System/getenv "ASSETMAN_PYTHON")
      (throw (ex-info "ASSETMAN_PYTHON is not set; run via mise or export it" {}))))

(defonce ^:private init
  (delay (py/initialize! :python-executable (python-executable))
         (py/import-module "assetman.api")))

(defn- api [] @init)

(defn- ->clj
  "Python result -> Clojure data with keyword keys at the top levels.
  Stats keys like \"Total Return [%]\" stay strings since they aren't identifiers,
  and keep vectorbt's ordering (an array-map built in one go preserves it)."
  [x]
  (let [m     (py/->jvm x)
        stats (->> (py/call-attr (py/get-item x "stats") "items")
                   (mapcat (fn [kv] (py/->jvm kv)))
                   (apply array-map))]
    (-> (walk/keywordize-keys (dissoc m "stats"))
        (assoc :stats stats))))

(defrecord PythonEngine []
  Engine
  (run-backtest [_ spec]
    (->clj (py/call-attr (api) "run_backtest" (py/->python (walk/stringify-keys spec)))))
  (strategies [_]
    (vec (py/->jvm (py/call-attr (api) "list_strategies")))))

(def default-engine (->PythonEngine))
