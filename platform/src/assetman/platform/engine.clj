(ns assetman.platform.engine
  "Bridge to the backtesting engine.

  The platform only talks to engines through the `Engine` protocol: plain data in,
  plain data out. The default implementation embeds the Python/vectorbt engine via
  libpython-clj; an out-of-process (HTTP/Arrow) or Go/Rust engine can be swapped in."
  (:require [clojure.string :as str]
            [clojure.walk :as walk]
            [libpython-clj2.python :as py]))

(defprotocol Engine
  (run-backtest [engine spec]
    "Run one backtest. `spec` keys: :strategy :symbols :source :interval :start :end
    :params :offline :data_dir. Returns {:spec :metrics :stats [{:name :value}]
    :equity {:index :values :benchmark :benchmark_vol_target :cash} :trades [...]}.")
  (strategies [engine]
    "[{:name :kind :doc :params [{:name :type :default :doc? :min? :max? :choices?}]}]")
  (plan [engine spec]
    "The exact bars a run of `spec` reads: {:series [{:alias :ticker :source :symbol
    :interval :first :last :bars :warmup_needed :warmup_available :missing}]}.
    Throws ex-info {:type :engine-error} for invalid specs.")
  (screen [engine spec]
    "Run a grid's settings on synthetic histories made from one ticker's bars. `spec`: a
    backtest spec without :params, plus :grid {param [values]}, :cells [{:swept :params}],
    :harmless [swept] and :min_trades_per_year. Returns {:passed :failed :passing_grid :years
    :cells [{:params :trades_per_year :noise_alpha :found :passed :failed}] :rules}.")
  (code-version [engine]
    "Opaque string that changes whenever results could change for the same inputs."))

(defn- python-executable []
  (or (System/getenv "ASSETMAN_PYTHON")
      (throw (ex-info "ASSETMAN_PYTHON is not set; run via mise or export it" {}))))

(defonce ^:private init
  (delay (py/initialize! :python-executable (python-executable))
         (py/import-module "assetman.api")))

(defn python-error
  "Turn a libpython-clj exception (message = Python traceback) into ex-info
  {:type :engine-error :python-type \"ValueError\" ...} with the exception's own
  message, keeping the traceback under :traceback."
  [^Throwable e]
  (let [tb (or (ex-message e) "")
        last-line (or (last (remove str/blank? (str/split-lines tb))) (str (class e)))
        [_ ptype msg] (re-matches #"(?s)([A-Za-z_][\w.]*(?:Error|Exception|Warning)):\s*(.*)" last-line)]
    (ex-info (or msg last-line)
             {:type :engine-error
              :python-type (some-> ptype (str/split #"\.") last)
              :traceback tb}
             e)))

(defn- call [f & args]
  (try
    (walk/keywordize-keys (py/->jvm (apply py/call-attr @init f (map py/->python args))))
    (catch clojure.lang.ExceptionInfo e (throw e))
    (catch Exception e (throw (python-error e)))))

(defrecord PythonEngine []
  Engine
  (run-backtest [_ spec] (call "run_backtest" (walk/stringify-keys spec)))
  (strategies [_] (call "describe_strategies"))
  (plan [_ spec] (call "plan" (walk/stringify-keys spec)))
  (screen [_ spec] (call "screen" (walk/stringify-keys spec)))
  (code-version [_] (call "code_version")))

(def default-engine (->PythonEngine))

(defn redirect-python-stdout!
  "Point Python's sys.stdout at stderr (for the MCP stdio transport, where stdout
  must carry only protocol messages). Initializes the embedded interpreter."
  []
  @init
  (py/run-simple-string "import sys\nsys.stdout = sys.stderr\n"))
