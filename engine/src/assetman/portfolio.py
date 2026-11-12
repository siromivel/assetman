"""Portfolio construction: strategy positions + weights -> one shared-cash vbt.Portfolio.

Allocation model (sleeves):
  - each asset i has a target weight w_i (normalized to sum to 1);
  - while the strategy is long asset i, the portfolio targets w_i of its *total*
    value in that asset; while flat, that sleeve sits in cash;
  - orders are placed only when an asset's target changes (entry/exit), and, with
    `rebalance`, on the first bar of every period for each held asset, resetting
    drifted positions to their targets.
All assets share one cash pool; within a bar sells execute before buys.
"""

from __future__ import annotations

from collections.abc import Mapping

import numpy as np
import pandas as pd
import vectorbt as vbt

REBALANCE = {"weekly": "W", "monthly": "M", "quarterly": "Q", "yearly": "Y"}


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
    rebalance: str | None = None,
    init_cash: float = 10_000.0,
    fees: float = 0.001,
    freq: str = "1D",
) -> vbt.Portfolio:
    size = order_targets(position, weights, rebalance)
    return vbt.Portfolio.from_orders(
        close,
        size,
        size_type="targetpercent",
        group_by=True,
        cash_sharing=True,
        call_seq="auto",
        init_cash=init_cash,
        fees=fees,
        freq=freq,
    )


def benchmark_value(close: pd.DataFrame, weights: pd.Series, init_cash: float) -> pd.Series:
    """Buy & hold of the same weights from the first bar (no fees, no rebalancing)."""
    return (close / close.iloc[0]).mul(weights, axis=1).sum(axis=1) * init_cash
