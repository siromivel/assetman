"""Indicators: registry, reference values, causality, and multi-indicator divergence."""

import numpy as np
import pandas as pd
import pytest

from assetman import api
from assetman.data import DURATION, synthetic_ohlcv
from assetman.indicator import Indicator, indicators
from assetman.indicators import (
    CCI,
    CMF,
    MACD,
    MFI,
    OBV,
    RSI,
    Divergence,
    MACDHist,
    Momentum,
    Stochastic,
)
from assetman.strategies import DivergenceStrategy
from assetman.strategies.base import rsi
from assetman.strategy import Data, Param, Strategy, check_lookahead, evaluate

DAY = DURATION["1d"]


def data(n=400, syms=("A", "B")):
    return Data({s: synthetic_ohlcv(s, "1d", n) for s in syms}, DAY)


def bars(close, high=None, low=None, volume=None):
    close = np.asarray(close, dtype=float)
    idx = pd.bdate_range("2024-01-01", periods=len(close), name="ts")
    return pd.DataFrame(
        {
            "open": close,
            "high": close if high is None else high,
            "low": close if low is None else low,
            "close": close,
            "volume": 1.0 if volume is None else volume,
        },
        index=idx,
    )


# ── registry ────────────────────────────────────────────────────────────────


def test_builtins_are_registered():
    assert set(indicators()) >= {
        "macd", "macd_hist", "rsi", "stoch", "cci", "mom", "obv", "cmf", "mfi",
    }  # fmt: skip


def test_new_indicators_become_divergence_params():
    class TestOnlyDouble(Indicator):
        """Twice the close."""

        scale = Param(2.0, min=0.0)

        def compute(self, data):
            return data.close * self.scale

    try:
        names = {p["name"] for p in DivergenceStrategy.describe()["params"]}
        assert "test_only_double_scale" in names
        s = DivergenceStrategy(indicators="rsi, test_only_double", test_only_double_scale=3.0)
        assert s.divergence().indicators["test_only_double"].scale == 3.0
    finally:
        Indicator.registry.pop("test_only_double")
    with pytest.raises(ValueError, match="unknown params"):
        DivergenceStrategy(test_only_double_scale=3.0)


def test_divergence_strategy_validates():
    with pytest.raises(ValueError, match="unknown indicators"):
        DivergenceStrategy(indicators="rsi,nope")
    with pytest.raises(ValueError, match="exceeds"):
        DivergenceStrategy(indicators="rsi", enter_min=2)
    with pytest.raises(ValueError, match="listed twice"):
        DivergenceStrategy(indicators="rsi,rsi", enter_min=1, exit_min=1)
    with pytest.raises(ValueError, match="regular divergences, hidden"):
        DivergenceStrategy(regular=False, hidden=False)
    with pytest.raises(ValueError, match="min_gap"):
        DivergenceStrategy(min_gap=70)
    with pytest.raises(ValueError, match="fast"):
        DivergenceStrategy(macd_fast=30)


# ── reference values ────────────────────────────────────────────────────────


def test_simple_indicators_match_hand_computation():
    close = [10, 11, 10, 12, 12, 9]
    vol = [100, 200, 300, 400, 500, 600]
    d = Data({"A": bars(close, volume=vol)}, DAY)
    assert Momentum(window=2)(d)["A"].tolist()[2:] == [0, 1, 2, -3]
    # up +200, down -300, up +400, flat 0, down -600
    assert OBV()(d)["A"].tolist() == [0, 200, -100, 300, 300, -300]


def test_range_indicators_match_hand_computation():
    high = np.array([12.0, 13, 14, 13])
    low = np.array([8.0, 9, 10, 11])
    close = np.array([10.0, 12, 11, 12])
    vol = np.array([10.0, 20, 30, 40])
    d = Data({"A": bars(close, high, low, vol)}, DAY)
    # %K(3), no smoothing, at bar 2: (11 - 8) / (14 - 8)
    assert Stochastic(k=3, smooth=1)(d)["A"].iloc[2] == pytest.approx(50.0)
    # CMF(2) at bar 1: mult = [(2-2)/4, (3-1)/4] = [0, .5]; sum(mult*vol)/sum(vol) = 10/30
    assert CMF(window=2)(d)["A"].iloc[1] == pytest.approx(10 / 30)
    # MFI(2) at bar 3: tp = [10, 11.33, 11.67, 12]; bars 2,3 both up -> 100
    assert MFI(window=2)(d)["A"].iloc[3] == pytest.approx(100.0)
    tp = (high + low + close) / 3
    w = tp[1:4]
    expected = (w[-1] - w.mean()) / (0.015 * np.abs(w - w.mean()).mean())
    assert CCI(window=3)(d)["A"].iloc[3] == pytest.approx(expected)


