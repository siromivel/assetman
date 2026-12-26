(ns assetman.platform.results
  "Stored backtest results: one gzipped JSON file per run id under <data-dir>/backtests/."
  (:require [clojure.java.io :as io]
            [jsonista.core :as json])
  (:import (java.io File)
           (java.nio.file Files StandardCopyOption)
           (java.util.zip GZIPInputStream GZIPOutputStream)))

(defn- result-file ^File [data-dir id]
  (io/file data-dir "backtests" (subs id 0 2) (str id ".json.gz")))

(defn write-result!
  "Store a run's result, whole or not at all. Returns its size in bytes."
  [data-dir id result]
  (let [f (result-file data-dir id)
        tmp (io/file (.getParentFile f) (str "." (.getName f) ".tmp"))]
    (.mkdirs (.getParentFile f))
    (with-open [out (GZIPOutputStream. (io/output-stream tmp))]
      (json/write-value out result))
    (Files/move (.toPath tmp) (.toPath f) (into-array [StandardCopyOption/ATOMIC_MOVE
                                                       StandardCopyOption/REPLACE_EXISTING]))
    (.length f)))

(defn read-result
  "A run's stored result, nil if there is none."
  [data-dir id]
  (let [f (result-file data-dir id)]
    (when (.exists f)
      (with-open [in (GZIPInputStream. (io/input-stream f))]
        (json/read-value in json/keyword-keys-object-mapper)))))
