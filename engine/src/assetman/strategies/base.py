"""Helpers shared by strategies.

A registered strategy is `fn(close: DataFrame, **params) -> DataFrame[bool]`: one
column per asset, True where the strategy wants to be long. It says nothing about
sizing; `assetman.portfolio` turns positions + weights into orders.
"""

from __future__ import annotations

import numpy as np
import pandas as pd


def position_from_signals(close: pd.DataFrame, entries, exits) -> pd.DataFrame:
    """Entry/exit events -> held-position mask (long from an entry until the next exit).

    Matches vbt.Portfolio.from_signals semantics: entries while long and exits while
    flat are ignored. `entries`/`exits` may carry indicator column levels; they are
    aligned to `close` by position.
    """
    e = np.asarray(entries, dtype=bool).reshape(close.shape)
    x = np.asarray(exits, dtype=bool).reshape(close.shape)
    state = np.where(e, 1.0, np.where(x, 0.0, np.nan))
    held = pd.DataFrame(state, index=close.index, columns=close.columns).ffill().fillna(0.0)
    return held.astype(bool)
