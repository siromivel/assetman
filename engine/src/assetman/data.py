"""Market data access for the engine.

Bars are ingested by the platform (Clojure ETL) into a Parquet store; the engine
only reads. Layout and schema are defined in platform/src/assetman/platform/store.clj:

    <data_dir>/bars/<source>/<interval>/<encoded symbol>/<year>.parquet
    columns: source, symbol, interval, ts (UTC), open, high, low, close,
             adj_close, volume, ingested_at
"""

from __future__ import annotations

import os
from pathlib import Path

import duckdb
import numpy as np
import pandas as pd

_SAFE = set("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-")


def data_dir(override: str | os.PathLike | None = None) -> Path:
    return Path(override or os.environ.get("ASSETMAN_DATA_DIR") or "data")


def encode_segment(s: str) -> str:
    """Path-safe symbol. Must match store.clj/encode-segment."""
    return "".join(chr(b) if chr(b) in _SAFE else f"%{b:02X}" for b in s.encode("utf-8"))


def series_dir(source: str, interval: str, symbol: str, root=None) -> Path:
    return data_dir(root) / "bars" / source / interval / encode_segment(symbol)


def load_bars(
    symbol: str,
    source: str = "yahoo",
    interval: str = "1d",
    start: str | None = None,
    end: str | None = None,
    root: str | os.PathLike | None = None,
) -> pd.DataFrame:
    """OHLCV bars indexed by UTC `ts`, filtered to [start, end)."""
    d = series_dir(source, interval, symbol, root)
    files = sorted(str(p) for p in d.glob("*.parquet"))
    if not files:
        raise FileNotFoundError(
            f"no stored bars for {source}/{interval}/{symbol} under {d}; ingest first: "
            f"mise run platform -- ingest {source} {symbol} --interval {interval}"
        )
    df = (
        duckdb.connect()
        .read_parquet(files)
        .select("ts, open, high, low, close, adj_close, volume")
        .order("ts")
        .df()
        .set_index("ts")
    )
    if start is not None:
        df = df[df.index >= pd.Timestamp(start)]
    if end is not None:
        df = df[df.index < pd.Timestamp(end)]
    return df


def load_prices(
    symbols: str | list[str],
    source: str = "yahoo",
    interval: str = "1d",
    start: str | None = None,
    end: str | None = None,
    adjusted: bool = True,
    root: str | os.PathLike | None = None,
) -> pd.Series | pd.DataFrame:
    """Close prices (split/dividend adjusted where the feed provides it).

    One symbol -> Series; several -> DataFrame aligned on common timestamps.
    """

    def one(sym: str) -> pd.Series:
        bars = load_bars(sym, source, interval, start, end, root)
        close = bars["adj_close"].fillna(bars["close"]) if adjusted else bars["close"]
        return close.rename(sym)

    if isinstance(symbols, str):
        return one(symbols)
    return pd.concat([one(s) for s in symbols], axis=1).dropna()


def load_open_close(
    symbol: str,
    source: str = "yahoo",
    interval: str = "1d",
    start: str | None = None,
    end: str | None = None,
    root: str | os.PathLike | None = None,
) -> pd.DataFrame:
    """Adjusted open and close: the open is scaled by the same adj_close/close factor
    as the close, so opens and closes are comparable across splits and dividends."""
    bars = load_bars(symbol, source, interval, start, end, root)
    factor = (bars["adj_close"] / bars["close"]).fillna(1.0)
    return pd.DataFrame({"open": bars["open"] * factor, "close": bars["close"] * factor})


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
    index = pd.bdate_range("2020-01-01", periods=n, name="ts")
    return pd.DataFrame(100 * np.exp(np.cumsum(rets, axis=0)), index=index, columns=symbols)
