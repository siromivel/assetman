"""Stable engine entry point.

The functions here are the single boundary other runtimes (the Clojure platform
via libpython-clj, a future HTTP/Arrow worker, a Go/Rust engine) call into. They
take plain data and return plain, JSON-safe data: no pandas/vectorbt objects
leak out.

  describe_strategies() -> [{name, kind, doc,
                             params: [{name, type, default, doc?, min?, max?, choices?}]}]
  code_version()        -> str   hash of engine + user strategy source and key library versions
  plan(spec)            -> {series: [...], canonical_params: {...}}  the exact bars a run
                           will read (for identity/ingest), the T-bill yields its cash
                           earns included, and params to rewrite before hashing it
                           (see `canonical_changes`)
  run_backtest(spec)    -> {spec, metrics, stats, equity, assets, trades, bias}
  screen(spec)          -> {passed, passing_grid, cells, years, rules}  (synthetic histories)

spec keys:
  strategy     str              registered strategy name (required)
  symbols      list[str]        tickers; 'source:TICKER' overrides `source`
  source       str              default data source (default "yahoo")
  interval     str              base bar interval (default "1d")
  start/end    str | None       ISO dates/instants, [start, end)
  weights      dict | None      ticker -> weight for signal strategies (normalized; default equal)
  rebalance    str | None       weekly | monthly | quarterly | yearly
  membership   dict | None      point-in-time universe: ticker -> [[from, to|None], ...]
                                (to exclusive); a ticker is only held while a member
  missing_data str              "error" (default) | "exclude": tickers with no stored data
  params       dict             strategy params + portfolio params (see describe_strategies)
  offline      bool             synthetic prices instead of the store
  data_dir     str | None       store root (default $ASSETMAN_DATA_DIR or ./data)
"""

from __future__ import annotations

import hashlib
import math
from dataclasses import dataclass
from functools import partial
from importlib.metadata import version
from pathlib import Path
from typing import Any

import numpy as np
import pandas as pd
import vectorbt as vbt

from assetman import cash, portfolio
from assetman import screen as screening
from assetman.data import DURATION, bar_times, load_ohlcv, synthetic_ohlcv
from assetman.strategies import load_plugins, plugin_files
from assetman.strategy import Data, Strategy, check_lookahead, check_settled, evaluate

load_plugins()

# Extra history loaded beyond a strategy's declared warmup so stateful strategies
# (held until an opposite signal) have settled by the start: about a year of bars,
# at least the warmup again, at most this many.
SETTLE_MAX_BARS = 5000


def settle_bars(interval: str, warmup: int) -> int:
    year = math.ceil(pd.Timedelta(days=365) / DURATION[interval])
    return max(warmup, min(SETTLE_MAX_BARS, year))


# Supported intervals -> nominal frequency (a fallback; stats annualize from the bars).
FREQ = {"1m": "1min", "5m": "5min", "15m": "15min", "1h": "1h", "4h": "4h", "1d": "1D", "1wk": "7D"}


def strategies() -> dict[str, type[Strategy]]:
    load_plugins()
    return dict(sorted(Strategy.registry.items()))


def list_strategies() -> list[str]:
    return list(strategies())


def describe_strategies() -> list[dict[str, Any]]:
    out = []
    for cls in strategies().values():
        d = cls.describe()
        d["params"] = d["params"] + [p.describe() for p in portfolio.PARAMS.values()]
        out.append(d)
    return out


def code_version() -> str:
    """Changes whenever engine code, user strategies or the numeric stack change:
    part of run dedup keys."""
    h = hashlib.sha256()
    pkg = Path(__file__).parent
    for p in sorted(pkg.rglob("*.py")):
        h.update(str(p.relative_to(pkg)).encode())
        h.update(p.read_bytes())
    for p in plugin_files():
        h.update(b"plugin:" + p.name.encode())
        h.update(p.read_bytes())
    for lib in ("vectorbt", "numba", "numpy", "pandas"):
        h.update(f"{lib}=={version(lib)}".encode())
    return h.hexdigest()[:16]


def make_strategy(name: str, params: dict[str, Any] | None) -> tuple[Strategy, dict[str, Any]]:
    """Instantiate a strategy and resolve portfolio params; reject unknown keys."""
    reg = strategies()
    if name not in reg:
        raise ValueError(f"unknown strategy {name!r}; available: {list(reg)}")
    params = dict(params or {})
    pf_params = {
        k: p.coerce(params.pop(k)) if k in params else p.default
        for k, p in portfolio.PARAMS.items()
    }
    return reg[name](**params), pf_params


