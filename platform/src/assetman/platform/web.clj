(ns assetman.platform.web
  "Web UI: server-rendered HTML (hiccup) over the same services as the JSON API.

    /              new backtest: strategy, tickers, params
    /runs          past runs (deduplicated registry), filterable
    /runs/:id      results: metrics, equity vs buy & hold, stats, trades
    /data          stored series, ingest form, dead letters

  JavaScript is progressive enhancement only (/static/app.js: param fieldset
  switching, interval filtering, the equity chart); every page works without it."
  (:require [assetman.platform.backtests :as backtests]
            [assetman.platform.bars :as bars]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.etl :as etl]
            [assetman.platform.source :as source]
            [assetman.platform.universes :as universes]
            [clojure.set]
            [clojure.string :as str]
            [hiccup2.core :as h]
            [jsonista.core :as json])
  (:import (java.net URLEncoder)
           (java.nio.charset StandardCharsets)))

;; ── helpers ─────────────────────────────────────────────────────────────────

(defn- html-response [status body]
  {:status status
   :headers {"Content-Type" "text/html; charset=utf-8"}
   :body (str "<!DOCTYPE html>\n" (h/html body))})

(defn- redirect [location] {:status 303 :headers {"Location" location} :body ""})

(defn- url-encode [s] (URLEncoder/encode (str s) StandardCharsets/UTF_8))

(defn- query-string [m]
  (str/join "&" (for [[k v] m :when (some? v)] (str (url-encode (name k)) "=" (url-encode v)))))

(defn- json-script
  "Embed data for page scripts. `</` is escaped so the payload can't close the tag."
  [id data]
  [:script {:type "application/json" :id id}
   (h/raw (str/replace (json/write-value-as-string data) "</" "<\\/"))])

(defn- fmt-num
  ([x] (fmt-num x 2))
  ([x digits]
   (cond (nil? x) "–"
         (integer? x) (format "%,d" x)
         (number? x) (format (str "%,." digits "f") (double x))
         :else (str x))))

