"""Strategy framework.

A strategy is a class: typed, documented parameters declared as `Param`s, plus a
vectorized `target(data)` that turns market data into target holdings. The
framework (assetman.portfolio / assetman.api) owns everything that can bias a
backtest: data loading and warmup, calendar alignment, higher-interval
alignment, lookahead checks, sizing, fills and costs.

    class MACrossover(Strategy):
        '''Long while the fast moving average is above the slow one.'''
        name = "ma_crossover"
        fast = Param(20, min=1, doc="fast window (bars)")
        slow = Param(50, min=2, doc="slow window (bars)")

        def validate(self):
            if self.fast >= self.slow:
                raise ValueError("fast must be < slow")

        def warmup(self):
            return self.slow

        def target(self, data):
            return data.close.rolling(self.fast).mean() > data.close.rolling(self.slow).mean()

Kinds:
  "signal"      target(data) -> per-asset exposure in [0, 1] (bool ok): the share of
                that asset's sleeve to hold. Computed on each asset's own bars
                (one column at a time), so assets with different calendars never
                see each other's gaps. The portfolio applies the user's weights.
  "allocation"  target(data) -> portfolio weights per asset (rows sum to <= 1).
                Sees all assets at once on the union calendar (close is the last
                known price; `data.available` marks real bars). User weights don't
                apply.

Rules the framework enforces:
  - `target` must be causal: the value at bar t may depend only on bars <= t.
    Every run re-evaluates the strategy on truncated data and refuses results if
    any past decision changes (see `check_lookahead`).
  - Extra intervals (`series()`) are exposed through `data.at(alias)` only once
    each of their bars has closed.
  - `warmup()` bars before the requested start are loaded so indicators are
    valid on the first bar; runs report when history is too short.
"""

from __future__ import annotations

import inspect
import re
from collections.abc import Mapping
from types import SimpleNamespace
from typing import Any, ClassVar

import numpy as np
import pandas as pd

KINDS = ("signal", "allocation")
_TYPES = {bool: "boolean", int: "integer", float: "number", str: "string"}


class Param:
    """A declared strategy parameter: default (which fixes its type), bounds, choices, doc."""

    def __init__(
        self,
        default: Any,
        *,
        doc: str = "",
        min: float | None = None,  # noqa: A002 - reads naturally at the call site
        max: float | None = None,  # noqa: A002
        choices: list[Any] | None = None,
    ):
        self.default = default
        self.doc = doc
        self.min = min
        self.max = max
        self.choices = list(choices) if choices is not None else None
        self.name = ""

    def __set_name__(self, owner, name):
        self.name = name

    def __get__(self, obj, objtype=None):
        if obj is None:
            return self
        return obj.__dict__.get(self.name, self.default)

    @property
    def type(self) -> str:
        return _TYPES.get(type(self.default), "string")

    def coerce(self, v: Any) -> Any:
        d = self.default
        if isinstance(d, bool):
            if not isinstance(v, bool):
                raise ValueError(f"param {self.name} must be a boolean, got {v!r}")
        elif isinstance(d, int):
            if isinstance(v, bool) or not isinstance(v, int | float) or float(v) != int(v):
                raise ValueError(f"param {self.name} must be an integer, got {v!r}")
            v = int(v)
        elif isinstance(d, float):
            if isinstance(v, bool) or not isinstance(v, int | float):
                raise ValueError(f"param {self.name} must be a number, got {v!r}")
            v = float(v)
        elif isinstance(d, str) and not isinstance(v, str):
            raise ValueError(f"param {self.name} must be a string, got {v!r}")
        if self.choices is not None and v not in self.choices:
            raise ValueError(f"param {self.name} must be one of {self.choices}, got {v!r}")
        if self.min is not None and v < self.min:
            raise ValueError(f"param {self.name} must be >= {self.min}, got {v!r}")
        if self.max is not None and v > self.max:
            raise ValueError(f"param {self.name} must be <= {self.max}, got {v!r}")
        return v

    def describe(self) -> dict[str, Any]:
        out: dict[str, Any] = {"name": self.name, "type": self.type, "default": self.default}
        for k in ("doc", "min", "max", "choices"):
            v = getattr(self, k)
            if v not in (None, ""):
                out[k] = v
        return out


