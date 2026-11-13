"""Indicator library. Importing this package registers the built-in indicators
(subclasses of `assetman.indicator.Indicator` register themselves by name)."""

from assetman.indicator import Indicator, indicators, make_indicator
from assetman.indicators.divergence import Divergence, DivergenceResult
from assetman.indicators.library import (
    CCI,
    CMF,
    MACD,
    MFI,
    OBV,
    RSI,
    MACDHist,
    Momentum,
    Stochastic,
)

__all__ = [
    "CCI",
    "CMF",
    "MACD",
    "MFI",
    "OBV",
    "RSI",
    "Divergence",
    "DivergenceResult",
    "Indicator",
    "MACDHist",
    "Momentum",
    "Stochastic",
    "indicators",
    "make_indicator",
]
