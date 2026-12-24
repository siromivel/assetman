"""Strategy framework: params, registration, data alignment and bias protections."""

import pandas as pd
import pytest

from assetman import api
from assetman.data import DURATION, synthetic_ohlcv
from assetman.strategies import MACrossover, MomentumRotation
from assetman.strategy import (
    Data,
    LookaheadError,
    Param,
    Strategy,
    check_lookahead,
    check_settled,
    evaluate,
)

DAY = DURATION["1d"]


def daily(sym="A", n=400):
    return synthetic_ohlcv(sym, "1d", n)


# ── params & registry ────────────────────────────────────────────────────────


def test_params_are_typed_bounded_and_described():
    s = MACrossover(fast=10.0)
    assert s.fast == 10 and isinstance(s.fast, int)
    with pytest.raises(ValueError, match="integer"):
        MACrossover(fast=1.5)
    with pytest.raises(ValueError, match=">= 1"):
        MACrossover(fast=0)
    with pytest.raises(ValueError, match="one of"):
        MACrossover(ma="wma")
    with pytest.raises(ValueError, match="smaller than slow"):
        MACrossover(fast=60)
    with pytest.raises(ValueError, match="unknown params"):
        MACrossover(fsat=5)
    d = MACrossover.describe()
    assert d["kind"] == "signal"
    assert {
        "name": "fast",
        "type": "integer",
        "default": 20,
        "doc": "fast moving-average window (bars)",
        "min": 1,
    } in d["params"]


def test_subclasses_register_themselves():
    class TestOnlyAlwaysFlat(Strategy):
        """Never invested."""

        level = Param(0.0, min=0.0, max=1.0)

        def target(self, data):
            return pd.DataFrame(self.level, index=data.index, columns=data.symbols)

    try:
        assert Strategy.registry["test_only_always_flat"] is TestOnlyAlwaysFlat
        assert "test_only_always_flat" in api.list_strategies()
    finally:
        Strategy.registry.pop("test_only_always_flat")


# ── lookahead ────────────────────────────────────────────────────────────────


class _PeeksTomorrow(Strategy, abstract=True):
    def target(self, data):
        return data.close.shift(-1) > data.close  # tomorrow's close


class _NormalizesOnFullSample(Strategy, abstract=True):
    def target(self, data):
        z = (data.close - data.close.mean()) / data.close.std()  # uses the whole history
        return z < 0


class _Honest(Strategy, abstract=True):
    def target(self, data):
        return data.close > data.close.rolling(20).mean()


@pytest.mark.parametrize("cls", [_PeeksTomorrow, _NormalizesOnFullSample])
def test_lookahead_is_refused(cls):
    data = Data({"A": daily()}, DAY)
    s = cls()
    with pytest.raises(LookaheadError, match="uses future data"):
        check_lookahead(s, data, evaluate(s, data))


def test_causal_strategy_passes():
    data = Data({"A": daily()}, DAY)
    s = _Honest()
    assert len(check_lookahead(s, data, evaluate(s, data))) == 4


def test_every_registered_strategy_is_causal():
    tickers = ["A", "B", "C"]
    for name, cls in api.strategies().items():
        extra = {}
        params = {"trend_interval": "1wk", "trend_window": 5} if name == "rsi_reversion" else {}
        s = cls(**params)
        for alias, iv in s.series().items():
            extra[alias] = ({t: synthetic_ohlcv(t, iv, 200) for t in tickers}, DURATION[iv])
        data = Data({t: daily(t) for t in tickers}, DAY, extra)
        check_lookahead(s, data, evaluate(s, data), checkpoints=6)


def test_higher_interval_bars_are_visible_only_after_they_close():
    d = daily(n=30)
    weeks = synthetic_ohlcv("A", "1wk", 10)
    data = Data({"A": d}, DAY, {"w": ({"A": weeks}, DURATION["1wk"])})
    seen = data.align(weeks["close"].to_frame("A"), "w")["A"]
    for t, v in seen.dropna().items():
        week_open = weeks.index[weeks["close"] == v][0]
        assert week_open + DURATION["1wk"] <= t + DAY  # closed by the base bar's close