def test_macd_and_rsi_match_their_definitions():
    d = data(n=300, syms=("A",))
    c = d.close["A"]
    ema = lambda s, n: s.ewm(span=n, adjust=False, min_periods=n).mean()  # noqa: E731
    line = ema(c, 12) - ema(c, 26)
    pd.testing.assert_series_equal(MACD()(d)["A"], line, check_names=False)
    pd.testing.assert_series_equal(MACDHist()(d)["A"], line - ema(line, 9), check_names=False)
    pd.testing.assert_frame_equal(RSI(window=14)(d), rsi(d.close, 14))


def test_bounded_indicators_stay_in_range_after_warmup():
    d = data(n=500)
    for ind, lo, hi in [
        (RSI(), 0, 100), (Stochastic(), 0, 100), (MFI(), 0, 100), (CMF(), -1, 1),
    ]:  # fmt: skip
        v = ind(d).iloc[ind.warmup() :]
        assert v.notna().all().all(), ind
        assert ((v >= lo) & (v <= hi)).all().all(), ind


def test_volume_indicators_are_nan_without_volume():
    b = bars(np.linspace(10, 20, 40), volume=0.0)
    d = Data({"A": b}, DAY)
    assert CMF()(d)["A"].isna().all()
    assert MFI()(d)["A"].isna().all()


# ── causality: every registered indicator ───────────────────────────────────


@pytest.mark.parametrize("name", sorted(indicators()))
def test_every_registered_indicator_is_causal(name):
    ind = indicators()[name]()
    d = data(n=300)
    full = ind(d)
    assert full.iloc[ind.warmup() + 5 :].notna().all().all(), "NaN after the declared warmup"
    for cut in (80, 150, 299):
        cutoff = d.index[cut]
        part = ind(d.truncate(cutoff))
        np.testing.assert_allclose(part.to_numpy(), full.loc[part.index].to_numpy(), rtol=1e-9)


# ── divergence ──────────────────────────────────────────────────────────────


class _Fixed(Indicator, abstract=True):
    """Returns a fixed series (test only)."""

    def __init__(self, label, values):
        super().__init__()
        self.name = label
        self.values = np.asarray(values, dtype=float)

    def compute(self, data):
        return pd.DataFrame({data.symbols[0]: self.values[: len(data.index)]}, index=data.index)


def _path(n, points):
    xs, ys = zip(*points, strict=True)
    return np.interp(np.arange(n), xs, ys)


N = 70
# price: lower low at 40 than at 20 (a single high in between at 30)
PRICE = _path(N, [(0, 110), (20, 90), (30, 100), (40, 85), (69, 120)])


def _div(*inds, **kw):
    kw = {"price": "close", "match_window": 3} | kw
    return Divergence(list(inds), **kw)


def test_regular_bullish_divergence_fires_when_both_swings_are_confirmed():
    # A: higher low exactly at price's lows. B: higher low two bars after price's.
    a = _Fixed("a", _path(N, [(0, 50), (20, 10), (30, 40), (40, 20), (69, 60)]))
    b = _Fixed("b", _path(N, [(0, 50), (20, 10), (30, 40), (42, 20), (69, 60)]))
    # C: lower low -> agrees with price, no divergence. D: its swing is too far away.
    c = _Fixed("c", _path(N, [(0, 50), (20, 10), (30, 40), (40, 5), (69, 60)]))
    far = _Fixed("far", _path(N, [(0, 50), (20, 10), (30, 40), (50, 20), (69, 60)]))
    d = Data({"A": bars(PRICE)}, DAY)
    res = _div(a, b, c, far).compute(d)
    ev = {k: res.events[k]["regular_bull"]["A"] for k in res.events}
    assert ev["a"].to_numpy().nonzero()[0].tolist() == [45]  # 40 + right
    assert ev["b"].to_numpy().nonzero()[0].tolist() == [47]  # matched swing at 42 + right
    assert not ev["c"].any() and not ev["far"].any()
    # running count over price swing 40's window [45, 40 + 5 + 3]
    bull = res.bull["A"]
    assert bull.iloc[44:50].tolist() == [0, 1, 1, 2, 2, 0]
    assert not res.bear["A"].any()


def test_hidden_divergence_and_toggles():
    # price higher low (90 -> 95), indicator lower low (20 -> 10): hidden bullish
    price = _path(N, [(0, 110), (20, 90), (30, 100), (40, 95), (69, 120)])
    ind = _Fixed("i", _path(N, [(0, 50), (20, 20), (30, 40), (40, 10), (69, 60)]))
    d = Data({"A": bars(price)}, DAY)
    both = _div(ind).compute(d)
    assert both.counts["hidden_bull"]["A"].iloc[45] == 1
    assert both.bull["A"].iloc[45] == 1
    regular_only = _div(ind, hidden=False).compute(d)
    assert regular_only.bull["A"].sum() == 0
    assert regular_only.counts["hidden_bull"]["A"].iloc[45] == 1  # still computed, not watched


