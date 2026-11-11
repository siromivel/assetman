"""Market data loading."""

from __future__ import annotations

import numpy as np
import pandas as pd
import vectorbt as vbt


def load_prices(
    symbols: str | list[str],
    start: str = "2018-01-01",
    end: str | None = None,
    field: str = "Close",
) -> pd.DataFrame | pd.Series:
    """Download price data from Yahoo Finance via vectorbt."""
    data = vbt.YFData.download(symbols, start=start, end=end, missing_index="drop")
    return data.get(field)


def synthetic_prices(
    n: int = 1000,
    symbols: list[str] | None = None,
    mu: float = 0.0003,
    sigma: float = 0.015,
    seed: int = 42,
) -> pd.DataFrame:
    """Geometric Brownian motion price paths — useful for tests and offline work."""
    symbols = symbols or ["SYN"]
    rng = np.random.default_rng(seed)
    rets = rng.normal(mu, sigma, size=(n, len(symbols)))
    index = pd.bdate_range("2020-01-01", periods=n, name="Date")
    return pd.DataFrame(100 * np.exp(np.cumsum(rets, axis=0)), index=index, columns=symbols)