def declared_params(cls: type) -> dict[str, Param]:
    """Params declared on `cls` and its bases, base-class params first, then any
    `dynamic_params()` (params generated at lookup time, e.g. from a registry)."""
    out: dict[str, Param] = {}
    for klass in reversed(cls.__mro__):
        for k, v in vars(klass).items():
            if isinstance(v, Param):
                out[k] = v
    dynamic = getattr(cls, "dynamic_params", None)
    if dynamic is not None:
        out |= dynamic()
    return out


def _snake(name: str) -> str:
    return re.sub(r"(?<!^)(?=[A-Z])", "_", name).lower()


class Configurable:
    """Typed params from `Param` declarations: `__init__(**values)` coerces and
    bounds them, rejects unknown names, then runs `validate()`. Shared by
    strategies and indicators."""

    name: ClassVar[str] = ""

    def __init__(self, **values: Any):
        params = declared_params(type(self))
        unknown = sorted(set(values) - set(params))
        if unknown:
            raise ValueError(
                f"unknown params for {self.name}: {unknown}; accepted: {sorted(params)}"
            )
        for k, p in params.items():
            self.__dict__[k] = p.coerce(values[k]) if k in values else p.default
        self.validate()

    def validate(self) -> None:
        """Cross-parameter checks; raise ValueError."""

    @classmethod
    def dynamic_params(cls) -> dict[str, Param]:
        """Params not declared in the class body, resolved when looked up. Their
        `name` must be set; values are read like any other param (`self.<name>`)."""
        return {}

    @property
    def params(self) -> dict[str, Any]:
        return {k: getattr(self, k) for k in declared_params(type(self))}

    def canonical_params(self) -> dict[str, Any]:
        """`params` as they affect results: equivalent settings written one way, and
        params that have no effect given the others reset to their defaults. Run
        identity uses this, so requests that can only produce the same result share
        a run. Override when some params make others irrelevant."""
        return self.params


def register(registry: dict[str, type], cls: type, what: str) -> None:
    """Add `cls` under `cls.name` (defaulting to its snake_cased class name);
    re-registering the same class (e.g. a reloaded module) is fine."""
    if not cls.__dict__.get("name"):
        cls.name = _snake(cls.__name__)
    if cls.name in registry and registry[cls.name] is not cls:
        existing = registry[cls.name]
        if (existing.__module__, existing.__qualname__) != (cls.__module__, cls.__qualname__):
            raise TypeError(f"{what} name {cls.name!r} is already registered")
    registry[cls.name] = cls


class Strategy(Configurable):
    """Base class; subclasses register themselves by `name`."""

    registry: ClassVar[dict[str, type[Strategy]]] = {}
    kind: ClassVar[str] = "signal"

    def __init_subclass__(cls, abstract: bool = False, **kwargs):
        super().__init_subclass__(**kwargs)
        if abstract:
            return
        if cls.kind not in KINDS:
            raise TypeError(f"{cls.__name__}.kind must be one of {KINDS}")
        register(Strategy.registry, cls, "strategy")

    # ── to override ─────────────────────────────────────────────────────────

    def warmup(self) -> int | Mapping[str, int]:
        """Bars of history needed before the first decision: an int for the base
        interval, or {alias: bars} including "base" and any `series()` alias."""
        return 0

    def series(self) -> dict[str, str]:
        """Extra intervals this instance needs: {alias: interval}, e.g. {"trend": "1d"}."""
        return {}

    def target(self, data: Data) -> pd.DataFrame:  # pragma: no cover - abstract
        raise NotImplementedError

    # ── helpers ─────────────────────────────────────────────────────────────

    def warmup_bars(self) -> dict[str, int]:
        w = self.warmup()
        return (
            {"base": int(w)}
            if isinstance(w, int | np.integer)
            else {k: int(v) for k, v in w.items()}
        )

    @classmethod
    def describe(cls) -> dict[str, Any]:
        doc = inspect.cleandoc(cls.__doc__ or "")
        return {
            "name": cls.name,
            "kind": cls.kind,
            "doc": " ".join(doc.split("\n\n")[0].split()),
            "params": [p.describe() for p in declared_params(cls).values()],
        }


# ── data ─────────────────────────────────────────────────────────────────────

FIELDS = ("open", "high", "low", "close", "volume")


