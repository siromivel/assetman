(ns assetman.platform.http
  (:require [babashka.http-client :as http]
            [clojure.string :as str]
            [jsonista.core :as json]))

(def ^:private user-agent "Mozilla/5.0 (X11; Linux x86_64) assetman")

(defn- feed-message
  "A feed's own error text from a decoded error body, for the common shapes
  {\"msg\" ...}, {\"message\" ...} and {\"error\" \"...\"}; nil otherwise."
  [body-json]
  (when (map? body-json)
    (some #(let [v (get body-json %)] (when (and (string? v) (not (str/blank? v))) v))
          ["msg" "message" "error"])))

(defn http-error
  "ex-info for a non-200 response: the feed's own message (when the body has one in
  a common shape) after the status, the decoded body under :json for sources to
  interpret, and :retryable? for 429 and 5xx."
  [status url body]
  (let [body (str body)
        body-json (try (json/read-value body) (catch Exception _ nil))
        detail (feed-message body-json)]
    (ex-info (str "HTTP " status " from " url (when detail (str ": " detail)))
             {:status status
              :body (subs body 0 (min 500 (count body)))
              :json body-json
              :retryable? (or (= 429 status) (>= status 500))})))

(defn get-json
  "GET `url` and decode the JSON body (string keys). Throws `http-error` on non-200."
  [url query-params]
  (let [{:keys [status body]} (http/get url {:query-params query-params
                                             :headers {"User-Agent" user-agent}
                                             :timeout 30000
                                             :throw false})]
    (if (= 200 status)
      (json/read-value body)
      (throw (http-error status url body)))))
