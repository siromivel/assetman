# assetman

Portfolio / asset management platform for LLM agents: strategy research, simulation and
backtesting. See [`docs/assetman-spec-v0.md`](docs/assetman-spec-v0.md) for goals.

## Agent-first

assetman is built to be used by agents and watched by people.

- **MCP is the primary interface.** New capabilities land in the [MCP server](#mcp) first.
  Tool names, schemas, descriptions, results and errors are designed for what lets an LLM use
  them correctly: structured, self-describing output that states its own caveats (every run
  carries its bias, selection and holdout reports), and errors that say what to change.
- **Humans observe.** The web UI, HTTP API and CLI run on the same services as the MCP server,
  so everything an agent runs, tries and sees is visible and auditable. They're maintained, but
  they exist to watch and check agent work.
- **Agents win ties.** When what's best for an agent and what's most comfortable for a person
  conflict, assetman takes the agent's side.

## Architecture

Hybrid monorepo:

| Part        | Language                     | Owns                                                        |
| ----------- | ---------------------------- | ----------------------------------------------------------- |
| `engine/`   | Python 3.12 + [vectorbt]     | strategies, simulation, backtest stats                      |
| `platform/` | Clojure (JVM 21)             | ETL/storage, run registry, API, MCP, web UI, CLI            |

The platform talks to the engine only through **one small contract**:

```
describe_strategies() -> [{name, kind, doc, params: [{name, type, default, doc?, min?, max?, choices?}]}]
code_version()        -> str
plan(spec)            -> {series: [{alias, ticker, source, symbol, interval, first, last, warmup_*, missing}]}
screen(spec)          -> {passed, passing_grid, cells: [...], years, rules}   (see Screens)
run_backtest(spec)    -> {spec, metrics, stats: [{name, value}],
                          equity: {index, values, benchmark, benchmark_vol_target, cash},
                          assets: [...], trades: [...], bias: {lookahead, warmup, coverage, survivorship}}
spec = {strategy, symbols, source?, interval?, start?, end?, weights?, rebalance?, membership?,
        missing_data?, params?, offline?, data_dir?}
```

- Python: `assetman.api` (`engine/src/assetman/api.py`). Plain, JSON-safe data in and out.
- Clojure: the `Engine` protocol in `platform/src/assetman/platform/engine.clj`. The default
  `PythonEngine` embeds CPython via [libpython-clj]. An out-of-process engine (HTTP/Arrow,
  or a future Go/Rust engine) can implement the same protocol.

## Strategies

A strategy is a class (`engine/src/assetman/strategy.py`). It declares typed, documented
parameters and implements a vectorized `target(data)`:

```python
from assetman.strategy import Param, Strategy

class MACrossover(Strategy):
    """Long when the fast moving average crosses above the slow one."""
    name = "ma_crossover"
    fast = Param(20, min=1, doc="fast moving-average window (bars)")
    slow = Param(50, min=2, doc="slow moving-average window (bars)")

    def validate(self):                 # cross-parameter checks
        if self.fast >= self.slow: raise ValueError("fast must be < slow")

    def warmup(self):                   # bars of history needed before the start date
        return self.slow

    def target(self, data):             # True/exposure per asset and bar, from data <= that bar
        fast = data.close.rolling(self.fast).mean()
        return fast > data.close.rolling(self.slow).mean()
```

- **Registration:** subclassing registers the strategy. The UI form, the API/MCP schemas and
  validation all come from the `Param`s (type, bounds, choices, doc).
- **Kinds:**
  - `signal` (default): returns an exposure from 0 to 1 per asset. It runs on each asset's
    own bars, and the user's weights size it.
  - `allocation`: returns portfolio weights across all assets at once (e.g. rotation).
    User weights don't apply.
- **Data:** `data.open/high/low/close/volume` plus masks:
  - `available` — the asset traded on this bar;
  - `member` — it was in the run's universe;
  - `tradable` — both.

  Other intervals are declared in `series()`, e.g. `{"trend": "1d"}`. Compute on
  `data.extra("trend")`, then bring the result back with `data.align(frame, "trend")`. That
  only exposes bars that have already closed.
- **Built in:** `buy_and_hold`, `ma_crossover`, `donchian_breakout`, `rsi_reversion` (with an
  optional higher-interval trend filter), `divergence`, `confluence` and `momentum_rotation`
  (allocation).
- **Combining indicators:** `confluence` goes long when at least `enter_min` of the rules listed
  in `rules` are bullish and every rule in `require` is too. It goes flat when at least
  `exit_min` are bearish. The rules are `trend`, `ma_cross`, `rsi`, `macd`, `stoch`, `cci`,
  `obv` and `donchian`, each with its own flat params (`rsi_buy`, `trend_window`, …). So
  `{"rules": "rsi,macd", "require": "trend", "enter_min": 2}` is a sweepable spec, and every
  combination tried counts toward the one strategy's deflated Sharpe. Settings of unlisted
  rules are ignored, so sweeping them collapses into one cell. When a bar has enough votes both
  ways, the position doesn't change. Mixing rule types makes that common: `rsi`, `stoch` and
  `cci` call a dip bullish (oversold) while the trend-following rules call it bearish. To buy
  dips in an uptrend, put `trend` in `require` rather than letting it vote.
- **Your own strategies:** put `*.py` files in a directory listed in `$ASSETMAN_STRATEGY_PATH`.
  They are imported at startup and included in the engine's code version, so editing one
  produces new run ids.
- **Portfolio params** every strategy accepts: `init_cash`, `fees`, `slippage`, `execution`,
  `band` (skip orders that change a weight by less than this), and `target_vol` + `vol_window`
  (a volatility-targeting overlay).

## Bias protections

The framework enforces these protections itself, so individual strategies can't skip them:

| Bias | Protection |
| ---- | ---------- |
| Lookahead | Every run re-evaluates the strategy on data cut off at 4 points and refuses the result if any earlier decision changes, so `shift(-1)`, centred windows and full-sample normalization are caught. Fills happen at the next bar's open. Higher intervals are visible only after their bars close. Bars still forming (today, this week) are excluded. |
| Warmup | `warmup()` bars before the start are loaded, plus a **settle period** (about a year of bars, at most 5,000) so stateful strategies (held from an entry until an exit, like crossovers or RSI bands) start in the position they'd really be in rather than flat. Each run checks whether its decisions depend on history before the declared warmup and whether half the settle period already gives the same answer; if not, it's flagged. The run's id fingerprints exactly the bars read. Insufficient history is flagged. |
| Survivorship | Each asset trades only on its own bars; there is no inner join that silently drops dates. An asset whose data ends early is sold at its last close. **Point-in-time universes** (`universe` instead of `symbols`) only hold a ticker while it was a member. Tickers with no data fail the run unless `missing_data=exclude`, and exclusions are reported. Hand-picked ticker lists carry a survivorship note. |
| Selection (data snooping) | Each result reports the variants of the same strategy tried on the same tickers, data and exact dates (from the registry; reruns of one spec count once, synthetic runs never mix with real ones), plus the **probabilistic** and **deflated Sharpe ratio** (Bailey & López de Prado), which account for return skew, fat tails, sample length and the number of variants tried. Every cell of a [sweep](#sweeps-and-the-lockbox) counts (`trials`), but near-copies count once: the deflation uses `trial_groups`, the groups of variants whose returns over cash correlate at 0.6 or more on average (`groups.clj`; the cutoff was picked on simulated prices without an edge). `selection.scope` says what was counted. Shifted date ranges don't count as each other's trials, so `trials_any_range` reports the variants over all dates (it isn't used in the deflation). |
| Overfitting to the sample | A **lockbox** reserves the most recent data as a holdout that research runs can't read. A chosen configuration is evaluated on it once; every evaluation is recorded and numbered, because only the first is a clean out-of-sample test. |

Results carry these as `bias` (engine), `selection` and `holdout` (platform). The web UI shows them in
a "Bias checks" panel.

### Sweeps and the lockbox

A sweep runs one request over a grid of param values. Each cell is an ordinary backtest
(deduplicated, cached), so repeating a sweep is free and every cell is a trial in the
deflated Sharpe (cells with similar returns as one). Cells the strategy rejects (e.g. `fast >= slow`) are skipped with the reason.

```sh
mise run platform -- lockbox set 2024-01-01 --note "last ~2 years"   # reserve the holdout first
mise run platform -- sweep ma_crossover SPY --start 2010-01-01 -g fast=5:50:5 -g slow=50:200:25
# … ranked cells, best by Sharpe, its deflated Sharpe and the Sharpe that luck alone would give
mise run platform -- lockbox evaluate <best run id>    # once, for the configuration you commit to
```

Values are lists (`5,10,20`) or inclusive ranges (`lo:hi:step`); at most 500 cells. In the web
UI, open "Parameter sweep" on the backtest form. The sweep page draws a heatmap for one or
two swept params (diverging around 0 when results straddle it, one-hue otherwise) and ranks
every cell.

The lockbox is a fixed date, not a fraction, so newly ingested bars join the holdout instead
of shifting the boundary:

- **Research runs and sweeps end before it.** A blank end becomes the lockbox start, and a
  range reaching into it is refused. Weekly bars still open at the boundary are left out.
- **`lockbox evaluate RUN`** (or "Evaluate on holdout" in the UI, `POST
  /api/backtests/{id}/holdout`, MCP `evaluate_holdout`) runs that exact configuration on
  the holdout, records it, and shows research vs holdout side by side. Holdout runs aren't
  counted as variants.
- **Each evaluation is numbered.** Evaluating several candidates and keeping the best
  turns the holdout into one more in-sample period, so evaluations after the first are
  flagged.
- **Setting a start that finished runs have already read is refused** unless forced (that
  data has been seen); a forced lockbox is recorded and shown. Runs made before the lockbox
  existed are flagged as having read it and can't be evaluated; re-run them first.
- Synthetic-data (`offline`) runs are exempt. Agents can read the lockbox and evaluate on
  it, but can't move it: MCP has no tool for that.

### Walk-forward

A sweep picks the best params with hindsight. Walk-forward asks whether *re-tuning* would
have worked: the research period is cut into test windows, each with a train window right
before it (rolling, or `--anchored` from the start). Per fold, the grid is swept on the
train window, the best cell (by `--select-by`, default Sharpe) is run on the test window,
and the test windows are stitched into one out-of-sample equity curve.

```sh
mise run platform -- walkforward ma_crossover SPY --start 2005-01-01 \
  -g fast=10:50:10 -g slow=50:200:50 --train 5y --test 1y
```

- The result shows out-of-sample return and Sharpe, the mean in-sample Sharpe of the picks
  and how much of it survived, every fold's pick (stable picks are a good sign), and a
  deflated Sharpe over the walk-forwards tried on the same data.
- `fold_counts` counts the folds, the ones with a test window, and how those came out:
  `positive` (it beat T-bills), `negative`, `flat`, `no_trade`, `no_pick` (no train cell had
  the selection metric, so nothing was tested) and `unfinished`. The outcomes add up to
  `test_folds`.
- The last fold has no test window: it trains on the most recent data, and its pick is the
  configuration you'd trade now and the one to evaluate on the lockbox.
- Each train window is an ordinary sweep (linked, with its heatmap) and each test window an
  ordinary backtest marked `walk_forward`. Test runs don't count as variants tried and have
  no `selection` report, since nothing was chosen on their data. The walk-forward's own
  report counts walk-forwards, over any dates, each once however often it was rerun.
- It runs in the background. Submitting the same request again resumes an interrupted
  analysis, since finished runs are reused. At most 40 folds and 5,000 backtests.
- Web: fill in train/test under "Parameter sweep" on the backtest form. API:
  `POST /api/walk-forwards`. MCP: `run_walk_forward`, `get_walk_forward`.

### Screens

Every sweep cell is a trial, and every trial raises the bar for the rest. A screen runs a
sweep's grid on synthetic histories first, to drop the settings that could never show an edge.
It isn't a backtest, so it never counts as a trial. Send a sweep request for one ticker to
`run_screen` (MCP) or `POST /api/screens`, and sweep the `passing_grid` it returns.

The histories are made from the ticker's own bars in the requested range, never the lockbox:

- **noise** (40 histories): the real moves in random order, each bar turned upside down or not
  at random. Move sizes, gaps and calm and wild spells stay; there's nothing left to predict.
- **trend, dip, slow_dip** (20 each): noise with a strong pattern planted in it. A drift that
  switches direction, or a mispricing that halves every 5 or every 20 bars.

A setting passes if, on noise, it closes at least `min_trades_per_year` trades a year (default 2)
and shows alpha over vol-targeted buy & hold in at most 10% of the histories, and if it finds at
least one planted pattern in half of its histories. The patterns' strengths are fixed, set so
that textbook strategies find them (`engine/src/assetman/screen.py`). Passing says a setting is
worth a trial, not that it has an edge; a strategy built for some other pattern can fail
unfairly. At most 60 settings, a few seconds each. Combinations the strategy rejects aren't run,
as in a sweep: `skipped` counts them and `skipped_cells` gives each one's reason.

### Universes

```sh
cat > etfs.csv <<CSV
symbol,from,to
SPY,,
EEM,2010-01-01,2022-01-01     # left the universe: `to` is exclusive
GLD,2015-01-01,
CSV
mise run platform -- universe set etfs etfs.csv -d "asset-class ETFs"
mise run platform -- backtest momentum_rotation --universe etfs --start 2012-01-01
```

The same operations are at `/api/universes`, in the MCP tools (`list_universes`, `get_universe`,
`set_universe`) and on the web UI's Data page.

## Execution model

What a backtest assumes, and the params that control it:

| Param       | Default     | Meaning                                                                  |
| ----------- | ----------- | ------------------------------------------------------------------------ |
| `execution` | `next_open` | Decide on bar t's close, fill at bar t+1's open. `close` fills on the signal bar (optimistic) |
| `slippage`  | `0.0005`    | 5 bps adverse price move on every fill                                   |
| `fees`      | `0.001`     | 10 bps of traded value per fill                                          |
| `init_cash` | `10000`     | starting capital                                                         |
| `band`      | `0.02`      | skip orders that move an asset's weight by less than this                |

- Prices are split- and dividend-adjusted. Opens are scaled by the same factor as closes.
- **Annualization** uses the bars actually present (bars per calendar year), so daily
  equities get about 252 periods a year, daily crypto 365, and intraday whatever trades.
  Durations in the stats are calendar time.
- **Trades** are whole positions, from entry until fully closed, so rebalancing doesn't
  inflate trade counts or win rate. `trades` includes a position still open at the end;
  `closed_trades` doesn't.
- **Calendars:** each asset trades only on its own bars. A decision made while its market is
  closed (e.g. Saturday, for a stock in a crypto portfolio) fills at its next open.
- **Costs matter at high turnover.** Hourly BTC `ma_crossover` makes about 230% with free
  fills and about 28% with 5 bps slippage, because it does roughly 950 round trips.

## Portfolios

A run with several tickers is **one portfolio with shared cash**:

- **Weights:** each asset has a target weight, equal by default and always normalized
  to sum to 1, so `SPY=60, TLT=40` is the same run as `SPY=0.6, TLT=0.4`.
- **Sleeves:** while the strategy is long an asset, the portfolio holds that asset's weight of
  its total value in it. While the strategy is flat, that slice sits in cash.
- **Cash:** idle cash earns the 3-month T-bill yield (Yahoo's `^IRX`, ingested on the first run
  that needs it and refreshed like any series), in the run and in both benchmarks. Sharpe, Sortino,
  `beta`, `alpha_pct`, `alpha_t` and the deflated Sharpe are on the returns over that yield, so
  money that never left cash has no Sharpe rather than a bond's. `annual_return_pct` is the
  return per year with the interest, `risk_free_pct` the yield per year, `invested_pct` the
  average share of the money in the market, and `interest_pct` what the interest added to the
  total return. Synthetic prices (`offline`, and screens) have no yield. Results from before
  2026-12-24 counted cash as earning nothing and have no `risk_free_pct`: run them again to
  compare.
- **Orders:** orders go in only when an asset's signal changes. With `rebalance`
  (`weekly`, `monthly`, `quarterly` or `yearly`), held positions are also reset to their
  targets on the first bar of each period. Sells execute before buys within a bar.
- **Mixed feeds:** `binance:BTCUSDT` overrides the run's default source for one ticker.
  Each asset keeps its own calendar; valuation carries the last known price.
- **Benchmarks:** buy & hold of the same weights, with no fees and no rebalancing; and
  volatility-targeted buy & hold, which pays the run's fees and slippage and uses its
  `target_vol` and `vol_window` (15% over 20 bars when it has no target). `beta`,
  `alpha_pct` and `alpha_t` measure a run against the first, and the same names with
  `_vol_target` against the second. Volatility targeting alone can beat plain buy & hold,
  so only the second says whether the entries and exits add anything.
- **Per-asset breakdown:** results list each asset's PnL, its contribution to the total return
  (these and `interest_pct` add up to it), trades, time in market, and its own buy & hold return.
- `buy_and_hold` + weights + `rebalance` gives a static allocation, e.g. a monthly-rebalanced 60/40.

Tickers are upper-cased and sorted for run identity, so ticker order doesn't create new runs.
A single ticker is a one-asset portfolio and gives the same numbers as before.

## Data layer (ETL)

The platform ingests market data. The engine only reads it, so backtests never hit external APIs.

```
Source (per feed)                 etl.clj                              data/
  windows  → API-sized requests   extract   fetch + retry/backoff      bars/<source>/<interval>/<symbol>/<year>.parquet
  fetch    → raw payload          transform record->bar + validate     catalog.sqlite
  records  → raw records          load      parquet merge (dedupe)       ingest_runs, series, dead_letters
  record->bar  ← the serializer   DLQ       anything that failed
```

- **Sources:** `yahoo` (equities/ETFs/indices: 1d, 1wk, 1h) and `binance` (crypto spot:
  1m–1wk). To add a feed, implement `assetman.platform.source/Source` and register it in
  `system.clj/sources`.
- **Canonical bars:** `ts` (UTC; daily bars use the exchange-local session date, weekly bars
  the Monday their week starts on; a run is refused when its weekly bars don't close where the
  daily bars of their week do),
  OHLC, `adj_close` (nullable), `volume`. Defined in `bars.clj`. The engine reads them in
  `engine/src/assetman/data.py`.
- **Incremental:** ingest fetches only what's missing, re-pulling a 2-bar overlap at the end
  so partial bars get completed. `--start` earlier than what's stored backfills the head.
  `--force` re-fetches everything.
- **Storage:** writes merge into year files through DuckDB and replace them atomically.
  The newest ingest of a timestamp wins. A lock file per series (`data/locks/`) keeps a
  CLI ingest and the server from overwriting each other's writes.
  `data/locks/workers.lock` shows which processes still run (see Execution below), so don't
  delete it while one does.
- **Background ingest:** ingests run one at a time on their own worker. Each is recorded
  right away as an ingest run (`queued` → `running` → `ok`/`partial`/`failed`, or
  `interrupted` if its process died), and an identical request already in flight is
  shared. The ingest form, `POST /api/ingest` (`wait` to block), MCP `ingest`, the CLI and
  backtests auto-ingesting a missing series all go through this queue.
- **Scheduled refresh:** while `platform serve` runs, a check every minute queues each
  stored series once a new bar has closed *by its market's hours*. Bars stay in UTC; only
  the schedule is local. The hours come from the feed: Yahoo's chart metadata gives each
  listing's exchange timezone and regular session (stored with the series at ingest; until
  then a guess from the ticker suffix, `.T` Tokyo, `.L` London, … or US), and Binance is
  24/7 UTC. Then a short publish delay (30 min for exchanges, adjustable with
  `platform refresh delay N` or `PUT /api/refresh {"delay_minutes": N}`; 2 min for 24/7). So US daily bars refresh at 16:30 New York time
  (DST included), Tokyo's at 16:00 JST, and crypto just after each UTC boundary. A partial
  bar stored mid-session is completed after the close. Only fetches up to the present
  count, so a backfill with an explicit end doesn't mark a series current. After a
  failure, a series waits the bar interval (clamped to 15 min – 6 h), doubling per
  consecutive failure up to a day. Holidays aren't modelled (the fetch finds nothing new);
  sessions are assumed Mon–Fri.
- **Controls:** turn the refresh off or pause single series on the Data page, `PUT
  /api/refresh`, `PUT /api/refresh/paused`, or `platform refresh off|pause yahoo/1d/SPY`;
  `serve --no-refresh` skips it for one process. Without a server, run `platform refresh
  now` from cron (`--all` for every series). With a lockbox, refreshed bars land in the
  holdout, so research runs keep their ids and cached results.
- **Dead-letter queue:** fetch failures (after retries) store the request. Parse and
  validation failures store the raw record. `dlq retry` replays them through the
  current code, so you can fix a serializer and then replay. A retry drains every
  matching letter in one go. Letters that fail again keep their place for the next
  retry.

## Backtest registry

Every backtest request goes through `assetman.platform.backtests`. The CLI, the web UI,
the HTTP API and the MCP server all share it.

- **Identity:** a run's id is the hash of three things:
  1. the normalized spec: strategy defaults filled in, params typed, dates canonical;
  2. a content fingerprint of the exact bars in the requested range;
  3. the engine's code version (engine source plus the vectorbt, numba, numpy and pandas versions).

  Identical requests return the stored result; for example, `{}` and `{"fast": 20}` are the
  same run. Revised data in range, or changed engine code, produces a new run.
- **Storage:** one row per run in the `backtests` table in `catalog.sqlite`, with the headline
  metrics and a request counter. The full result (stats, equity curve, trades) is stored
  once at `data/backtests/<id>.json.gz`.
- **Execution:** runs go through a single background worker. The embedded engine
  holds Python's GIL, so more workers wouldn't help. Concurrent identical requests share
  one execution. Failed runs, and runs whose owning process died, run again on resubmit.
  Each process holds a kernel lock on its own byte of `data/locks/workers.lock` while it lives,
  so a restarted or replaced container's runs are known to be cut off, and those of other
  processes and containers on the data directory aren't. Like SQLite's WAL mode, this needs
  them all on one machine, with a file system that shares locks. Runs that a version without
  this lock left in a container since replaced can't be checked: they count as running until a
  day after that version was last asked for them, then run again on resubmit.

## MCP, HTTP API and web UI

`mise run platform -- serve [--port 8080]` starts one server on 127.0.0.1 with:

| Path        | What                                                                    |
| ----------- | ----------------------------------------------------------------------- |
| `/`         | web UI: pick a strategy, enter tickers and params, run                  |
| `/runs`     | past runs (deduplicated), filterable; each links to its results         |
| `/runs/:id` | results: metrics, equity vs buy & hold, stats, trades, holdout, "Edit & re-run" |
| `/sweeps`   | parameter sweeps; each has a heatmap, ranked cells and the best cell's deflated Sharpe |
| `/walk-forwards` | walk-forward analyses: folds, picks, stitched out-of-sample equity |
| `/data`     | ingest form and jobs, stored series with refresh state, universes, lockbox, dead letters |
| `/api/...`  | JSON API (below); interactive docs at `/api-docs`, spec at `/openapi.json` |
| `/mcp`      | MCP over HTTP (Streamable HTTP, stateless, JSON responses)              |

The UI is server-rendered (hiccup) and works without JavaScript. `resources/public/app.js`
only adds the equity chart and form conveniences. There is no auth, so the server binds to
localhost by default and:

- refuses state-changing requests (and all MCP traffic) from other web origins (CSRF);
- refuses any request whose `Host` header is a domain it wasn't told about, which is what
  stops DNS rebinding. `localhost` and IP addresses always work; to reach it under a name,
  pass `--allowed-host assetman.lan` (repeatable).

The Docker image binds `0.0.0.0` inside the container, so publish the port on loopback only
unless you mean to expose an unauthenticated server to your network:
`docker run -p 127.0.0.1:8080:8080 …`.

### MCP

Tools: `list_strategies`, `run_backtest`, `get_backtest` (optional trades and thinned equity),
`list_backtests` (date filters; newest first, paged with `cursor`), `run_screen`, `get_screen`, `run_sweep`, `get_sweep`, `run_walk_forward`, `get_walk_forward`, `get_lockbox`, `evaluate_holdout`, `list_universes`,
`get_universe`, `set_universe`, `list_series` (with refresh state), `ingest`, `refresh_data`,
`list_dead_letters`,
`retry_dead_letters`. Run results include the bias, selection and holdout reports. The
server's instructions tell agents to evaluate on the holdout once, at the end.
A `run_*` tool that returns an unfinished run names the `get_*` tool to poll in `poll_tool`;
with `wait_seconds` (up to 600), that tool waits for the run to finish before it answers.
`serverInfo.version` carries the git commit that is running (`0.1.0+3f5487f1a2b3`).
Same services as the API, so runs started by an agent show up in the web UI and vice versa.

- **stdio** (the client launches it): `mise run platform -- mcp`. For Claude Code:
  ```sh
  claude mcp add assetman -- mise -C /path/to/assetman run platform -- mcp
  ```
- **HTTP** (against a running `serve`): `http://127.0.0.1:8080/mcp`, e.g.
  `claude mcp add --transport http assetman http://127.0.0.1:8080/mcp`.

### HTTP API

| Method | Path                      | Purpose                                                |
| ------ | ------------------------- | ------------------------------------------------------ |
| GET    | `/api/health`             | liveness, version and the git commit that is running   |
| GET    | `/api/strategies`         | strategies + params with defaults                      |
| POST   | `/api/backtests`          | submit; 202 + link while running, `wait` (s) to block  |
| GET    | `/api/backtests`          | past runs (deduplicated); filter strategy/symbol/status and exact start/end dates (`none` = open) |
| GET    | `/api/backtests/{id}`     | one run + result (`?result=false` for metadata only, `?points=N` to thin the equity curve) |
| POST   | `/api/backtests/{id}/holdout` | evaluate a research run on the lockbox (recorded)  |
| POST   | `/api/sweeps`             | run a grid (`grid: {"fast": [5, 10], ...}`); `wait` to block |
| GET    | `/api/sweeps`, `/api/sweeps/{id}` | sweeps; one with every cell and the best       |
| POST   | `/api/walk-forwards`      | walk-forward (sweep request + `train`, `test`, `anchored?`, `select_by?`) |
| GET    | `/api/walk-forwards`, `/api/walk-forwards/{id}` | analyses; one with folds and out-of-sample metrics (`?points=N`) |
| GET/PUT/DELETE | `/api/lockbox`    | the holdout start (`{"start": "2024-01-01", "force"?}`) and evaluation count |
| GET    | `/api/universes`          | point-in-time universes                                |
| GET/PUT/DELETE | `/api/universes/{name}` | one universe (members with from/to dates)      |
| GET    | `/api/series`             | stored data coverage                                   |
| POST   | `/api/ingest`             | queue ingests; 202 while running, `wait` (s) to block  |
| GET    | `/api/ingest/runs`, `/api/ingest/runs/{id}` | ingest runs (`?active=true` for queued/running) |
| GET/PUT/POST | `/api/refresh`      | scheduled refresh: state of every series; `{"enabled", "delay_minutes"}`; refresh now (`all?`) |
| PUT    | `/api/refresh/paused`     | pause/resume one series                                |
| GET    | `/api/dead-letters`       | DLQ                                                    |
| POST   | `/api/dead-letters/retry` | replay DLQ                                             |

```sh
curl -s localhost:8080/api/backtests -H 'Content-Type: application/json' \
  -d '{"strategy":"ma_crossover","symbols":["SPY"],"start":"2018-01-01","params":{"fast":10},"wait":60}'
```

[vectorbt]: https://vectorbt.dev
[libpython-clj]: https://github.com/clj-python/libpython-clj

## Setup

Requires [mise](https://mise.jdx.dev). It pins Python 3.12 (numba lags new CPython), uv,
Temurin 21, the Clojure CLI and clj-kondo. It also manages `engine/.venv` and sets `ASSETMAN_PYTHON`
so libpython-clj embeds that interpreter.

```sh
mise trust && mise install
mise run sync
```

## Tasks

| Task                   | What it does                                         |
| ---------------------- | ---------------------------------------------------- |
| `mise run sync`        | uv sync + fetch Clojure deps                         |
| `mise run test`        | pytest + Clojure tests (offline, synthetic data)     |
| `mise run lint`        | ruff + clj-kondo                                     |
| `mise run py:fmt`      | ruff auto-fix + format                               |
| `mise run platform`    | Clojure CLI: serve, mcp, ingest, refresh, dlq, backtest(s), sweep(s), walkforward(s), lockbox, … |
| `mise run py:backtest` | Python CLI, incl. multi-symbol, `--sweep` and `--plot` |
| `mise run clj:repl`    | nREPL with CIDER middleware (`dev/user.clj`)         |
| `mise run lab`         | JupyterLab in `notebooks/`                           |

CI ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)) runs `lint`, `py:test` and
`clj:test` through these same tasks on every push to `master` and every pull request, with
`UV_LOCKED=1` so a stale `uv.lock` fails. It also builds the Docker image and checks that it
serves `/api/health` and lists strategies through the embedded engine.

