import duckdb
import pandas as pd
import pytest

from assetman import cash
from assetman.data import series_dir


@pytest.fixture
def bills():
    """Store T-bill discount rates (percent) the way the platform does: one rate for every
    business day of [first, last], or a Series of them."""

    def write(root, first, last=None, rate=5.0):
        if not isinstance(rate, pd.Series):
            rate = pd.Series(rate, index=pd.bdate_range(first, last))
        d = series_dir(cash.SOURCE, cash.INTERVAL, cash.SYMBOL, root)
        d.mkdir(parents=True, exist_ok=True)
        df = pd.DataFrame({"ts": rate.index} | {c: rate.to_numpy() for c in OHLC})
        duckdb.connect().from_df(df.assign(volume=0.0)).write_parquet(str(d / "all.parquet"))

    return write


OHLC = ("open", "high", "low", "close", "adj_close")
