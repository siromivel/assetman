"""Idle cash earns the T-bill yield, and every ratio is measured over it (assetman.cash)."""

import duckdb
import numpy as np
import pandas as pd
import pytest

from assetman import api, cash, portfolio
from assetman.data import series_dir, synthetic_ohlcv

DAYS = pd.bdate_range("2020-01-01", periods=1000)  # synthetic_ohlcv's


def store(root, symbol, close, index=DAYS):
    df = pd.DataFrame({c: close for c in ("open", "high", "low", "close", "adj_close")})
    df = df.assign(ts=index, volume=1e6)
    d = series_dir("yahoo", "1d", symbol, root)
    d.mkdir(parents=True)
    duckdb.connect().from_df(df).write_parquet(str(d / "all.parquet"))


def run(root, strategy="buy_and_hold", symbols=("A",), **spec):
    return api.run_backtest(
        {"strategy": strategy, "symbols": list(symbols), "data_dir": str(root)} | spec
    )


def test_a_quoted_discount_rate_becomes_a_yield():
    # A 91-day bill at a 5% discount costs 100 - 5 * 91/360, and pays 100
    price = 100 - 5 * 91 / 360
    assert cash.bill_yield(5.0) == pytest.approx((100 / price - 1) * 365 / 91)
    assert cash.bill_yield(0.0) == 0
    assert cash.bill_yield(-0.1) < 0  # March 2020


def test_interest_is_by_calendar_time_at_the_rate_known_before():
    rate = pd.Series(
        [5.0, 5.0, 1.0], index=pd.to_datetime(["2024-01-03", "2024-01-04", "2024-01-05"])
    )
    index = pd.to_datetime(
        ["2024-01-04", "2024-01-05", "2024-01-08", "2024-01-09"]
    )  # Thu Fri Mon Tue
    five, one = cash.bill_yield(5.0) / 365, cash.bill_yield(1.0) / 365
    # Friday's rate is known after Friday: it first counts from Monday's bar on
    assert cash.accrual(rate, index) == pytest.approx([0, five, 3 * five, one])
    assert cash.accrual(rate[:0].reindex(rate.index).fillna(2.0), index)[1] > 0


def test_a_run_reads_only_the_yields_it_uses():
    times = pd.bdate_range("2020-01-01", "2024-12-31")
    first, last = pd.Timestamp("2021-06-07"), pd.Timestamp("2023-06-09")  # a Monday, a Friday
    used = cash.span(times, first, last)
    assert (used[0], used[-1]) == (pd.Timestamp("2021-06-04"), pd.Timestamp("2023-06-08"))
    # newer yields change nothing, so a stored run stays the same run
    assert cash.span(times[times <= "2023-07-01"], first, last).equals(used)
    # a few days short is fine (a first bar on the first yield's day), years aren't
    assert cash.span(times, pd.Timestamp("2019-12-27"), last)[0] == times[0]
    for a, b in ((pd.Timestamp("2015-01-01"), last), (first, pd.Timestamp("2025-06-01"))):
        with pytest.raises(ValueError, match="T-bill yields .* 2020-01-01 to 2024-12-31"):
            cash.span(times, a, b)


def test_the_plan_has_the_yields_so_they_are_part_of_a_runs_identity(tmp_path, bills):
    store(tmp_path, "A", np.linspace(100, 200, 1000))
    spec = {"strategy": "buy_and_hold", "symbols": ["A"], "data_dir": str(tmp_path)}
    (_, missing) = api.plan(spec)["series"]
    assert (missing["source"], missing["symbol"], missing["interval"]) == ("yahoo", "^IRX", "1d")
    assert missing["missing"]  # so the platform ingests it
    with pytest.raises(FileNotFoundError, match="T-bill yields"):
        run(tmp_path, missing_data="exclude")  # never quietly 0
    bills(tmp_path, "2019-12-02", "2024-12-31")
    (_, planned) = api.plan(spec | {"start": "2021-01-04", "end": "2022-01-01"})["series"]
    assert (planned["first"][:10], planned["last"][:10]) == ("2021-01-01", "2021-12-30")
    assert len(api.plan(spec | {"symbols": ["SYN"], "offline": True})["series"]) == 1


