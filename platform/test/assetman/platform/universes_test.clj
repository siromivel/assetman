(ns assetman.platform.universes-test
  (:require [assetman.platform.api :as api]
            [assetman.platform.backtests :as bt]
            [assetman.platform.stub-engine :as stub]
            [assetman.platform.test-util :refer [seeded-system with-temp-dirs]]
            [assetman.platform.universes :as universes]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [jsonista.core :as json]
            [ring.mock.request :as mock]))

(use-fixtures :each with-temp-dirs)

(deftest csv-and-normalization
  (is (= [{:symbol "AAPL" :from "1990-01-01" :to nil} {:symbol "ENRN" :from nil :to "2001-12-02"}]
         (universes/parse-csv "symbol,from,to\nAAPL,1990-01-01,\n# comment\nENRN,,2001-12-02\n")))
  (is (= [{:symbol "AAPL" :from "1990-01-01T00:00:00" :to nil}
          {:symbol "binance:BTCUSDT" :from nil :to nil}]
         (universes/normalize-members [{:symbol "BINANCE:btcusdt"} {:symbol "aapl" :from "1990-01-01"}])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"from must be before to"
                        (universes/normalize-members [{:symbol "A" :from "2020-01-01" :to "2019-01-01"}]))))

(deftest backtests-on-a-universe
  (let [state (stub/new-state)
        sys (assoc (seeded-system) :engine (stub/stub state))]
    (universes/put! sys {:name "tech" :members [{:symbol "QQQ" :from "2024-01-10"}
                                                {:symbol "SPY" :to "2024-01-20"}
                                                {:symbol "SPY" :from "2024-01-25"}]})
    (let [run (bt/submit! sys {:strategy "ma_crossover" :universe "tech"} {:wait-ms 5000 :result? true})
          spec (-> @state :calls first)]
      (is (= "done" (:status run)))
      (is (= ["QQQ" "SPY"] (:symbols spec)))
      (is (= {"QQQ" [["2024-01-10T00:00:00" nil]]
              "SPY" [[nil "2024-01-20T00:00:00"] ["2024-01-25T00:00:00" nil]]}
             (:membership spec)))
      (is (= "tech" (:universe spec))))
    (testing "membership is part of the run's identity"
      (let [id #(:id (bt/submit! sys {:strategy "ma_crossover" :universe "tech"} {:wait-ms 5000}))
            before (id)]
        (universes/put! sys {:name "tech" :members [{:symbol "QQQ"} {:symbol "SPY"}]})
        (is (not= before (id)))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"either tickers or a universe"
                          (bt/normalize sys {:strategy "ma_crossover" :universe "tech" :symbols ["SPY"]})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown universe"
                          (bt/normalize sys {:strategy "ma_crossover" :universe "nope"})))))

(deftest engine-validation-errors-are-bad-requests
  (let [sys (seeded-system)]
    (is (= :bad-request (:type (ex-data (try (bt/submit! sys {:strategy "ma_crossover" :symbols ["SPY"]
                                                              :params {:fast 500}} {})
                                             (catch clojure.lang.ExceptionInfo e e))))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"sets its own weights"
                          (bt/normalize sys {:strategy "rotation" :symbols ["SPY" "QQQ"] :weights {:SPY 1 :QQQ 1}})))
    (is (nil? (:weights (bt/normalize sys {:strategy "rotation" :symbols ["SPY" "QQQ"]}))))))

(deftest universe-api
  (let [app (api/handler (seeded-system))
        put (app (mock/json-body (mock/request :put "/api/universes/etfs")
                                 {:description "two ETFs" :members [{:symbol "SPY"} {:symbol "QQQ" :from "2024-01-05"}]}))
        listed (json/read-value (slurp (:body (app (mock/request :get "/api/universes"))))
                                json/keyword-keys-object-mapper)]
    (is (= 200 (:status put)))
    (is (= [{:name "etfs" :tickers 2 :current 2}] (map #(select-keys % [:name :tickers :current]) listed)))
    (is (= 400 (:status (app (mock/json-body (mock/request :put "/api/universes/bad%21name") {:members [{:symbol "X"}]})))))
    (is (= 204 (:status (app (mock/request :delete "/api/universes/etfs")))))
    (is (= 404 (:status (app (mock/request :get "/api/universes/etfs")))))))
