"""Always-invested strategy."""

from __future__ import annotations

import pandas as pd


def buy_and_hold(close: pd.DataFrame) -> pd.DataFrame:
    """Always long every asset: with weights and rebalancing, a static-allocation portfolio.

    E.g. SPY=60, TLT=40 with monthly rebalancing is a classic 60/40.
    """
    return pd.DataFrame(True, index=close.index, columns=close.columns)