(defn- fmt-compact
  "Up to `digits` decimals, trailing zeros dropped: 10000.0 → 10,000, 0.001 → 0.001."
  ([x] (fmt-compact x 4))
  ([x digits]
   (if (and (number? x) (not (integer? x)))
     (-> (fmt-num x digits) (str/replace #"(\.\d*?)0+$" "$1") (str/replace #"\.$" ""))
     (fmt-num x))))

(defn- fmt-pct [x] (if (number? x) (str (fmt-num x) "%") "–"))

(defn- signed-class [x] (cond (not (number? x)) nil (neg? x) "neg" (pos? x) "pos"))

(defn- date-part [s] (some-> s (subs 0 (min 10 (count s)))))

(defn- fmt-ts
  "ISO timestamp → 'YYYY-MM-DD HH:MM' (date only when the time is midnight)."
  [s]
  (when s
    (let [s (str/replace (str s) #"[Z]|\.\d+|[+-]\d\d:\d\d$" "")
          [d t] (str/split s #"T")]
      (if (or (nil? t) (str/starts-with? t "00:00:00")) d (str d " " (subs t 0 (min 5 (count t))))))))

(def ^:private status-icon {"done" "✓" "failed" "✕" "running" "◔" "queued" "…"})

(defn- status-badge [status]
  [:span.badge {:class status} [:span {:aria-hidden "true"} (status-icon status "?")] " " status])

(defn- range-label [{:keys [start end]}]
  (str (or (date-part start) "earliest") " → " (or (date-part end) "latest")))

(defn- equal-weights? [weights]
  (let [ws (vals weights)] (or (empty? ws) (every? #(< (Math/abs (- (double %) (double (first ws)))) 1e-9) ws))))

(defn- pct-weight [w] (str (fmt-compact (* 100 (double w)) 2) "%"))

(defn- tickers-label
  "SPY · QQQ, or with unequal weights SPY 60% · TLT 40%."
  [{:keys [symbols weights]}]
  (let [ws (update-keys (or weights {}) #(if (keyword? %) (subs (str %) 1) (str %)))]
    (str/join " · " (for [s symbols]
                      (if (equal-weights? ws) s (str s " " (pct-weight (get ws s 0))))))))

(defn- params-label [params]
  (str/join " " (for [[k v] (sort-by key params)] (str (name k) "=" (fmt-compact v)))))

;; ── layout ──────────────────────────────────────────────────────────────────

(defn- layout [{:keys [title active refresh]} & body]
  [:html {:lang "en"}
   [:head
    [:meta {:charset "utf-8"}]
    [:meta {:name "viewport" :content "width=device-width, initial-scale=1"}]
    (when refresh [:meta {:http-equiv "refresh" :content (str refresh)}])
    [:title (str title " · assetman")]
    [:link {:rel "stylesheet" :href "/static/app.css"}]
    [:script {:src "/static/app.js" :defer true}]]
   [:body
    [:header.top
     [:a.brand {:href "/"} "assetman"]
     [:nav
      (for [[k href label] [[:new "/" "New backtest"] [:runs "/runs" "Runs"] [:data "/data" "Data"]
                            [:api "/api-docs" "API"]]]
        [:a {:href href :class (when (= k active) "active")} label])]]
    (into [:main] body)]])

(defn- error-box [msg] (when msg [:div.alert {:role "alert"} msg]))

;; ── new backtest ────────────────────────────────────────────────────────────

(defn- default-label [v]
  (if (and (number? v) (not (integer? v)))
    (-> (format "%.8f" (double v)) (str/replace #"0+$" "") (str/replace #"\.$" ""))
    (str v)))

(defn- common-param-names
  "Params every strategy accepts (portfolio/execution settings), shown once."
  [strategies]
  (if (< (count strategies) 2)
    #{}
    (apply clojure.set/intersection (map #(set (map :name (:params %))) strategies))))

(defn- field-name [scope name] (if (= :common scope) (str "c." name) (str "p." scope "." name)))

(defn- param-field [scope {:keys [name type default choices doc min max]} values]
  (let [field (field-name scope name)
        v (get values field)
        id (str "f-" (if (= :common scope) "common" scope) "-" name)]
    [:label.field {:for id}
     [:span.label name]
     (cond
       (seq choices)
       [:select {:id id :name field}
        (for [c choices] [:option {:value c :selected (= c (or (not-empty v) default))} c])]

       (= "boolean" type)
       [:input {:type "checkbox" :id id :name field
                          :checked (if (contains? values field) (= "on" v) (true? default))}]
       :else
       [:input {:type (if (#{"integer" "number"} type) "number" "text")
                :step (case type "integer" "1" "number" "any" nil)
                :min min :max max
                :id id :name field :value v :placeholder (default-label default)}])
     [:span.hint (if (seq doc) doc type) (when-not (seq choices) (str " · default " (default-label default)))]]))

(defn- source-options [sys selected]
  (for [[id src] (sort-by key (:sources sys))]
    [:option {:value id :selected (= id selected)
              :data-intervals (str/join " " (sort-by #(.toSeconds (bars/duration %))
                                                     (source/supported-intervals src)))}
     id]))

(defn- interval-options [selected]
  (for [i (sort-by #(.toSeconds (bars/duration %)) (keys bars/intervals))]
    [:option {:value i :selected (= i selected)} i]))

(defn- new-page [sys values error]
  (let [strategies (backtests/strategies sys)
        common (common-param-names strategies)
        common-params (filter (comp common :name) (:params (first strategies)))
        universes (universes/list-universes sys)
        selected (or (get values "strategy") (:name (first strategies)))]
    (layout {:title "New backtest" :active :new}
            [:h1 "New backtest"]
            (error-box error)
            [:form.card {:method "post" :action "/runs" :id "backtest-form"}
             [:div.row
              [:label.field {:for "f-strategy"}
               [:span.label "Strategy"]
               [:select {:name "strategy" :id "f-strategy"}
                (for [{:keys [name]} strategies]
                  [:option {:value name :selected (= name selected)} name])]]
              [:label.field.grow {:for "f-symbols"}
               [:span.label "Tickers"]
               [:input {:type "text" :name "symbols" :id "f-symbols"
                        :value (get values "symbols") :placeholder "SPY=60, TLT=40, binance:BTCUSDT=10"
                        :autocomplete "off" :spellcheck "false"}]
               [:span.hint "Comma-separated. Optional weights as TICKER=weight (default equal); "
                "prefix a source to mix feeds, e.g. binance:BTCUSDT"]]
              [:label.field {:for "f-universe"}
               [:span.label "or Universe"]
               [:select {:name "universe" :id "f-universe"}
                [:option {:value ""} "—"]
                (for [{:keys [name tickers]} universes]
                  [:option {:value name :selected (= name (get values "universe"))}
                   (str name " (" tickers ")")])]
               [:span.hint "Point-in-time membership; " [:a {:href "/data#universes"} "manage"]]]]
             [:div.row
              [:fieldset.field.radios
               [:legend.label "Run as"]
               (for [[v label] [["portfolio" "One portfolio (shared cash)"]
                                ["separate" "A separate backtest per ticker"]]]
                 [:label.radio
                  [:input {:type "radio" :name "mode" :value v
                           :checked (= v (get values "mode" "portfolio"))}]
                  " " label])]
              [:label.field {:for "f-rebalance"}
               [:span.label "Rebalance"]
               [:select {:name "rebalance" :id "f-rebalance"}
                (for [[v label] [["" "Never"] ["weekly" "Weekly"] ["monthly" "Monthly"]
                                 ["quarterly" "Quarterly"] ["yearly" "Yearly"]]]
                  [:option {:value v :selected (= v (get values "rebalance" ""))} label])]
               [:span.hint "Portfolios only: reset held positions to target weights"]]]
             [:div.row
              [:label.field {:for "f-source"}
               [:span.label "Source"]
               [:select {:name "source" :id "f-source"} (source-options sys (get values "source" "yahoo"))]]
              [:label.field {:for "f-interval"}
               [:span.label "Interval"]
               [:select {:name "interval" :id "f-interval"} (interval-options (get values "interval" "1d"))]]
              [:label.field {:for "f-start"}
               [:span.label "Start"]
               [:input {:type "date" :name "start" :id "f-start" :value (get values "start")}]]
              [:label.field {:for "f-end"}
               [:span.label "End"]
               [:input {:type "date" :name "end" :id "f-end" :value (get values "end")}]
               [:span.hint "Exclusive; blank = latest"]]]
             (for [{:keys [name doc params kind]} strategies]
               [:fieldset.params {:data-strategy name :hidden (not= name selected)}
                [:legend "Parameters · " name]
                (when (seq doc) [:p.doc doc
                                 (when (= "allocation" kind)
                                   [:span.muted " Picks its own weights; ticker weights don't apply."])])
                [:div.row (for [p params :when (not (common (:name p)))] (param-field name p values))]])
             (when (seq common-params)
               [:details.params-common {:open (boolean (some #(str/starts-with? (key %) "c.") (filter (comp not-empty val) values)))}
                [:summary "Portfolio & execution"]
                [:div.row (for [p common-params] (param-field :common p values))]])
             [:div.actions
              [:button {:type "submit"} "Run backtest"]
              [:span.hint "Missing market data is downloaded on first use. Identical runs return the stored result."]]])))

(defn- parse-param [{:keys [type]} ^String raw]
  (let [s (str/trim raw)]
    (case type
      "integer" (or (parse-long s) (parse-double s) s)
      "number" (or (parse-double s) s)
      s)))

(defn- form->requests
  "Form params → one backtest request per ticker."
  [sys form]
  (let [strategy (get form "strategy")
        desc (some #(when (= strategy (:name %)) %) (backtests/strategies sys))
        common (common-param-names (backtests/strategies sys))
        params (into {}
                     (for [{:keys [name type] :as p} (:params desc)
                           :let [field (field-name (if (common name) :common strategy) name)
                                 raw (get form field)]
                           :when (if (= "boolean" type) true (not (str/blank? raw)))]
                       [name (if (= "boolean" type) (= "on" raw) (parse-param p raw))]))
        tokens (->> (str/split (str (get form "symbols")) #"[,\s]+") (remove str/blank?))
        entries (for [t tokens
                      :let [[sym w] (str/split t #"=" 2)]]
                  [sym (when w (or (parse-double (str/replace w #"%$" ""))
                                   (throw (ex-info (str "weight for " sym " must be a number, got " (pr-str w))
                                                   {:type :bad-request}))))])
        weighted (filter second entries)
        blank->nil #(when-not (str/blank? %) %)
        base {:strategy strategy
              :source (get form "source") :interval (get form "interval")
              :start (blank->nil (get form "start")) :end (blank->nil (get form "end"))
              :params params}]
    (when (and (empty? entries) (str/blank? (get form "universe")))
      (throw (ex-info "enter at least one ticker or pick a universe" {:type :bad-request})))
    (when (and (seq weighted) (not= (count weighted) (count entries)))
      (throw (ex-info "give every ticker a weight, or none (equal weights)" {:type :bad-request})))
    (cond
      (not (str/blank? (get form "universe")))
      (do (when (seq entries)
            (throw (ex-info "give either tickers or a universe, not both" {:type :bad-request})))
          [(assoc base :universe (get form "universe") :rebalance (blank->nil (get form "rebalance")))])

      (= "separate" (get form "mode"))
      (for [[sym] (distinct entries)] (assoc base :symbols [sym]))

      :else
      [(assoc base
              :symbols (mapv first entries)
              :weights (when (seq weighted) (into {} weighted))
              :rebalance (blank->nil (get form "rebalance")))])))

(defn- submit-form [sys {:keys [form-params]}]
  (try
    (let [reqs (doall (form->requests sys form-params))
          ;; validate + identify everything first so a typo doesn't leave half the runs queued
          runs (mapv #(backtests/submit! sys % {:wait-ms (if (= 1 (count reqs)) 3000 0)}) reqs)]
      (if (= 1 (count runs))
        (redirect (str "/runs/" (:id (first runs))))
        (redirect (str "/runs?" (query-string {:ids (str/join "," (map :id runs))})))))
    (catch clojure.lang.ExceptionInfo e
      (if (= :bad-request (:type (ex-data e)))
        (html-response 400 (new-page sys form-params (ex-message e)))
        (throw e)))))

;; ── runs list ───────────────────────────────────────────────────────────────

(defn- run-row [{:keys [id status strategy source interval spec metrics requests last_requested_at]}]
  [:tr
   [:td [:a {:href (str "/runs/" id)} (status-badge status)]]
   [:td.small [:a {:href (str "/runs/" id)}
               (if-let [u (:universe spec)]
                 (str "universe " u " (" (count (:symbols spec)) ")")
                 (tickers-label spec))]]
   [:td strategy]
   [:td.muted (str source " · " interval)]
   [:td.muted (range-label spec)]
   [:td.muted.small (params-label (:params spec))
    (when-let [r (:rebalance spec)] (str " rebalance=" r))]
   [:td.num {:class (signed-class (:total_return_pct metrics))} (fmt-pct (:total_return_pct metrics))]
   [:td.num.muted (fmt-pct (:benchmark_return_pct metrics))]
   [:td.num (fmt-num (:sharpe metrics))]
   [:td.num (fmt-pct (:max_drawdown_pct metrics))]
   [:td.num (fmt-num (:trades metrics))]
   [:td.num.muted requests]
   [:td.muted.small (fmt-ts last_requested_at)]])

(defn- runs-page [sys {:keys [query-params]}]
  (let [q (fn [k] (not-empty (get query-params k)))
        ids (some-> (q "ids") (str/split #","))
        runs (if ids
               (keep #(backtests/get-run sys %) ids)
               (backtests/list-runs sys {:strategy (q "strategy") :symbol (q "symbol")
                                         :status (q "status") :limit 200}))
        refresh? (some #(#{"queued" "running"} (:status %)) runs)]
    (layout {:title "Runs" :active :runs :refresh (when refresh? 3)}
            [:h1 "Runs"]
            [:form.filters {:method "get" :action "/runs"}
             [:select {:name "strategy" :aria-label "Strategy"}
              [:option {:value ""} "All strategies"]
              (for [{:keys [name]} (backtests/strategies sys)]
                [:option {:value name :selected (= name (q "strategy"))} name])]
             [:input {:type "text" :name "symbol" :placeholder "Ticker" :value (q "symbol")
                      :aria-label "Ticker" :spellcheck "false"}]
             [:select {:name "status" :aria-label "Status"}
              [:option {:value ""} "Any status"]
              (for [s ["done" "running" "queued" "failed"]]
                [:option {:value s :selected (= s (q "status"))} s])]
             [:button.secondary {:type "submit"} "Filter"]
             (when (or ids (q "strategy") (q "symbol") (q "status")) [:a {:href "/runs"} "Clear"])]
            (if (empty? runs)
              [:p.empty "No runs yet. " [:a {:href "/"} "Run a backtest"] "."]
              [:div.table-wrap
               [:table
                [:thead
                 [:tr [:th "Status"] [:th "Ticker"] [:th "Strategy"] [:th "Data"] [:th "Range"]
                  [:th "Params"] [:th.num "Return"] [:th.num "Buy & hold"] [:th.num "Sharpe"]
                  [:th.num "Max DD"] [:th.num "Trades"] [:th.num {:title "Times requested"} "Req."]
                  [:th "Last requested"]]]
                [:tbody (map run-row runs)]]])
            [:p.hint "Identical requests share one run, so this list is already deduplicated; "
             "“Req.” counts how often each was asked for."])))

;; ── run detail ──────────────────────────────────────────────────────────────

(defn- rerun-href [common {:keys [strategy symbols universe source interval start end params weights rebalance]}]
  (let [ws (update-keys (or weights {}) #(if (keyword? %) (subs (str %) 1) (str %)))
        tickers (when-not universe
                  (str/join ", " (for [s symbols]
                                   (if (equal-weights? ws) s
                                       (str s "=" (fmt-compact (* 100 (double (get ws s 0))) 4))))))]
    (str "/?" (query-string (merge {:strategy strategy :symbols tickers :universe universe
                                    :source source :interval interval :rebalance rebalance
                                    :start (date-part start) :end (date-part end)}
                                   (into {} (for [[k v] params
                                                  :let [n (name k)]]
                                              [(field-name (if (common n) :common strategy) n)
                                               (if (boolean? v) (when v "on") v)])))))))

(defn- check-row
  "One bias check: status icon + label (never color alone), title, detail."
  [ok? title & detail]
  [:li.check {:class (if ok? "ok" "warn")}
   [:span.check-icon {:aria-hidden "true"} (if ok? "✓" "!")]
   [:span.sr-only (if ok? "passed: " "warning: ")]
   [:span [:b title] (when (seq detail) (into [:span.muted " — "] detail))]])

(defn- bias-panel [{:keys [lookahead warmup coverage survivorship]} selection]
  (let [short (filter :short warmup)
        early (filter :ends_early coverage)
        excluded (:excluded_missing_data survivorship)
        {:keys [trials psr dsr]} selection]
    [:section.card.bias
     [:h2 "Bias checks"]
     [:ul.checks
      (check-row (:passed lookahead) "No lookahead"
                 (str "every past decision was unchanged when later bars were removed ("
                      (count (:checkpoints lookahead)) " checkpoints)"))
      (if (empty? short)
        (check-row true "Warmup satisfied" "indicators had their full history before the first bar")
        (apply check-row false "Warmup short"
               (interpose ", " (for [{:keys [ticker series available needed]} short]
                                 (str ticker " " series ": " available " of " needed " bars")))))
      (if (and (empty? early) (empty? excluded))
        (check-row true "Full coverage" "every ticker has data through the end of the run")
        (check-row false "Coverage gaps"
                   (str/join "; " (concat
                                   (for [{:keys [ticker last]} early]
                                     (str ticker " ends " (fmt-ts last) " (sold at its last close)"))
                                   (when (seq excluded)
                                     [(str "excluded for missing data: " (str/join ", " excluded))])))))
      (if (:point_in_time_universe survivorship)
        (check-row true "Point-in-time universe" "tickers only held while they were members")
        (check-row false "Hand-picked tickers" (:note survivorship)))
      (when trials
        (check-row (and dsr (>= dsr 0.95))
                   (str trials " variant" (when (> trials 1) "s") " tried on this data")
                   (str "probability the Sharpe is above zero: " (fmt-pct (some-> psr (* 100)))
                        "; after deflating for the variants tried: " (fmt-pct (some-> dsr (* 100)))
                        (cond (nil? dsr) ""
                              (>= dsr 0.95) " — likely real"
                              (>= dsr 0.5) " — weak evidence"
                              :else " — indistinguishable from luck"))))]]))

(defn- tile [label value & [cls sub]]
  [:div.tile
   [:div.tile-label label]
   [:div.tile-value {:class cls} value]
   (when sub [:div.tile-sub sub])])

(defn- metric-tiles [{:keys [total_return_pct benchmark_return_pct sharpe sortino max_drawdown_pct
                             win_rate_pct trades]}]
  [:div.tiles
   (tile "Total return" (fmt-pct total_return_pct) (signed-class total_return_pct)
         (when (number? benchmark_return_pct) (str "buy & hold " (fmt-pct benchmark_return_pct))))
   (tile "Excess vs buy & hold"
         (if (and (number? total_return_pct) (number? benchmark_return_pct))
           (str (when (>= total_return_pct benchmark_return_pct) "+")
                (fmt-num (- total_return_pct benchmark_return_pct)) " pp")
           "–")
         (when (and (number? total_return_pct) (number? benchmark_return_pct))
           (signed-class (- total_return_pct benchmark_return_pct))))
   (tile "Sharpe" (fmt-num sharpe) nil (str "Sortino " (fmt-num sortino)))
   (tile "Max drawdown" (fmt-pct max_drawdown_pct))
   (tile "Win rate" (fmt-pct win_rate_pct))
   (tile "Trades" (fmt-num trades))])

(defn- bps [x] (when (number? x) (str (fmt-compact (* 10000 (double x)) 2) " bps")))

(defn- execution-note
  "The assumptions behind the numbers, in one line."
  [params {:keys [periods_per_year]}]
  (let [p (update-keys params #(if (keyword? %) (name %) (str %)))
        timing (case (get p "execution")
                 "next_open" "Fills at the next bar's open"
                 "close" "Fills at the signal bar's close (optimistic)"
                 nil)]
    [:p.hint.assumptions
     (str/join " · " (remove nil? [timing
                                   (some->> (bps (get p "slippage")) (str "slippage "))
                                   (some->> (bps (get p "fees")) (str "fees "))
                                   (when (number? periods_per_year)
                                     (str "annualized over " (fmt-compact periods_per_year 0)
                                          " bars/year"))]))]))

(defn- stat-value [v]
  (cond (number? v) (fmt-compact v)
        (and (string? v) (re-matches #"\d{4}-\d\d-\d\dT.*" v)) (fmt-ts v)
        :else (or v "–")))

(def ^:private max-trades-shown 250)

(defn- assets-table [assets]
  [:section
   [:h2 "Assets"]
   [:div.table-wrap
    [:table
     [:thead [:tr [:th "Ticker"] [:th.num "Weight"] [:th.num "Contribution"] [:th.num "PnL"]
              [:th.num "Trades"] [:th.num "Win rate"] [:th.num {:title "Share of bars with a position"} "In market"]
              [:th.num "Asset buy & hold"]]]
     [:tbody
      (for [{:keys [symbol weight contribution_pct pnl trades win_rate_pct exposure_pct buy_hold_return_pct]} assets]
        [:tr [:td symbol] [:td.num (pct-weight weight)]
         [:td.num {:class (signed-class contribution_pct)} (fmt-pct contribution_pct)]
         [:td.num {:class (signed-class pnl)} (fmt-num pnl)]
         [:td.num (fmt-num trades)] [:td.num (fmt-pct win_rate_pct)] [:td.num (fmt-pct exposure_pct)]
         [:td.num.muted (fmt-pct buy_hold_return_pct)]])]]]
   [:p.hint "Contribution is each asset's PnL as a share of starting cash; they add up to the total return. "
    "Trades are whole positions (entry until fully closed)."]])

(defn- trades-table [trades]
  (let [n (count trades)
        multi? (< 1 (count (distinct (map :symbol trades))))
        shown (take max-trades-shown (rseq (vec trades)))]
    [:section
     [:h2 "Trades " [:span.muted (str "(" n ")")]]
     (when (> n max-trades-shown)
       [:p.hint (str "Showing the latest " max-trades-shown " of " n
                     ". The full list is in the JSON result.")])
     (if (zero? n)
       [:p.empty "No trades."]
       [:div.table-wrap
        [:table
         [:thead [:tr (when multi? [:th "Ticker"]) [:th "Entry"] [:th.num "Entry price"] [:th "Exit"] [:th.num "Exit price"]
                  [:th.num "Size"] [:th.num "PnL"] [:th.num "Return"] [:th "Direction"] [:th "Status"]]]
         [:tbody
          (for [{:keys [symbol entry_ts entry_price exit_ts exit_price size pnl direction status] :as t} shown
                :let [ret (:return t)]]
            [:tr
             (when multi? [:td symbol])
             [:td (fmt-ts entry_ts)] [:td.num (fmt-num entry_price)]
             [:td (if (= "Open" status) "–" (fmt-ts exit_ts))] [:td.num (fmt-num exit_price)]
             [:td.num (fmt-compact size)]
             [:td.num {:class (signed-class pnl)} (fmt-num pnl)]
             [:td.num {:class (signed-class ret)} (if (number? ret) (fmt-pct (* 100 ret)) "–")]
             [:td direction] [:td status]])]]])]))

(defn- run-page [sys id]
  (if-let [{:keys [status spec result error requests created_at finished_at duration_ms engine_version
                   data result_bytes selection]}
           (backtests/get-run sys id {:result? true :max-points 1500})]
    (let [{:keys [strategy symbols source interval params rebalance universe]} spec
          common (common-param-names (backtests/strategies sys))
          heading (or (some->> universe (str "Universe ")) (str/join ", " symbols))
          pending? (#{"queued" "running"} status)]
      (layout {:title (str strategy " · " heading) :active :runs
               :refresh (when pending? 2)}
              [:div.title-row
               [:h1 heading " " [:span.muted "· " strategy]]
               (status-badge status)]
              [:p.subtitle (str/join " · " (remove nil? [(when (and (not universe) (< 1 (count symbols)))
                                                            (tickers-label spec))
                                                          (when universe (str (count symbols) " tickers"))
                                                          source interval (range-label spec)
                                                          (when rebalance (str "rebalanced " rebalance))
                                                          (params-label params)]))]
              [:div.actions
               [:a.button.secondary {:href (rerun-href common spec)} "Edit & re-run"]
               [:a.button.secondary {:href (str "/api/backtests/" id)} "JSON"]]
              (case status
                ("queued" "running")
                [:div.card.pending [:p (if (= "queued" status) "Waiting for the backtest worker…" "Running…")
                                    " This page refreshes automatically."]]
                "failed" (error-box (str "Backtest failed: " error))
                "done"
                (list
                 (metric-tiles (:metrics result))
                 (execution-note params (:metrics result))
                 (when (:bias result) (bias-panel (:bias result) selection))
                 [:section.card
                  [:h2 "Equity"]
                  [:div#equity-chart.chart {:aria-label "Portfolio value of the strategy and buy & hold over time"}
                   [:noscript "Enable JavaScript to see the equity chart."]]
                  (json-script "equity-data" (:equity result))
                  (when-let [n (get-in result [:equity :downsampled_from])]
                    [:p.hint (str "Showing " (count (get-in result [:equity :values])) " of " n
                                  " points (min/max kept per bucket).")])]
                 [:div.split
                  [:section
                   [:h2 "Statistics"]
                   [:table.kv
                    [:tbody (for [{:keys [name value]} (:stats result)]
                              [:tr [:th name] [:td.num (stat-value value)]])]]]
                  [:section
                   [:h2 "Run"]
                   [:table.kv
                    [:tbody
                     [:tr [:th "Id"] [:td [:code id]]]
                     [:tr [:th "Requested"] [:td (str requests "×")]]
                     [:tr [:th "Created"] [:td (fmt-ts created_at)]]
                     [:tr [:th "Finished"] [:td (fmt-ts finished_at)]]
                     [:tr [:th "Duration"] [:td (some-> duration_ms (str " ms"))]]
                     [:tr [:th "Result size"] [:td (some-> result_bytes (quot 1024) (str " KB gz"))]]
                     [:tr [:th "Engine version"] [:td [:code engine_version]]]
                     (for [[sym fp] data :when (map? fp)]
                       [:tr [:th (str "Data · " (name sym))]
                        [:td (str (fmt-num (:rows fp)) " bars, " (fmt-ts (:first_ts fp)) " → "
                                  (fmt-ts (:last_ts fp)))]])
                     (for [[k v] (sort-by key params)]
                       [:tr [:th (str "Param · " (name k))] [:td (fmt-compact v)]])]]]]
                 (when (< 1 (count (:assets result))) (assets-table (:assets result)))
                 (trades-table (:trades result)))
                nil)))
    (html-response 404 (layout {:title "Not found" :active :runs}
                               [:h1 "Run not found"]
                               [:p "No backtest with id " [:code id] ". " [:a {:href "/runs"} "All runs"]]))))

;; ── data ────────────────────────────────────────────────────────────────────

(defn- data-page [sys {:keys [values results error]}]
  (let [{:keys [catalog]} sys
        series (catalog/all-series catalog)
        letters (catalog/dead-letters catalog {:limit 50})
        universe-list (universes/list-universes sys)]
    (layout {:title "Data" :active :data}
            [:h1 "Market data"]
            (error-box error)
            (when (seq results)
              [:div.card
               [:h2 "Ingest results"]
               [:table
                [:thead [:tr [:th "Series"] [:th "Status"] [:th.num "Fetched"] [:th.num "Loaded"]
                         [:th.num "Dead-lettered"] [:th "Error"]]]
                [:tbody (for [{:keys [source symbol interval status fetched loaded dead-lettered error]} results]
                          [:tr [:td (str source "/" interval "/" symbol)]
                           [:td (status-badge (if (= "failed" status) "failed" "done"))]
                           [:td.num (fmt-num fetched)] [:td.num (fmt-num loaded)]
                           [:td.num (fmt-num dead-lettered)] [:td.small error]])]]])
            [:form.card {:method "post" :action "/data/ingest"}
             [:h2 "Ingest"]
             [:div.row
              [:label.field {:for "i-source"} [:span.label "Source"]
               [:select {:name "source" :id "i-source"} (source-options sys (get values "source" "yahoo"))]]
              [:label.field.grow {:for "i-symbols"} [:span.label "Tickers"]
               [:input {:type "text" :name "symbols" :id "i-symbols" :required true
                        :value (get values "symbols") :placeholder "SPY, QQQ, ^GSPC" :spellcheck "false"}]]
              [:label.field {:for "i-interval"} [:span.label "Interval"]
               [:select {:name "interval" :id "i-interval"} (interval-options (get values "interval" "1d"))]]
              [:label.field {:for "i-start"} [:span.label "Start"]
               [:input {:type "date" :name "start" :id "i-start" :value (get values "start")}]
               [:span.hint "Blank = source default"]]]
             [:div.actions [:button {:type "submit"} "Ingest"]
              [:span.hint "Incremental: only missing bars are fetched. Large intraday backfills take a while."]]]
            [:section#universes
             [:h2 "Universes " [:span.muted (str "(" (count universe-list) ")")]]
             [:p.hint "Point-in-time ticker sets: a backtest on a universe only holds a ticker while it was "
              "a member, so names that later dropped out count too (no survivorship bias)."]
             (when (seq universe-list)
               [:div.table-wrap
                [:table
                 [:thead [:tr [:th "Name"] [:th.num "Tickers"] [:th.num "Current members"] [:th "Description"]
                          [:th "Updated"] [:th ""]]]
                 [:tbody (for [{:keys [name tickers current description updated_at]} universe-list]
                           [:tr [:td [:a {:href (str "/api/universes/" (url-encode name))} name]]
                            [:td.num tickers] [:td.num current] [:td.small description]
                            [:td.muted.small (fmt-ts updated_at)]
                            [:td [:a {:href (str "/?" (query-string {:universe name}))} "Backtest"]]])]]])
             [:form.card {:method "post" :action "/data/universes"}
              [:div.row
               [:label.field {:for "u-name"} [:span.label "Name"]
                [:input {:type "text" :name "name" :id "u-name" :required true :pattern "[A-Za-z0-9._-]{1,64}"
                         :value (get values "name") :spellcheck "false"}]]
               [:label.field.grow {:for "u-desc"} [:span.label "Description"]
                [:input {:type "text" :name "description" :id "u-desc" :value (get values "description")}]]]
              [:label.field {:for "u-members"} [:span.label "Members (CSV: symbol,from,to)"]
               [:textarea {:name "members" :id "u-members" :rows 6 :required true :spellcheck "false"
                           :placeholder "symbol,from,to\nAAPL,1982-11-30,\nENRNQ,1990-01-01,2001-11-29"}
                (get values "members")]
               [:span.hint "Dates are when the ticker joined and left (exclusive); blank to = still a member. "
                "Saving an existing name replaces it."]]
              [:div.actions [:button {:type "submit"} "Save universe"]]]]
            [:section
             [:h2 "Stored series " [:span.muted (str "(" (count series) ")")]]
             (if (empty? series)
               [:p.empty "Nothing stored yet."]
               [:div.table-wrap
                [:table
                 [:thead [:tr [:th "Source"] [:th "Ticker"] [:th "Interval"] [:th "First bar"]
                          [:th "Last bar"] [:th.num "Bars"] [:th "Updated"] [:th ""]]]
                 [:tbody (for [{:keys [source symbol interval first_ts last_ts rows updated_at]} series]
                           [:tr [:td source] [:td symbol] [:td interval] [:td (fmt-ts first_ts)]
                            [:td (fmt-ts last_ts)] [:td.num (fmt-num rows)] [:td.muted.small (fmt-ts updated_at)]
                            [:td [:a {:href (str "/?" (query-string {:symbols symbol :source source
                                                                     :interval interval}))}
                                  "Backtest"]]])]]])]
            [:section
             [:h2 "Dead letters " [:span.muted (str "(" (count letters) " unresolved)")]]
             (if (empty? letters)
               [:p.empty "None. Failed fetches and invalid records would show up here."]
               (list
                [:form {:method "post" :action "/data/dead-letters/retry"}
                 [:button.secondary {:type "submit"} "Retry all"]]
                [:div.table-wrap
                 [:table
                  [:thead [:tr [:th.num "Id"] [:th "Series"] [:th "Stage"] [:th.num "Attempts"]
                           [:th "Created"] [:th "Error"]]]
                  [:tbody (for [{:keys [id source symbol interval stage attempts created_at error]} letters]
                            [:tr [:td.num id] [:td (str source "/" interval "/" symbol)] [:td stage]
                             [:td.num attempts] [:td.small (fmt-ts created_at)]
                             [:td.small (some-> error (subs 0 (min 160 (count error))))]])]]]))])))

(defn- ingest-form [sys {:keys [form-params]}]
  (try
    (let [symbols (->> (str/split (str (get form-params "symbols")) #"[,\s]+") (remove str/blank?) distinct)
          start (not-empty (get form-params "start"))]
      (when (empty? symbols) (throw (ex-info "enter at least one ticker" {:type :bad-request})))
      (html-response 200 (data-page sys {:values form-params
                                         :results (mapv #(etl/ingest! sys {:source (get form-params "source")
                                                                           :interval (get form-params "interval")
                                                                           :symbol % :start start})
                                                        symbols)})))
    (catch clojure.lang.ExceptionInfo e
      (if (= :bad-request (:type (ex-data e)))
        (html-response 400 (data-page sys {:values form-params :error (ex-message e)}))
        (throw e)))))

;; ── routes ──────────────────────────────────────────────────────────────────

(defn routes [sys]
  [["/" {:no-doc true
         :get (fn [{:keys [query-params]}] (html-response 200 (new-page sys query-params nil)))}]
   ["/runs" {:no-doc true
             :get (fn [req] (html-response 200 (runs-page sys req)))
             :post (partial submit-form sys)}]
   ["/runs/:id" {:no-doc true
                 :get (fn [{{:keys [id]} :path-params}]
                        (let [r (run-page sys id)]
                          (if (map? r) r (html-response 200 r))))}]
   ["/data" {:no-doc true
             :get (fn [_] (html-response 200 (data-page sys {})))}]
   ["/data/ingest" {:no-doc true :post (partial ingest-form sys)}]
   ["/data/universes" {:no-doc true
                       :post (fn [{:keys [form-params]}]
                               (try
                                 (universes/put! sys {:name (str/trim (str (get form-params "name")))
                                                      :description (not-empty (get form-params "description"))
                                                      :members (universes/parse-csv (get form-params "members"))})
                                 (redirect "/data#universes")
                                 (catch clojure.lang.ExceptionInfo e
                                   (if (= :bad-request (:type (ex-data e)))
                                     (html-response 400 (data-page sys {:values form-params :error (ex-message e)}))
                                     (throw e)))))}]
   ["/data/dead-letters/retry" {:no-doc true
                                :post (fn [_] (etl/retry-dead-letters! sys {}) (redirect "/data"))}]])