def test_regular_bearish_divergence_on_highs():
    price = _path(N, [(0, 90), (20, 110), (30, 100), (40, 115), (69, 80)])
    ind = _Fixed("i", _path(N, [(0, 10), (20, 50), (30, 30), (40, 40), (69, 5)]))
    res = _div(ind).compute(Data({"A": bars(price)}, DAY))
    assert res.events["i"]["regular_bear"]["A"].to_numpy().nonzero()[0].tolist() == [45]
    assert res.bear["A"].iloc[45] == 1


def test_swing_gap_limits():
    a = _Fixed("a", _path(N, [(0, 50), (20, 10), (30, 40), (40, 20), (69, 60)]))
    d = Data({"A": bars(PRICE)}, DAY)
    assert _div(a, max_gap=19).compute(d).bull["A"].sum() == 0
    assert _div(a, min_gap=21, max_gap=60).compute(d).bull["A"].sum() == 0
    assert _div(a, min_gap=20, max_gap=20).compute(d).bull["A"].sum() > 0


def test_divergence_never_fires_before_confirmation():
    a = _Fixed("a", _path(N, [(0, 50), (20, 10), (30, 40), (40, 20), (69, 60)]))
    d = Data({"A": bars(PRICE)}, DAY)
    div = _div(a)
    for cut in range(41, N):
        part = div.compute(d.truncate(d.index[cut])).bull["A"]
        assert (part.sum() > 0) == (cut >= 45), cut


@pytest.mark.parametrize(
    "params",
    [
        {},
        {"price": "close", "hidden": False},
        {"regular": False, "match_window": 0, "pivot_left": 2, "pivot_right": 2},
        {"indicators": "rsi,obv,mfi", "enter_min": 1, "exit_min": 1, "match_window": 6},
    ],
)
def test_divergence_strategy_is_causal(params):
    s = DivergenceStrategy(**params)
    d = data(n=600, syms=("A", "B", "C"))
    target = evaluate(s, d)
    check_lookahead(s, d, target, checkpoints=8)


def test_divergence_strategy_trades_offline():
    r = api.run_backtest(
        {
            "strategy": "divergence",
            "symbols": ["A", "B"],
            "offline": True,
            "start": "2021-06-01",
            "params": {"enter_min": 1, "exit_min": 1},
        }
    )
    assert r["metrics"]["trades"] > 0
    assert r["bias"]["lookahead"]


def test_strategies_can_use_divergence_directly():
    class TestOnlyRsiObvDivergence(Strategy):
        """Long on bullish RSI+OBV divergence, flat on any bearish one."""

        def warmup(self):
            return self.div().warmup()

        def div(self):
            return Divergence([RSI(), OBV()])

        def target(self, data):
            res = self.div().compute(data)
            from assetman.strategies.base import position_from_signals

            return position_from_signals(res.bull >= 2, res.bear >= 1)

    try:
        d = data(n=500)
        s = TestOnlyRsiObvDivergence()
        check_lookahead(s, d, evaluate(s, d))
    finally:
        Strategy.registry.pop("test_only_rsi_obv_divergence")


# ── run identity: equivalent settings canonicalize ──────────────────────────


def test_unlisted_indicator_settings_are_canonicalized_away():
    s = DivergenceStrategy(indicators="rsi, obv", rsi_window=10, macd_fast=8, cci_window=30)
    canon = s.canonical_params()
    assert canon["indicators"] == "obv,rsi"
    assert canon["rsi_window"] == 10, "a listed indicator's settings are kept"
    assert canon["macd_fast"] == 12 and canon["cci_window"] == 20, "unlisted ones reset"
    assert api.canonical_changes(s) == {"indicators": "obv,rsi", "macd_fast": 12, "cci_window": 20}
    same = DivergenceStrategy(indicators="obv,rsi", rsi_window=10)
    assert same.canonical_params() == canon


def test_plan_reports_canonical_changes_and_runs_use_them():
    spec = {
        "strategy": "divergence",
        "symbols": ["A"],
        "offline": True,
        "start": "2021-06-01",
        "params": {"indicators": "rsi,mom", "enter_min": 1, "exit_min": 1, "cmf_window": 7},
    }
    assert api.plan(spec)["canonical_params"] == {"indicators": "mom,rsi", "cmf_window": 20}
    r = api.run_backtest(spec)
    assert r["spec"]["params"]["cmf_window"] == 20
    assert r["spec"]["params"]["indicators"] == "mom,rsi"


def test_strategies_without_equivalent_settings_report_no_changes():
    for name in api.list_strategies():
        if name != "divergence":
            assert (
                api.plan({"strategy": name, "symbols": ["A"], "offline": True})["canonical_params"]
                == {}
            ), name


def test_indicator_param_names_must_not_clash():
    class TestOnlyMin(Indicator):
        """Clashes: min + gap -> min_gap."""

        name = "min"
        gap = Param(1)

        def compute(self, data):
            return data.close

    try:
        with pytest.raises(TypeError, match="clashes"):
            DivergenceStrategy.describe()
    finally:
        Indicator.registry.pop("min")
