"""Screening a grid on synthetic histories: the histories, the simulation, and the verdict."""

import json

import numpy as np
import pandas as pd
import pytest

from assetman import api, screen
from assetman.data import synthetic_ohlcv

BARS = synthetic_ohlcv("SYN", "1d", 1500)
REL, VOLUME = screen.moves(BARS)


def history(kind, seed=0, index=BARS.index):
    return screen.history(REL, VOLUME, index, kind, seed)


@pytest.mark.parametrize("kind", screen.KINDS)
def test_histories_are_plausible_bars_and_repeatable(kind):
    h = history(kind)
    assert list(h.index) == list(BARS.index)
    assert (h["high"] >= h[["open", "close"]].max(axis=1) * (1 - 1e-12)).all()
    assert (h["low"] <= h[["open", "close"]].min(axis=1) * (1 + 1e-12)).all()
    assert (h["low"] > 0).all()
    pd.testing.assert_frame_equal(h, history(kind))
    assert not np.allclose(h["close"], history(kind, seed=1)["close"])


def test_every_kind_is_as_volatile_as_the_instrument():
    real = REL[:, 3].std()
    for kind in screen.KINDS:
        vols = [np.log(history(kind, s)["close"]).diff().std() for s in range(10)]
        assert np.mean(vols) == pytest.approx(real, rel=0.05), kind


def test_the_planted_patterns_are_there_and_noise_has_none():
    def corr(kind, horizon):
        """Correlation of the last `horizon` bars' move with the next `horizon` bars'."""
        out = []
        for s in range(20):
            c = np.log(history(kind, s)["close"])
            past, ahead = c.diff(horizon), c.shift(-horizon) - c
            out.append(past.corr(ahead))
        return np.mean(out)

    assert corr("trend", 20) > 0.1
    assert corr("dip", 5) < -0.1
    assert corr("slow_dip", 20) < -0.1
    assert abs(corr("noise", 5)) < 0.05


def test_weeks_are_aggregated_as_stored_ones_are():
    pd.testing.assert_frame_equal(
        screen.aggregate(BARS, "1wk"), synthetic_ohlcv("SYN", "1wk", 300), check_freq=False
    )


@pytest.mark.parametrize(
    ("strategy", "params"),
    [
        ("ma_crossover", {"fast": 10, "slow": 30, "target_vol": 0.1}),
        ("donchian_breakout", {}),
        ("rsi_reversion", {"trend_interval": "1wk", "trend_window": 10}),
    ],
)
def test_a_cell_gets_the_numbers_a_backtest_of_that_history_would(monkeypatch, strategy, params):
    h = history("noise", seed=0)
    monkeypatch.setattr(
        api, "synthetic_ohlcv", lambda s, iv="1d", n=0: h if iv == "1d" else screen.aggregate(h, iv)
    )
    start = h.index[500]
    full = api.run_backtest(
        {"strategy": strategy, "symbols": ["X"], "offline": True, "params": params}
        | {"start": start.isoformat()}
    )
    (rec,) = screen.run_cells(
        [api.make_strategy(strategy, params)],
        BARS,
        interval="1d",
        run_from=start,
        vs_benchmark=api.vs_benchmark,
        histories={"noise": 1},
    )
    assert rec["closed_trades"] == [full["metrics"]["closed_trades"]]
    # nearly: the backtest loads a year before the start, the screen everything it has
    assert rec["noise"][0] == pytest.approx(full["metrics"]["alpha_t_vol_target"], abs=0.02)


def test_judge_names_what_failed():
    good = {"closed_trades": [30, 40, 50], "noise": [0.1] * 40, "trend": [3.0] * 11 + [0.0] * 9}
    good |= {"dip": [None] * 20, "slow_dip": [-1.0] * 20}
    ok = screen.judge(good, years=10, min_trades_per_year=2)
    assert ok["passed"] and ok["failed"] == [] and ok["trades_per_year"] == 4
    assert ok["found"] == {"trend": 0.55, "dip": 0.0, "slow_dip": 0.0}
    few = screen.judge(good | {"closed_trades": [5, 5, 5]}, 10, 2)
    assert few["failed"] == ["closes 0.50 trades a year, fewer than 2"]
    leaky = screen.judge(good | {"noise": [2.5] * 5 + [0.0] * 35}, 10, 2)
    assert leaky["failed"] == ["shows alpha in 12% of histories of pure noise"]
    blind = screen.judge(good | {"trend": [3.0] * 9 + [0.0] * 11}, 10, 2)
    assert blind["failed"] == ["finds none of the planted patterns in half of their histories"]


def combos(*pairs):
    return [{"fast": f, "slow": s} for f, s in pairs]


def test_passing_grid():
    grid = {"fast": [5, 10, 50], "slow": [50, 100]}
    everything = combos((5, 50), (5, 100), (10, 50), (10, 100), (50, 100))
    # 50/50 is rejected by the strategy: a sweep skips it, so it doesn't narrow the grid
    assert screen.passing_grid(grid, everything, combos((50, 50))) == grid
    assert screen.passing_grid(grid, everything, []) == {"fast": [5, 10], "slow": [50, 100]}
    assert screen.passing_grid(grid, combos((5, 100), (10, 100), (50, 100)), []) == {
        "fast": [5, 10, 50],
        "slow": [100],
    }
    assert screen.passing_grid(grid, combos((10, 50)), []) == {"fast": [10], "slow": [50]}
    assert screen.passing_grid(grid, [], combos((50, 50))) is None
    # 50/50 and 60/50 are skipped: that doesn't speak for 50 and 60, or against slow=100
    grid = {"fast": [5, 10, 50, 60], "slow": [50, 100]}
    good = combos((5, 50), (10, 50), (5, 100), (10, 100))
    assert screen.passing_grid(grid, good, combos((50, 50), (60, 50))) == {
        "fast": [5, 10],
        "slow": [50, 100],
    }
    assert screen.passing_grid({"fast": [5, 50], "slow": [50]}, good, combos((50, 50))) == {
        "fast": [5],
        "slow": [50],
    }


def _spec(**more):
    return {"strategy": "ma_crossover", "symbols": ["SYN"], "offline": True} | more


def test_screen_is_json_safe_and_repeatable():
    grid = {"fast": [5, 10], "slow": [30]}
    cells = [{"swept": {"fast": f, "slow": 30}, "params": {"fast": f, "slow": 30}} for f in (5, 10)]
    few = {k: 3 for k in screen.KINDS}
    spec = _spec(grid=grid, cells=cells, harmless=[], histories=few)
    res = api.screen(spec)
    json.dumps(res, allow_nan=False)
    assert res == api.screen(spec)
    assert res["passed"] + res["failed"] == 2 == len(res["cells"])
    assert res["cells"][0]["params"] == {"fast": 5, "slow": 30}
    assert res["rules"]["min_trades_per_year"] == screen.MIN_TRADES_PER_YEAR
    strict = api.screen(spec | {"min_trades_per_year": 1000})
    assert strict["passed"] == 0 and strict["passing_grid"] is None


def test_screen_refuses_what_it_cant_do():
    cells = [{"swept": {"fast": 5}, "params": {"fast": 5}}]
    spec = _spec(grid={"fast": [5]}, cells=cells)
    with pytest.raises(ValueError, match="one ticker"):
        api.screen(spec | {"symbols": ["A", "B"]})
    with pytest.raises(ValueError, match="at least 500"):
        api.screen(spec | {"start": "2023-06-01"})