class Data:
    """Market data handed to `Strategy.target`.

    Fields are DataFrames (index = bar open time, one column per asset):
    `open high low close volume`. `close` carries the last known price forward on
    bars where an asset didn't trade; the others are NaN there.
    `available`: the asset traded on this bar. `member`: it was in the run's
    universe at this bar. `tradable` = both.

    Extra intervals (declared in `Strategy.series()`):
      `extra(alias)`        that interval's own Data (compute indicators on it)
      `align(frame, alias)` bring a frame indexed by its bars onto this data's bars,
                            exposing each bar only once it has closed
      `at(alias)`           shorthand: the extra interval's raw fields, aligned
    """

    def __init__(
        self,
        bars: Mapping[str, pd.DataFrame],
        bar_duration: pd.Timedelta,
        extra: Mapping[str, tuple[Mapping[str, pd.DataFrame], pd.Timedelta]] | None = None,
        index: pd.DatetimeIndex | None = None,
        member: pd.DataFrame | None = None,
    ):
        self._bars = dict(bars)
        self.bar_duration = bar_duration
        self._extra = dict(extra or {})
        if index is None:
            index = pd.DatetimeIndex(sorted(set().union(*(b.index for b in bars.values()))))
        self.index = index.rename("ts")
        index = self.index
        self.symbols = list(bars)
        frames = {
            f: pd.DataFrame({s: b[f] for s, b in bars.items()}, index=index, columns=self.symbols)
            for f in FIELDS
        }
        self.available = frames["close"].notna()
        self.close = frames["close"].ffill()
        self.open = frames["open"]
        self.high = frames["high"]
        self.low = frames["low"]
        self.volume = frames["volume"]
        if member is None:
            member = pd.DataFrame(True, index=index, columns=self.symbols)
        self.member = member.reindex(index=index, columns=self.symbols).fillna(False).astype(bool)

    @property
    def tradable(self) -> pd.DataFrame:
        return self.available & self.member

    @property
    def returns(self) -> pd.DataFrame:
        return self.close.pct_change(fill_method=None)

    # ── extra intervals ─────────────────────────────────────────────────────

    def extra(self, alias: str) -> Data:
        if alias not in self._extra:
            raise KeyError(f"no extra series {alias!r}; declare it in Strategy.series()")
        bars, duration = self._extra[alias]
        return Data(bars, duration)

    def align(self, frame: pd.DataFrame | pd.Series, alias: str) -> pd.DataFrame:
        """Values of `frame` (indexed by the extra interval's bar open times) as known
        at the close of each of this data's bars: the latest extra bar whose close
        time (open + duration) is at or before the base bar's close."""
        if alias not in self._extra:
            raise KeyError(f"no extra series {alias!r}; declare it in Strategy.series()")
        _, duration = self._extra[alias]
        if isinstance(frame, pd.Series):
            frame = frame.to_frame(self.symbols[0] if len(self.symbols) == 1 else frame.name)
        known_at = pd.DataFrame({"_t": self.index + self.bar_duration})
        src = frame.copy()
        src.index = src.index + duration  # when each extra bar's values become known
        src = src.sort_index()
        src.index.name = "_t"
        merged = pd.merge_asof(known_at, src.reset_index(), on="_t", direction="backward")
        out = merged.drop(columns="_t")
        out.index = self.index
        return out.reindex(columns=self.symbols)

    def at(self, alias: str) -> SimpleNamespace:
        """The extra interval's raw fields, aligned (see `align`)."""
        ex = self.extra(alias)
        return SimpleNamespace(**{f: self.align(getattr(ex, f), alias) for f in FIELDS})

    # ── views ───────────────────────────────────────────────────────────────

    def column(self, symbol: str) -> Data:
        """Single-asset view on that asset's own bars (used for signal strategies)."""
        bars = {symbol: self._bars[symbol]}
        extra = {
            a: ({symbol: b[symbol]} if symbol in b else {}, d) for a, (b, d) in self._extra.items()
        }
        own = self._bars[symbol].index
        return Data(bars, self.bar_duration, extra, member=self.member[[symbol]].reindex(own))

    def truncate(self, cutoff: pd.Timestamp) -> Data:
        """Everything known at the close of bar `cutoff`: base bars up to it and extra
        bars that had closed by then. Used by the lookahead check."""
        bars = {s: b[b.index <= cutoff] for s, b in self._bars.items()}
        known_at = cutoff + self.bar_duration
        extra = {
            a: ({s: b[b.index + d <= known_at] for s, b in bs.items()}, d)
            for a, (bs, d) in self._extra.items()
        }
        index = self.index[self.index <= cutoff]
        return Data(bars, self.bar_duration, extra, index=index, member=self.member.loc[index])

    def since(self, cuts: Mapping[tuple[str, str], pd.Timestamp]) -> Data:
        """Drop history before each series' cut, keyed (alias, ticker) with alias
        "base" for the base bars. Used by the settle check."""

        def keep(alias: str, sym: str, b: pd.DataFrame) -> pd.DataFrame:
            c = cuts.get((alias, sym))
            return b if c is None else b[b.index >= c]

        bars = {s: keep("base", s, b) for s, b in self._bars.items()}
        extra = {
            a: ({s: keep(a, s, b) for s, b in bs.items()}, d) for a, (bs, d) in self._extra.items()
        }
        base_cuts = [c for (a, _), c in cuts.items() if a == "base"]
        index = self.index[self.index >= min(base_cuts)] if base_cuts else self.index
        return Data(bars, self.bar_duration, extra, index=index, member=self.member.loc[index])


