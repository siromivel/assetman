"""Small, causal building blocks for strategies (all operate on DataFrames)."""

from __future__ import annotations

import numpy as np
import pandas as pd


def position_from_signals(entries: pd.DataFrame, exits: pd.DataFrame) -> pd.DataFrame:
    """Entry/exit events -> held-position mask (long from an entry until the next exit).

    Matches vbt.Portfolio.from_signals: entries while long and exits while flat are
    ignored; an entry and exit on the same bar keeps the current state.
    """
    e = entries.fillna(False).astype(bool)
    x = exits.fillna(False).astype(bool)
    state = pd.DataFrame(np.nan, index=e.index, columns=e.columns)
    state = state.mask(x & ~e, 0.0).mask(e & ~x, 1.0)
    return state.ffill().fillna(0.0).astype(bool)


def crossed_above(a: pd.DataFrame, b: pd.DataFrame) -> pd.DataFrame:
    return (a > b) & (a.shift(1) <= b.shift(1))


def crossed_below(a: pd.DataFrame, b: pd.DataFrame) -> pd.DataFrame:
    return (a < b) & (a.shift(1) >= b.shift(1))


def moving_average(x: pd.DataFrame, window: int, kind: str = "sma") -> pd.DataFrame:
    if kind == "ema":
        # adjust=False is the recursive (causal) form; min_periods keeps warmup NaN.
        return x.ewm(span=window, adjust=False, min_periods=window).mean()
    return x.rolling(window).mean()


def rsi(close: pd.DataFrame, window: int) -> pd.DataFrame:
    """Wilder's RSI (recursive smoothing; causal)."""
    delta = close.diff()
    gain = delta.clip(lower=0).ewm(alpha=1 / window, adjust=False, min_periods=window).mean()
    loss = (-delta.clip(upper=0)).ewm(alpha=1 / window, adjust=False, min_periods=window).mean()
    rs = gain / loss
    return 100 - 100 / (1 + rs)
