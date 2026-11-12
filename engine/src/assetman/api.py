"""Stable engine entry point.

The functions here are the single boundary other runtimes (the Clojure platform
via libpython-clj, a future HTTP/Arrow worker, a Go/Rust engine) call into. They
take plain data and return plain, JSON-safe data — no pandas/vectorbt objects
leak out.

  describe_strategies() -> [{name, doc, params: [{name, type, default}]}]
  code_version()        -> str   hash of engine source + key library versions
  run_backtest(spec)    -> {spec, metrics, stats, equity{index, values, benchmark}, assets, trades}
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

from assetman import portfolio
from assetman.data import load_open_close, synthetic_prices
from assetman.strategies import buy_and_hold, ma_crossover_position

# name -> fn(close: DataFrame, **params) -> held-position mask (see strategies/base.py)
STRATEGIES: dict[str, Callable[..., pd.DataFrame]] = {
    "buy_and_hold": buy_and_hold,
    "ma_crossover": ma_crossover_position,
}

# Portfolio settings every strategy accepts (forwarded to the portfolio builder).
COMMON_PARAMS: dict[str, Any] = {
    "init_cash": 10_000.0,
    "fees": 0.001,  # fraction of traded value, per fill
    "slippage": 0.0005,  # fraction of price, always adverse
    "execution": "next_open",  # or "close"; see assetman.portfolio
}

# Allowed values for string params (exposed as `choices` in describe_strategies).
PARAM_CHOICES: dict[str, list[str]] = {"execution": list(portfolio.EXECUTION)}

# Supported intervals -> nominal pandas frequency (a fallback; stats annualize from the bars).
FREQ = {"1m": "1min", "5m": "5min", "15m": "15min", "1h": "1h", "4h": "4h", "1d": "1D", "1wk": "7D"}

_TYPES = {bool: "boolean", int: "integer", float: "number", str: "string"}


def list_strategies() -> list[str]:
    return sorted(STRATEGIES)


def _strategy_defaults(fn: Callable) -> dict[str, Any]:
    params = list(inspect.signature(fn).parameters.values())[1:]  # skip close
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
            | ({"choices": PARAM_CHOICES[k]} if k in PARAM_CHOICES else {})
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
        if k in PARAM_CHOICES and v not in PARAM_CHOICES[k]:
            raise ValueError(f"param {k} must be one of {PARAM_CHOICES[k]}, got {v!r}")
        out[k] = v
    return out


def parse_symbol(symbol: str, default_source: str) -> tuple[str, str]:
    """'binance:BTCUSDT' -> ('binance', 'BTCUSDT'); 'SPY' -> (default_source, 'SPY')."""
    src, sep, sym = symbol.partition(":")
    return (src, sym) if sep else (default_source, symbol)


def _load_prices(
    spec: dict[str, Any], symbols: list[str], interval: str
) -> tuple[pd.DataFrame, pd.DataFrame]:
    """(open, close), one column per symbol, on the timestamps every symbol has
    (e.g. crypto weekends drop out next to equities)."""
    if spec.get("offline"):
        close = synthetic_prices(symbols=symbols)
        return close.shift(1).fillna(close), close
    default_source = spec.get("source") or "yahoo"
    frames = {}
    for s in symbols:
        source, sym = parse_symbol(s, default_source)
        frames[s] = load_open_close(
            sym,
            source=source,
            interval=interval,
            start=spec.get("start"),
            end=spec.get("end"),
            root=spec.get("data_dir"),
        )
    both = pd.concat(frames, axis=1, join="inner").dropna()
    return both.xs("open", axis=1, level=1), both.xs("close", axis=1, level=1)


def run_backtest(spec: dict[str, Any]) -> dict[str, Any]:
    """Run one backtest of a single asset or a portfolio described by `spec`.

    spec keys:
      strategy   str               name in STRATEGIES (required)
      symbols    list[str]         one or more tickers; 'source:TICKER' overrides `source`
      source     str               default data source (default "yahoo")
      interval   str               bar interval (default "1d")
      start/end  str | None        ISO dates, [start, end)
      weights    dict | None       symbol -> weight (normalized; default equal)
      rebalance  str | None        weekly | monthly | quarterly | yearly (default none)
      params     dict              strategy + portfolio params (see describe_strategies)
      offline    bool              synthetic GBM prices instead of the store
      data_dir   str | None        store root (default $ASSETMAN_DATA_DIR or ./data)
    """
    name = spec["strategy"]
    if name not in STRATEGIES:
        raise ValueError(f"unknown strategy {name!r}; available: {list_strategies()}")
    symbols = list(spec.get("symbols") or ["SPY"])
    if len(set(symbols)) != len(symbols):
        raise ValueError(f"duplicate symbols: {symbols}")
    interval = spec.get("interval") or "1d"
    if interval not in FREQ:
        raise ValueError(f"unknown interval {interval!r}; available: {list(FREQ)}")
    params = resolve_params(name, spec.get("params"))
    weights = portfolio.normalize_weights(symbols, spec.get("weights"))
    rebalance = spec.get("rebalance")

    open_, close = _load_prices(spec, symbols, interval)
    if len(close) < 2:
        raise ValueError("not enough overlapping price data in the requested range")

    strategy_params = {k: v for k, v in params.items() if k not in COMMON_PARAMS}
    position = STRATEGIES[name](close, **strategy_params)
    pf = portfolio.simulate(
        close,
        position,
        weights,
        open=open_,
        execution=params["execution"],
        rebalance=rebalance,
        init_cash=params["init_cash"],
        fees=params["fees"],
        slippage=params["slippage"],
        freq=portfolio.bar_freq(close.index, fallback=FREQ[interval]),
    )
    equity = pf.value()
    benchmark = portfolio.benchmark_value(close, weights, params["init_cash"])
    stats = pf.stats()
    bench_return = (benchmark.iloc[-1] / benchmark.iloc[0] - 1) * 100
    if "Benchmark Return [%]" in stats.index:
        stats["Benchmark Return [%]"] = bench_return
    return _to_jsonable(
        {
            "spec": spec | {"params": params, "weights": weights.to_dict(), "rebalance": rebalance},
            "metrics": _metrics(stats)
            | {
                "benchmark_return_pct": bench_return,
                "periods_per_year": portfolio.periods_per_year(close.index),
            },
            "stats": [{"name": k, "value": v} for k, v in stats.items()],
            "equity": {
                "index": [ts.isoformat() for ts in equity.index],
                "values": equity.tolist(),
                "benchmark": benchmark.tolist(),
            },
            "assets": _assets(pf, close, position, weights, params["init_cash"]),
            "trades": _trades(pf),
        }
    )


def _assets(pf, close, position, weights, init_cash) -> list[dict[str, Any]]:
    """Per-asset breakdown of the portfolio."""
    trades = pf.trades.records_readable
    out = []
    for sym in close.columns:
        t = trades[trades["Column"] == sym]
        pnl = float(t["PnL"].sum()) if len(t) else 0.0
        out.append(
            {
                "symbol": sym,
                "weight": float(weights[sym]),
                "trades": len(t),
                "pnl": pnl,
                "contribution_pct": pnl / init_cash * 100,
                "win_rate_pct": float((t["PnL"] > 0).mean() * 100) if len(t) else None,
                "exposure_pct": float(position[sym].mean() * 100),
                "buy_hold_return_pct": float((close[sym].iloc[-1] / close[sym].iloc[0] - 1) * 100),
            }
        )
    return out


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
        "Column": "symbol",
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