# ── warmup, calendars, survivorship ─────────────────────────────────────────


def test_plan_loads_warmup_before_start():
    p = api.plan(
        {
            "strategy": "ma_crossover",
            "symbols": ["A"],
            "offline": True,
            "start": "2021-01-04",
            "params": {"slow": 30, "fast": 10},
        }
    )["series"][0]
    times = synthetic_ohlcv("A").index
    pos = times.get_loc(pd.Timestamp("2021-01-04"))
    # declared warmup plus a settle period (a year of bars), clipped to the data
    assert p["first"] == times[max(0, pos - 30 - 365)].isoformat()
    assert p["settle_needed"] == 365
    assert (p["warmup_needed"], p["warmup_available"]) == (30, pos)  # all history there is


def test_short_warmup_is_reported():
    res = api.run_backtest(
        {"strategy": "ma_crossover", "symbols": ["A"], "offline": True, "start": "2020-01-10"}
    )
    (w,) = res["bias"]["warmup"]
    assert w["short"] and w["available"] < w["needed"]


def _store(tmp_path, source, symbol, df):
    import duckdb

    d = tmp_path / "bars" / source / "1d" / symbol
    d.mkdir(parents=True)
    out = df.reset_index().assign(
        adj_close=df["close"], source=source, symbol=symbol, interval="1d"
    )
    con = duckdb.connect()
    con.register("df", out)
    con.execute(f"COPY df TO '{d / '2020.parquet'}' (FORMAT parquet)")


def test_calendars_delisting_and_membership(tmp_path, bills):
    bills(tmp_path, "2019-12-02", "2021-12-31")
    stock = synthetic_ohlcv("STK", "1d", 300)  # business days
    coin = (
        synthetic_ohlcv("CN", "1h", 300 * 24)
        .resample("1D")
        .agg({"open": "first", "high": "max", "low": "min", "close": "last", "volume": "sum"})
    )  # every day, weekends included
    gone = synthetic_ohlcv("GONE", "1d", 150)  # data stops halfway: delisted
    _store(tmp_path, "yahoo", "STK", stock)
    _store(tmp_path, "yahoo", "GONE", gone)
    _store(tmp_path, "binance", "CN", coin)
    spec = {
        "strategy": "buy_and_hold",
        "symbols": ["STK", "GONE", "binance:CN"],
        "data_dir": str(tmp_path),
        "end": str(stock.index[-1]),
        "params": {"execution": "close"},
    }
    res = api.run_backtest(spec)
    trades = pd.DataFrame(res["trades"])
    stk_entry = pd.Timestamp(trades.loc[trades.symbol == "STK", "entry_ts"].iloc[0])
    assert stk_entry.dayofweek < 5  # only traded on its own bars
    g = trades[trades.symbol == "GONE"].iloc[0]
    assert g["status"] == "Closed"
    assert pd.Timestamp(g["exit_ts"]) == gone.index[-1]  # sold at its last bar
    assert {c["ticker"]: c["ends_early"] for c in res["bias"]["coverage"]}["GONE"]
    assert res["bias"]["survivorship"]["note"]

    # Point-in-time membership: STK only a member for the second half.
    half = str(stock.index[150].date())
    res = api.run_backtest(
        spec
        | {
            "membership": {
                "STK": [[half, None]],
                "GONE": [[None, None]],
                "binance:CN": [[None, None]],
            }
        }
    )
    stk = pd.DataFrame(res["trades"]).query("symbol == 'STK'")
    assert pd.Timestamp(stk["entry_ts"].iloc[0]) >= pd.Timestamp(half)
    assert res["bias"]["survivorship"]["point_in_time_universe"]


