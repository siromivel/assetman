"""Stable engine entry point.

The functions here are the single boundary other runtimes (the Clojure platform
via libpython-clj, a future HTTP/Arrow worker, a Go/Rust engine) call into. They
take plain data and return plain, JSON-safe data — no pandas/vectorbt objects
leak out.

  describe_strategies() -> [{name, doc, params: [{name, type, default}]}]
  code_version()        -> str   hash of engine source + key library versions
  run_backtest(spec)    -> {spec, metrics, stats, equity{index, values, benchmark}, trades}
"""

from __future__ import annotations

import hashlib
import inspect
import math
from collections.abc import Callable
from importlib.metadata import version
from pathlib import Path
from typing import Any

import numpy as np
import pandas as pd
import vectorbt as vbt

from assetman.data import load_prices, synthetic_prices
from assetman.strategies import ma_crossover

STRATEGIES: dict[str, Callable[..., vbt.Portfolio]] = {
    "ma_crossover": ma_crossover,
}

# Portfolio settings every strategy accepts (forwarded to vbt.Portfolio.*).
COMMON_PARAMS: dict[str, Any] = {"init_cash": 10_000.0, "fees": 0.001}

# Canonical interval -> pandas frequency (vectorbt uses it to annualise stats).
FREQ = {"1m": "1min", "5m": "5min", "15m": "15min", "1h": "1h", "4h": "4h", "1d": "1D", "1wk": "7D"}

_TYPES = {bool: "boolean", int: "integer", float: "number", str: "string"}


def list_strategies() -> list[str]:
    return sorted(STRATEGIES)


def _strategy_defaults(fn: Callable) -> dict[str, Any]:
    params = list(inspect.signature(fn).parameters.values())[1:]  # skip prices
    return {
        p.name: p.default
        for p in params
        if p.kind is p.POSITIONAL_OR_KEYWORD or p.kind is p.KEYWORD_ONLY
    }


def _param_defaults(name: str) -> dict[str, Any]:
    return _strategy_defaults(STRATEGIES[name]) | COMMON_PARAMS


def describe_strategies() -> list[dict[str, Any]]:
    out = []
    for name in list_strategies():
        fn = STRATEGIES[name]
        params = [
            {"name": k, "type": _TYPES.get(type(v), "string"), "default": v}
            for k, v in _param_defaults(name).items()
        ]
        doc = inspect.getdoc(fn) or ""
        out.append({"name": name, "doc": doc.split("\n\n")[0], "params": params})
    return out


def code_version() -> str:
    """Changes whenever engine code or the numeric stack changes — part of run dedup keys."""
    h = hashlib.sha256()
    pkg = Path(__file__).parent
    for p in sorted(pkg.rglob("*.py")):
        h.update(str(p.relative_to(pkg)).encode())
        h.update(p.read_bytes())
    for lib in ("vectorbt", "numba", "numpy", "pandas"):
        h.update(f"{lib}=={version(lib)}".encode())
    return h.hexdigest()[:16]


def resolve_params(name: str, params: dict[str, Any] | None) -> dict[str, Any]:
    """Fill defaults, reject unknown keys, coerce to the default's type."""
    defaults = _param_defaults(name)
    params = params or {}
    unknown = sorted(set(params) - set(defaults))
    if unknown:
        raise ValueError(f"unknown params for {name}: {unknown}; accepted: {sorted(defaults)}")
    out = {}
    for k, default in defaults.items():
        v = params.get(k, default)
        if isinstance(default, bool):
            v = bool(v)
        elif isinstance(default, int):
            if isinstance(v, float) and not v.is_integer():
                raise ValueError(f"param {k} must be an integer, got {v}")
            v = int(v)
        elif isinstance(default, float):
            v = float(v)
        out[k] = v
    return out


def run_backtest(spec: dict[str, Any]) -> dict[str, Any]:
    """Run one backtest described by `spec`.

    spec keys:
      strategy  str             name in STRATEGIES (required)
      symbols   list[str]       tickers; a single symbol is required for now
      source    str             data source in the store (default "yahoo")
      interval  str             bar interval (default "1d")
      start/end str | None      ISO dates, [start, end)
      data_dir  str | None      store root (default $ASSETMAN_DATA_DIR or ./data)
      params    dict            strategy + portfolio params (see describe_strategies)
      offline   bool            use synthetic GBM prices instead of the store
    """
    name = spec["strategy"]
    if name not in STRATEGIES:
        raise ValueError(f"unknown strategy {name!r}; available: {list_strategies()}")
    symbols = list(spec.get("symbols") or ["SPY"])
    if len(symbols) != 1:
        raise ValueError("run_backtest currently supports exactly one symbol")
    interval = spec.get("interval") or "1d"
    if interval not in FREQ:
        raise ValueError(f"unknown interval {interval!r}; available: {list(FREQ)}")
    params = resolve_params(name, spec.get("params"))

    if spec.get("offline"):
        close = synthetic_prices(symbols=symbols)[symbols[0]]
    else:
        close = load_prices(
            symbols[0],
            source=spec.get("source") or "yahoo",
            interval=interval,
            start=spec.get("start"),
            end=spec.get("end"),
            root=spec.get("data_dir"),
        )
    if close.empty:
        raise ValueError("no price data in the requested range")

    pf = STRATEGIES[name](close, freq=FREQ[interval], **params)
    stats = pf.stats()
    equity = pf.value()
    benchmark = pf.benchmark_value()
    return _to_jsonable(
        {
            "spec": spec | {"params": params},
            "metrics": _metrics(stats),
            "stats": [{"name": k, "value": v} for k, v in stats.items()],
            "equity": {
                "index": [ts.isoformat() for ts in equity.index],
                "values": equity.tolist(),
                "benchmark": benchmark.tolist(),
            },
            "trades": _trades(pf),
        }
    )


def _metrics(stats: pd.Series) -> dict[str, Any]:
    """Headline numbers with stable snake_case keys (for run listings)."""
    pick = {
        "total_return_pct": "Total Return [%]",
        "benchmark_return_pct": "Benchmark Return [%]",
        "max_drawdown_pct": "Max Drawdown [%]",
        "sharpe": "Sharpe Ratio",
        "sortino": "Sortino Ratio",
        "win_rate_pct": "Win Rate [%]",
        "trades": "Total Trades",
    }
    return {k: stats.get(v) for k, v in pick.items()}


def _trades(pf: vbt.Portfolio) -> list[dict[str, Any]]:
    cols = {
        "Entry Timestamp": "entry_ts",
        "Avg Entry Price": "entry_price",
        "Exit Timestamp": "exit_ts",
        "Avg Exit Price": "exit_price",
        "Size": "size",
        "PnL": "pnl",
        "Return": "return",
        "Direction": "direction",
        "Status": "status",
    }
    df = pf.trades.records_readable
    df = df[[c for c in cols if c in df.columns]].rename(columns=cols)
    return df.to_dict("records")


def _to_jsonable(x: Any) -> Any:
    if isinstance(x, dict):
        return {str(k): _to_jsonable(v) for k, v in x.items()}
    if isinstance(x, list | tuple):
        return [_to_jsonable(v) for v in x]
    if isinstance(x, np.generic):
        x = x.item()
    if isinstance(x, float):
        return None if math.isnan(x) or math.isinf(x) else x
    if isinstance(x, pd.Timestamp):
        return x.isoformat()
    if isinstance(x, pd.Timedelta):
        return str(x)
    if x is None or isinstance(x, str | int | bool):
        return x
    return str(x)
