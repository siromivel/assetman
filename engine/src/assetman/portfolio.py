"""Portfolio construction: strategy targets -> one shared-cash vbt.Portfolio.

Targets are portfolio weights per asset and bar (signal strategies' exposures are
multiplied by the user's normalized weights first; allocation strategies return
weights directly). All assets share one cash pool; within a bar sells execute
before buys.

Orders:
  - an asset is only traded on bars where it actually has a price (`tradable`);
    a decision made while its market is closed waits for its next bar;
  - an order is placed when an asset's target goes to/from zero or moves more
    than `band` (portfolio weight) from the last ordered target, and, with
    `rebalance`, on each asset's first tradable bar of every period while held;
  - an asset whose data ends before the run does (delisted, merged, feed ended)
    is sold at its last close: nothing is silently held at a stale price.

Execution:
  - "next_open" (default): a target decided on bar t's close is filled at the
    asset's next tradable open;
  - "close": filled at the deciding bar's close (optimistic).
  Fills pay `slippage` (fraction of price, adverse) plus `fees` (fraction of value).

Annualization uses bars per calendar year observed in the index, so daily equities
get ~252 periods, daily crypto 365, intraday whatever actually trades; durations
in stats are calendar time. Trades are whole positions (entry until fully closed).
"""

from __future__ import annotations

from collections.abc import Mapping

import numpy as np
import pandas as pd
import vectorbt as vbt
from numba import njit

from assetman.strategy import Param

REBALANCE = {"weekly": "W", "monthly": "M", "quarterly": "Q", "yearly": "Y"}
EXECUTION = ("next_open", "close")

# Portfolio-level params every strategy accepts (alongside its own).
PARAMS: dict[str, Param] = {
    "init_cash": Param(10_000.0, min=0.01, doc="starting capital"),
    "fees": Param(0.001, min=0.0, max=0.1, doc="fraction of traded value per fill"),
    "slippage": Param(0.0005, min=0.0, max=0.1, doc="adverse fraction of price per fill"),
    "execution": Param(
        "next_open",
        choices=list(EXECUTION),
        doc="next_open: fill at the next bar's open; close: at the deciding bar's close",
    ),
    "band": Param(
        0.02,
        min=0.0,
        max=1.0,
        doc="skip orders that move an asset's weight by less than this "
        "(entries and exits always trade)",
    ),
    "target_vol": Param(
        0.0,
        min=0.0,
        max=5.0,
        doc="annualized volatility target per asset, 0 = off: "
        "exposure is scaled by target/realized volatility, at most 1",
    ),
    "vol_window": Param(20, min=2, doc="bars of returns used for realized volatility"),
}
for _k, _p in PARAMS.items():
    _p.name = _k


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


def periods_per_year(index: pd.DatetimeIndex) -> float | None:
    """Bars per calendar year observed in `index` (None with fewer than 2 bars)."""
    if len(index) < 2:
        return None
    years = (index[-1] - index[0]) / pd.Timedelta(days=365.25)
    return (len(index) - 1) / years if years > 0 else None


def bar_freq(index: pd.DatetimeIndex, fallback: str | pd.Timedelta = "1D") -> pd.Timedelta:
    """Average calendar time per bar, scaled so vectorbt's 365-day year yields
    `periods_per_year` periods (its ann_factor = year_freq / freq)."""
    ppy = periods_per_year(index)
    if not ppy:
        return pd.Timedelta(fallback)
    return (pd.Timedelta(days=365) / ppy).round("s")


def rebalance_starts(index: pd.DatetimeIndex, rebalance: str | None) -> np.ndarray:
    """Bool per bar: first bar of a new period (never the very first bar)."""
    if not rebalance:
        return np.zeros(len(index), dtype=bool)
    if rebalance not in REBALANCE:
        raise ValueError(f"unknown rebalance {rebalance!r}; available: {list(REBALANCE)}")
    naive = index.tz_convert(None) if index.tz is not None else index
    period = naive.to_period(REBALANCE[rebalance]).asi8
    return np.r_[False, period[1:] != period[:-1]]


@njit(cache=True)
def _order_targets_nb(target, tradable, starts, band):  # pragma: no cover - numba
    n, m = target.shape
    out = np.full((n, m), np.nan)
    for j in range(m):
        last = 0.0
        pending_rebalance = False
        for i in range(n):
            if starts[i]:
                pending_rebalance = True
            if not tradable[i, j]:
                continue
            t = target[i, j]
            due = ((t == 0.0) != (last == 0.0)) or abs(t - last) > band
            if pending_rebalance and t > 0.0:
                due = True
            if due:
                out[i, j] = t
                last = t
            pending_rebalance = False
    return out


