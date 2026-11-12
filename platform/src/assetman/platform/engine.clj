(ns assetman.platform.engine
  "Bridge to the backtesting engine.

  The platform only talks to engines through the `Engine` protocol: plain data in,
  plain data out. The default implementation embeds the Python/vectorbt engine via
  libpython-clj; an out-of-process (HTTP/Arrow) or Go/Rust engine can be swapped in."
  (:require [clojure.walk :as walk]
            [libpython-clj2.python :as py]))

(defprotocol Engine
  (run-backtest [engine spec]
    "Run one backtest. `spec` keys: :strategy :symbols :source :interval :start :end
    :params :offline :data_dir. Returns {:spec :metrics :stats [{:name :value}]
    :equity {:index :values :benchmark} :trades [...]}.")
  (strategies [engine]
    "[{:name :doc :params [{:name :type :default}]}]")
  (code-version [engine]
    "Opaque string that changes whenever results could change for the same inputs."))

(defn- python-executable []
  (or (System/getenv "ASSETMAN_PYTHON")
      (throw (ex-info "ASSETMAN_PYTHON is not set; run via mise or export it" {}))))

(defonce ^:private init
  (delay (py/initialize! :python-executable (python-executable))
         (py/import-module "assetman.api")))

(defn- call [f & args]
  (walk/keywordize-keys (py/->jvm (apply py/call-attr @init f (map py/->python args)))))

(defrecord PythonEngine []
  Engine
  (run-backtest [_ spec] (call "run_backtest" (walk/stringify-keys spec)))
  (strategies [_] (call "describe_strategies"))
  (code-version [_] (call "code_version")))

(def default-engine (->PythonEngine))

(defn redirect-python-stdout!
  "Point Python's sys.stdout at stderr (for the MCP stdio transport, where stdout
  must carry only protocol messages). Initializes the embedded interpreter."
  []
  @init
  (py/run-simple-string "import sys\nsys.stdout = sys.stderr\n"))
