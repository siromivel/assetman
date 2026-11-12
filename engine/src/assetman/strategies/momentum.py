"""Cross-sectional momentum rotation."""

from __future__ import annotations

import numpy as np
import pandas as pd

from assetman.portfolio import rebalance_starts
from assetman.strategy import Data, Param, Strategy


class MomentumRotation(Strategy):
    """Each period, hold the top N assets by trailing return, equally weighted;
    optionally only those with positive momentum (the rest stays in cash).

    Ranks use returns over `lookback` bars ending `skip` bars ago (skipping the most
    recent bars avoids short-term reversal). Only assets that are tradable and in the
    universe on the ranking bar are eligible.
    """

    name = "momentum_rotation"
    kind = "allocation"
    lookback = Param(126, min=2, doc="momentum lookback (bars), ~6 months of daily bars")
    skip = Param(21, min=0, doc="most recent bars excluded from the lookback")
    top_n = Param(3, min=1, doc="number of assets to hold")
    every = Param("monthly", choices=["weekly", "monthly", "quarterly"], doc="re-ranking schedule")
    absolute = Param(True, doc="only hold assets whose own momentum is positive")

    def warmup(self) -> int:
        return self.lookback + self.skip + 1

    def target(self, data: Data) -> pd.DataFrame:
        past = data.close.shift(self.skip)
        mom = past / past.shift(self.lookback) - 1
        eligible = data.tradable & mom.notna()
        if self.absolute:
            eligible &= mom > 0
        score = mom.where(eligible)
        rank = score.rank(axis=1, ascending=False, method="first")
        chosen = (rank <= self.top_n) & eligible
        weights = chosen.div(self.top_n).astype(float)

        # Re-rank only on the first bar of each period; hold in between.
        starts = rebalance_starts(data.index, self.every)
        starts[0] = True
        held = weights.where(pd.Series(starts, index=data.index), np.nan).ffill()
        return held.fillna(0.0)
