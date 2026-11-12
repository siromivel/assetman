# assetman

Portfolio / asset management platform: strategy research, simulation and backtesting.
See [`docs/assetman-spec-v0.md`](docs/assetman-spec-v0.md) for goals.

## Architecture

Hybrid monorepo:

| Part        | Language                     | Owns                                                        |
| ----------- | ---------------------------- | ----------------------------------------------------------- |
| `engine/`   | Python 3.12 + [vectorbt]     | strategies, simulation, backtest stats                      |
| `platform/` | Clojure (JVM 21)             | ETL/storage, run registry, API, MCP, web UI, CLI            |

The platform talks to the engine only through **one small contract**:

```
describe_strategies() -> [{name, doc, params: [{name, type, default}]}]
code_version()        -> str
run_backtest(spec)    -> {spec, metrics, stats: [{name, value}], equity: {index, values, benchmark},
                          assets: [{symbol, weight, pnl, contribution_pct, …}], trades}
spec = {strategy, symbols, source?, interval?, start?, end?, weights?, rebalance?, params?, offline?, data_dir?}
```

- Python: `assetman.api` (`engine/src/assetman/api.py`). Plain, JSON-safe data in and out.
- Clojure: the `Engine` protocol in `platform/src/assetman/platform/engine.clj`. The default
  `PythonEngine` embeds CPython via [libpython-clj]. An out-of-process engine (HTTP/Arrow,
  or a future Go/Rust engine) can implement the same protocol.

New strategies go in `engine/src/assetman/strategies/` and get registered in
`STRATEGIES` in `api.py`. A strategy is `fn(close, **params) -> position mask`: a boolean
DataFrame, one column per asset, True where it wants to be long. Sizing and allocation
belong to the portfolio builder (`engine/src/assetman/portfolio.py`), so every strategy
works on one ticker or many.

## Execution model

What a backtest assumes, and the params that control it:

| Param       | Default     | Meaning                                                                  |
| ----------- | ----------- | ------------------------------------------------------------------------ |
| `execution` | `next_open` | Decide on bar t's close, fill at bar t+1's open. `close` fills on the signal bar (optimistic) |
| `slippage`  | `0.0005`    | 5 bps adverse price move on every fill                                   |
| `fees`      | `0.001`     | 10 bps of traded value per fill                                          |
| `init_cash` | `10000`     | starting capital                                                         |

- Prices are split- and dividend-adjusted. Opens are scaled by the same factor as closes.
- **Annualization** uses the bars actually present (bars per calendar year), so daily
  equities get about 252 periods a year, daily crypto 365, and intraday whatever trades.
  Durations in the stats are calendar time.
- **Trades** are whole positions, from entry until fully closed, so rebalancing doesn't
  inflate trade counts or win rate.
- **Costs matter at high turnover.** Hourly BTC `ma_crossover` makes about 230% with free
  fills and about 28% with 5 bps slippage, because it does roughly 950 round trips.

## Portfolios

A run with several tickers is **one portfolio with shared cash**:

- **Weights:** each asset has a target weight, equal by default and always normalized
  to sum to 1, so `SPY=60, TLT=40` is the same run as `SPY=0.6, TLT=0.4`.
- **Sleeves:** while the strategy is long an asset, the portfolio holds that asset's weight of
  its total value in it. While the strategy is flat, that slice sits in cash.
- **Orders:** orders go in only when an asset's signal changes. With `rebalance`
  (`weekly`, `monthly`, `quarterly` or `yearly`), held positions are also reset to their
  targets on the first bar of each period. Sells execute before buys within a bar.
- **Mixed feeds:** `binance:BTCUSDT` overrides the run's default source for one ticker.
  Bars are aligned on the timestamps every asset has, so crypto weekends drop out next to equities.
- **Benchmark:** buy & hold of the same weights, with no fees and no rebalancing.
- **Per-asset breakdown:** results list each asset's PnL, its contribution to the total return
  (these add up), trades, time in market, and its own buy & hold return.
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
  the Monday their week starts on),
  OHLC, `adj_close` (nullable), `volume`. Defined in `bars.clj`. The engine reads them in
  `engine/src/assetman/data.py`.
