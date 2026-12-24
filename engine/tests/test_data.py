import duckdb
import numpy as np
import pandas as pd
import pytest

from assetman.api import run_backtest
from assetman.data import encode_segment, load_bars, load_prices, series_dir

# Same vectors as platform/test/assetman/platform/store_test.clj — keep in sync.
ENCODING_CASES = {
    "SPY": "SPY",
    "BTC-USD": "BTC-USD",
    "^GSPC": "%5EGSPC",
    "EURUSD=X": "EURUSD%3DX",
    "BRK.B": "BRK.B",
    "a/b c": "a%2Fb%20c",
    ".": "%2E",
    "..": "%2E%2E",
    "...": "%2E%2E%2E",
    "A..B": "A..B",
}


@pytest.mark.parametrize(("symbol", "encoded"), ENCODING_CASES.items())
def test_encode_segment(symbol, encoded):
    assert encode_segment(symbol) == encoded


def write_series(root, symbol, df, source="yahoo", interval="1d"):
    """Write bars the way the platform store does (one file per year)."""
    d = series_dir(source, interval, symbol, root)
    d.mkdir(parents=True)
    df = df.assign(source=source, symbol=symbol, interval=interval)
    con = duckdb.connect()
    for year, part in df.groupby(df["ts"].dt.year):
        con.from_df(part).write_parquet(str(d / f"{year}.parquet"))


def make_bars(n=400, start="2023-06-01", seed=0):
    rng = np.random.default_rng(seed)
    close = 100 * np.exp(np.cumsum(rng.normal(0, 0.01, n)))
    ts = pd.date_range(start, periods=n, freq="D")
    return pd.DataFrame(
        {
            "ts": ts,
            "open": close,
            "high": close * 1.01,
            "low": close * 0.99,
            "close": close,
            "adj_close": close * 0.9,
            "volume": 1e6,
            "ingested_at": pd.Timestamp("2026-01-01"),
        }
    )


def test_load_bars_spans_years_sorted_and_filtered(tmp_path):
    bars = make_bars()
    write_series(tmp_path, "SPY", bars.sample(frac=1, random_state=1))  # shuffled on disk
    df = load_bars("SPY", root=tmp_path)
    assert len(df) == len(bars)
    assert df.index.is_monotonic_increasing
    window = load_bars("SPY", start="2024-01-01", end="2024-02-01", root=tmp_path)
    assert len(window) == 31
    assert window.index.min() == pd.Timestamp("2024-01-01")


def test_load_prices_prefers_adjusted_and_falls_back(tmp_path):
    bars = make_bars(n=10)
    bars.loc[3, "adj_close"] = np.nan
    write_series(tmp_path, "X", bars)
    s = load_prices("X", root=tmp_path)
    assert s.iloc[0] == pytest.approx(bars["close"].iloc[0] * 0.9)
    assert s.iloc[3] == pytest.approx(bars["close"].iloc[3])  # fallback to close
    raw = load_prices("X", adjusted=False, root=tmp_path)
    assert raw.iloc[0] == pytest.approx(bars["close"].iloc[0])


def test_missing_series_has_ingest_hint(tmp_path):
    with pytest.raises(FileNotFoundError, match="platform -- ingest yahoo NOPE"):
        load_bars("NOPE", root=tmp_path)


def test_run_backtest_from_store(tmp_path, bills):
    bills(tmp_path, "2023-05-01", "2024-12-31")
    write_series(tmp_path, "BTCUSDT", make_bars(), source="binance")
    res = run_backtest(
        {
            "strategy": "ma_crossover",
            "symbols": ["BTCUSDT"],
            "source": "binance",
            "interval": "1d",
            "data_dir": str(tmp_path),
            "params": {"fast": 5, "slow": 20},
        }
    )
    assert res["stats"][0]["value"].startswith("2023-06-01")
    assert len(res["equity"]["values"]) == 400
