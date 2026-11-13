"""Indicator framework.

An indicator is a class: typed params declared as `Param`s (same as strategies),
a `warmup()` and a vectorized, causal `compute(data)` returning one DataFrame on
`data.index` with one column per asset. Subclasses register themselves by `name`,
so adding one makes it available everywhere indicators are chosen by name (e.g.
the `divergence` strategy's `indicators` list and its `<indicator>_<param>` params):

    class Momentum(Indicator):
        '''Close minus the close `window` bars ago.'''
        name = "mom"
        window = Param(10, min=1, doc="lookback (bars)")

        def warmup(self):
            return self.window + 1

        def compute(self, data):
            return data.close - data.close.shift(self.window)

User indicators can live in the strategy plugin directories ($ASSETMAN_STRATEGY_PATH):
any `Indicator` subclass imported there registers the same way.

Like strategy targets, `compute` must be causal: the value at bar t may depend
only on bars <= t. Every registered indicator is checked for that in the tests.
"""

from __future__ import annotations

import inspect
from typing import Any, ClassVar

import pandas as pd

from assetman.strategy import Configurable, Data, Param, declared_params, register


class Indicator(Configurable):
    """Base class; subclasses register themselves by `name`."""

    registry: ClassVar[dict[str, type[Indicator]]] = {}

    def __init_subclass__(cls, abstract: bool = False, **kwargs):
        super().__init_subclass__(**kwargs)
        if not abstract:
            register(Indicator.registry, cls, "indicator")

    # ── to override ─────────────────────────────────────────────────────────

    def warmup(self) -> int:
        """Bars of history needed before the first valid value."""
        return 0

    def compute(self, data: Data) -> pd.DataFrame:  # pragma: no cover - abstract
        raise NotImplementedError

    # ── helpers ─────────────────────────────────────────────────────────────

    def __call__(self, data: Data) -> pd.DataFrame:
        out = self.compute(data)
        if isinstance(out, pd.Series):
            out = out.to_frame(data.symbols[0])
        if not isinstance(out, pd.DataFrame) or not out.index.equals(data.index):
            raise TypeError(f"indicator {self.name} must return a DataFrame on data.index")
        return out.reindex(columns=data.symbols).astype(float)

    def __repr__(self) -> str:
        args = ", ".join(f"{k}={v!r}" for k, v in self.params.items())
        return f"{type(self).__name__}({args})"

    @classmethod
    def describe(cls) -> dict[str, Any]:
        doc = inspect.cleandoc(cls.__doc__ or "")
        return {
            "name": cls.name,
            "doc": " ".join(doc.split("\n\n")[0].split()),
            "params": [p.describe() for p in declared_params(cls).values()],
        }


def indicators() -> dict[str, type[Indicator]]:
    """Registered indicators by name (built-ins plus loaded plugins)."""
    import assetman.indicators  # noqa: F401 - registers the built-ins
    from assetman.strategies import load_plugins

    load_plugins()
    return dict(sorted(Indicator.registry.items()))


def make_indicator(name: str, **params: Any) -> Indicator:
    reg = indicators()
    if name not in reg:
        raise ValueError(f"unknown indicator {name!r}; available: {list(reg)}")
    return reg[name](**params)


def prefixed_params(prefix: str, cls: type[Indicator]) -> dict[str, Param]:
    """`cls`'s params renamed `<prefix>_<param>`, for exposing an indicator's
    settings as params of a strategy (see `Configurable.dynamic_params`)."""
    out = {}
    for k, p in declared_params(cls).items():
        doc = f"{prefix}: {p.doc}" if p.doc else prefix
        q = Param(p.default, doc=doc, min=p.min, max=p.max, choices=p.choices)
        q.name = f"{prefix}_{k}"
        out[q.name] = q
    return out
