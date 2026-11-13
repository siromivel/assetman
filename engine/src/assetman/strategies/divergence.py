"""Multi-indicator divergence strategy."""

from __future__ import annotations

from typing import Any

import pandas as pd

from assetman.indicator import indicators, prefixed_params
from assetman.indicators.divergence import PRICE, Divergence
from assetman.strategies.base import position_from_signals
from assetman.strategy import Data, Param, Strategy

DEFAULT_INDICATORS = "macd,macd_hist,rsi,stoch,cci,mom,obv,cmf,mfi"


class DivergenceStrategy(Strategy):
    """Go long when at least `enter_min` indicators show a bullish divergence with
    price; go flat when at least `exit_min` show a bearish one.

    `indicators` is a comma-separated list of registered indicator names; each
    indicator's own settings are exposed as `<indicator>_<param>` (ignored when
    that indicator isn't listed). Watch regular divergences (reversals), hidden
    ones (continuations), or both.
    """

    name = "divergence"
    indicators = Param(DEFAULT_INDICATORS, doc="comma-separated indicator names")
    enter_min = Param(2, min=1, doc="enter when at least this many show bullish divergence")
    exit_min = Param(2, min=1, doc="exit when at least this many show bearish divergence")
    regular = Param(
        True, doc="watch regular divergences (price and indicator disagree on a new extreme)"
    )
    hidden = Param(
        True, doc="watch hidden divergences (indicator makes the new extreme, price doesn't)"
    )
    pivot_left = Param(5, min=1, doc="bars before a swing point it must be the extreme of")
    pivot_right = Param(5, min=1, doc="bars after a swing point before it's confirmed (signal lag)")
    min_gap = Param(5, min=1, doc="fewest bars between the two swing points compared")
    max_gap = Param(60, min=1, doc="most bars between the two swing points compared")
    match_window = Param(3, min=0, doc="bars an indicator's swing may sit from price's")
    price = Param("high_low", choices=list(PRICE), doc="price swings from bar highs/lows or closes")

    @classmethod
    def dynamic_params(cls) -> dict[str, Param]:
        out: dict[str, Param] = {}
        own = {k for k, v in vars(cls).items() if isinstance(v, Param)}
        for name, ind in indicators().items():
            for k, p in prefixed_params(name, ind).items():
                if k in out or k in own:
                    raise TypeError(
                        f"indicator {name!r} param {k!r} clashes with another divergence param"
                    )
                out[k] = p
        return out

    def canonical_params(self) -> dict[str, Any]:
        """Indicator order doesn't matter, and settings of unlisted indicators have
        no effect: sort the list and reset those settings to their defaults."""
        out = self.params
        names = self.selected()
        out["indicators"] = ",".join(sorted(names))
        for name, ind in indicators().items():
            if name not in names:
                out |= {k: p.default for k, p in prefixed_params(name, ind).items()}
        return out

    def selected(self) -> list[str]:
        return [s.strip() for s in self.indicators.split(",") if s.strip()]

    def validate(self) -> None:
        names = self.selected()
        reg = indicators()
        if not names:
            raise ValueError("list at least one indicator")
        unknown = [n for n in names if n not in reg]
        if unknown:
            raise ValueError(f"unknown indicators {unknown}; available: {sorted(reg)}")
        if len(set(names)) != len(names):
            raise ValueError("an indicator is listed twice")
        for p in ("enter_min", "exit_min"):
            if getattr(self, p) > len(names):
                raise ValueError(
                    f"{p} ({getattr(self, p)}) exceeds the {len(names)} indicators listed"
                )
        self.divergence()  # raises on bad pivot/gap/kind settings

    def divergence(self) -> Divergence:
        reg = indicators()
        inds = []
        for n in self.selected():
            own = prefixed_params(n, reg[n])
            inds.append(reg[n](**{q.name[len(n) + 1 :]: getattr(self, k) for k, q in own.items()}))
        return Divergence(
            inds,
            left=self.pivot_left,
            right=self.pivot_right,
            min_gap=self.min_gap,
            max_gap=self.max_gap,
            match_window=self.match_window,
            price=self.price,
            regular=self.regular,
            hidden=self.hidden,
        )

    def warmup(self) -> int:
        return self.divergence().warmup()

    def target(self, data: Data) -> pd.DataFrame:
        div = self.divergence().compute(data)
        return position_from_signals(div.bull >= self.enter_min, div.bear >= self.exit_min)
