"""Screen a parameter grid on synthetic histories, before it runs on real data.

A run on real data is a trial: every one raises the bar (the deflated Sharpe) for all the
others. A screen isn't, so it can drop settings that could never show an edge first. It says
which settings are worth a trial, never that one has an edge.

The histories are made from the instrument's own bars in the requested range (never the
lockbox: the platform clips the range):

  noise     the bars' moves in random order, in blocks of BLOCK bars, each bar turned upside
            down or not at random around the average drift: real move sizes, gaps and calm and
            wild spells, but no direction left to predict. (Without the coin flips, blocks keep
            real momentum: 5/50 crossovers on BTC showed alpha in 15% of such histories.)
  trend     noise plus a drift that switches between up and down every 120 bars on average.
  dip       noise plus a temporary mispricing that halves every 5 bars.
  slow_dip  the same, larger, halving every 20 bars.

The planted patterns are scaled to the instrument's volatility, and the moves are shrunk to
make room, so every kind is equally volatile. The patterns are strong, and their strengths are
fixed. They were set on SPY (2026-12-23) so that a textbook strategy for each finds it in most
histories: moving-average crossovers and Donchian breakouts the trend, a 5-bar RSI the dip, a
14-bar RSI the slow dip. Don't tune them until a strategy passes: that's what a screen is for.

A setting passes when
  - on noise it closes at least `min_trades_per_year` trades a year (the median history): with
    fewer, real data can't tell its skill from luck;
  - on noise it rarely shows alpha over volatility-targeted buy & hold (alpha_t at 2 or above
    in at most MAX_FALSE_ALARMS of the histories): more often is a bug or a leak, not skill;
  - it shows that alpha in at least MIN_FOUND of the histories of one planted pattern: a
    strategy that misses a strong pattern it was handed won't find a weak one.
"""

from __future__ import annotations

import itertools
from collections.abc import Callable
from typing import Any

import numpy as np
import pandas as pd

from assetman import portfolio
from assetman.data import DURATION
from assetman.strategy import Data, Strategy, evaluate

BLOCK = 20
NOISE_HISTORIES = 40
PLANTED_HISTORIES = 20
TREND = {"bars": 120, "drift": 0.15}  # drift per bar
DIPS = {"dip": {"half_life": 5, "size": 1.5}, "slow_dip": {"half_life": 20, "size": 3.5}}
# drift and size are in standard deviations of the instrument's bar returns
PLANTED = ("trend", *DIPS)
KINDS = ("noise", *PLANTED)

MIN_TRADES_PER_YEAR = 2.0
ALPHA_T = 2.0
MAX_FALSE_ALARMS = 0.1
MIN_FOUND = 0.5
MIN_BARS = 500

_PRICES = ["open", "high", "low", "close"]


# ── histories ───────────────────────────────────────────────────────────────


def moves(bars: pd.DataFrame) -> tuple[np.ndarray, np.ndarray]:
    """Each bar's log open, high, low and close relative to the previous close, and its volume."""
    b = bars.dropna(subset=_PRICES)
    prices = b[_PRICES].to_numpy(dtype=float)
    return np.log(prices[1:] / prices[:-1, 3:4]), b["volume"].to_numpy(dtype=float)[1:]


def _planted(kind: str, n: int, rng: np.random.Generator) -> np.ndarray:
    """The pattern's move per bar, in standard deviations of the instrument's returns."""
    if kind == "trend":
        switches = np.cumsum(rng.random(n) < 1 / TREND["bars"]) + rng.integers(2)
        return np.where(switches % 2 == 0, 1.0, -1.0) * TREND["drift"]
    if kind in DIPS:
        phi = 0.5 ** (1 / DIPS[kind]["half_life"])
        x = np.empty(n + 1)
        x[0] = rng.normal()
        shocks = rng.normal(size=n) * np.sqrt(1 - phi**2)
        for i in range(n):
            x[i + 1] = phi * x[i] + shocks[i]
        return np.diff(x) * DIPS[kind]["size"]
    return np.zeros(n)