- **Incremental:** ingest fetches only what's missing, re-pulling a 2-bar overlap at the end
  so partial bars get completed. `--start` earlier than what's stored backfills the head.
  `--force` re-fetches everything.
- **Storage:** writes merge into year files through DuckDB and replace them atomically.
  The newest ingest of a timestamp wins.
- **Dead-letter queue:** fetch failures (after retries) store the request. Parse and
  validation failures store the raw record. `dlq retry` replays them through the
  current code, so you can fix a serializer and then replay.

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

## Web UI, HTTP API and MCP

`mise run platform -- serve [--port 8080]` starts one server on 127.0.0.1 with:

| Path        | What                                                                    |
| ----------- | ----------------------------------------------------------------------- |
| `/`         | web UI: pick a strategy, enter tickers and params, run                  |
| `/runs`     | past runs (deduplicated), filterable; each links to its results         |
| `/runs/:id` | results: metrics, equity vs buy & hold, stats, trades, "Edit & re-run"  |
| `/data`     | stored series, ingest form, dead letters                                |
| `/api/...`  | JSON API (below); interactive docs at `/api-docs`, spec at `/openapi.json` |
| `/mcp`      | MCP over HTTP (Streamable HTTP, stateless, JSON responses)              |

The UI is server-rendered (hiccup) and works without JavaScript. `resources/public/app.js`
only adds the equity chart and form conveniences. There is no auth, so the server binds to
localhost and refuses state-changing requests from other web origins (CSRF / DNS rebinding).

### HTTP API

| Method | Path                      | Purpose                                                |
| ------ | ------------------------- | ------------------------------------------------------ |
| GET    | `/api/strategies`         | strategies + params with defaults                      |
| POST   | `/api/backtests`          | submit; 202 + link while running, `wait` (s) to block  |
| GET    | `/api/backtests`          | past runs (deduplicated); filter strategy/symbol/status |
| GET    | `/api/backtests/{id}`     | one run + result (`?result=false` for metadata only, `?points=N` to thin the equity curve) |
| GET    | `/api/series`             | stored data coverage                                   |
| POST   | `/api/ingest`             | ingest symbols                                         |
| GET    | `/api/ingest/runs`        | ingest history                                         |
| GET    | `/api/dead-letters`       | DLQ                                                    |
| POST   | `/api/dead-letters/retry` | replay DLQ                                             |

```sh
curl -s localhost:8080/api/backtests -H 'Content-Type: application/json' \
  -d '{"strategy":"ma_crossover","symbols":["SPY"],"start":"2018-01-01","params":{"fast":10},"wait":60}'
```

### MCP

Tools: `list_strategies`, `run_backtest`, `get_backtest` (optional trades and thinned equity),
`list_backtests`, `list_series`, `ingest`, `list_dead_letters`, `retry_dead_letters`.
Same services as the API, so runs started by an agent show up in the web UI and vice versa.

- **stdio** (the client launches it): `mise run platform -- mcp`. For Claude Code:
  ```sh
  claude mcp add assetman -- mise -C /path/to/assetman run platform -- mcp
  ```
- **HTTP** (against a running `serve`): `http://127.0.0.1:8080/mcp`, e.g.
  `claude mcp add --transport http assetman http://127.0.0.1:8080/mcp`.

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
| `mise run platform`    | Clojure CLI: serve, mcp, ingest, dlq, backtest(s), … |
| `mise run py:backtest` | Python CLI, incl. multi-symbol, `--sweep` and `--plot` |
| `mise run clj:repl`    | nREPL with CIDER middleware (`dev/user.clj`)         |
| `mise run lab`         | JupyterLab in `notebooks/`                           |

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
  src/assetman/portfolio.py  positions + weights → shared-cash portfolio
  src/assetman/strategies/
platform/               Clojure project (deps.edn)
  src/assetman/platform/engine.clj   Engine protocol + libpython-clj bridge
  src/assetman/platform/backtests.clj  run registry (dedup, worker, result blobs)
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
