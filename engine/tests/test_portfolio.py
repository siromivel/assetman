import numpy as np
import pandas as pd
import pytest

from assetman import portfolio
from assetman.api import run_backtest
from assetman.data import synthetic_prices
from assetman.strategies import MACrossover, ma_crossover
from assetman.strategy import Data


@pytest.fixture
def close():
    return synthetic_prices(n=600, symbols=["A", "B", "C"])


def _ones(close, weights):
    return pd.DataFrame(1.0, index=close.index, columns=close.columns).mul(weights, axis=1)


def test_normalize_weights():
    assert portfolio.normalize_weights(["A", "B"], None).tolist() == [0.5, 0.5]
    assert portfolio.normalize_weights(["A", "B"], {"A": 60, "B": 40}).tolist() == [0.6, 0.4]
    with pytest.raises(ValueError, match="missing"):
        portfolio.normalize_weights(["A", "B"], {"A": 1})
    with pytest.raises(ValueError, match="positive"):
        portfolio.normalize_weights(["A", "B"], {"A": 1, "B": 0})


def test_position_matches_from_signals(close):
    """Single asset: position mask + targetpercent sizing == vectorbt all-in from_signals."""
    one = close[["A"]].copy()
    bars = pd.DataFrame(
        {"open": one["A"], "high": one["A"], "low": one["A"], "close": one["A"], "volume": 1.0}
    )
    data = Data({"A": bars}, pd.Timedelta(days=1))
    pos = MACrossover(fast=10, slow=30).target(data).astype(float)
    pf_old = ma_crossover(one["A"], fast=10, slow=30)
    pf_new = portfolio.simulate(one, pos, execution="close", slippage=0.0, freq="1D", band=0.0)
    assert np.isclose(pf_old.total_return(), pf_new.total_return())
    assert pf_old.trades.count() == pf_new.trades.count()


def test_orders_only_on_changes_and_rebalances():
    idx = pd.date_range("2024-01-29", periods=6, freq="D")  # crosses into February
    pos = pd.DataFrame({"A": [1, 1, 1, 1, 0, 0], "B": [0, 1, 1, 1, 1, 1]}, index=idx) * 0.5
    plain = portfolio.order_targets(pos)
    assert plain["A"].notna().tolist() == [True, False, False, False, True, False]
    assert plain["B"].notna().tolist() == [False, True, False, False, False, False]
    monthly = portfolio.order_targets(pos, rebalance="monthly")  # 2024-02-01 is idx[3]
    assert monthly["A"].notna().tolist() == [True, False, False, True, True, False]
    assert monthly["B"].notna().tolist() == [False, True, False, True, False, False]


def test_orders_wait_for_a_tradable_bar_and_respect_the_band():
    idx = pd.date_range("2024-01-01", periods=5, freq="D")
    target = pd.DataFrame({"A": [0.0, 0.5, 0.5, 0.51, 0.7]}, index=idx)
    tradable = pd.DataFrame({"A": [True, False, True, True, True]}, index=idx)
    out = portfolio.order_targets(target, tradable, band=0.05)
    assert out["A"].tolist()[1:] == pytest.approx([np.nan, 0.5, np.nan, 0.7], nan_ok=True)


def test_static_allocation_tracks_benchmark(close):
    w = pd.Series({"A": 0.6, "B": 0.3, "C": 0.1})
    pf = portfolio.simulate(close, _ones(close, w), execution="close", fees=0.0, slippage=0.0)
    expected = (close / close.iloc[0]).mul(w, axis=1).sum(axis=1) * 10_000
    assert np.allclose(pf.value().to_numpy(), expected.to_numpy())


def test_rebalancing_holds_weights(close):
    ab = close[["A", "B"]]
    pf = portfolio.simulate(
        ab,
        _ones(ab, pd.Series({"A": 0.5, "B": 0.5})),
        rebalance="monthly",
        execution="close",
        fees=0.0,
        slippage=0.0,
    )
    alloc = pf.asset_value(group_by=False).div(pf.value(), axis=0)
    starts = portfolio.rebalance_starts(close.index, "monthly")
    assert np.allclose(alloc[starts].to_numpy(), 0.5, atol=1e-6)


def test_next_open_fills_at_the_following_open():
    idx = pd.date_range("2024-01-01", periods=5, freq="D")
    close = pd.DataFrame({"A": [10.0, 11.0, 12.0, 13.0, 14.0]}, index=idx)
    open_ = pd.DataFrame({"A": [9.0, 10.5, 11.5, 12.5, 13.5]}, index=idx)
    pos = pd.DataFrame({"A": [0.0, 1.0, 1.0, 0.0, 0.0]}, index=idx)
    pf = portfolio.simulate(close, pos, open=open_, fees=0.0, slippage=0.0)
    orders = pf.orders.records_readable
    assert orders["Timestamp"].tolist() == [idx[2], idx[4]]  # signal bar + 1
    assert orders["Price"].tolist() == [11.5, 13.5]  # at the open


def test_slippage_is_adverse():
    idx = pd.date_range("2024-01-01", periods=3, freq="D")
    close = pd.DataFrame({"A": [10.0, 10.0, 10.0]}, index=idx)
    pos = pd.DataFrame({"A": [1.0, 1.0, 0.0]}, index=idx)
    pf = portfolio.simulate(close, pos, execution="close", fees=0.0, slippage=0.01)
    buy, sell = pf.orders.records_readable["Price"].tolist()
    assert (buy, sell) == (pytest.approx(10.1), pytest.approx(9.9))


def test_annualization_follows_the_bars():
    business = pd.bdate_range("2020-01-01", "2023-12-31")
    assert portfolio.periods_per_year(business) == pytest.approx(261, abs=1)
    hourly = pd.date_range("2024-01-01", periods=24 * 400, freq="h")
    assert portfolio.periods_per_year(hourly) == pytest.approx(8766, rel=1e-3)
    assert portfolio.periods_per_year(business[:1]) is None


def test_portfolio_backtest_contract():
    res = run_backtest(
        {
            "strategy": "ma_crossover",
            "symbols": ["A", "B"],
            "offline": True,
            "weights": {"A": 3, "B": 1},
            "rebalance": "quarterly",
        }
    )
    assert res["spec"]["weights"] == {"A": 0.75, "B": 0.25}
    assert [a["symbol"] for a in res["assets"]] == ["A", "B"]
    total = sum(a["contribution_pct"] for a in res["assets"])
    assert np.isclose(total, res["metrics"]["total_return_pct"])
    assert {t["symbol"] for t in res["trades"]} == {"A", "B"}
    assert len(res["equity"]["benchmark"]) == len(res["equity"]["values"])


def test_buy_and_hold_matches_benchmark_without_costs():
    res = run_backtest(
        {
            "strategy": "buy_and_hold",
            "symbols": ["A", "B"],
            "offline": True,
            "params": {"fees": 0.0, "slippage": 0.0, "execution": "close"},
        }
    )
    m = res["metrics"]
    assert np.isclose(m["total_return_pct"], m["benchmark_return_pct"])


def test_rebalancing_counts_positions_not_partial_fills():
    res = run_backtest(
        {"strategy": "buy_and_hold", "symbols": ["A", "B"], "offline": True, "rebalance": "monthly"}
    )
    assert res["metrics"]["trades"] == 2


def test_allocation_strategies_reject_weights():
    with pytest.raises(ValueError, match="sets its own weights"):
        run_backtest(
            {
                "strategy": "momentum_rotation",
                "symbols": ["A", "B"],
                "offline": True,
                "weights": {"A": 1, "B": 1},
            }
        )
