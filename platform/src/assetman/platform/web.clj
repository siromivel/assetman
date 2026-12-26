(ns assetman.platform.web
  "Web UI: server-rendered HTML (hiccup) over the same services as the JSON API.

    /              new backtest: strategy, tickers, params
    /runs          past runs (deduplicated registry), filterable
    /runs/:id      results: metrics, equity vs buy & hold, stats, trades, holdout
    /sweeps        parameter sweeps; /sweeps/:id heatmap + ranked cells
    /walk-forwards walk-forward analyses; /walk-forwards/:id folds + out-of-sample equity
    /data          stored series, ingest form, universes, lockbox, dead letters

  JavaScript is progressive enhancement only (/static/app.js: param fieldset
  switching, interval filtering, the equity chart); every page works without it."
  (:require [assetman.platform.backtests :as backtests]
            [assetman.platform.bars :as bars]
            [assetman.platform.catalog :as catalog]
            [assetman.platform.etl :as etl]
            [assetman.platform.ingest :as ingest]
            [assetman.platform.jobs :as jobs]
            [assetman.platform.lockbox :as lockbox]
            [assetman.platform.refresh :as refresh]
            [assetman.platform.source :as source]
            [assetman.platform.sweeps :as sweeps]
            [assetman.platform.universes :as universes]
            [assetman.platform.walkforward :as walkforward]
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

(defn- truncate [s n] (some-> s (subs 0 (min n (count s)))))

(defn- date-part [s] (some-> s (subs 0 (min 10 (count s)))))

(defn- fmt-ts
  "ISO timestamp → 'YYYY-MM-DD HH:MM' (date only when the time is midnight)."
  [s]
  (when s
    (let [s (str/replace (str s) #"[Z]|\.\d+|[+-]\d\d:\d\d$" "")
          [d t] (str/split s #"T")]
      (if (or (nil? t) (str/starts-with? t "00:00:00")) d (str d " " (subs t 0 (min 5 (count t))))))))

(def ^:private status-icon {"done" "✓" "ok" "✓" "partial" "!" "failed" "✕" "running" "◔" "queued" "…"
                            "skipped" "–" "interrupted" "✕"})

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
      (for [[k href label] [[:new "/" "New backtest"] [:runs "/runs" "Runs"] [:sweeps "/sweeps" "Sweeps"]
                            [:walk-forwards "/walk-forwards" "Walk-forward"]
                            [:data "/data" "Data"]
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
        selected (or (get values "strategy") (:name (first strategies)))
        lb (:start (backtests/lockbox sys))]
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
               [:span.hint (if lb
                             [:span "Exclusive; blank = the " [:a {:href "/data#lockbox"} "lockbox"]
                              " (" (date-part lb) ")"]
                             "Exclusive; blank = latest")]]]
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
             [:details.params-sweep {:open (not (str/blank? (get values "grid")))}
              [:summary "Parameter sweep"]
              [:label.field {:for "f-grid"}
               [:span.label "Values to sweep"]
               [:textarea {:name "grid" :id "f-grid" :rows 3 :spellcheck "false"
                           :placeholder "fast=5,10,20\nslow=50:200:50"}
                (get values "grid")]
               [:span.hint "One param per line as name=values: a list (5,10,20) or an inclusive range "
                "(lo:hi:step). Every combination is one backtest, at most " sweeps/max-cells
                "; sweeping one or two params draws a heatmap. Each combination counts as a variant "
                "tried, which lowers the deflated Sharpe."]]
              [:div.row.wf-row
               [:label.field {:for "f-train"}
                [:span.label "Walk-forward: train"]
                [:input {:type "text" :name "train" :id "f-train" :value (get values "train") :placeholder "3y"
                         :size 6 :spellcheck "false"}]]
               [:label.field {:for "f-test"}
                [:span.label "test"]
                [:input {:type "text" :name "test" :id "f-test" :value (get values "test") :placeholder "1y"
                         :size 6 :spellcheck "false"}]]
               [:label.field {:for "f-select"}
                [:span.label "pick by"]
                [:select {:name "select_by" :id "f-select"}
                 (for [[v label] [["sharpe" "Sharpe"] ["sortino" "Sortino"] ["total_return_pct" "Total return"]]]
                   [:option {:value v :selected (= v (get values "select_by" "sharpe"))} label])]]
               [:div.field
                [:span.label "Train window"]
                [:label.radio {:for "f-anchored"}
                 [:input {:type "checkbox" :name "anchored" :id "f-anchored" :checked (= "on" (get values "anchored"))}]
                 " anchored (from the start)"]]
               [:span.hint.grow "Optional. With train and test set (3y, 18m, 26w, 90d), the sweep is re-run on "
                "each train window and its best cell traded on the next test window, giving an "
                "out-of-sample result."]]]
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

(defn- submit-runs
  "Identify (validate) every request before queueing any, so a typo in one ticker
  doesn't leave half the runs queued."
  [sys reqs]
  (let [jobs (mapv #(backtests/identify sys %) reqs)
        launched (mapv #(backtests/launch! sys %) jobs)]
    (backtests/await-all launched (when (= 1 (count launched)) 3000))
    (if (= 1 (count launched))
      (redirect (str "/runs/" (:id (first launched))))
      (redirect (str "/runs?" (query-string {:ids (str/join "," (map :id launched))}))))))

(defn- submit-form [sys {:keys [form-params]}]
  (try
    (let [reqs (doall (form->requests sys form-params))
          grid (get form-params "grid")]
      (if-not (str/blank? grid)
        (do (when (< 1 (count reqs))
              (throw (ex-info "a sweep runs one portfolio; choose “One portfolio” or a single ticker"
                              {:type :bad-request})))
            (if (str/blank? (get form-params "train"))
              (redirect (str "/sweeps/" (:id (sweeps/submit! sys (assoc (first reqs) :grid (sweeps/parse-grid grid))
                                                               {:wait-ms 0}))))
              (redirect (str "/walk-forwards/"
                             (:id (walkforward/submit! sys (assoc (first reqs)
                                                                  :grid (sweeps/parse-grid grid)
                                                                  :train (get form-params "train")
                                                                  :test (get form-params "test")
                                                                  :anchored (= "on" (get form-params "anchored"))
                                                                  :select_by (get form-params "select_by"))
                                                       {}))))))
        (submit-runs sys reqs)))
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
   [:td strategy (when (:holdout spec) [:span.tag "holdout"])
    (when (:walk_forward spec) [:span.tag {:title "a walk-forward test window"} "walk-forward"])]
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
        refresh? (some (comp jobs/pending? :status) runs)]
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

(defn- dsr-verdict [dsr]
  (cond (nil? dsr) ""
        (>= dsr 0.95) " — likely real"
        (>= dsr 0.5) " — weak evidence"
        :else " — indistinguishable from luck"))

(defn- holdout-check [{:keys [period lockbox_start overlaps evaluation evaluations]} spec]
  (case period
    "research"
    (if overlaps
      (check-row false "Read lockbox data"
                 (str "made before the lockbox was set, this run read bars from " (date-part lockbox_start)
                      " on; re-run it for a clean research result"))
      (check-row true "Holdout untouched"
                 (if (= (date-part (:end spec)) (date-part lockbox_start))
                   (str "the run stops where the lockbox starts (" (date-part lockbox_start) ")")
                   (str "the run stops before " (date-part (:end spec)) "; bars from " (date-part lockbox_start)
                        " on are reserved"))))
    "unprotected"
    (check-row false "No holdout reserved"
               "every bar is in-sample; reserve a lockbox on the " [:a {:href "/data#lockbox"} "Data page"]
               " before tuning")
    "holdout"
    (if (= 1 evaluation)
      (check-row true "Out-of-sample" (str "the first evaluation of this holdout ("
                                           (date-part lockbox_start) " on)"))
      (check-row false (str "Holdout evaluation " (or evaluation "?") " of " evaluations)
                 "earlier evaluations saw this data; choosing between them makes the holdout partly in-sample"))
    nil))

(defn- bias-panel [{:keys [lookahead warmup coverage survivorship settle]} selection holdout spec]
  (let [short (filter :short warmup)
        early (filter :ends_early coverage)
        excluded (:excluded_missing_data survivorship)
        {:keys [trials trial_groups trials_any_range psr dsr]} selection]
    [:section.card.bias
     [:h2 "Bias checks"]
     [:ul.checks
      (check-row (:passed lookahead) "No lookahead"
                 (str "every past decision was unchanged when later bars were removed ("
                      (count (:checkpoints lookahead)) " checkpoints)"))
      (cond
        (and (empty? short) (:path_dependent settle) (not (:settled settle)))
        (check-row false "State may not have settled"
                   "positions at the start depend on history before the warmup, and the extra history "
                   "loaded didn't pin them down; start later in the data")
        (and (empty? short) (:path_dependent settle))
        (check-row true "Warmup satisfied"
                   (str "a stateful strategy: positions at the start depend on earlier history, so "
                        (some-> (first warmup) :settle) " extra bars were loaded to settle them"))
        (empty? short)
        (check-row true "Warmup satisfied" "indicators had their full history before the first bar")
        :else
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
                   (str trials " variant" (when (> trials 1) "s") " tried on these dates (" trials_any_range " on any)")
                   (str "probability the Sharpe is above zero: " (fmt-pct (some-> psr (* 100)))
                        "; after deflating for the " trial_groups " group" (when (> trial_groups 1) "s")
                        " of similar variants: " (fmt-pct (some-> dsr (* 100)))
                        (dsr-verdict dsr))))
      (holdout-check holdout spec)]]))

(defn- tile [label value & [cls sub]]
  [:div.tile
   [:div.tile-label label]
   [:div.tile-value {:class cls} value]
   (when sub [:div.tile-sub sub])])

(defn- metric-tiles [{:keys [total_return_pct benchmark_return_pct sharpe sortino max_drawdown_pct
                             win_rate_pct trades risk_free_pct]}]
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
   (tile "Sharpe" (fmt-num sharpe) nil
         (str "Sortino " (fmt-num sortino)
              (when (number? risk_free_pct) (str " · over T-bills at " (fmt-pct risk_free_pct) " a year"))))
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

(def ^:private compare-metrics
  [[:total_return_pct "Total return" fmt-pct] [:benchmark_return_pct "Buy & hold" fmt-pct]
   [:sharpe "Sharpe" fmt-num] [:max_drawdown_pct "Max drawdown" fmt-pct] [:trades "Trades" fmt-num]])

(defn- evaluate-form [id]
  [:form.inline {:method "post" :action (str "/runs/" id "/holdout")
                 :data-confirm (str "Evaluate this configuration on the holdout? It's recorded, and only the "
                                    "first evaluation of a holdout is a clean out-of-sample test.")}
   [:button {:type "submit"} "Evaluate on holdout"]])

(defn- holdout-section
  "Research run: evaluate it on the lockbox (or link the evaluation). Holdout run:
  research vs holdout side by side."
  [id {:keys [period lockbox_start overlaps evaluated research_run research_metrics research_range]} metrics]
  (case period
    "research"
    [:section.card.holdout
     [:h2 "Holdout"]
     (cond
       overlaps [:p.hint "This run read lockbox data, so it can't be tested on it. Re-run it ("
                 [:i "Edit & re-run"] ") to get a research run that stops before the lockbox."]
       (seq evaluated) [:p "Evaluated on the holdout: "
                        (interpose ", " (for [h evaluated] [:a {:href (str "/runs/" h)} [:code h]]))]
       :else (list [:p.hint (str "Data from " (date-part lockbox_start) " on is reserved. When this is the "
                                 "configuration you're committing to, test it there once.")]
                   (evaluate-form id)))]
    "holdout"
    [:section.card.holdout
     [:h2 "Research vs holdout"]
     [:div.table-wrap
      [:table
       [:thead [:tr [:th ""]
                [:th.num [:a {:href (str "/runs/" research_run)} "Research"]
                 [:div.hint (range-label research_range)]]
                [:th.num "Holdout" [:div.hint (str (date-part lockbox_start) " → latest")]]]]
       [:tbody (for [[k label f] compare-metrics]
                 [:tr [:th label] [:td.num (f (get research_metrics k))] [:td.num (f (get metrics k))]])]]]
     [:p.hint "Expect the holdout to be weaker: research numbers carry the optimism of having been chosen. "
      "A holdout Sharpe near zero or below says the edge didn't survive."]]
    nil))

(defn- run-page [sys id]
  (if-let [{:keys [status spec result error requests created_at finished_at duration_ms engine_version
                   data result_bytes selection holdout]}
           (backtests/get-run sys id {:result? true :max-points 1500})]
    (let [{:keys [strategy symbols source interval params rebalance universe]} spec
          common (common-param-names (backtests/strategies sys))
          heading (or (some->> universe (str "Universe ")) (str/join ", " symbols))
          pending? (jobs/pending? status)]
      (layout {:title (str strategy " · " heading) :active :runs
               :refresh (when pending? 2)}
              [:div.title-row
               [:h1 heading " " [:span.muted "· " strategy] (when (:holdout spec) [:span.tag "holdout"])
                (when (:walk_forward spec) [:span.tag "walk-forward test"])]
               (status-badge status)]
              [:p.subtitle (str/join " · " (remove nil? [(when (and (not universe) (< 1 (count symbols)))
                                                            (tickers-label spec))
                                                          (when universe (str (count symbols) " tickers"))
                                                          source interval (range-label spec)
                                                          (when rebalance (str "rebalanced " rebalance))
                                                          (params-label params)]))]
              [:div.actions
               (when-not (:holdout spec)
                 [:a.button.secondary {:href (rerun-href common spec)} "Edit & re-run"])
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
                 (when (:bias result) (bias-panel (:bias result) selection holdout spec))
                 (holdout-section id holdout (:metrics result))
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

;; ── sweeps ──────────────────────────────────────────────────────────────────

(def ^:private heat-metrics
  {"sharpe" {:label "Sharpe" :fmt fmt-num}
   "total_return_pct" {:label "Total return" :fmt fmt-pct}})

(defn- heat-scale
  "Values straddling zero get a diverging scale (blue above, red below, gray at 0,
  symmetric so equal distances from 0 look equal). Values all on one side get a
  one-hue sequential scale over their own range, so the color resolves the
  differences between cells instead of spending itself on the distance from 0."
  [vs]
  (let [vs (filter number? vs)]
    (when (seq vs)
      (let [lo (apply min vs) hi (apply max vs)]
        (cond (and (neg? lo) (pos? hi)) {:mode :diverging :lo (- (max (- lo) hi)) :hi (max (- lo) hi)}
              (neg? lo) {:mode :negative :lo lo :hi hi}
              :else {:mode :positive :lo lo :hi hi})))))

(defn- heat-class [v {:keys [mode lo hi]}]
  (if-not (and (number? v) mode)
    "hm-none"
    (let [v (double v)
          step (fn [t] (min 4 (max 1 (long (Math/ceil (* 4 t))))))
          span (- hi lo)]
      (case mode
        :diverging (let [t (/ (Math/abs v) hi)]
                     (if (< t 0.05) "hm-0" (str (if (pos? v) "hm-p" "hm-m") (step t))))
        :positive (str "hm-p" (if (pos? span) (step (max 0.01 (/ (- v lo) span))) 4))
        ;; all below zero: the most negative is the strongest red
        :negative (str "hm-m" (if (pos? span) (step (max 0.01 (/ (- hi v) span))) 4))))))

(defn- cell-tip [{:keys [params metrics status error]}]
  (str/join "\n" (concat [(str/join " " (for [[k v] params] (str (name k) "=" (fmt-compact v))))]
                         (if (= "done" status)
                           [(str "Sharpe " (fmt-num (:sharpe metrics)))
                            (str "Return " (fmt-pct (:total_return_pct metrics)))
                            (str "Max drawdown " (fmt-pct (:max_drawdown_pct metrics)))
                            (str "Trades " (fmt-num (:trades metrics)))]
                           [(str status (some->> error (str ": ")))]))))

(defn- heatmap
  "Grid of cells colored by `metric` for one or two swept params (rows: the first,
  columns: the second). Each cell links to its run; values are printed in the
  cells, and the ranked table below is the same data as text."
  [{:keys [grid cells best]} metric]
  (let [{:keys [label] f :fmt} (heat-metrics metric)
        [rp cp] (map :param grid)
        k (keyword metric)
        by (into {} (for [c cells] [[(get-in c [:params (keyword rp)]) (when cp (get-in c [:params (keyword cp)]))] c]))
        scale (heat-scale (for [c cells :when (= "done" (:status c))] (get-in c [:metrics k])))
        cols (if cp (:values (second grid)) [nil])
        labels? (<= (count cells) 80)]
    [:div.heatmap-wrap
     (when scale
       [:div.legend.heat-legend {:aria-hidden "true"}
        [:span (str label ": ")]
        [:span (f (:lo scale))]
        (for [c (case (:mode scale)
                  :diverging ["hm-m4" "hm-m3" "hm-m2" "hm-m1" "hm-0" "hm-p1" "hm-p2" "hm-p3" "hm-p4"]
                  :positive ["hm-p1" "hm-p2" "hm-p3" "hm-p4"]
                  :negative ["hm-m4" "hm-m3" "hm-m2" "hm-m1"])]
          [:span.swatch {:class c}])
        [:span (f (:hi scale))]
        [:span.muted (if (= :diverging (:mode scale)) "· centered on 0 · ★ best Sharpe" "· ★ best Sharpe")]])
     [:table.heatmap {:aria-label (str label " by " rp (when cp (str " and " cp)))}
      [:thead [:tr [:th.corner [:span rp] (when cp [:span.muted (str " ↓ · " cp " →")])]
               (for [c cols] [:th.num (if cp (fmt-compact c) label)])]]
      [:tbody
       (for [r (:values (first grid))]
         [:tr [:th.num (fmt-compact r)]
          (for [c cols
                :let [{:keys [run status metrics] :as cell} (by [r c])
                      v (get metrics k)
                      best? (and cell (= run (:run best)))]]
            [:td {:class (str (heat-class (when (= "done" status) v) scale) (when best? " best"))}
             (when cell
               [:a {:href (when run (str "/runs/" run)) :data-tip (cell-tip cell)
                    :aria-label (cell-tip cell) :tabindex (when-not run 0)}
                (when best? [:span.star {:aria-hidden "true"} "★"])
                (cond (not= "done" status) [:span.muted (status-icon status "?")]
                      labels? (f v))])])])]]]))

(defn- sweep-title [{:keys [spec]}]
  (str (:strategy spec) " · " (or (some->> (:universe spec) (str "universe ")) (str/join ", " (:symbols spec)))))

(defn- sweep-rerun-href [common {:keys [spec grid]}]
  (str (rerun-href common spec) "&"
       (query-string {:grid (str/join "\n" (for [{:keys [param values]} grid]
                                            (str param "=" (str/join "," (map fmt-compact values)))))})))

(defn- sweeps-page [sys]
  (let [sws (sweeps/list-sweeps sys {:limit 100})]
    (layout {:title "Sweeps" :active :sweeps :refresh (when (some #(= "running" (:status %)) sws) 3)}
            [:h1 "Sweeps"]
            (if (empty? sws)
              [:p.empty "No sweeps yet. Open " [:i "Parameter sweep"] " on the " [:a {:href "/"} "backtest form"] "."]
              [:div.table-wrap
               [:table
                [:thead [:tr [:th "Status"] [:th "Sweep"] [:th "Data"] [:th "Swept"] [:th.num "Cells"]
                         [:th "Best (by Sharpe)"] [:th.num "Sharpe"] [:th.num {:title "Deflated Sharpe"} "DSR"]
                         [:th "Last requested"]]]
                [:tbody
                 (for [{:keys [id status counts grid best spec last_requested_at] :as sw} sws]
                   [:tr
                    [:td [:a {:href (str "/sweeps/" id)} (status-badge status)]]
                    [:td [:a {:href (str "/sweeps/" id)} (sweep-title sw)]]
                    [:td.muted (str (:source spec) " · " (:interval spec))]
                    [:td.small (str/join " × " (for [{:keys [param values]} grid] (str param " (" (count values) ")")))]
                    [:td.num (reduce + (vals counts))]
                    [:td.small (some-> best :params params-label)]
                    [:td.num (fmt-num (get-in best [:metrics :sharpe]))]
                    [:td.num (fmt-pct (some-> best :selection :dsr (* 100)))]
                    [:td.muted.small (fmt-ts last_requested_at)]])]]]))))

(defn- sweep-page [sys id {:keys [query-params]}]
  (if-let [{:keys [spec grid cells counts status best] :as sw} (sweeps/get-sweep sys id)]
    (let [metric (if (contains? heat-metrics (get query-params "metric")) (get query-params "metric") "sharpe")
          common (common-param-names (backtests/strategies sys))
          n (count cells)
          done (counts "done" 0)
          pending? (= "running" status)
          {:keys [selection holdout]} best
          ppy (get-in best [:metrics :periods_per_year])]
      (layout {:title (str "Sweep · " (sweep-title sw)) :active :sweeps :refresh (when pending? 3)}
              [:div.title-row [:h1 "Sweep " [:span.muted "· " (sweep-title sw)]] (status-badge status)]
              [:p.subtitle (str/join " · " (remove str/blank?
                                                   [(:source spec) (:interval spec) (range-label spec)
                                                    (some->> (:rebalance spec) (str "rebalanced "))
                                                    (some->> (not-empty (:params spec)) params-label (str "fixed: "))]))]
              [:div.actions
               [:a.button.secondary {:href (sweep-rerun-href common sw)} "Edit & re-run"]
               [:a.button.secondary {:href (str "/api/sweeps/" id)} "JSON"]]
              (when pending?
                [:div.card.pending [:p (str done " of " (- n (counts "skipped" 0)) " cells done") (when (pos? (counts "failed" 0))
                                                                          (str ", " (counts "failed") " failed"))
                                    ". This page refreshes automatically."]])
              (when best
                [:section.card.best
                 [:h2 "Best by Sharpe"]
                 [:p [:a {:href (str "/runs/" (:run best))} (params-label (:params best))] " → Sharpe "
                  [:b (fmt-num (get-in best [:metrics :sharpe]))] ", return "
                  [:b {:class (signed-class (get-in best [:metrics :total_return_pct]))}
                   (fmt-pct (get-in best [:metrics :total_return_pct]))]
                  ", max drawdown " (fmt-pct (get-in best [:metrics :max_drawdown_pct]))]
                 (when-let [{:keys [trials trial_groups trials_any_range dsr expected_max_sharpe]} selection]
                   [:p.hint
                    (str trials " variants tried on these dates (" trials_any_range " on any), in " trial_groups
                         " group" (when (> trial_groups 1) "s") " with similar returns. Picking the best of " trial_groups
                         " with no edge at all would show a Sharpe of about "
                         (fmt-num (when (and expected_max_sharpe ppy) (* expected_max_sharpe (Math/sqrt ppy))))
                         "; probability the best one's edge is real after deflating for that: "
                         (fmt-pct (some-> dsr (* 100))) (dsr-verdict dsr) ".")])
                 (case (:period holdout)
                   "research" (if (seq (:evaluated holdout))
                                [:p "Evaluated on the holdout: "
                                 (interpose ", " (for [h (:evaluated holdout)] [:a {:href (str "/runs/" h)} [:code h]]))]
                                (evaluate-form (:run best)))
                   "unprotected" [:p.hint "No holdout is reserved, so there's no out-of-sample test for this pick. "
                                  [:a {:href "/data#lockbox"} "Reserve a lockbox"] " before tuning."]
                   nil)])
              (when (<= 1 (count grid) 2)
                [:section.card
                 [:div.title-row
                  [:h2 (str (:label (heat-metrics metric)) " by " (str/join " and " (map :param grid)))]
                  [:nav.segmented {:aria-label "Metric"}
                   (for [[m {:keys [label]}] heat-metrics]
                     [:a {:href (str "/sweeps/" id "?metric=" m) :class (when (= m metric) "active")
                          :aria-current (when (= m metric) "true")} label])]]
                 (heatmap sw metric)])
              [:section
               [:h2 "Cells " [:span.muted (str "(" n ", ranked by Sharpe)")]]
               [:div.table-wrap
                [:table
                 [:thead [:tr [:th "Status"] (for [{:keys [param]} grid] [:th.num param])
                          [:th.num "Sharpe"] [:th.num "Return"] [:th.num "Buy & hold"] [:th.num "Max DD"]
                          [:th.num "Trades"] [:th "Run"]]]
                 [:tbody
                  (for [{:keys [params metrics status run error]}
                        (sort-by #(- (or (get-in % [:metrics :sharpe]) ##-Inf)) cells)]
                    [:tr {:class (when (= run (:run best)) "best-row")}
                     [:td (status-badge status)]
                     (for [{:keys [param]} grid] [:td.num (fmt-compact (get params (keyword param)))])
                     [:td.num (fmt-num (:sharpe metrics))]
                     [:td.num {:class (signed-class (:total_return_pct metrics))} (fmt-pct (:total_return_pct metrics))]
                     [:td.num.muted (fmt-pct (:benchmark_return_pct metrics))]
                     [:td.num (fmt-pct (:max_drawdown_pct metrics))]
                     [:td.num (fmt-num (:trades metrics))]
                     [:td (when run [:a {:href (str "/runs/" run)} [:code (subs run 0 8)]])
                      (when error [:span.small.muted (str " " (truncate error 80))])]])]]]]))
    (html-response 404 (layout {:title "Not found" :active :sweeps}
                               [:h1 "Sweep not found"]
                               [:p "No sweep with id " [:code id] ". " [:a {:href "/sweeps"} "All sweeps"]]))))

;; ── walk-forward ────────────────────────────────────────────────────────────

(defn- wf-title [{:keys [spec]}]
  (str (:strategy spec) " · " (or (some->> (:universe spec) (str "universe ")) (str/join ", " (:symbols spec)))))

(defn- wf-config-label [{:keys [config]}]
  (str "train " (:train config) (when (:anchored config) " anchored") " · test " (:test config)
       " · pick by " (:select_by config)))

(defn- wf-rerun-href [common {:keys [spec config]}]
  (str (rerun-href common (assoc spec :start (:start config) :end (:end config))) "&"
       (query-string {:grid (str/join "\n" (for [{:keys [param values]} (:grid config)]
                                            (str param "=" (str/join "," (map fmt-compact values)))))
                      :train (:train config) :test (:test config) :select_by (:select_by config)
                      :anchored (when (:anchored config) "on")})))

(defn- walk-forwards-page [sys]
  (let [rs (walkforward/list-walk-forwards sys {:limit 100})]
    (layout {:title "Walk-forward" :active :walk-forwards :refresh (when (some #(= "running" (:status %)) rs) 3)}
            [:h1 "Walk-forward"]
            [:p.hint "Re-tune on each train window, trade the next window with the pick: an out-of-sample "
             "estimate of what tuning this strategy would have earned. Start one from the "
             [:a {:href "/"} "backtest form"] " (Parameter sweep → Walk-forward)."]
            (if (empty? rs)
              [:p.empty "No walk-forward analyses yet."]
              [:div.table-wrap
               [:table
                [:thead [:tr [:th "Status"] [:th "Analysis"] [:th "Data"] [:th "Windows"] [:th "Range"]
                         [:th.num "OOS return"] [:th.num "Buy & hold"] [:th.num "OOS Sharpe"] [:th "Last requested"]]]
                [:tbody
                 (for [{:keys [id status config metrics spec last_requested_at] :as r} rs]
                   [:tr
                    [:td [:a {:href (str "/walk-forwards/" id)} (status-badge status)]]
                    [:td [:a {:href (str "/walk-forwards/" id)} (wf-title r)]]
                    [:td.muted (str (:source spec) " · " (:interval spec))]
                    [:td.small (wf-config-label r)]
                    [:td.muted (str (:start config) " → " (:end config))]
                    [:td.num {:class (signed-class (:total_return_pct metrics))} (fmt-pct (:total_return_pct metrics))]
                    [:td.num.muted (fmt-pct (:benchmark_return_pct metrics))]
                    [:td.num (fmt-num (:sharpe metrics))]
                    [:td.muted.small (fmt-ts last_requested_at)]])]]]))))

(defn- walk-forward-page [sys id]
  (if-let [{:keys [config folds status error metrics in_sample efficiency selection equity] :as r}
           (walkforward/get-walk-forward sys id {:max-points 1500})]
    (let [common (common-param-names (backtests/strategies sys))
          tested (filter :test folds)
          current (last folds)
          picked (count (filter #(= "done" (:test_status %)) tested))
          pending? (= "running" status)
          lb (:start (backtests/lockbox sys))
          ppy (:periods_per_year metrics)
          {:keys [trials dsr psr expected_max_sharpe]} selection]
      (layout {:title (str "Walk-forward · " (wf-title r)) :active :walk-forwards :refresh (when pending? 3)}
              [:div.title-row [:h1 "Walk-forward " [:span.muted "· " (wf-title r)]] (status-badge status)]
              [:p.subtitle (str/join " · " [(get-in r [:spec :source]) (get-in r [:spec :interval])
                                            (str (:start config) " → " (:end config)) (wf-config-label r)
                                            (str "grid " (str/join " × " (for [{:keys [param values]} (:grid config)]
                                                                           (str param " (" (count values) ")"))))])]
              [:div.actions
               [:a.button.secondary {:href (wf-rerun-href common r)} "Edit & re-run"]
               [:a.button.secondary {:href (str "/api/walk-forwards/" id)} "JSON"]]
              (case status
                "running" [:div.card.pending
                           [:p (str picked " of " (count tested) " test windows done. Each fold sweeps its train "
                                    "window first. This page refreshes automatically.")]]
                "interrupted" (error-box (list "The process running this analysis stopped. "
                                               [:a {:href (wf-rerun-href common r)} "Submit it again"]
                                               " to resume; finished runs are reused."))
                "failed" (error-box (str "Walk-forward failed: " error))
                nil)
              (when metrics
                (list
                 [:div.tiles
                  (tile "Out-of-sample return" (fmt-pct (:total_return_pct metrics))
                        (signed-class (:total_return_pct metrics))
                        (str "buy & hold " (fmt-pct (:benchmark_return_pct metrics))))
                  (tile "Out-of-sample Sharpe" (fmt-num (:sharpe metrics)) nil
                        (str "in-sample picks " (fmt-num (:mean_sharpe in_sample))))
                  (tile "Kept out of sample" (if efficiency (fmt-pct (* 100 efficiency)) "–") nil
                        "OOS Sharpe ÷ mean in-sample Sharpe")
                  (tile "Max drawdown" (fmt-pct (:max_drawdown_pct metrics)))
                  (tile "Trades" (fmt-num (:trades metrics)))
                  (tile "Folds" (fmt-num (count tested)))]
                 [:section.card.bias
                  [:h2 "Bias checks"]
                  [:ul.checks
                   (check-row true "Out-of-sample by construction"
                              "each test window was traded with params picked on data before it")
                   (when trials
                     (check-row (and dsr (>= dsr 0.95))
                                (str trials " walk-forward" (when (> trials 1) "s") " tried on this data")
                                (str "probability the out-of-sample Sharpe is above zero: " (fmt-pct (some-> psr (* 100)))
                                     "; after deflating for the analyses tried: " (fmt-pct (some-> dsr (* 100)))
                                     (dsr-verdict dsr)
                                     (when (and (> trials 1) expected_max_sharpe ppy)
                                       (str " (luck alone: ~" (fmt-num (* expected_max_sharpe (Math/sqrt ppy))) ")")))))
                   (if lb
                     (check-row true "Holdout untouched" (str "the analysis stops before the lockbox ("
                                                              (date-part lb) ")"))
                     (check-row false "No holdout reserved"
                                "re-tuning the walk-forward settings until it looks good is selection too; "
                                [:a {:href "/data#lockbox"} "reserve a lockbox"]))]]
                 [:section.card
                  [:h2 "Out-of-sample equity"]
                  [:div#equity-chart.chart {:aria-label "Stitched out-of-sample portfolio value vs buy & hold"}
                   [:noscript "Enable JavaScript to see the equity chart."]]
                  (json-script "equity-data" equity)
                  [:p.hint "The test windows chained end to end: each starts from the previous one's ending value. "
                   "Positions are re-established at each window's start."]]))
              (when-let [p (:pick current)]
                [:section.card
                 [:h2 "Current pick"]
                 [:p [:a {:href (str "/runs/" (:run p))} (params-label (:params p))]
                  [:span.muted (str " — best on " (str/join " → " (:train current)) ", Sharpe "
                                    (fmt-num (get-in p [:metrics :sharpe])))]]
                 (let [h (:holdout (backtests/get-run sys (:run p)))]
                   (case (:period h)
                     "research" (if (seq (:evaluated h))
                                  [:p "Evaluated on the holdout: "
                                   (interpose ", " (for [x (:evaluated h)] [:a {:href (str "/runs/" x)} [:code x]]))]
                                  (evaluate-form (:run p)))
                     nil))])
              [:section
               [:h2 "Folds"]
               [:div.table-wrap
                [:table
                 [:thead [:tr [:th.num "#"] [:th "Train (sweep)"] [:th "Test"] [:th "Pick"]
                          [:th.num "In-sample Sharpe"] [:th.num "OOS Sharpe"] [:th.num "OOS return"]
                          [:th.num "Buy & hold"] [:th "Status"]]]
                 [:tbody
                  (for [[i {:keys [train test sweep pick test_run test_metrics test_status sweep_status]}]
                        (map-indexed vector folds)]
                    [:tr {:class (when-not test "best-row")}
                     [:td.num (if test (inc i) "now")]
                     [:td [:a {:href (str "/sweeps/" sweep)} (str/join " → " train)]]
                     [:td (if test
                            (if test_run [:a {:href (str "/runs/" test_run)} (str/join " → " test)] (str/join " → " test))
                            [:span.muted "current pick"])]
                     [:td.small (some-> pick :params params-label)]
                     [:td.num (fmt-num (get-in pick [:metrics :sharpe]))]
                     [:td.num (fmt-num (:sharpe test_metrics))]
                     [:td.num {:class (signed-class (:total_return_pct test_metrics))}
                      (fmt-pct (:total_return_pct test_metrics))]
                     [:td.num.muted (fmt-pct (:benchmark_return_pct test_metrics))]
                     [:td (status-badge (or test_status (if (= "running" sweep_status) "running" sweep_status)))]])]]]
               [:p.hint "Picks that jump around between folds suggest the in-sample optimum is noise. "
                "Each train window links to its sweep heatmap."]]))
    (html-response 404 (layout {:title "Not found" :active :walk-forwards}
                               [:h1 "Walk-forward not found"]
                               [:p "No analysis with id " [:code id] ". "
                                [:a {:href "/walk-forwards"} "All walk-forwards"]]))))

;; ── data ────────────────────────────────────────────────────────────────────

(defn- lockbox-section [sys values]
  (let [{:keys [lockbox evaluations]} (lockbox/status sys)
        {:keys [start set_at note forced_over_runs]} lockbox]
    [:section#lockbox
     [:h2 "Lockbox"]
     [:p.hint "A holdout period kept away from research: backtests and sweeps stop before it, so once "
      "you've settled on a configuration you can test it on data it was never tuned on. Only the first "
      "evaluation is a clean test; each one is recorded."]
     [:div.card
      (if lockbox
        (list
         [:p "Data from " [:b (date-part start)] " on is the holdout"
          (when note [:span.muted (str " — " note)]) "."]
         [:ul.checks
          (check-row (zero? evaluations)
                     (case evaluations 0 "Not evaluated yet" 1 "Evaluated once" (str "Evaluated " evaluations " times"))
                     (if (> evaluations 1)
                       "only the first evaluation was out-of-sample; later ones were chosen knowing earlier results"
                       "evaluate a run from its page or a sweep's best cell"))
          (when (pos? (or forced_over_runs 0))
            (check-row false "Set over seen data"
                       (str forced_over_runs " run(s) had already read this period when it was reserved")))]
         [:p.hint (str "Set " (fmt-ts set_at) ". ")])
        [:p "No lockbox: every bar is research data, so nothing is left for an out-of-sample test."])
      [:form {:method "post" :action "/data/lockbox"}
       [:div.row
        [:label.field {:for "l-start"} [:span.label (if lockbox "Move the start to" "Holdout starts")]
         [:input {:type "date" :name "start" :id "l-start" :required true :value (get values "lockbox-start")}]]
        [:label.field.grow {:for "l-note"} [:span.label "Note"]
         [:input {:type "text" :name "note" :id "l-note" :value (get values "note")
                  :placeholder "e.g. last 2 years, untouched since 2025-06"}]]
        [:div.field
         [:span.label "Seen data"]
         [:label.radio {:for "l-force"}
          [:input {:type "checkbox" :name "force" :id "l-force" :checked (= "on" (get values "force"))}]
          " Reserve it anyway"]]]
       [:div.actions [:button {:type "submit"} (if lockbox "Move lockbox" "Reserve holdout")]
        [:span.hint "Refused if finished runs already read bars from that date on, unless you tick the box. "
         "A fixed date means newly ingested bars join the holdout."]]]
      (when lockbox
        [:form.inline {:method "post" :action "/data/lockbox/clear"
                       :data-confirm "Remove the lockbox? All data becomes research data."}
         [:button.secondary {:type "submit"} "Remove lockbox"]])]]))

(defn- jobs-section [runs]
  [:section#jobs
   [:h2 "Ingest jobs " [:a.small {:href "/api/ingest/runs?limit=100"} "all (JSON)"]]
   (if (empty? runs)
     [:p.empty "None yet."]
     [:div.table-wrap
      [:table
       [:thead [:tr [:th "Status"] [:th "Series"] [:th "Trigger"] [:th.num "Fetched"] [:th.num "Loaded"]
                [:th.num "Dead-lettered"] [:th "Started"] [:th "Finished"] [:th "Error"]]]
       [:tbody (for [{:keys [source symbol interval status trigger fetched loaded dead_lettered started_at
                             finished_at error]} runs]
                 [:tr [:td (status-badge status)] [:td (str source "/" interval "/" symbol)]
                  [:td.muted (or trigger "–")]
                  [:td.num (fmt-num fetched)] [:td.num (fmt-num loaded)] [:td.num (fmt-num dead_lettered)]
                  [:td.muted.small (fmt-ts started_at)] [:td.muted.small (fmt-ts finished_at)]
                  [:td.small (truncate error 120)]])]]])])

(defn- series-key-params [{:keys [source symbol interval]}]
  (list [:input {:type "hidden" :name "source" :value source}]
        [:input {:type "hidden" :name "symbol" :value symbol}]
        [:input {:type "hidden" :name "interval" :value interval}]))

(defn- refresh-cell [{:keys [paused in_progress stale due last_attempt last_status failures next_at]}]
  (cond paused [:span.muted "paused"]
        in_progress [:span "updating…"]
        (not stale) [:span.muted "up to date · next " (fmt-ts next_at) " UTC"]
        :else [:span (if due "due" (str "next " (fmt-ts next_at)))
               (when (pos? failures)
                 [:span.small.neg (str " · " failures " failed attempt" (when (> failures 1) "s"))])
               (when (and last_attempt (zero? failures))
                 [:span.small.muted (str " · tried " (fmt-ts last_attempt) " (" last_status ")")])]))

(defn- data-page [sys {:keys [values error]}]
  (let [{:keys [catalog]} sys
        {:keys [enabled] series :series} (refresh/status sys)
        active (ingest/list-runs sys {:active? true :limit 500})
        ;; everything still in flight, plus the latest few finished
        runs (concat active (take 6 (remove (comp jobs/pending? :status) (ingest/list-runs sys {:limit 20}))))
        active? (some (comp jobs/pending? :status) active)
        letters (catalog/dead-letters catalog {:limit 50})
        universe-list (universes/list-universes sys)]
    (layout {:title "Data" :active :data :refresh (when active? 3)}
            [:h1 "Market data"]
            (error-box error)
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
              [:span.hint "Runs in the background (one at a time); this page updates as it goes. Incremental: "
               "only missing bars are fetched. Large intraday backfills take a while."]]]
            (jobs-section runs)
            (lockbox-section sys values)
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
            [:section#series
             [:div.title-row
              [:h2 "Stored series " [:span.muted (str "(" (count series) ")")]]
              [:div.actions.inline-actions
               [:form.inline {:method "post" :action "/data/refresh"}
                [:button.secondary {:type "submit"} "Refresh stale now"]]
               [:form.inline {:method "post" :action "/data/refresh/enabled"}
                [:input {:type "hidden" :name "enabled" :value (if enabled "false" "true")}]
                [:button.secondary {:type "submit"} (if enabled "Turn scheduled refresh off" "Turn scheduled refresh on")]]]]
             [:p.hint (if enabled
                        (str "Scheduled refresh is on: while the server runs, each series is fetched once a new bar "
                             "has closed by its market's hours (e.g. US daily bars at 16:30 New York, Tokyo's at "
                             "16:00 JST, crypto just after each UTC boundary), backing off after failures. "
                             "Times are shown in UTC.")
                        "Scheduled refresh is off: series only update when you ingest or refresh them.")]
             (if (empty? series)
               [:p.empty "Nothing stored yet."]
               [:div.table-wrap
                [:table
                 [:thead [:tr [:th "Source"] [:th "Ticker"] [:th "Interval"] [:th "Market hours"] [:th "Last bar"]
                          [:th.num "Bars"] [:th "Refresh"] [:th ""] [:th ""]]]
                 [:tbody (for [{:keys [source symbol interval last_ts rows paused market_label] :as sr} series]
                           [:tr [:td source] [:td symbol] [:td interval] [:td.small.muted market_label]
                            [:td (fmt-ts last_ts)]
                            [:td.num (fmt-num rows)]
                            [:td.small (refresh-cell sr)]
                            [:td [:form.inline {:method "post" :action "/data/refresh/paused"}
                                  (series-key-params sr)
                                  [:input {:type "hidden" :name "paused" :value (if paused "false" "true")}]
                                  [:button.link {:type "submit"} (if paused "Resume" "Pause")]]]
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
                           [:th "Created"] [:th "Error"] [:th ""] [:th ""]]]
                  [:tbody (for [{:keys [id source symbol interval stage attempts created_at error] :as l} letters]
                            [:tr [:td.num id] [:td (str source "/" interval "/" symbol)] [:td stage]
                             [:td.num attempts] [:td.small (fmt-ts created_at)]
                             [:td.small (truncate error 160)]
                             [:td [:form.inline {:method "post" :action "/data/dead-letters/discard"}
                                   [:input {:type "hidden" :name "id" :value id}]
                                   [:button.link {:type "submit" :title "Discard this letter"} "Discard"]]]
                             [:td [:form.inline {:method "post" :action "/data/dead-letters/discard"}
                                   (series-key-params l)
                                   [:button.link {:type "submit"
                                                  :title (str "Discard every open letter for " source "/"
                                                              interval "/" symbol)}
                                    "Discard series"]]]])]]]))])))

(defn- ingest-form [sys {:keys [form-params]}]
  (try
    (let [symbols (->> (str/split (str (get form-params "symbols")) #"[,\s]+") (remove str/blank?) distinct)
          start (not-empty (get form-params "start"))]
      (when (empty? symbols) (throw (ex-info "enter at least one ticker" {:type :bad-request})))
      (ingest/submit! sys {:source (get form-params "source") :interval (get form-params "interval")
                           :symbols symbols :start start}
                      {:wait-ms 1500})
      (redirect "/data#jobs"))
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
   ["/runs/:id/holdout" {:no-doc true
                         :post (fn [{{:keys [id]} :path-params}]
                                 (try (redirect (str "/runs/" (:id (lockbox/evaluate! sys id {:wait-ms 3000}))))
                                      (catch clojure.lang.ExceptionInfo e
                                        (if (= :bad-request (:type (ex-data e)))
                                          (html-response 400 (layout {:title "Can't evaluate" :active :runs}
                                                                     [:h1 "Can't evaluate on the holdout"]
                                                                     (error-box (ex-message e))
                                                                     [:p [:a {:href (str "/runs/" id)} "Back to the run"]]))
                                          (throw e)))))}]
   ["/sweeps" {:no-doc true :get (fn [_] (html-response 200 (sweeps-page sys)))}]
   ["/walk-forwards" {:no-doc true :get (fn [_] (html-response 200 (walk-forwards-page sys)))}]
   ["/walk-forwards/:id" {:no-doc true
                          :get (fn [{{:keys [id]} :path-params}]
                                 (let [r (walk-forward-page sys id)]
                                   (if (map? r) r (html-response 200 r))))}]
   ["/sweeps/:id" {:no-doc true
                   :get (fn [{{:keys [id]} :path-params :as req}]
                          (let [r (sweep-page sys id req)]
                            (if (map? r) r (html-response 200 r))))}]
   ["/data" {:no-doc true
             :get (fn [_] (html-response 200 (data-page sys {})))}]
   ["/data/lockbox" {:no-doc true
                     :post (fn [{:keys [form-params]}]
                             (try
                               (lockbox/reserve! sys (get form-params "start")
                                                 {:force (= "on" (get form-params "force"))
                                                  :note (not-empty (str/trim (str (get form-params "note"))))})
                               (redirect "/data#lockbox")
                               (catch clojure.lang.ExceptionInfo e
                                 (if (= :bad-request (:type (ex-data e)))
                                   (html-response 400 (data-page sys {:values (assoc form-params "lockbox-start"
                                                                                     (get form-params "start"))
                                                                      :error (ex-message e)}))
                                   (throw e)))))}]
   ["/data/lockbox/clear" {:no-doc true :post (fn [_] (lockbox/clear! sys) (redirect "/data#lockbox"))}]
   ["/data/ingest" {:no-doc true :post (partial ingest-form sys)}]
   ["/data/refresh" {:no-doc true :post (fn [_] (refresh/refresh! sys {:all? false}) (redirect "/data#jobs"))}]
   ["/data/refresh/enabled" {:no-doc true
                             :post (fn [{:keys [form-params]}]
                                     (refresh/set-enabled! sys (= "true" (get form-params "enabled")))
                                     (redirect "/data#series"))}]
   ["/data/refresh/paused" {:no-doc true
                            :post (fn [{:keys [form-params]}]
                                    (refresh/set-paused! sys {:source (get form-params "source")
                                                              :symbol (get form-params "symbol")
                                                              :interval (get form-params "interval")}
                                                         (= "true" (get form-params "paused")))
                                    (redirect "/data#series"))}]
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
                                :post (fn [_] (etl/retry-dead-letters! sys {}) (redirect "/data"))}]
   ["/data/dead-letters/discard" {:no-doc true
                                  :post (fn [{:keys [form-params]}]
                                          (let [id (some-> (get form-params "id") parse-long)]
                                            (etl/discard-dead-letters!
                                             sys (if id
                                                   {:ids [id]}
                                                   {:source (get form-params "source")
                                                    :symbol (get form-params "symbol")
                                                    :interval (get form-params "interval")}))
                                            (redirect "/data")))}]])
