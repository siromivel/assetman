(ns assetman.platform.build-test
  (:require [assetman.platform.build :as build]
            [clojure.test :refer [deftest is testing]]))

(deftest commit-source
  (is (= "abc123" (build/find-commit " abc123\n")) "the image's build argument wins")
  (testing "without it (or with an empty one): the checkout's commit, or unknown outside one"
    (doseq [env [nil ""]]
      (is (re-matches #"[0-9a-f]{40}(-dirty)?|unknown" (build/find-commit env))))))

(deftest version-string
  (is (= "0.1.0+3f5487f1a2b3" (build/full-version "0.1.0" "3f5487f1a2b3c4d5e6f708192a3b4c5d6e7f8091")))
  (is (= "0.1.0+3f5487f1a2b3-dirty" (build/full-version "0.1.0" "3f5487f1a2b3c4d5e6f708192a3b4c5d6e7f8091-dirty")))
  (is (= "0.1.0+3f5487f" (build/full-version "0.1.0" "3f5487f")))
  (is (= "0.1.0+unknown" (build/full-version "0.1.0" "unknown"))))
