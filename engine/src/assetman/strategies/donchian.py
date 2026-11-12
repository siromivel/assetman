"""Donchian channel breakout (trend following)."""

from __future__ import annotations

import pandas as pd

from assetman.strategies.base import position_from_signals
from assetman.strategy import Data, Param, Strategy


class DonchianBreakout(Strategy):
    """Long when the close breaks above the highest high of the prior `entry` bars;
    exit when it breaks below the lowest low of the prior `exit` bars.

    The classic Turtle-style breakout. Channels exclude the current bar, so a bar can
    break out of the range formed before it.
    """

    name = "donchian_breakout"
    entry = Param(55, min=2, doc="breakout lookback (bars)")
    exit = Param(20, min=2, doc="exit lookback (bars)")

    def warmup(self) -> int:
        return max(self.entry, self.exit) + 1

    def target(self, data: Data) -> pd.DataFrame:
        upper = data.high.rolling(self.entry).max().shift(1)
        lower = data.low.rolling(self.exit).min().shift(1)
        return position_from_signals(data.close > upper, data.close < lower)
