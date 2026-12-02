"""Market data access for the engine.

Bars are ingested by the platform (Clojure ETL) into a Parquet store; the engine
only reads. Layout and schema are defined in platform/src/assetman/platform/store.clj:

    <data_dir>/bars/<source>/<interval>/<encoded symbol>/<year>.parquet
    columns: source, symbol, interval, ts (UTC), open, high, low, close,
             adj_close, volume, ingested_at
"""

from __future__ import annotations

import os
import zlib
from pathlib import Path

import duckdb
import numpy as np
import pandas as pd

_SAFE = set("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-")


def data_dir(override: str | os.PathLike | None = None) -> Path:
    return Path(override or os.environ.get("ASSETMAN_DATA_DIR") or "data")


def encode_segment(s: str) -> str:
    """Path-safe symbol. Must match store.clj/encode-segment.

    A symbol of only dots (".", "..") is fully encoded so it can't name the
    current or parent directory.
    """
    if s and set(s) == {"."}:
        return "%2E" * len(s)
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


DURATION = {
    "1m": pd.Timedelta(minutes=1),
    "5m": pd.Timedelta(minutes=5),
    "15m": pd.Timedelta(minutes=15),
    "1h": pd.Timedelta(hours=1),
    "4h": pd.Timedelta(hours=4),
    "1d": pd.Timedelta(days=1),
    "1wk": pd.Timedelta(days=7),
}


def utc_now() -> pd.Timestamp:
    """Current UTC time as a naive timestamp (the store's convention)."""
    return pd.Timestamp.now(tz="UTC").tz_localize(None)


def bar_times(
    symbol: str,
    source: str,
    interval: str,
    root: str | os.PathLike | None = None,
    now: pd.Timestamp | None = None,
) -> pd.DatetimeIndex:
    """Timestamps of stored bars that have closed by `now` (bar open + duration <= now).

    The newest bar of a live series is still forming (today's daily bar, this week's
    weekly bar); using it would treat a partial bar as final. Empty if nothing stored.
    """
    files = sorted(str(p) for p in series_dir(source, interval, symbol, root).glob("*.parquet"))
    if not files:
        return pd.DatetimeIndex([], name="ts")
    ts = duckdb.connect().read_parquet(files).select("ts").order("ts").df()["ts"]
    idx = pd.DatetimeIndex(ts, name="ts")
    if idx.tz is not None:
        idx = idx.tz_convert(None)
    cutoff = (now if now is not None else utc_now()) - DURATION[interval]
    return idx[idx <= cutoff]


def load_ohlcv(
    symbol: str,
    source: str,
    interval: str,
    first: str | pd.Timestamp,
    last: str | pd.Timestamp,
    root: str | os.PathLike | None = None,
) -> pd.DataFrame:
    """Adjusted OHLCV for bars with first <= ts <= last. Open/high/low are scaled by
    the same adj_close/close factor as the close, so all fields are comparable
    across splits and dividends."""
    bars = load_bars(symbol, source, interval, root=root)
    if bars.index.tz is not None:
        bars.index = bars.index.tz_convert(None)
    bars = bars[(bars.index >= pd.Timestamp(first)) & (bars.index <= pd.Timestamp(last))]
    factor = (bars["adj_close"] / bars["close"]).fillna(1.0)
    out = bars[["open", "high", "low", "close"]].mul(factor, axis=0)
    out["volume"] = bars["volume"]
    return out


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


def synthetic_ohlcv(symbol: str, interval: str = "1d", n: int = 1000) -> pd.DataFrame:
    """Deterministic GBM bars for `symbol` (seeded by its name) for offline runs/tests.

    Daily bars are business days from 2020-01-01; weekly bars are those days
    aggregated by week (keyed by the week's Monday); intraday bars are continuous.
    """
    seed = zlib.crc32(symbol.encode())
    if interval == "1wk":
        daily = synthetic_ohlcv(symbol, "1d", n * 5)
        week = daily.index.to_period("W-SUN").start_time
        return (
            daily.groupby(week)
            .agg({"open": "first", "high": "max", "low": "min", "close": "last", "volume": "sum"})
            .rename_axis("ts")
        )
    if interval == "1d":
        index = pd.bdate_range("2020-01-01", periods=n, name="ts")
    else:
        index = pd.date_range("2020-01-01", periods=n, freq=DURATION[interval], name="ts")
    rng = np.random.default_rng(seed)
    close = 100 * np.exp(np.cumsum(rng.normal(0.0003, 0.015, n)))
    open_ = np.r_[close[0], close[:-1]] * np.exp(rng.normal(0, 0.002, n))
    spread = np.abs(rng.normal(0, 0.006, n))
    return pd.DataFrame(
        {
            "open": open_,
            "high": np.maximum(open_, close) * (1 + spread),
            "low": np.minimum(open_, close) * (1 - spread),
            "close": close,
            "volume": rng.integers(1_000_000, 5_000_000, n).astype(float),
        },
        index=index,
    )
