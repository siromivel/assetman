"""RSI mean reversion with an optional higher-interval trend filter."""

from __future__ import annotations

import pandas as pd

from assetman.strategies.base import moving_average, position_from_signals, rsi
from assetman.strategy import Data, Param, Strategy


class RSIReversion(Strategy):
    """Buy oversold dips (RSI below a threshold) and sell into strength,
    optionally only while a higher interval is in an uptrend.

    With trend_interval set (e.g. 1d for hourly bars, 1wk for daily bars), entries
    require the last *closed* higher-interval bar to be above its moving average.
    """

    name = "rsi_reversion"
    window = Param(14, min=2, doc="RSI window (bars)")
    entry_below = Param(30.0, min=0.0, max=100.0, doc="enter when RSI falls below this")
    exit_above = Param(55.0, min=0.0, max=100.0, doc="exit when RSI rises above this")
    trend_interval = Param(
        "none",
        choices=["none", "1h", "4h", "1d", "1wk"],
        doc="higher interval for the trend filter (none = no filter)",
    )
    trend_window = Param(50, min=2, doc="moving-average window on the trend interval (its bars)")

    def validate(self) -> None:
        if self.entry_below >= self.exit_above:
            raise ValueError("entry_below must be smaller than exit_above")

    def series(self) -> dict[str, str]:
        return {} if self.trend_interval == "none" else {"trend": self.trend_interval}

    def warmup(self) -> dict[str, int]:
        w = {"base": self.window * 5}  # Wilder smoothing needs a few windows to settle
        if self.trend_interval != "none":
            w["trend"] = self.trend_window
        return w

    def target(self, data: Data) -> pd.DataFrame:
        r = rsi(data.close, self.window)
        entries = r < self.entry_below
        if self.trend_interval != "none":
            trend = data.extra("trend")
            up = trend.close > moving_average(trend.close, self.trend_window)
            entries &= data.align(up, "trend").fillna(False).astype(bool)
        return position_from_signals(entries, r > self.exit_above)
