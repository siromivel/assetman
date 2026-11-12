"""Portfolio construction: strategy positions + weights -> one shared-cash vbt.Portfolio.

Allocation model (sleeves):
  - each asset i has a target weight w_i (normalized to sum to 1);
  - while the strategy is long asset i, the portfolio targets w_i of its *total*
    value in that asset; while flat, that sleeve sits in cash;
  - orders are placed only when an asset's target changes (entry/exit), and, with
    `rebalance`, on the first bar of every period for each held asset, resetting
    drifted positions to their targets.
All assets share one cash pool; within a bar sells execute before buys.

Execution (see `simulate`):
  - "next_open" (default): a position decided on bar t's close is filled at bar t+1's
    open, so a strategy never trades at a price it used to make the decision;
  - "close": filled at the signal bar's close (optimistic; the old behavior).
  Fills pay `slippage` (fraction of price, adverse) plus `fees` (fraction of value).

Annualization: periods per year are measured from the bars themselves (bars per
calendar year over the run), so daily equities annualize with ~252 periods, daily
crypto with 365, and intraday bars with however many actually trade. Durations in
the stats are calendar time.

Trades are reported per position (entry until fully closed), so rebalancing adds
to or trims a position without counting as extra trades.
"""

from __future__ import annotations

from collections.abc import Mapping

import numpy as np
import pandas as pd
import vectorbt as vbt

REBALANCE = {"weekly": "W", "monthly": "M", "quarterly": "Q", "yearly": "Y"}
EXECUTION = ("next_open", "close")


def periods_per_year(index: pd.DatetimeIndex) -> float | None:
    """Bars per calendar year observed in `index` (None with fewer than 2 bars)."""
    if len(index) < 2:
        return None
    years = (index[-1] - index[0]) / pd.Timedelta(days=365.25)
    return (len(index) - 1) / years if years > 0 else None


def bar_freq(index: pd.DatetimeIndex, fallback: str = "1D") -> pd.Timedelta:
    """Average calendar time per bar, scaled so vectorbt's 365-day year yields
    `periods_per_year` periods (its ann_factor = year_freq / freq)."""
    ppy = periods_per_year(index)
    if not ppy:
        return pd.Timedelta(fallback)
    return (pd.Timedelta(days=365) / ppy).round("s")


def normalize_weights(columns: list[str], weights: Mapping[str, float] | None) -> pd.Series:
    """Equal weights by default; otherwise every column needs a positive weight."""
    if not weights:
        return pd.Series(1.0 / len(columns), index=columns)
    unknown = sorted(set(weights) - set(columns))
    missing = sorted(set(columns) - set(weights))
    if unknown or missing:
        raise ValueError(
            f"weights must cover exactly the symbols; unknown {unknown}, missing {missing}"
        )
    w = pd.Series({c: float(weights[c]) for c in columns})
    if (w <= 0).any() or not np.isfinite(w).all():
        raise ValueError(f"weights must be positive numbers, got {dict(w)}")
    return w / w.sum()


def rebalance_starts(index: pd.DatetimeIndex, rebalance: str | None) -> np.ndarray:
    """Bool per bar: first bar of a new period (never the very first bar)."""
    if not rebalance:
        return np.zeros(len(index), dtype=bool)
    if rebalance not in REBALANCE:
        raise ValueError(f"unknown rebalance {rebalance!r}; available: {list(REBALANCE)}")
    naive = index.tz_convert(None) if index.tz is not None else index
    period = naive.to_period(REBALANCE[rebalance]).asi8
    starts = np.r_[False, period[1:] != period[:-1]]
    return starts


def order_targets(
    position: pd.DataFrame, weights: pd.Series, rebalance: str | None = None
) -> pd.DataFrame:
    """Target percent per asset on bars where an order is due, NaN elsewhere."""
    target = position.astype(float).mul(weights, axis=1)
    changed = target.ne(target.shift())
    changed.iloc[0] = target.iloc[0] > 0
    due = changed.to_numpy() | (
        rebalance_starts(target.index, rebalance)[:, None] & (target > 0).to_numpy()
    )
    return target.where(due)


def simulate(
    close: pd.DataFrame,
    position: pd.DataFrame,
    weights: pd.Series,
    *,
    open: pd.DataFrame | None = None,  # noqa: A002 - mirrors the OHLC column name
    execution: str = "next_open",
    rebalance: str | None = None,
    init_cash: float = 10_000.0,
    fees: float = 0.001,
    slippage: float = 0.0005,
    freq: str | pd.Timedelta | None = None,
) -> vbt.Portfolio:
    if execution not in EXECUTION:
        raise ValueError(f"unknown execution {execution!r}; available: {list(EXECUTION)}")
    if execution == "next_open":
        if open is None:
            raise ValueError("next_open execution needs open prices")
        held = position.shift(1, fill_value=False).astype(bool)
        price = open
    else:
        held, price = position, close
    size = order_targets(held, weights, rebalance)
    return vbt.Portfolio.from_orders(
        close,
        size,
        size_type="targetpercent",
        price=price,
        group_by=True,
        cash_sharing=True,
        call_seq="auto",
        init_cash=init_cash,
        fees=fees,
        slippage=slippage,
        freq=freq if freq is not None else bar_freq(close.index),
        trades_type="positions",
    )


def benchmark_value(close: pd.DataFrame, weights: pd.Series, init_cash: float) -> pd.Series:
    """Buy & hold of the same weights from the first bar (no fees, no rebalancing)."""
    return (close / close.iloc[0]).mul(weights, axis=1).sum(axis=1) * init_cash
