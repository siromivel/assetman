"""Stable engine entry point.

`run_backtest` is the single boundary other runtimes (the Clojure platform via
libpython-clj, a future HTTP/Arrow worker, a Go/Rust engine) call into. It takes
plain data and returns plain, JSON-safe data — no pandas/vectorbt objects leak out.
"""

from __future__ import annotations

import math
from collections.abc import Callable
from typing import Any

import numpy as np
import pandas as pd
import vectorbt as vbt

from assetman.data import load_prices, synthetic_prices
from assetman.strategies import ma_crossover

STRATEGIES: dict[str, Callable[..., vbt.Portfolio]] = {
    "ma_crossover": ma_crossover,
}


def list_strategies() -> list[str]:
    return sorted(STRATEGIES)


def run_backtest(spec: dict[str, Any]) -> dict[str, Any]:
    """Run one backtest described by `spec`.

    spec keys:
      strategy  str             name in STRATEGIES (required)
      symbols   list[str]       tickers; a single symbol is required for now
      start/end str | None      ISO dates (Yahoo only)
      params    dict            strategy keyword arguments
      offline   bool            use synthetic GBM prices instead of Yahoo
    """
    name = spec["strategy"]
    if name not in STRATEGIES:
        raise ValueError(f"unknown strategy {name!r}; available: {list_strategies()}")
    symbols = list(spec.get("symbols") or ["SPY"])
    if len(symbols) != 1:
        raise ValueError("run_backtest currently supports exactly one symbol")

    if spec.get("offline"):
        close = synthetic_prices(symbols=symbols)[symbols[0]]
    else:
        close = load_prices(
            symbols[0], start=spec.get("start") or "2018-01-01", end=spec.get("end")
        )

    pf = STRATEGIES[name](close, **(spec.get("params") or {}))
    equity = pf.value()
    return {
        "spec": _to_jsonable(spec),
        "stats": _to_jsonable(pf.stats().to_dict()),
        "equity": {
            "index": [ts.isoformat() for ts in equity.index],
            "values": _to_jsonable(equity.tolist()),
        },
    }


def _to_jsonable(x: Any) -> Any:
    if isinstance(x, dict):
        return {str(k): _to_jsonable(v) for k, v in x.items()}
    if isinstance(x, list | tuple):
        return [_to_jsonable(v) for v in x]
    if isinstance(x, np.generic):
        x = x.item()
    if isinstance(x, float):
        return None if math.isnan(x) or math.isinf(x) else x
    if isinstance(x, pd.Timestamp | pd.Timedelta):
        return str(x)
    if x is None or isinstance(x, str | int | bool):
        return x
    return str(x)
