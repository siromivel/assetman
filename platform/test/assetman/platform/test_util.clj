(ns assetman.platform.test-util
  (:require [assetman.platform.system :as system]
            [clojure.java.io :as io]
            [jsonista.core :as json])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn fixture [name] (json/read-value (slurp (io/resource (str "fixtures/" name)))))

(defn temp-dir []
  (str (Files/createTempDirectory "assetman-test" (make-array FileAttribute 0))))

(defn temp-system
  ([] (temp-system system/sources))
  ([sources] (system/open {:data-dir (temp-dir) :sources sources})))
