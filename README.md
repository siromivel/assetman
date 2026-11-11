# assetman

Portfolio / asset management platform: strategy research, simulation and backtesting.
See [`docs/assetman-spec-v0.md`](docs/assetman-spec-v0.md) for goals.

## Architecture

Hybrid monorepo:

| Part        | Language                     | Owns                                                        |
| ----------- | ---------------------------- | ----------------------------------------------------------- |
| `engine/`   | Python 3.12 + [vectorbt]     | strategies, simulation, backtest stats                      |
| `platform/` | Clojure (JVM 21)             | ETL/storage, run registry, API, MCP, web UI, CLI (growing)  |

The platform talks to the engine only through **one contract**:

```
run_backtest(spec) -> {spec, stats, equity: {index, values}}
spec = {strategy, symbols, start?, end?, params?, offline?}
```

- Python: `assetman.api.run_backtest` (`engine/src/assetman/api.py`). Plain, JSON-safe data in and out.
- Clojure: the `Engine` protocol in `platform/src/assetman/platform/engine.clj`. The default
  `PythonEngine` embeds CPython via [libpython-clj]. An out-of-process engine (HTTP/Arrow,
  or a future Go/Rust engine) can implement the same protocol.

New strategies go in `engine/src/assetman/strategies/` and get registered in
`STRATEGIES` in `api.py`.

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
| `mise run platform`    | Clojure CLI → engine (`-- --help` for args)          |
| `mise run py:backtest` | Python CLI, incl. multi-symbol, `--sweep` and `--plot` |
| `mise run clj:repl`    | nREPL with CIDER middleware (`dev/user.clj`)         |
| `mise run lab`         | JupyterLab in `notebooks/`                           |

Examples:

```sh
mise run platform -- ma_crossover SPY --fast 20 --slow 50
mise run platform -- ma_crossover SPY --offline
mise run py:backtest -- SPY QQQ --sweep
```

## Layout

```
engine/                 Python package `assetman`
  src/assetman/api.py   run_backtest contract + strategy registry
  src/assetman/data.py  Yahoo (vbt.YFData) + synthetic GBM prices
  src/assetman/strategies/
platform/               Clojure project (deps.edn)
  src/assetman/platform/engine.clj   Engine protocol + libpython-clj bridge
  src/assetman/platform/cli.clj
docs/                   specs
notebooks/              research
data/                   local data (git-ignored)
```
