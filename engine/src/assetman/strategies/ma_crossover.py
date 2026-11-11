"""Moving-average crossover strategy."""

from __future__ import annotations

from collections.abc import Iterable

import pandas as pd
import vectorbt as vbt


def _signals_to_portfolio(close, fast_ma, slow_ma, **pf_kwargs) -> vbt.Portfolio:
    entries = fast_ma.ma_crossed_above(slow_ma)
    exits = fast_ma.ma_crossed_below(slow_ma)
    pf_kwargs = {"init_cash": 10_000.0, "fees": 0.001, "freq": "1D"} | pf_kwargs
    return vbt.Portfolio.from_signals(close, entries, exits, **pf_kwargs)


def ma_crossover(
    close: pd.Series | pd.DataFrame,
    fast: int = 20,
    slow: int = 50,
    **pf_kwargs,
) -> vbt.Portfolio:
    """Long when the fast MA crosses above the slow MA, flat when it crosses below."""
    fast_ma = vbt.MA.run(close, fast, short_name="fast")
    slow_ma = vbt.MA.run(close, slow, short_name="slow")
    return _signals_to_portfolio(close, fast_ma, slow_ma, **pf_kwargs)


def ma_crossover_sweep(
    close: pd.Series | pd.DataFrame,
    windows: Iterable[int] = range(10, 110, 10),
    **pf_kwargs,
) -> vbt.Portfolio:
    """Backtest every (fast, slow) pair with fast < slow from `windows` in one vectorized pass."""
    fast_ma, slow_ma = vbt.MA.run_combs(
        close, window=list(windows), r=2, short_names=["fast", "slow"]
    )
    return _signals_to_portfolio(close, fast_ma, slow_ma, **pf_kwargs)