def order_targets(
    target: pd.DataFrame,
    tradable: pd.DataFrame | None = None,
    rebalance: str | None = None,
    band: float = 0.0,
) -> pd.DataFrame:
    """Target percent per asset on bars where an order is due, NaN elsewhere."""
    if tradable is None:
        tradable = pd.DataFrame(True, index=target.index, columns=target.columns)
    out = _order_targets_nb(
        target.to_numpy(dtype=float),
        tradable.to_numpy(dtype=bool),
        rebalance_starts(target.index, rebalance),
        float(band),
    )
    return pd.DataFrame(out, index=target.index, columns=target.columns)


def simulate(
    close: pd.DataFrame,
    target: pd.DataFrame,
    *,
    open: pd.DataFrame | None = None,  # noqa: A002 - mirrors the OHLC column name
    available: pd.DataFrame | None = None,
    execution: str = "next_open",
    rebalance: str | None = None,
    band: float = 0.0,
    init_cash: float = 10_000.0,
    fees: float = 0.001,
    slippage: float = 0.0005,
    freq: str | pd.Timedelta | None = None,
    cash_growth: np.ndarray | None = None,
) -> vbt.Portfolio:
    """`close`: raw closes (NaN where an asset didn't trade); `target`: portfolio
    weights decided at each bar's close; `available`: bars with real data
    (defaults to close.notna()). With `cash_growth` (what 1 left in cash has become by each
    bar), idle cash earns it: everything is priced in units of that account, where cash earns
    0, which is how vectorbt keeps it. Orders are shares of the portfolio's value and costs are
    shares of the order, so nothing else changes. The portfolio's value times `cash_growth` is
    money again, and its returns are the returns over cash."""
    if execution not in EXECUTION:
        raise ValueError(f"unknown execution {execution!r}; available: {list(EXECUTION)}")

    def like_close(df):
        return df.reindex(index=close.index, columns=close.columns).set_axis(close.index, axis=0)

    target = like_close(target).fillna(0.0)
    open = like_close(open) if open is not None else None  # noqa: A001
    available = (
        close.notna() if available is None else like_close(available).fillna(False).astype(bool)
    )
    if execution == "next_open":
        if open is None:
            raise ValueError("next_open execution needs open prices")
        target = target.shift(1, fill_value=0.0)
        price = open.where(available)
    else:
        price = close.where(available)
    price = price.copy()
    target = target.copy()
    tradable = available & price.notna()

    # Data ends before the run does (delisted, merged, feed stopped): exit at the
    # last close rather than holding at a stale price.
    for sym in close.columns:
        rows = np.flatnonzero(available[sym].to_numpy())
        if len(rows) and rows[-1] < len(close.index) - 1:
            lb = close.index[rows[-1]]
            target.loc[lb, sym] = 0.0
            price.loc[lb, sym] = close.loc[lb, sym]
            tradable.loc[lb, sym] = True

    size = order_targets(target, tradable, rebalance, band)
    # Valuation uses the last known price. Before an asset's first bar it isn't held,
    # so any finite placeholder works (bfill keeps vectorbt's arithmetic NaN-free).
    val_close = close.ffill().bfill()
    price = price.fillna(val_close)
    if cash_growth is not None:
        val_close, price = val_close.div(cash_growth, axis=0), price.div(cash_growth, axis=0)
    return vbt.Portfolio.from_orders(
        val_close,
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


# The volatility target of the benchmark for runs that don't set `target_vol` themselves.
BENCHMARK_TARGET_VOL = 0.15
BENCHMARK_VOL_WINDOW = 20


def vol_scale(close: pd.Series, target_vol: float, window: int, ppy: float | None) -> pd.Series:
    """Exposure multiplier min(1, target_vol / realized vol), realized from the
    trailing `window` returns up to and including each bar (causal)."""
    rets = close.pct_change(fill_method=None)
    realized = rets.rolling(window).std() * np.sqrt(ppy or 252.0)
    scale = (target_vol / realized).clip(upper=1.0)
    return scale.replace([np.inf, -np.inf], np.nan).fillna(0.0)