def test_money_all_in_cash_earns_the_yield_and_nothing_over_it(tmp_path, bills):
    store(tmp_path, "DOWN", np.linspace(200, 100, 1000))  # never a bullish crossover
    bills(tmp_path, "2019-12-02", "2024-12-31")
    res = run(tmp_path, "ma_crossover", ["DOWN"])
    m = res["metrics"]
    assert m["trades"] == 0 and m["invested_pct"] == 0
    years = (DAYS[-1] - DAYS[0]).days / 365
    assert m["total_return_pct"] == pytest.approx(
        ((1 + 0.05135 / 252) ** (252 * years) - 1) * 100, rel=5e-3
    )
    assert m["interest_pct"] == pytest.approx(m["total_return_pct"])
    assert (
        m["annual_return_pct"] == pytest.approx(m["risk_free_pct"]) == pytest.approx(5.27, abs=0.03)
    )
    assert m["sharpe"] is None and m["sr_period"] is None, "no excess return at all"
    assert res["equity"]["values"] == pytest.approx(res["equity"]["cash"])


def test_a_fully_invested_run_keeps_its_return_and_loses_sharpe(tmp_path, bills):
    a = synthetic_ohlcv("A")["close"].to_numpy()
    store(tmp_path, "A", a)
    bills(tmp_path, "2019-12-02", "2024-12-31", rate=0.0)
    free = run(tmp_path, params={"execution": "close", "fees": 0.0, "slippage": 0.0})
    bills(tmp_path, "2019-12-02", "2024-12-31", rate=5.0)
    res = run(tmp_path, params={"execution": "close", "fees": 0.0, "slippage": 0.0})
    m, m0 = res["metrics"], free["metrics"]
    assert m["total_return_pct"] == pytest.approx(m0["total_return_pct"])
    assert m["max_drawdown_pct"] == pytest.approx(m0["max_drawdown_pct"])
    rets = pd.Series(a).pct_change().fillna(0)
    vol = rets.std() * m["periods_per_year"] ** 0.5
    assert m0["sharpe"] - m["sharpe"] == pytest.approx(0.0513 / vol, rel=0.02)
    assert m["sharpe"] == pytest.approx(m["sr_period"] * m["periods_per_year"] ** 0.5, rel=1e-3)
    assert {s["name"]: s["value"] for s in res["stats"]}["Sharpe Ratio"] == m["sharpe"]
    assert m["beta"] == pytest.approx(1) and m["alpha_t"] is None


def test_interest_matches_an_account_kept_by_hand(tmp_path, bills):
    # Half the money waits in cash until B's first bar, then buys B
    a, b = (synthetic_ohlcv(s)["close"].to_numpy() for s in "AB")
    store(tmp_path, "A", a)
    store(tmp_path, "B", b[500:], DAYS[500:])
    bills(tmp_path, "2019-12-02", "2024-12-31")
    res = run(
        tmp_path, symbols=("A", "B"), params={"execution": "close", "fees": 0.0, "slippage": 0.0}
    )
    held, idle, other = 5000 / a[0], 5000.0, 0.0  # shares of A, cash, shares of B
    rf = np.diff(res["equity"]["cash"]) / res["equity"]["cash"][:-1]
    by_hand = [10_000.0]
    for i in range(1, 1000):
        idle *= 1 + rf[i - 1]
        if i == 500:
            buy = min(idle, (held * a[i] + idle) / 2)
            other, idle = buy / b[i], idle - buy
        by_hand.append(held * a[i] + idle + other * b[i])
    assert res["equity"]["values"] == pytest.approx(by_hand, rel=1e-9)
    assert res["metrics"]["interest_pct"] > 2
    # what the assets made and the interest are the whole return
    parts = sum(x["contribution_pct"] for x in res["assets"]) + res["metrics"]["interest_pct"]
    assert parts == pytest.approx(res["metrics"]["total_return_pct"])


def test_restated_stats_are_vectorbts_own_when_the_yield_is_nothing():
    close = synthetic_ohlcv("SYN")[["close"]]
    target = (close > close.rolling(20).mean()).astype(float)
    freq = portfolio.bar_freq(close.index)
    pf = portfolio.simulate(close, target, execution="close", freq=freq)
    want, got = pf.stats(), pf.stats()
    cash.restate(got, pf.value(), pf.returns(), pf.init_cash, freq)
    for k in want.index:
        assert got[k] == (pytest.approx(want[k]) if isinstance(want[k], float) else want[k]), k


def test_synthetic_prices_have_no_yield():
    spec = {"strategy": "ma_crossover", "symbols": ["SYN"], "offline": True}
    res = api.run_backtest(spec)
    assert res["metrics"]["risk_free_pct"] == res["metrics"]["interest_pct"] == 0
    assert set(res["equity"]["cash"]) == {10_000.0}
