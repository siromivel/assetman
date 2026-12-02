(ns assetman.platform.store-test
  (:require [assetman.platform.store :as store]
            [assetman.platform.test-util :refer [temp-dir with-temp-dirs]]
            [clojure.test :refer [deftest is testing use-fixtures]])
  (:import (java.time LocalDateTime)))

(use-fixtures :each with-temp-dirs)

;; Same vectors as engine/tests/test_data.py — keep in sync.
(deftest encode-segment-matches-engine
  (doseq [[sym enc] {"SPY" "SPY" "BTC-USD" "BTC-USD" "^GSPC" "%5EGSPC"
                     "EURUSD=X" "EURUSD%3DX" "BRK.B" "BRK.B" "a/b c" "a%2Fb%20c"
                     "." "%2E" ".." "%2E%2E" "..." "%2E%2E%2E" "A..B" "A..B"}]
    (is (= enc (store/encode-segment sym)) sym)))

(defn- bar [ts close]
  {:ts (LocalDateTime/parse ts) :open close :high (+ close 1) :low (- close 1)
   :close close :adj-close nil :volume 10.0})

(deftest merge-dedupes-and-splits-years
  (let [dir (temp-dir)
        series {:source "test" :symbol "^X" :interval "1d"}]
    (store/write-bars! dir series [(bar "2023-12-30T00:00" 1.0) (bar "2023-12-31T00:00" 2.0)
                                   (bar "2024-01-01T00:00" 3.0)])
    (testing "one file per year under the encoded symbol dir"
      (is (= #{"2023.parquet" "2024.parquet"}
             (set (.list (store/series-dir dir series))))))
    (testing "re-ingesting an overlapping range replaces rows, newest wins"
      (Thread/sleep 5) ; distinct ingested_at
      (store/write-bars! dir series [(bar "2024-01-01T00:00" 30.0) (bar "2024-01-02T00:00" 4.0)])
      (is (= [1.0 2.0 30.0 4.0] (map :close (store/read-bars dir series)))))
    (is (= {:first_ts "2023-12-30T00:00:00" :last_ts "2024-01-02T00:00:00" :rows 4}
           (store/series-stats dir series)))
    (testing "no temp files left behind"
      (is (every? #(.endsWith ^String % ".parquet") (.list (store/series-dir dir series)))))))

(deftest missing-series
  (is (nil? (store/series-stats (temp-dir) {:source "s" :symbol "X" :interval "1d"})))
  (is (= [] (store/read-bars (temp-dir) {:source "s" :symbol "X" :interval "1d"}))))
