(ns assetman.platform.cli
  (:require [assetman.platform.engine :as engine]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [clojure.tools.cli :as cli])
  (:gen-class))

(def options
  [[nil "--fast N" "Fast MA window" :default 20 :parse-fn parse-long]
   [nil "--slow N" "Slow MA window" :default 50 :parse-fn parse-long]
   [nil "--start DATE" "Start date (ISO)" :default "2018-01-01"]
   [nil "--end DATE" "End date (ISO)"]
   [nil "--offline" "Use synthetic prices instead of Yahoo"]
   ["-h" "--help"]])

(defn usage [summary]
  (str/join \newline ["Usage: platform STRATEGY SYMBOL [options]" "" summary]))

(defn -main [& args]
  (let [{:keys [options arguments errors summary]} (cli/parse-opts args options)
        [strategy symbol] arguments]
    (cond
      (:help options) (println (usage summary))
      (or errors (nil? strategy))
      (do (binding [*out* *err*]
            (println (str/join \newline (or errors ["missing STRATEGY"])))
            (println (usage summary)))
          (System/exit 1))
      :else
      (let [{:keys [fast slow start end offline]} options
            res (engine/run-backtest engine/default-engine
                                     {:strategy strategy
                                      :symbols [(or symbol "SPY")]
                                      :start start :end end
                                      :offline (boolean offline)
                                      :params {:fast fast :slow slow}})]
        (pp/print-table [:stat :value]
                        (for [[k v] (:stats res)] {:stat k :value v}))
        (shutdown-agents)))))