def resolve_params(name: str, params: dict[str, Any] | None) -> dict[str, Any]:
    """All params (strategy + portfolio) with defaults filled and types coerced."""
    strat, pf_params = make_strategy(name, params)
    return strat.params | pf_params


def parse_symbol(symbol: str, default_source: str) -> tuple[str, str]:
    """'binance:BTCUSDT' -> ('binance', 'BTCUSDT'); 'SPY' -> (default_source, 'SPY')."""
    src, sep, sym = symbol.partition(":")
    return (src, sym) if sep else (default_source, symbol)


# ── planning: exactly which bars a run reads ────────────────────────────────


@dataclass
class SeriesPlan:
    alias: str  # "base" or a Strategy.series() alias
    ticker: str  # as given in the spec (may carry a source prefix)
    source: str
    symbol: str
    interval: str
    first: pd.Timestamp | None  # first bar read, warmup included
    last: pd.Timestamp | None  # last bar read
    bars: int
    warmup_needed: int
    warmup_available: int  # history before the start actually loaded (warmup + settle)
    missing: bool  # nothing stored for this series
    settle_needed: int = 0  # extra bars beyond the warmup, for stateful strategies
    warm_first: pd.Timestamp | None = None  # first bar with only the declared warmup
    half_first: pd.Timestamp | None = None  # first bar with warmup + half the settle

    def to_json(self) -> dict[str, Any]:
        return {
            "alias": self.alias,
            "ticker": self.ticker,
            "source": self.source,
            "symbol": self.symbol,
            "interval": self.interval,
            "first": self.first.isoformat() if self.first is not None else None,
            "last": self.last.isoformat() if self.last is not None else None,
            "bars": self.bars,
            "warmup_needed": self.warmup_needed,
            "warmup_available": self.warmup_available,
            "settle_needed": self.settle_needed,
            "missing": self.missing,
        }


def _ts(x: str | None) -> pd.Timestamp | None:
    if x is None:
        return None
    t = pd.Timestamp(x)
    return t.tz_convert(None) if t.tz is not None else t


def _spec_basics(spec: dict[str, Any]):
    symbols = list(spec.get("symbols") or [])
    if not symbols:
        raise ValueError("at least one symbol is required")
    if len(set(symbols)) != len(symbols):
        raise ValueError(f"duplicate symbols: {symbols}")
    interval = spec.get("interval") or "1d"
    if interval not in FREQ:
        raise ValueError(f"unknown interval {interval!r}; available: {list(FREQ)}")
    return symbols, interval


def _times(spec, source, symbol, interval) -> pd.DatetimeIndex:
    if spec.get("offline"):
        return synthetic_ohlcv(symbol, interval).index
    return bar_times(symbol, source, interval, root=spec.get("data_dir"))


