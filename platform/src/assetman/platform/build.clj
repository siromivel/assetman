(ns assetman.platform.build
  "Which build is running: the version and the git commit it was built from."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str])
  (:import (java.io File)))

(def version "0.1.0")

(defn- git [^File dir & args]
  (try (let [{:keys [exit out]} (apply shell/sh "git" "-C" (str dir) args)]
         (when (zero? exit) (str/trim out)))
       (catch java.io.IOException _ nil)))             ; no git

(defn- checkout-commit
  "HEAD of the checkout this code was loaded from (\"-dirty\" when tracked files are
  modified), or nil outside one."
  []
  (let [src (io/resource "assetman/platform/build.clj")]
    (when (= "file" (some-> src .getProtocol))
      (let [dir (.getParentFile (io/file src))]
        ;; tracked: not a copy sitting inside some other repository
        (when (git dir "ls-files" "--error-unmatch" "build.clj")
          (some-> (git dir "rev-parse" "HEAD")
                  (str (when (seq (git dir "status" "--porcelain" "--untracked-files=no")) "-dirty"))))))))

(defn find-commit
  "ASSETMAN_COMMIT (set when the image is built), else the checkout's commit, else \"unknown\"."
  [env]
  (or (not-empty (str/trim (or env ""))) (checkout-commit) "unknown"))

;; Read when the code is loaded: a commit made while the server runs isn't what is live.
(def commit (find-commit (System/getenv "ASSETMAN_COMMIT")))

(defn full-version
  "Semver with the commit as build metadata: 0.1.0+3f5487f1a2b3 (or …-dirty)."
  [version commit]
  (let [[sha & more] (str/split commit #"-")
        meta (str/join "-" (cons (subs sha 0 (min 12 (count sha))) more))]
    (str version "+" meta)))

(def info {:version version :commit commit})
