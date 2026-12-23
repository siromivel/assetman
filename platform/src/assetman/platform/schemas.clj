(ns assetman.platform.schemas
  "Malli schemas for requests, shared by the HTTP API (OpenAPI) and the MCP server
  (JSON Schema tool inputs).")

(def Interval [:enum "1m" "5m" "15m" "1h" "4h" "1d" "1wk"])

(def Date
  [:maybe [:string {:description "ISO date (YYYY-MM-DD) or instant; ranges are [start, end)"}]])

(def BacktestRequest
  [:map
   [:strategy [:string {:description "Strategy name (see list_strategies)"}]]
   [:symbols {:optional true} [:vector {:min 1 :max 100
                       :description (str "Tickers. Several form one portfolio sharing cash. "
                                         "Prefix with a source to mix feeds, e.g. binance:BTCUSDT. "
                                         "Give either symbols or universe.")}
              :string]]
   [:universe {:optional true
               :description (str "Name of a point-in-time universe (see /api/universes): its tickers, "
                                 "each only held while it was a member. Avoids survivorship bias.")}
    :string]
   [:missing_data {:optional true
                   :description (str "error (default): fail if a ticker has no data; exclude: drop it "
                                     "and report it (can bias results)")}
    [:enum "error" "exclude"]]
   [:source {:optional true} [:string {:description "Data source: yahoo (default) or binance"}]]
   [:interval {:optional true :description "Bar interval (default 1d)"} Interval]
   [:start {:optional true} Date]
   [:end {:optional true} Date]
   [:params {:optional true
             :description "Strategy + portfolio params; omitted ones take their defaults"}
    [:map-of :keyword :any]]
   [:weights {:optional true
              :description (str "Ticker -> target weight, normalized to sum to 1 (default equal). "
                                "An asset holds its weight of portfolio value while its signal is long; "
                                "otherwise that sleeve is cash.")}
    [:map-of :keyword [:and number? [:> 0]]]]
   [:rebalance {:optional true
                :description "Reset held positions to their target weights at the start of each period (default never)"}
    [:maybe [:enum "weekly" "monthly" "quarterly" "yearly"]]]
   [:offline {:optional true :description "Use synthetic prices instead of stored data"} :boolean]])

(def IngestRequest
  [:map
   [:source [:string {:description "yahoo or binance"}]]
   [:symbols [:vector {:min 1} :string]]
   [:interval {:optional true :description "Bar interval (default 1d)"} Interval]
   [:start {:optional true} Date]
   [:end {:optional true} Date]
   [:force {:optional true :description "Re-fetch the whole range instead of only gaps"} :boolean]])

(def RunFilters
  [:map
   [:strategy {:optional true} :string]
   [:symbol {:optional true} :string]
   [:status {:optional true} [:enum "queued" "running" "done" "failed"]]
   [:start {:optional true
            :description "Only runs with exactly this start date (YYYY-MM-DD or ISO instant); \"none\" = runs without one"}
    :string]
   [:end {:optional true
          :description "Only runs with exactly this (exclusive) end date; \"none\" = runs without one"}
    :string]
   [:limit {:optional true} [:int {:min 1 :max 500}]]])

(def UniverseMember
  [:map
   [:symbol :string]
   [:from {:optional true} Date]
   [:to {:optional true :description "exclusive; null = still a member"} Date]])

(def UniverseRequest
  [:map
   [:description {:optional true} [:maybe :string]]
   [:members [:vector {:min 1} UniverseMember]]])

(def Grid
  ;; Validation accepts both forms; the advertised JSON Schema is the object form only.
  ;; An `anyOf` here is rewritten by the MLflow AI Gateway, after which models send grid
  ;; as a JSON-encoded string (market-research run 4, trace 1972a391).
  [:or {:description (str "Params to sweep and their values, e.g. {\"fast\": [5, 10, 20], \"slow\": [50, 100]}. "
                          "Every combination is one backtest (at most 500).")
        :json-schema {:type "object"
                      :description (str "Params to sweep and their values, e.g. {\"fast\": [5, 10, 20], \"slow\": [50, 100]}. "
                                        "Every combination is one backtest (at most 500).")
                      :additionalProperties {:type "array" :minItems 1}}}
   [:map-of :keyword [:vector {:min 1} [:or number? :string :boolean]]]
   [:vector {:min 1} [:map [:param :string] [:values [:vector {:min 1} [:or number? :string :boolean]]]]]])

(def SweepRequest
  (conj BacktestRequest [:grid Grid]))

(def ScreenRequest
  (conj SweepRequest
        [:min_trades_per_year
         {:optional true
          :description "Closed trades a year a setting needs on noise to pass (default 2)"}
         [:and number? [:>= 0]]]))

(def LockboxRequest
  [:map
   [:start [:string {:description "First day of the holdout (YYYY-MM-DD); bars from then on are hidden from research"}]]
   [:force {:optional true
            :description "Set it even though finished runs already read that data (the holdout is then partly in-sample)"}
    :boolean]
   [:note {:optional true} [:maybe :string]]])

(def WalkForwardRequest
  (conj SweepRequest
        [:train [:string {:description "Train window length: 3y, 18m, 26w or 90d"}]]
        [:test [:string {:description "Test window length (also the step between folds)"}]]
        [:anchored {:optional true
                    :description "Train from the start of the range each fold (expanding) instead of a fixed window"}
         :boolean]
        [:select_by {:optional true :description "Metric that picks each fold's params (default sharpe)"}
         [:enum "sharpe" "total_return_pct" "sortino"]]))