Examples:

```sh
mise run platform -- ingest yahoo SPY QQQ ^GSPC
mise run platform -- ingest binance BTCUSDT ETHUSDT --interval 1h
mise run platform -- series
mise run platform -- dlq            # list; `dlq retry [ID...]` to replay
mise run platform -- serve --port 8080   # web UI at http://127.0.0.1:8080/
mise run platform -- mcp                 # MCP server on stdio
mise run platform -- strategies
mise run platform -- backtest ma_crossover SPY --start 2018-01-01 -p fast=10 -p slow=40
mise run platform -- backtest ma_crossover BTCUSDT --source binance --interval 1h
mise run platform -- backtest buy_and_hold SPY TLT -w SPY=60 -w TLT=40 --rebalance monthly
mise run platform -- backtest ma_crossover SPY QQQ binance:ETHUSDT --start 2018-01-01
mise run platform -- backtests          # the registry; `backtests ID` shows one run
mise run platform -- ingest-runs
mise run py:backtest -- SPY QQQ --sweep   # reads the same store
```

## Layout

```
engine/                 Python package `assetman`
  src/assetman/api.py   engine contract + strategy registry
  src/assetman/data.py  reads the parquet store + synthetic GBM prices
  src/assetman/strategy.py   Strategy/Param/Data framework + lookahead check
  src/assetman/portfolio.py  targets → shared-cash portfolio (calendars, delistings, costs)
  src/assetman/strategies/
platform/               Clojure project (deps.edn)
  src/assetman/platform/engine.clj   Engine protocol + libpython-clj bridge
  src/assetman/platform/backtests.clj  run registry (dedup, worker, result blobs)
  src/assetman/platform/selection.clj  probabilistic / deflated Sharpe over tried variants
  src/assetman/platform/groups.clj   groups of similar variants, which the deflated Sharpe counts
  src/assetman/platform/universes.clj  point-in-time universes
  src/assetman/platform/api.clj      HTTP server: JSON API (reitit + malli + OpenAPI), mounts UI + MCP
  src/assetman/platform/web.clj      web UI (server-rendered hiccup)
  src/assetman/platform/mcp.clj      MCP server (JSON-RPC; stdio + HTTP)
  src/assetman/platform/schemas.clj  request schemas shared by API (OpenAPI) and MCP (JSON Schema)
  resources/public/                  UI stylesheet + equity chart script
  src/assetman/platform/{source,bars,etl,store,catalog}.clj   data layer
  src/assetman/platform/sources/     yahoo, binance
  src/assetman/platform/cli.clj
docs/                   specs
notebooks/              research
data/                   market-data store + catalog (git-ignored)
```

## License

assetman is licensed under the [Apache License 2.0](LICENSE).

Its backtesting engine depends on [vectorbt], which is licensed under Apache 2.0 with the
[Commons Clause](https://commonsclause.com/): you may not sell software whose value derives
substantially from vectorbt. That restriction belongs to vectorbt, not to assetman's own code,
but it applies to anyone who distributes or sells assetman together with vectorbt.
