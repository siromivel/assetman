"""What cash earns: the 3-month T-bill yield, the risk-free rate of every ratio.

A strategy that's out of the market holds cash, and cash pays interest. Each run credits its idle
cash (and its benchmarks') with the T-bill yield, and measures Sharpe, Sortino, alpha and beta on
returns in excess of it. Both halves matter: without the interest, time out of the market looks
worse than it was; without the subtraction, a bond yield looks like skill. Money that's all in
cash has an excess return of exactly 0.

The yield is Yahoo's ^IRX: the 13-week bill's discount rate, in percent, stored like any other
daily series. Runs on synthetic prices (`offline`, and screens) have no yield: cash earns 0.
"""

from __future__ import annotations

from typing import Any

import numpy as np
import pandas as pd
import vectorbt as vbt

SOURCE, SYMBOL, INTERVAL = "yahoo", "^IRX", "1d"
BILL_DAYS = 91
DAY = pd.Timedelta(days=1)
# How far the stored yields may start after a run's first bar, or end before its last. Further
# than this, the nearest yield would be a guess.
MAX_GAP = pd.Timedelta(days=30)


def span(times: pd.DatetimeIndex, first: pd.Timestamp, last: pd.Timestamp) -> pd.DatetimeIndex:
    """The stored yields a run over [first, last] reads: from the last one known at its first bar
    to the last one known at its last. Later ones aren't read, so new yields don't change a run."""
    closed = times + DAY
    lo = max(0, int(np.searchsorted(closed, first, side="right")) - 1)
    used = times[lo : max(lo + 1, int(np.searchsorted(closed, last, side="right")))]
    if used[0] - first > MAX_GAP or last - used[-1] > MAX_GAP:
        raise ValueError(
            f"T-bill yields ({SOURCE}/{INTERVAL}/{SYMBOL}, what idle cash earns) are stored from "
            f"{times[0].date()} to {times[-1].date()}, and the run covers {first.date()} to "
            f"{last.date()}; ingest {SYMBOL} for the rest"
        )
    return used


def bill_yield(discount_pct):
    """A bill's simple annual yield (365 days) from its quoted discount rate (360 days, percent)."""
    d = np.asarray(discount_pct, dtype=float) / 100
    return 365 * d / (360 - BILL_DAYS * d)


def accrual(discount_pct: pd.Series, index: pd.DatetimeIndex) -> np.ndarray:
    """The return of cash over each bar: the last yield known at the previous bar, for the calendar
    time since. 0 on the first bar, before which the run held nothing."""
    q = discount_pct.dropna()
    known = np.searchsorted(q.index + DAY, index[:-1], side="right") - 1
    rate = bill_yield(q.to_numpy())[np.maximum(known, 0)]
    return np.r_[0.0, rate * (np.diff(index) / DAY) / 365]


def restate(stats: pd.Series, equity: pd.Series, excess: pd.Series, init: float, freq) -> None:
    """vectorbt's stats of a run, with the interest and over the risk-free rate (in place).
    `equity`: in money; `excess`: the returns over cash."""
    total = (equity / equity.shift(1, fill_value=init) - 1).vbt.returns(freq=freq)
    excess = excess.vbt.returns(freq=freq)
    new = {
        "End Value": equity.iloc[-1],
        "Total Return [%]": total.total() * 100,
        "Max Drawdown [%]": -total.max_drawdown() * 100,
        "Max Drawdown Duration": vbt.Drawdowns.from_ts(
            equity, wrapper_kwargs={"freq": freq}
        ).max_duration(),
        "Calmar Ratio": total.calmar_ratio(),
        "Sharpe Ratio": excess.sharpe_ratio(),
        "Omega Ratio": excess.omega_ratio(),
        "Sortino Ratio": excess.sortino_ratio(),
    }
    for k, v in new.items():
        if k in stats.index:
            stats[k] = v


def _per_year(growth: float, bars: int, ppy: float | None) -> float | None:
    return (growth ** (ppy / bars) - 1) * 100 if ppy and growth > 0 else None


def metrics(
    pf: vbt.Portfolio, no_interest: vbt.Portfolio, growth: np.ndarray, ppy: float | None
) -> dict[str, Any]:
    """`pf`: the run, simulated with `cash_growth`; `no_interest`: the same without."""
    total = float(pf.value().iloc[-1] * growth[-1] / pf.init_cash)
    plain = float(no_interest.value().iloc[-1] / no_interest.init_cash)
    return {
        "annual_return_pct": _per_year(total, len(growth), ppy),
        "risk_free_pct": _per_year(float(growth[-1]), len(growth), ppy),
        # what the interest added to the total return; the assets' contributions are the rest
        "interest_pct": (total - plain) * 100,
        "invested_pct": float((1 - pf.cash() / pf.value()).mean() * 100),
    }