def _plan(spec: dict[str, Any], strat: Strategy) -> list[SeriesPlan]:
    symbols, interval = _spec_basics(spec)
    start, end = _ts(spec.get("start")), _ts(spec.get("end"))
    default_source = spec.get("source") or "yahoo"
    warm = strat.warmup_bars()
    aliases = {"base": interval} | strat.series()
    for alias, iv in aliases.items():
        if iv not in DURATION:
            raise ValueError(f"unknown interval {iv!r} for series {alias!r}")
        if alias != "base" and DURATION[iv] < DURATION[interval]:
            raise ValueError(
                f"series {alias!r} ({iv}) must not be finer than the base interval ({interval})"
            )
    plans = []
    for ticker in symbols:
        source, symbol = parse_symbol(ticker, default_source)
        for alias, iv in aliases.items():
            times = _times(spec, source, symbol, iv)
            # extra intervals need at least the bar that closed before the run starts
            needed = warm.get(alias, 0) + (0 if alias == "base" else 1)
            settle = settle_bars(iv, needed)
            if len(times) == 0:
                plans.append(
                    SeriesPlan(alias, ticker, source, symbol, iv, None, None, 0, needed, 0, True)
                )
                continue
            before_end = times if end is None else times[times < end]
            pos = 0 if start is None else int(np.searchsorted(times, start, side="left"))
            first_i = max(0, pos - needed - settle)
            used = before_end[first_i:]
            plans.append(
                SeriesPlan(
                    alias,
                    ticker,
                    source,
                    symbol,
                    iv,
                    used[0] if len(used) else None,
                    used[-1] if len(used) else None,
                    len(used),
                    needed,
                    pos - first_i,
                    False,
                    settle,
                    times[max(0, pos - needed)] if pos - needed < len(times) else None,
                    times[max(0, pos - needed - settle // 2)]
                    if pos - needed - settle // 2 < len(times)
                    else None,
                )
            )
    return plans


def _cash_plan(spec: dict[str, Any], plans: list[SeriesPlan]) -> SeriesPlan | None:
    """The T-bill yields the run's cash earns (see assetman.cash). None on synthetic prices, or
    when no ticker has a bar in range."""
    if spec.get("offline"):
        return None
    times = _times(spec, cash.SOURCE, cash.SYMBOL, cash.INTERVAL)
    key = ("cash", cash.SYMBOL, cash.SOURCE, cash.SYMBOL, cash.INTERVAL)
    if len(times) == 0:
        return SeriesPlan(*key, None, None, 0, 0, 0, True)
    base = [p for p in plans if p.alias == "base" and p.first is not None]
    if not base:
        return None
    first, start = min(p.first for p in base), _ts(spec.get("start"))
    last = max(p.last for p in base)
    used = cash.span(times, first if start is None else min(max(first, start), last), last)
    return SeriesPlan(*key, used[0], used[-1], len(used), 0, 0, False)


def plan(spec: dict[str, Any]) -> dict[str, Any]:
    """The exact series and bar ranges a run of `spec` would read (warmup included,
    still-forming bars excluded). The platform fingerprints these ranges for run
    identity and ingests any series marked missing."""
    strat, _ = make_strategy(spec["strategy"], spec.get("params"))
    plans = _plan(spec, strat)
    bills = _cash_plan(spec, plans)
    return {
        "series": [p.to_json() for p in [*plans, *([bills] if bills else [])]],
        "canonical_params": canonical_changes(strat),
    }


def canonical_changes(strat: Strategy) -> dict[str, Any]:
    """The strategy params whose canonical value differs from the requested one
    (see `Strategy.canonical_params`): the platform applies these before hashing a
    run's identity. Empty for strategies without equivalent settings."""
    given = strat.params
    return {k: v for k, v in strat.canonical_params().items() if v != given[k]}


# ── data ────────────────────────────────────────────────────────────────────


def _load(
    spec, plans: list[SeriesPlan]
) -> tuple[dict[str, pd.DataFrame], dict[str, dict[str, pd.DataFrame]]]:
    base: dict[str, pd.DataFrame] = {}
    extra: dict[str, dict[str, pd.DataFrame]] = {}
    for p in plans:
        if p.missing or p.first is None:
            continue
        if spec.get("offline"):
            df = synthetic_ohlcv(p.symbol, p.interval)
            df = df[(df.index >= p.first) & (df.index <= p.last)]
        else:
            df = load_ohlcv(
                p.symbol, p.source, p.interval, p.first, p.last, root=spec.get("data_dir")
            )
        if p.alias == "base":
            base[p.ticker] = df
        else:
            extra.setdefault(p.alias, {})[p.ticker] = df
    return base, extra


def _membership(spec, tickers, index: pd.DatetimeIndex) -> pd.DataFrame | None:
    membership = spec.get("membership")
    if not membership:
        return None
    member = pd.DataFrame(False, index=index, columns=tickers)
    for t in tickers:
        for frm, to in membership.get(t, []):
            mask = np.ones(len(index), dtype=bool)
            if frm is not None:
                mask &= index >= _ts(frm)
            if to is not None:
                mask &= index < _ts(to)
            member.loc[mask, t] = True
    return member


# ── backtest ────────────────────────────────────────────────────────────────


def run_backtest(spec: dict[str, Any]) -> dict[str, Any]:
    """Run one backtest of a single asset or a portfolio described by `spec`."""
    strat, pp = make_strategy(spec["strategy"], spec.get("params"))
    symbols, interval = _spec_basics(spec)
    plans = _plan(spec, strat)
    bills = _cash_plan(spec, plans)

    missing = sorted({p.ticker for p in plans if p.missing})
    excluded: list[str] = []
    if missing:
        if spec.get("missing_data", "error") != "exclude":
            hint = ", ".join(f"{p.source}/{p.interval}/{p.symbol}" for p in plans if p.missing)
            raise FileNotFoundError(
                f"no stored bars for {hint}; ingest first, or set missing_data=exclude "
                "(excluded tickers are reported: dropping them can bias results)"
            )
        excluded = missing
        plans = [p for p in plans if p.ticker not in missing]
        symbols = [s for s in symbols if s not in missing]
        if not symbols:
            raise ValueError("no ticker has stored data")
    if bills and bills.missing:
        raise FileNotFoundError(
            f"no stored bars for {bills.source}/{bills.interval}/{bills.symbol} (T-bill yields, "
            "what idle cash earns); ingest first"
        )

    base_bars, extra_bars = _load(spec, plans)
    empty = [s for s in symbols if s not in base_bars or base_bars[s].empty]
    if empty:
        raise ValueError(f"no bars in the requested range for {empty}")
    durations = {p.alias: DURATION[p.interval] for p in plans}
    extra = {a: (bars, durations[a]) for a, bars in extra_bars.items()}
    index = pd.DatetimeIndex(sorted(set().union(*(b.index for b in base_bars.values()))), name="ts")
    data = Data(
        base_bars, DURATION[interval], extra, index=index, member=_membership(spec, symbols, index)
    )

    # Strategy targets on all loaded bars (warmup included), checked for lookahead.
    raw = evaluate(strat, data)
    lookahead = check_lookahead(strat, data, raw)

    if strat.kind == "signal":
        weights = portfolio.normalize_weights(symbols, spec.get("weights"))
        exposure = raw.clip(0.0, 1.0)
    else:
        if spec.get("weights"):
            raise ValueError(f"{strat.name} sets its own weights; omit weights")
        weights = pd.Series(1.0 / len(symbols), index=symbols)
        exposure = raw.clip(lower=0.0)
        exposure = exposure.div(exposure.sum(axis=1).clip(lower=1.0), axis=0)  # no leverage
    if pp["target_vol"] > 0:
        exposure = exposure * _vol_scales(base_bars, index, pp["target_vol"], pp["vol_window"])
    target = exposure.mul(weights, axis=1) if strat.kind == "signal" else exposure
    target = target.where(data.member, 0.0)

    # Simulate only the requested range; warmup bars just feed the strategy.
    start, end = _ts(spec.get("start")), _ts(spec.get("end"))
    run = np.ones(len(index), dtype=bool)
    if start is not None:
        run &= index >= start
    if end is not None:
        run &= index < end
    if run.sum() < 2:
        raise ValueError("fewer than 2 bars in the requested range")
    ri = index[run]
    settle = check_settled(
        strat,
        data,
        raw,
        ri,
        {(p.alias, p.ticker): p.warm_first for p in plans if p.warm_first is not None},
        {(p.alias, p.ticker): p.half_first for p in plans if p.half_first is not None},
    )
    close = data.close.where(data.available).loc[ri]
    available = data.available.loc[ri]
    freq = portfolio.bar_freq(ri, fallback=FREQ[interval])
    # Idle cash earns the T-bill yield, in the run and in both benchmarks; every ratio is over it.
    rf = np.zeros(len(ri))
    if bills:
        span = (bills.first, bills.last, spec.get("data_dir"))
        rate = load_ohlcv(bills.symbol, bills.source, bills.interval, *span)["close"]
        rf = cash.accrual(rate, ri)
    growth = np.cumprod(1 + rf)
    trade = partial(
        portfolio.simulate,
        close,
        target.loc[ri],
        open=data.open.loc[ri],
        available=available,
        execution=pp["execution"],
        rebalance=spec.get("rebalance"),
        band=pp["band"],
        init_cash=pp["init_cash"],
        fees=pp["fees"],
        slippage=pp["slippage"],
        freq=freq,
    )
    pf = trade(cash_growth=growth)
    # The trades and each asset's PnL are in money, so they come from a run without interest.
    traded = trade() if rf.any() else pf
    # Benchmark: buy & hold of the same weights (members only), no costs, no rebalancing.
    bench_pf = portfolio.simulate(
        close,
        pd.DataFrame(1.0, index=ri, columns=symbols)
        .mul(weights, axis=1)
        .where(data.member.loc[ri], 0.0),
        available=available,
        execution="close",
        band=1.0,
        init_cash=pp["init_cash"],
        fees=0.0,
        slippage=0.0,
        freq=freq,
        cash_growth=growth,
    )
    # Second benchmark: the same buy & hold, volatility-targeted, paying this run's costs. It's
    # what a `buy_and_hold` run with these params would do. The run's own target_vol, or a
    # standard one when it has none.
    vt = (
        (pp["target_vol"], pp["vol_window"])
        if pp["target_vol"] > 0
        else (portfolio.BENCHMARK_TARGET_VOL, portfolio.BENCHMARK_VOL_WINDOW)
    )
    vt_pf = portfolio.simulate(
        close,
        _vol_scales(base_bars, index, *vt).mul(weights, axis=1).where(data.member, 0.0).loc[ri],
        open=data.open.loc[ri],
        available=available,
        execution=pp["execution"],
        rebalance=spec.get("rebalance"),
        band=pp["band"],
        init_cash=pp["init_cash"],
        fees=pp["fees"],
        slippage=pp["slippage"],
        freq=freq,
        cash_growth=growth,
    )
    equity, benchmark, vt_equity = (p.value() * growth for p in (pf, bench_pf, vt_pf))
    # Returns over cash: priced in it, a portfolio's return is what it made beyond it.
    rets, bench_rets, vt_rets = (p.returns() for p in (pf, bench_pf, vt_pf))
    ppy = portfolio.periods_per_year(ri)
    stats = traded.stats()
    if rf.any():
        cash.restate(stats, equity, rets, pp["init_cash"], freq)
    bench_return = (benchmark.iloc[-1] / pp["init_cash"] - 1) * 100
    if "Benchmark Return [%]" in stats.index:
        stats["Benchmark Return [%]"] = bench_return

    params = strat.canonical_params() | pp
    return _to_jsonable(
        {
            "spec": spec
            | {
                "symbols": symbols,
                "params": params,
                "weights": weights.to_dict() if strat.kind == "signal" else None,
                "rebalance": spec.get("rebalance"),
            },
            "metrics": _metrics(stats)
            | {
                "benchmark_return_pct": bench_return,
                # `trades` counts a position still open at the end; this doesn't
                "closed_trades": int(traded.trades.closed.count()),
                "periods_per_year": ppy,
                # per-bar Sharpe and moments of the excess return, for probabilistic/deflated Sharpe
                "sr_period": _sr(rets),
                "skew": float(rets.skew()) if len(rets) > 2 else None,
                "kurtosis": float(rets.kurt()) + 3.0 if len(rets) > 3 else None,
                "n_obs": int(len(rets)),
            }
            | cash.metrics(pf, traded, growth, ppy)
            | vs_benchmark(rets, bench_rets, ppy)
            | {f"{k}_vol_target": v for k, v in vs_benchmark(rets, vt_rets, ppy).items()}
            | {"sharpe_vol_target": _annualized(_sr(vt_rets), ppy)},
            "stats": [{"name": k, "value": v} for k, v in stats.items()],
            "equity": {
                "index": [ts.isoformat() for ts in equity.index],
                "values": equity.tolist(),
                "benchmark": benchmark.tolist(),
                "benchmark_vol_target": vt_equity.tolist(),
                "cash": (growth * pp["init_cash"]).tolist(),
            },
            "assets": _assets(traded, close, available, target.loc[ri], weights, pp["init_cash"]),
            "trades": _trades(traded),
            "bias": _bias(spec, plans, lookahead, available, excluded, strat) | {"settle": settle},
        }
    )


def screen(spec: dict[str, Any]) -> dict[str, Any]:
    """Which settings of a grid are worth a run on real data (see assetman.screen): each is
    run on synthetic histories made from the ticker's own bars in the spec's range.

    `spec` is a backtest spec for one ticker, without `params`, plus `grid` ({param: values}),
    `cells` ([{swept, params}]: the swept values and the full params of each setting to run),
    `harmless` (swept values of combinations a sweep skips) and `min_trades_per_year`."""
    symbols, interval = _spec_basics(spec)
    if len(symbols) != 1:
        raise ValueError(
            "a screen takes one ticker: its histories are made from that ticker's bars"
        )
    if spec.get("membership"):
        raise ValueError("a screen takes a ticker, not a universe")
    min_trades = spec.get("min_trades_per_year")
    min_trades = screening.MIN_TRADES_PER_YEAR if min_trades is None else float(min_trades)
    cells = [make_strategy(spec["strategy"], c["params"]) for c in spec["cells"]]
    # every setting's warmup fits in the longest
    base = min(
        (p for strat, _ in cells for p in _plan(spec, strat) if p.alias == "base" and p.bars),
        key=lambda p: p.first,
        default=None,
    )
    if base is None:
        raise ValueError(f"no bars for {symbols[0]} in the requested range")
    bars = _load(spec, [base])[0][base.ticker].dropna(subset=["open", "high", "low", "close"])
    start = _ts(spec.get("start"))
    run_index = bars.index if start is None else bars.index[bars.index >= start]
    if len(run_index) < screening.MIN_BARS:
        raise ValueError(
            f"{len(run_index)} bars in the requested range; "
            f"a screen needs at least {screening.MIN_BARS}"
        )
    recs = screening.run_cells(
        cells,
        bars,
        interval=interval,
        run_from=run_index[0],
        vs_benchmark=vs_benchmark,
        rebalance=spec.get("rebalance"),
        histories=spec.get("histories"),
    )
    years = len(run_index) / (portfolio.periods_per_year(run_index) or 252.0)
    out = [
        {"params": c["swept"]} | screening.judge(rec, years, min_trades)
        for c, rec in zip(spec["cells"], recs, strict=True)
    ]
    passed = [c["params"] for c in out if c["passed"]]
    return _to_jsonable(
        {
            "passed": len(passed),
            "failed": len(out) - len(passed),
            "passing_grid": screening.passing_grid(
                spec["grid"], passed, list(spec.get("harmless") or [])
            ),
            "years": round(years, 2),
            "cells": out,
            "rules": {
                "min_trades_per_year": min_trades,
                "max_noise_alpha": screening.MAX_FALSE_ALARMS,
                "min_found": screening.MIN_FOUND,
                "alpha_t": screening.ALPHA_T,
            },
        }
    )


# Residual variance, as a share of the run's, below which two return series are the same one:
# rounding leaves about 1e-28, a single different fill far more.
SAME_SERIES = 1e-20


def vs_benchmark(rets, bench_rets, periods_per_year: float | None) -> dict[str, float | None]:
    """The run's per-bar returns over cash regressed on the benchmark's (buy & hold of the same
    weights): `beta`, the intercept annualized in percent (`alpha_pct`), and its
    t-statistic (`alpha_t`) with Newey-West standard errors (Bartlett kernel, lag
    floor(4 (n/100)^(2/9)), no small-sample correction, as statsmodels' HAC), so
    volatility clustering and autocorrelated returns don't inflate it. alpha_t near 0
    says the run's excess over its market exposure is noise; it isn't deflated for the
    variants tried (see the selection report). None with fewer than 30 bars or a flat
    benchmark; alpha_t is None too when the run is the benchmark (what's left is rounding).
    The platform stitches walk-forwards with the same formula."""
    none: dict[str, float | None] = {"beta": None, "alpha_pct": None, "alpha_t": None}
    y = np.asarray(rets, dtype=float)
    x = np.asarray(bench_rets, dtype=float)
    ok = np.isfinite(x) & np.isfinite(y)
    x, y = x[ok], y[ok]
    n = len(y)
    if n < 30 or not x.var() > 0:
        return none
    X = np.column_stack([np.ones(n), x])
    inv = np.linalg.inv(X.T @ X)
    b = inv @ X.T @ y
    resid = y - X @ b
    same = resid.var() <= SAME_SERIES * y.var()
    u = X * resid[:, None]
    s = u.T @ u
    lags = int(4 * (n / 100) ** (2 / 9))
    for lag in range(1, lags + 1):
        g = u[lag:].T @ u[:-lag]
        s += (1 - lag / (lags + 1)) * (g + g.T)
    var_alpha = (inv @ s @ inv)[0, 0]
    return {
        "beta": float(b[1]),
        "alpha_pct": float(b[0] * periods_per_year * 100) if periods_per_year else None,
        "alpha_t": float(b[0] / math.sqrt(var_alpha)) if var_alpha > 0 and not same else None,
    }


def _vol_scales(base_bars, index: pd.DatetimeIndex, target_vol: float, window: int) -> pd.DataFrame:
    """Each asset's volatility-targeting multiplier (portfolio.vol_scale, on its own bars), on
    the run's bars. 0 until `window` returns are known."""
    return pd.DataFrame(
        {
            s: portfolio.vol_scale(
                bars["close"], target_vol, window, portfolio.periods_per_year(bars.index)
            )
            .reindex(index)
            .ffill()
            for s, bars in base_bars.items()
        }
    ).fillna(0.0)


def _annualized(sr: float | None, periods_per_year: float | None) -> float | None:
    return sr * math.sqrt(periods_per_year) if sr is not None and periods_per_year else None


def _sr(rets: pd.Series) -> float | None:
    sd = rets.std()
    return float(rets.mean() / sd) if len(rets) > 1 and sd > 0 else None


def _bias(spec, plans, lookahead, available, excluded, strat) -> dict[str, Any]:
    run_end = available.index[-1]
    coverage = []
    for t in available.columns:
        rows = available.index[available[t].to_numpy()]
        coverage.append(
            {
                "ticker": t,
                "first": rows[0].isoformat() if len(rows) else None,
                "last": rows[-1].isoformat() if len(rows) else None,
                "bars": int(len(rows)),
                "ends_early": bool(len(rows) and rows[-1] < run_end),
            }
        )
    warmup = [
        {
            "ticker": p.ticker,
            "series": p.alias,
            "interval": p.interval,
            "needed": p.warmup_needed,
            "available": p.warmup_available,
            "settle": p.settle_needed,
            "short": p.warmup_available < p.warmup_needed,
        }
        for p in plans
    ]
    pit = bool(spec.get("membership"))
    return {
        "lookahead": {"passed": True, "checkpoints": lookahead, "strategy_kind": strat.kind},
        "warmup": warmup,
        "coverage": coverage,
        "survivorship": {
            "point_in_time_universe": pit,
            "excluded_missing_data": excluded,
            "note": None
            if pit
            else "Tickers were chosen by hand. If they were picked knowing how they turned out "
            "(e.g. today's index members or winners), results overstate what was achievable; "
            "use a point-in-time universe.",
        },
    }


def _metrics(stats: pd.Series) -> dict[str, Any]:
    """Headline numbers with stable snake_case keys (for run listings)."""
    pick = {
        "total_return_pct": "Total Return [%]",
        "benchmark_return_pct": "Benchmark Return [%]",
        "max_drawdown_pct": "Max Drawdown [%]",
        "sharpe": "Sharpe Ratio",
        "sortino": "Sortino Ratio",
        "win_rate_pct": "Win Rate [%]",
        "trades": "Total Trades",
    }
    return {k: stats.get(v) for k, v in pick.items()}


def _assets(pf, close, available, target, weights, init_cash) -> list[dict[str, Any]]:
    """Per-asset breakdown of the portfolio."""
    trades = pf.trades.records_readable
    out = []
    for sym in close.columns:
        t = trades[trades["Column"] == sym]
        pnl = float(t["PnL"].sum()) if len(t) else 0.0
        px = close[sym].dropna()
        avail = available[sym]
        out.append(
            {
                "symbol": sym,
                "weight": float(weights.get(sym, np.nan)),
                "trades": len(t),
                "pnl": pnl,
                "contribution_pct": pnl / init_cash * 100,
                "win_rate_pct": float((t["PnL"] > 0).mean() * 100) if len(t) else None,
                "exposure_pct": float((target[sym][avail] > 0).mean() * 100)
                if avail.any()
                else None,
                "buy_hold_return_pct": float((px.iloc[-1] / px.iloc[0] - 1) * 100)
                if len(px) > 1
                else None,
            }
        )
    return out


def _trades(pf: vbt.Portfolio) -> list[dict[str, Any]]:
    cols = {
        "Column": "symbol",
        "Entry Timestamp": "entry_ts",
        "Avg Entry Price": "entry_price",
        "Exit Timestamp": "exit_ts",
        "Avg Exit Price": "exit_price",
        "Size": "size",
        "PnL": "pnl",
        "Return": "return",
        "Direction": "direction",
        "Status": "status",
    }
    df = pf.trades.records_readable
    df = df[[c for c in cols if c in df.columns]].rename(columns=cols)
    return df.to_dict("records")


def _to_jsonable(x: Any) -> Any:
    if isinstance(x, dict):
        return {str(k): _to_jsonable(v) for k, v in x.items()}
    if isinstance(x, list | tuple):
        return [_to_jsonable(v) for v in x]
    if isinstance(x, np.generic):
        x = x.item()
    if isinstance(x, float):
        return None if math.isnan(x) or math.isinf(x) else x
    if isinstance(x, pd.Timestamp):
        return x.isoformat()
    if isinstance(x, pd.Timedelta):
        return str(x)
    if x is None or isinstance(x, str | int | bool):
        return x
    return str(x)
