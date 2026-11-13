"""Built-in indicators. All causal; NaN until enough history (or where an input,
e.g. volume, is missing)."""

from __future__ import annotations

import numpy as np
import pandas as pd

from assetman.indicator import Indicator
from assetman.strategies.base import moving_average, rsi
from assetman.strategy import Data, Param

# Exponential smoothing never fully forgets its seed; this many windows of
# history make the seed's influence negligible.
_EMA_SETTLE = 3


def _ema(x: pd.DataFrame, span: int) -> pd.DataFrame:
    return moving_average(x, span, "ema")


def _macd_line(close: pd.DataFrame, fast: int, slow: int) -> pd.DataFrame:
    return _ema(close, fast) - _ema(close, slow)


class _MACDParams(Indicator, abstract=True):
    fast = Param(12, min=1, doc="fast EMA (bars)")
    slow = Param(26, min=2, doc="slow EMA (bars)")
    signal = Param(9, min=1, doc="signal-line EMA (bars)")

    def validate(self) -> None:
        if self.fast >= self.slow:
            raise ValueError(
                f"{self.name}: fast ({self.fast}) must be smaller than slow ({self.slow})"
            )

    def warmup(self) -> int:
        return self.slow * _EMA_SETTLE + self.signal


class MACD(_MACDParams):
    """MACD line: fast EMA minus slow EMA of the close."""

    name = "macd"

    def warmup(self) -> int:
        return self.slow * _EMA_SETTLE

    def compute(self, data: Data) -> pd.DataFrame:
        return _macd_line(data.close, self.fast, self.slow)


class MACDHist(_MACDParams):
    """MACD histogram: MACD line minus its signal-line EMA."""

    name = "macd_hist"

    def compute(self, data: Data) -> pd.DataFrame:
        line = _macd_line(data.close, self.fast, self.slow)
        return line - _ema(line, self.signal)


class RSI(Indicator):
    """Wilder's relative strength index (0-100)."""

    name = "rsi"
    window = Param(14, min=2, doc="window (bars)")

    def warmup(self) -> int:
        return self.window * 5  # Wilder smoothing needs a few windows to settle

    def compute(self, data: Data) -> pd.DataFrame:
        return rsi(data.close, self.window)


class Stochastic(Indicator):
    """Slow stochastic %K (0-100): where the close sits in the `k`-bar high-low
    range, smoothed over `smooth` bars."""

    name = "stoch"
    k = Param(14, min=1, doc="high-low range window (bars)")
    smooth = Param(3, min=1, doc="%K smoothing (bars)")

    def warmup(self) -> int:
        return self.k + self.smooth

    def compute(self, data: Data) -> pd.DataFrame:
        lo = data.low.rolling(self.k).min()
        hi = data.high.rolling(self.k).max()
        fast_k = 100 * (data.close - lo) / (hi - lo).replace(0.0, np.nan)
        return fast_k.rolling(self.smooth).mean()


class CCI(Indicator):
    """Commodity channel index: typical price's distance from its moving average,
    in units of 0.015 mean absolute deviations."""

    name = "cci"
    window = Param(20, min=2, doc="window (bars)")

    def warmup(self) -> int:
        return self.window

    def compute(self, data: Data) -> pd.DataFrame:
        tp = (data.high + data.low + data.close) / 3
        mean = tp.rolling(self.window).mean()
        mad = tp.rolling(self.window).apply(lambda x: np.abs(x - x.mean()).mean(), raw=True)
        return (tp - mean) / (0.015 * mad.replace(0.0, np.nan))


class Momentum(Indicator):
    """Close minus the close `window` bars ago."""

    name = "mom"
    window = Param(10, min=1, doc="lookback (bars)")

    def warmup(self) -> int:
        return self.window + 1

    def compute(self, data: Data) -> pd.DataFrame:
        return data.close - data.close.shift(self.window)


class OBV(Indicator):
    """On-balance volume: running total of volume, added on up closes and
    subtracted on down closes.

    Its level depends on where the history starts; only differences between bars
    are meaningful (which is all divergence uses)."""

    name = "obv"

    def warmup(self) -> int:
        return 1

    def compute(self, data: Data) -> pd.DataFrame:
        step = np.sign(data.close.diff()) * data.volume
        return step.fillna(0.0).cumsum().where(data.volume.notna())


class CMF(Indicator):
    """Chaikin money flow (-1 to 1): volume-weighted close location within each
    bar's range, over `window` bars."""

    name = "cmf"
    window = Param(20, min=1, doc="window (bars)")

    def warmup(self) -> int:
        return self.window

    def compute(self, data: Data) -> pd.DataFrame:
        rng = data.high - data.low
        mult = ((data.close - data.low) - (data.high - data.close)) / rng.replace(0.0, np.nan)
        flow = mult.fillna(0.0).where(rng.notna()) * data.volume
        vol = data.volume.rolling(self.window).sum()
        return flow.rolling(self.window).sum() / vol.replace(0.0, np.nan)


class MFI(Indicator):
    """Money flow index (0-100): RSI-like ratio of up-bar to down-bar money flow
    (typical price x volume) over `window` bars."""

    name = "mfi"
    window = Param(14, min=1, doc="window (bars)")

    def warmup(self) -> int:
        return self.window + 1

    def compute(self, data: Data) -> pd.DataFrame:
        tp = (data.high + data.low + data.close) / 3
        flow = tp * data.volume
        change = tp.diff()
        pos = flow.where(change > 0, 0.0).where(change.notna()).rolling(self.window).sum()
        neg = flow.where(change < 0, 0.0).where(change.notna()).rolling(self.window).sum()
        total = pos + neg
        return (100 * pos / total.replace(0.0, np.nan)).where(data.volume.notna())
