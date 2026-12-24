import json
import math

import numpy as np
import pytest

from assetman.api import (
    code_version,
    describe_strategies,
    list_strategies,
    resolve_params,
    run_backtest,
    vs_benchmark,
)


def test_run_backtest_offline_is_json_safe():
    res = run_backtest(
        {
            "strategy": "ma_crossover",
            "symbols": ["SYN"],
            "offline": True,
            "params": {"fast": 10, "slow": 30},
        }
    )
    json.dumps(res, allow_nan=False)  # must round-trip as strict JSON
    assert set(res) == {"spec", "metrics", "stats", "equity", "assets", "trades", "bias"}
    assert math.isfinite(res["metrics"]["total_return_pct"])
    assert res["stats"][0]["name"] == "Start"  # ordered as vectorbt reports them
    assert len(res["equity"]["index"]) == len(res["equity"]["values"]) > 0
    assert len(res["equity"]["benchmark"]) == len(res["equity"]["values"])
    assert len(res["equity"]["cash"]) == len(res["equity"]["values"])
    assert res["equity"]["benchmark"][0] == res["equity"]["values"][0]
    assert res["metrics"]["trades"] == len(res["trades"])
    assert {"symbol", "entry_ts", "exit_ts", "pnl", "return"} <= set(res["trades"][0])
    assert res["spec"]["params"] == {
        "fast": 10,
        "slow": 30,
        "init_cash": 10_000.0,
        "fees": 0.001,
        "slippage": 0.0005,
        "execution": "next_open",
        "ma": "sma",
        "band": 0.02,
        "target_vol": 0.0,
        "vol_window": 20,
    }
    assert res["metrics"]["periods_per_year"] > 0
    for k in ("beta", "alpha_pct", "alpha_t"):
        assert {k, f"{k}_vol_target"} <= set(res["metrics"])
    assert len(res["equity"]["benchmark_vol_target"]) == len(res["equity"]["values"])
    closed = [t for t in res["trades"] if t["status"] == "Closed"]
    assert res["metrics"]["closed_trades"] == len(closed) > 0


def _offline(strategy, **params):
    return run_backtest(
        {"strategy": strategy, "symbols": ["SYN"], "offline": True, "start": "2021-06-01"}
        | {"params": params}
    )


@pytest.mark.parametrize("params", [{"target_vol": 0.1, "vol_window": 30}, {"target_vol": 0.15}])
def test_vol_target_benchmark_is_buy_and_hold_with_the_runs_target(params):
    held = _offline("buy_and_hold", **params)
    assert held["equity"]["benchmark_vol_target"] == held["equity"]["values"]
    m = held["metrics"]
    # against itself: all beta, no alpha, and no t-statistic made of rounding
    assert m["beta_vol_target"] == pytest.approx(1)
    assert m["alpha_pct_vol_target"] == pytest.approx(0, abs=1e-9)
    assert m["alpha_t_vol_target"] is None
    assert m["sharpe_vol_target"] == pytest.approx(m["sharpe"])
    assert m["closed_trades"] == 0 and m["trades"] == 1  # still open at the end
    # Any strategy with the same target is measured against the same curve, nearly: bars per
    # year come from the bars loaded, and strategies load different warmups.
    crossed = _offline("ma_crossover", fast=10, slow=30, **params)
    assert crossed["equity"]["benchmark_vol_target"] == pytest.approx(
        held["equity"]["values"], rel=1e-3
    )


def test_vol_target_benchmark_defaults_to_15_percent():
    plain, targeted = _offline("buy_and_hold"), _offline("buy_and_hold", target_vol=0.15)
    assert plain["equity"]["benchmark_vol_target"] == targeted["equity"]["values"]
    assert plain["equity"]["benchmark_vol_target"] != plain["equity"]["benchmark"]
    assert plain["metrics"]["alpha_t_vol_target"] is not None
    # vol_window alone sets nothing: without a target it has no effect on the run
    assert _offline("buy_and_hold", vol_window=60)["metrics"] == plain["metrics"]


def test_vol_target_benchmark_pays_the_runs_costs():
    free = _offline("buy_and_hold", fees=0.0, slippage=0.0)["equity"]["benchmark_vol_target"]
    paid = _offline("buy_and_hold", fees=0.01)["equity"]["benchmark_vol_target"]
    assert paid[-1] < free[-1]


def _series(n):
    t = np.arange(n)
    x = 0.01 * np.sin(0.7 * t) + 0.004 * np.cos(1.3 * t + 0.5)
    y = 0.0003 + 0.6 * x + 0.005 * np.sin(2.1 * t) * (1 + 0.5 * np.sin(0.05 * t))
    return y, x


@pytest.mark.parametrize(
    ("n", "beta", "alpha_pct", "alpha_t"),
    # statsmodels OLS(y, add_constant(x)).fit(cov_type="HAC", cov_kwds={"maxlags": 3 or 5,
    # "use_correction": False}); the platform's walkforward_test checks the same numbers
    [
        (40, 0.5927157374777745, 7.804177027348729, 0.8203674124882043),
        (500, 0.6016722923377951, 7.503785889308603, 32.8415787798484),
    ],
)
def test_vs_benchmark_matches_statsmodels(n, beta, alpha_pct, alpha_t):
    got = vs_benchmark(*_series(n), 252)
    assert got == pytest.approx(
        {"beta": beta, "alpha_pct": alpha_pct, "alpha_t": alpha_t}, rel=1e-9
    )


def test_vs_benchmark_needs_bars_and_a_moving_benchmark():
    y, x = _series(500)
    assert vs_benchmark(y[:29], x[:29], 252) == {"beta": None, "alpha_pct": None, "alpha_t": None}
    assert vs_benchmark(y, np.zeros(500), 252)["beta"] is None
    assert vs_benchmark(y, x, None)["alpha_pct"] is None


def test_unknown_strategy():
    assert "ma_crossover" in list_strategies()
    with pytest.raises(ValueError, match="unknown strategy"):
        run_backtest({"strategy": "nope", "offline": True})


def test_describe_strategies():
    (ma,) = [s for s in describe_strategies() if s["name"] == "ma_crossover"]
    params = {p["name"]: p for p in ma["params"]}
    assert params["fast"] == {
        "name": "fast",
        "type": "integer",
        "default": 20,
        "doc": "fast moving-average window (bars)",
        "min": 1,
    }
    assert params["fees"]["type"] == "number"
    assert params["execution"]["choices"] == ["next_open", "close"]
    assert ma["kind"] == "signal"
    assert ma["doc"]


def test_resolve_params():
    assert resolve_params("ma_crossover", {"fast": 5.0})["fast"] == 5
    with pytest.raises(ValueError, match="unknown params"):
        resolve_params("ma_crossover", {"fsat": 5})
    with pytest.raises(ValueError, match="integer"):
        resolve_params("ma_crossover", {"fast": 5.5})
    with pytest.raises(ValueError, match="one of"):
        resolve_params("ma_crossover", {"execution": "tomorrow"})


def test_code_version_is_stable():
    assert code_version() == code_version()
    assert len(code_version()) == 16