def history(
    rel: np.ndarray, volume: np.ndarray, index: pd.DatetimeIndex, kind: str, seed: int
) -> pd.DataFrame:
    """One synthetic history of `kind` on `index`, from an instrument's `moves`. The same
    arguments always give the same history."""
    n, m = len(index), len(rel)
    rng = np.random.default_rng([seed, KINDS.index(kind)])
    starts = rng.integers(0, m, n // BLOCK + 1)
    pick = ((starts[:, None] + np.arange(BLOCK)) % m).ravel()[:n]
    drift = rel[:, 3].mean()
    r = rel[pick].copy()
    flip = rng.random(n) < 0.5
    r[flip] = -r[flip][:, [0, 2, 1, 3]]  # upside down, the low becomes the high
    planted = _planted(kind, n, rng)
    r *= np.sqrt(max(0.0, 1 - planted.var()))
    # a flipped bar's drift points down, so the flips cancel it on average: put it back
    planted = planted * rel[:, 3].std() + drift
    # The planted move happens between the open and the close; high and low stretch to hold it.
    r[:, 1] += np.maximum(planted, 0)
    r[:, 2] += np.minimum(planted, 0)
    r[:, 3] += planted
    before = np.r_[0.0, np.cumsum(r[:, 3])[:-1]]
    out = pd.DataFrame(100 * np.exp(r + before[:, None]), index=index, columns=_PRICES)
    out["volume"] = volume[pick]
    return out


def aggregate(bars: pd.DataFrame, interval: str) -> pd.DataFrame:
    """`bars` as bars of a longer interval, keyed by their start (weeks by their Monday)."""
    key = (
        bars.index.to_period("W-SUN").start_time
        if interval == "1wk"
        else bars.index.floor(DURATION[interval])
    )
    return (
        bars.groupby(key)
        .agg({"open": "first", "high": "max", "low": "min", "close": "last", "volume": "sum"})
        .rename_axis("ts")
    )


# ── running the settings ────────────────────────────────────────────────────


def _simulate(bars, exposure, run_from, pp, rebalance, freq):
    """Per-bar returns and the portfolio, simulated as run_backtest does for one ticker."""
    close = bars["close"].to_frame("x").loc[run_from:]
    pf = portfolio.simulate(
        close,
        exposure.to_frame("x").loc[run_from:],
        open=bars["open"].to_frame("x").loc[run_from:],
        execution=pp["execution"],
        rebalance=rebalance,
        band=pp["band"],
        init_cash=pp["init_cash"],
        fees=pp["fees"],
        slippage=pp["slippage"],
        freq=freq,
    )
    value = np.r_[pp["init_cash"], pf.value().to_numpy(dtype=float)]
    return value[1:] / value[:-1] - 1, pf


def run_cells(
    cells: list[tuple[Strategy, dict[str, Any]]],
    bars: pd.DataFrame,
    *,
    interval: str,
    run_from: pd.Timestamp,
    vs_benchmark: Callable,
    rebalance: str | None = None,
    histories: dict[str, int] | None = None,
) -> list[dict[str, list]]:
    """For each setting (strategy, portfolio params), over every history: its alpha_t against
    volatility-targeted buy & hold by kind of history, and on noise its closed trades."""
    histories = histories or {
        k: NOISE_HISTORIES if k == "noise" else PLANTED_HISTORIES for k in KINDS
    }
    rel, volume = moves(bars)
    index = bars.index
    run_index = index[index >= run_from]
    ppy, ppy_all = portfolio.periods_per_year(run_index), portfolio.periods_per_year(index)
    freq = portfolio.bar_freq(run_index)
    held = pd.Series(1.0, index=index)
    out: list[dict[str, list]] = [{"closed_trades": []} | {k: [] for k in KINDS} for _ in cells]
    for kind, count in histories.items():
        for seed in range(count):
            h = history(rel, volume, index, kind, seed)
            exposures: dict[str, pd.Series] = {}  # settings often differ in portfolio params only
            benchmarks: dict[str, np.ndarray] = {}
            for (strat, pp), rec in zip(cells, out, strict=True):
                key = repr(sorted(strat.canonical_params().items()))
                if key not in exposures:
                    extra = {
                        alias: ({"x": aggregate(h, iv)}, DURATION[iv])
                        for alias, iv in strat.series().items()
                    }
                    data = Data({"x": h}, DURATION[interval], extra, index=index, member=None)
                    exposures[key] = evaluate(strat, data)["x"].clip(0.0, 1.0)
                exposure = exposures[key]
                own = pp["target_vol"] > 0
                target = (
                    (pp["target_vol"], pp["vol_window"])
                    if own
                    else (portfolio.BENCHMARK_TARGET_VOL, portfolio.BENCHMARK_VOL_WINDOW)
                )
                scale = portfolio.vol_scale(h["close"], *target, ppy_all)
                rets, pf = _simulate(
                    h, exposure * scale if own else exposure, run_from, pp, rebalance, freq
                )
                bkey = repr((target, sorted(pp.items())))
                if bkey not in benchmarks:
                    benchmarks[bkey], _ = _simulate(h, held * scale, run_from, pp, rebalance, freq)
                rec[kind].append(vs_benchmark(rets, benchmarks[bkey], ppy)["alpha_t"])
                if kind == "noise":
                    rec["closed_trades"].append(int(pf.trades.closed.count()))
    return out


# ── the verdict ─────────────────────────────────────────────────────────────


def _share(alpha_ts: list[float | None]) -> float:
    """The share of histories with alpha. None (the run was the benchmark) isn't alpha."""
    return float(np.mean([t is not None and t >= ALPHA_T for t in alpha_ts]))


def judge(rec: dict[str, list], years: float, min_trades_per_year: float) -> dict[str, Any]:
    """One setting's numbers, whether it passed, and why not."""
    trades = float(np.median(rec["closed_trades"])) / years
    noise = _share(rec["noise"])
    found = {k: _share(rec[k]) for k in PLANTED}
    failed = []
    if trades < min_trades_per_year:
        failed.append(f"closes {trades:.2f} trades a year, fewer than {min_trades_per_year:g}")
    if noise > MAX_FALSE_ALARMS:
        failed.append(f"shows alpha in {noise:.0%} of histories of pure noise")
    if max(found.values()) < MIN_FOUND:
        failed.append("finds none of the planted patterns in half of their histories")
    return {
        "trades_per_year": round(trades, 2),
        "noise_alpha": noise,
        "found": found,
        "passed": not failed,
        "failed": failed,
    }


def passing_grid(
    grid: dict[str, list], passed: list[dict[str, Any]], harmless: list[dict[str, Any]]
) -> dict[str, list] | None:
    """A grid inside `grid` that runs only settings that passed: while one that didn't is left,
    the value with the smallest share of passing ones is dropped (on a tie, from the param with
    the most values left). None if no such grid has a passing setting. `harmless`: ones a sweep
    skips, so they cost no trial, and don't count for or against a value."""

    def key(p):
        return tuple(p[k] for k in grid)

    good = {key(p) for p in passed}
    fine = good | {key(p) for p in harmless}
    skipped = fine - good
    left = {k: list(v) for k, v in grid.items()}
    while all(left.values()):
        combos = list(itertools.product(*left.values()))
        shares = []
        for i, values in enumerate(left.values()):
            for j, v in enumerate(values):
                runs = [c in good for c in combos if c[i] == v and c not in skipped]
                shares.append((np.mean(runs) if runs else 0.0, -len(values), i, j))
        share, _, i, j = min(shares)
        # a value no passing setting uses goes too, even if a sweep would skip all of its settings
        if share > 0 and all(c in fine for c in combos):
            return left
        del left[list(left)[i]][j]
    return None
