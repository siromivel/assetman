"""Moving-average crossover strategy."""

from __future__ import annotations

from collections.abc import Iterable

import pandas as pd
import vectorbt as vbt

from assetman.strategies.base import (
    crossed_above,
    crossed_below,
    moving_average,
    position_from_signals,
)
from assetman.strategy import Data, Param, Strategy


class MACrossover(Strategy):
    """Long when the fast moving average crosses above the slow one, flat when it crosses below."""

    name = "ma_crossover"
    fast = Param(20, min=1, doc="fast moving-average window (bars)")
    slow = Param(50, min=2, doc="slow moving-average window (bars)")
    ma = Param("sma", choices=["sma", "ema"], doc="simple or exponential moving average")

    def validate(self) -> None:
        if self.fast >= self.slow:
            raise ValueError(f"fast ({self.fast}) must be smaller than slow ({self.slow})")

    def warmup(self) -> int:
        return self.slow

    def target(self, data: Data) -> pd.DataFrame:
        fast = moving_average(data.close, self.fast, self.ma)
        slow = moving_average(data.close, self.slow, self.ma)
        return position_from_signals(crossed_above(fast, slow), crossed_below(fast, slow))


# ── research helpers: each column an independent, all-in vectorbt portfolio ─────


def _signals_to_portfolio(close, fast_ma, slow_ma, **pf_kwargs) -> vbt.Portfolio:
    entries = fast_ma.ma_crossed_above(slow_ma)
    exits = fast_ma.ma_crossed_below(slow_ma)
    pf_kwargs = {"init_cash": 10_000.0, "fees": 0.001, "freq": "1D"} | pf_kwargs
    return vbt.Portfolio.from_signals(close, entries, exits, **pf_kwargs)


def ma_crossover(
    close: pd.Series | pd.DataFrame, fast: int = 20, slow: int = 50, **pf_kwargs
) -> vbt.Portfolio:
    """Long when the fast MA crosses above the slow MA, flat when it crosses below."""
    fast_ma = vbt.MA.run(close, fast, short_name="fast")
    slow_ma = vbt.MA.run(close, slow, short_name="slow")
    return _signals_to_portfolio(close, fast_ma, slow_ma, **pf_kwargs)


def ma_crossover_sweep(
    close: pd.Series | pd.DataFrame, windows: Iterable[int] = range(10, 110, 10), **pf_kwargs
) -> vbt.Portfolio:
    """Backtest every (fast, slow) pair with fast < slow from `windows` in one vectorized pass."""
    fast_ma, slow_ma = vbt.MA.run_combs(
        close, window=list(windows), r=2, short_names=["fast", "slow"]
    )
    return _signals_to_portfolio(close, fast_ma, slow_ma, **pf_kwargs)
