(ns assetman.platform.test-util
  (:require [assetman.platform.catalog :as catalog]
            [assetman.platform.store :as store]
            [assetman.platform.stub-engine :as stub]
            [assetman.platform.system :as system]
            [clojure.java.io :as io]
            [jsonista.core :as json])
  (:import (java.time LocalDate)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn fixture [name] (json/read-value (slurp (io/resource (str "fixtures/" name)))))

(defn temp-dir []
  (str (Files/createTempDirectory "assetman-test" (make-array FileAttribute 0))))

(defn temp-system
  ([] (temp-system system/sources))
  ([sources] (system/open {:data-dir (temp-dir) :sources sources})))

(defn seeded-system
  "System with the stub engine (optionally over a given stub state) and 30 daily
  bars each of yahoo SPY and QQQ stored, 2024-01-01 through 2024-01-30."
  ([] (seeded-system (stub/new-state)))
  ([state]
  (let [sys (system/open {:data-dir (temp-dir) :engine (stub/stub state)})]
    (doseq [sym ["SPY" "QQQ"]
            :let [series {:source "yahoo" :symbol sym :interval "1d"}]]
      (store/write-bars! (:data-dir sys) series
                         (for [i (range 30)]
                           {:ts (.atStartOfDay (.plusDays (LocalDate/parse "2024-01-01") i))
                            :open 1.0 :high 1.0 :low 1.0 :close 1.0 :adj-close nil :volume 1.0}))
      (catalog/upsert-series! (:catalog sys) series (store/series-stats (:data-dir sys) series)))
    sys)))