def test_missing_data_is_an_error_unless_excluded(tmp_path, bills):
    bills(tmp_path, "2019-12-02", "2021-12-31")
    _store(tmp_path, "yahoo", "HAVE", synthetic_ohlcv("HAVE", "1d", 200))
    spec = {"strategy": "buy_and_hold", "symbols": ["HAVE", "NODATA"], "data_dir": str(tmp_path)}
    with pytest.raises(FileNotFoundError, match="NODATA"):
        api.run_backtest(spec)
    res = api.run_backtest(spec | {"missing_data": "exclude"})
    assert res["bias"]["survivorship"]["excluded_missing_data"] == ["NODATA"]
    assert [a["symbol"] for a in res["assets"]] == ["HAVE"]


def test_in_progress_bars_are_ignored(tmp_path):
    today = pd.Timestamp.now(tz="UTC").tz_localize(None).normalize()
    idx = pd.bdate_range(end=today, periods=100)
    df = synthetic_ohlcv("LIVE", "1d", 100).set_axis(idx, axis=0).rename_axis("ts")
    _store(tmp_path, "yahoo", "LIVE", df)
    p = api.plan({"strategy": "buy_and_hold", "symbols": ["LIVE"], "data_dir": str(tmp_path)})
    assert pd.Timestamp(p["series"][0]["last"]) < today  # today's bar is still forming


# ── strategies ───────────────────────────────────────────────────────────────


def test_momentum_holds_only_tradable_members():
    tickers = ["A", "B", "C", "D"]
    data = Data({t: daily(t, 600) for t in tickers}, DAY)
    data.member.loc[:, "D"] = False
    w = evaluate(MomentumRotation(top_n=2, lookback=60, skip=5), data)
    assert (w["D"] == 0).all()
    assert (w.sum(axis=1) <= 1 + 1e-9).all()
    changes = w.diff().abs().sum(axis=1) > 0
    months = w.index[changes].to_period("M")
    assert len(set(months)) == len(months)  # re-ranked at most once a month


def test_vol_target_reduces_exposure():
    base = {"strategy": "buy_and_hold", "symbols": ["A"], "offline": True}
    plain = api.run_backtest(base)
    scaled = api.run_backtest(base | {"params": {"target_vol": 0.05}})
    assert scaled["metrics"]["max_drawdown_pct"] < plain["metrics"]["max_drawdown_pct"]


# ── settle check ─────────────────────────────────────────────────────────────


class _Latch(Strategy, abstract=True):
    """Long forever once the close has been above 105: state from all history."""

    def target(self, data):
        return (data.close > 105).cummax().astype(float)


class _Above(Strategy, abstract=True):
    """Long while the close is above 100: no state beyond the current bar."""

    def target(self, data):
        return (data.close > 100).astype(float)


def _spike_data():
    idx = pd.date_range("2024-01-01", periods=100, freq="D")
    close = pd.Series(101.0, index=idx)
    close.iloc[10] = 110.0  # the only bar above 105
    bars = pd.DataFrame({"open": close, "high": close, "low": close, "close": close, "volume": 1.0})
    return Data({"A": bars}, DAY), idx


def test_settle_check_finds_state_that_needs_earlier_history():
    data, idx = _spike_data()
    run = idx[60:]
    full = evaluate(_Latch(), data)

    def cuts(i):
        return {("base", "A"): idx[i]}

    # only the warmup (from bar 50): never sees the spike, so it would start flat
    assert check_settled(_Latch(), data, full, run, cuts(50), cuts(30)) == {
        "path_dependent": True,
        "settled": False,
    }
    # half the settle period already reaches the spike: more history changes nothing
    assert check_settled(_Latch(), data, full, run, cuts(50), cuts(5)) == {
        "path_dependent": True,
        "settled": True,
    }
    stateless = evaluate(_Above(), data)
    assert check_settled(_Above(), data, stateless, run, cuts(50), cuts(30)) == {
        "path_dependent": False,
        "settled": True,
    }


def test_runs_report_the_settle_check():
    r = api.run_backtest(
        {"strategy": "ma_crossover", "symbols": ["A"], "offline": True, "start": "2021-06-01"}
    )
    assert set(r["bias"]["settle"]) == {"path_dependent", "settled"}
    assert r["bias"]["warmup"][0]["settle"] == 365
