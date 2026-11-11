(ns assetman.platform.http
  (:require [babashka.http-client :as http]
            [jsonista.core :as json]))

(def ^:private user-agent "Mozilla/5.0 (X11; Linux x86_64) assetman")

(defn get-json
  "GET `url` and decode the JSON body (string keys). Throws ex-info on non-200,
  with :retryable? set for 429 and 5xx."
  [url query-params]
  (let [{:keys [status body]} (http/get url {:query-params query-params
                                             :headers {"User-Agent" user-agent}
                                             :timeout 30000
                                             :throw false})]
    (if (= 200 status)
      (json/read-value body)
      (throw (ex-info (str "HTTP " status " from " url)
                      {:status status
                       :body (subs (str body) 0 (min 500 (count (str body))))
                       :retryable? (or (= 429 status) (>= status 500))})))))