# ── lookahead check ──────────────────────────────────────────────────────────


class LookaheadError(ValueError):
    pass


def evaluate(strategy: Strategy, data: Data) -> pd.DataFrame:
    """Run `strategy` on `data` and return targets on data.index (float, NaN-free)."""
    if strategy.kind == "signal":
        cols = {}
        for sym in data.symbols:
            col = data.column(sym)
            out = strategy.target(col)
            out = _as_frame(out, col.index, [sym])[sym]
            cols[sym] = out.reindex(data.index).ffill()
        target = pd.DataFrame(cols, index=data.index)
    else:
        target = _as_frame(strategy.target(data), data.index, data.symbols)
    return target.astype(float).fillna(0.0)


def _as_frame(out, index, columns) -> pd.DataFrame:
    if isinstance(out, pd.Series):
        out = out.to_frame(columns[0]) if len(columns) == 1 else out.to_frame()
    if not isinstance(out, pd.DataFrame):
        raise TypeError("Strategy.target must return a pandas DataFrame or Series")
    if not out.index.equals(index):
        raise ValueError("Strategy.target must return a frame on data.index")
    if list(out.columns) != list(columns):
        out = out.set_axis(columns, axis=1) if out.shape[1] == len(columns) else out[columns]
    return out


def check_lookahead(
    strategy: Strategy, data: Data, full: pd.DataFrame, checkpoints: int = 4
) -> list[str]:
    """Prefix invariance: re-run on data truncated at `checkpoints` bars spread over
    the run and require identical targets up to each cutoff. Raises LookaheadError
    naming the first bar whose decision changed; returns the cutoffs checked."""
    n = len(data.index)
    if n < 3:
        return []
    picks = sorted({int(round(x)) for x in np.linspace(n * 0.3, n - 2, checkpoints)})
    checked = []
    for i in picks:
        cutoff = data.index[i]
        part = evaluate(strategy, data.truncate(cutoff))
        expected = full.loc[part.index]
        same = np.isclose(part.to_numpy(), expected.to_numpy(), rtol=1e-9, atol=1e-12)
        if not same.all():
            r, c = np.argwhere(~same)[0]
            raise LookaheadError(
                f"strategy {strategy.name} uses future data: its target for "
                f"{part.columns[c]} at {part.index[r]} changes when bars after {cutoff} "
                "are removed. Targets must depend only on bars up to their own."
            )
        checked.append(cutoff.isoformat())
    return checked


# ── settle check ─────────────────────────────────────────────────────────────


def check_settled(
    strategy: Strategy,
    data: Data,
    full: pd.DataFrame,
    run_index: pd.DatetimeIndex,
    warmup_cuts: Mapping[tuple[str, str], pd.Timestamp],
    half_cuts: Mapping[tuple[str, str], pd.Timestamp],
) -> dict[str, bool]:
    """Is the strategy's state at the run's start determined by its declared warmup?

    Stateful strategies (entries/exits with hysteresis, crossovers held until the
    opposite cross) depend on history before their indicator warmup: with only
    `warmup()` bars they start flat even when they'd be long. The engine loads a
    settle period on top; this compares decisions over the run computed with only
    the declared warmup (`path_dependent` if they differ from `full`) and with half
    the settle period (`settled` if those match `full`, i.e. more history no longer
    changes anything)."""

    def same(cuts) -> bool:
        part = evaluate(strategy, data.since(cuts)).reindex(run_index)
        exp = full.reindex(run_index)
        return bool(
            np.isclose(part.to_numpy(), exp.to_numpy(), rtol=1e-9, atol=1e-12, equal_nan=True).all()
        )

    dependent = not same(warmup_cuts)
    return {"path_dependent": dependent, "settled": same(half_cuts) if dependent else True}
