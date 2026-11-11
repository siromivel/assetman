# assetman

Portfolio / asset management toolkit — strategy research, simulation and backtesting on
[vectorbt](https://vectorbt.dev).

## Setup

Requires [mise](https://mise.jdx.dev). It pins Python 3.12 (vectorbt → numba doesn't track the
newest CPython) and installs `uv`, then manages `.venv` automatically.

```sh
mise trust && mise install
mise run sync
```

## Tasks

| Task                 | What it does                               |
| -------------------- | ------------------------------------------ |
| `mise run sync`      | `uv sync` — install deps + dev group       |
| `mise run test`      | pytest (offline, synthetic data)           |
| `mise run lint`      | ruff check + format check                  |
| `mise run fmt`       | ruff auto-fix + format                     |
| `mise run backtest`  | sample backtest CLI (`-- --help` for args) |
| `mise run lab`       | JupyterLab in `notebooks/`                 |

Examples:

```sh
mise run backtest -- SPY --fast 20 --slow 50 --plot spy.html
mise run backtest -- SPY QQQ --sweep
mise run backtest -- --offline        # synthetic prices, no network
```

## Layout

```
src/assetman/
  data.py            # price loading (Yahoo via vbt.YFData) + synthetic GBM
  strategies/        # each strategy: prices -> vbt.Portfolio
  cli.py             # `assetman` entry point
tests/               # offline tests
notebooks/           # research
data/                # local data cache (git-ignored)
```
