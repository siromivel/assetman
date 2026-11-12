"""Always-invested strategy."""

from __future__ import annotations

import pandas as pd

from assetman.strategy import Data, Strategy


class BuyAndHold(Strategy):
    """Always long every asset: with weights and rebalancing, a static-allocation portfolio.

    E.g. SPY=60, TLT=40 with monthly rebalancing is a classic 60/40.
    """

    name = "buy_and_hold"

    def target(self, data: Data) -> pd.DataFrame:
        return pd.DataFrame(True, index=data.index, columns=data.symbols)
