"""Divergence between price and any number of indicators.

A divergence compares two consecutive swing points of price with the matching
swing points of an indicator:

  regular_bull  price lower low,   indicator higher low   (downtrend losing steam)
  hidden_bull   price higher low,  indicator lower low    (uptrend continuation)
  regular_bear  price higher high, indicator lower high   (uptrend losing steam)
  hidden_bear   price lower high,  indicator higher high  (downtrend continuation)

Swing points ("pivots") are found separately on price and on each indicator: a
pivot low at bar p is the lowest value of the `left` bars before it and strictly
lower than the `right` bars after it (highs likewise). It is only *known* at bar
p + right, and nothing here uses it earlier.

Each price pivot is matched to one of the indicator's own pivots of the same type
within `match_window` bars: the nearest one at or before the price pivot, else the
first one after it. Both rules are settled as soon as the pivots involved are
confirmed, so the result is causal. A divergence fires on the bar both the price
pivot and its matched indicator pivot are confirmed; indicators without a matching
pivot don't diverge.

Because indicators confirm on different bars, the per-bar counts (`bull`, `bear`)
are running totals for the latest price pivot: from its confirmation until its
match window has passed (or the next price pivot of that type is confirmed), the
number of indicators that have diverged at it so far; 0 otherwise. So
`result.bull >= k` reads "at least k indicators agree on a bullish divergence".
What to do about it (entries, exits, sizing) is up to the strategy.
"""

from __future__ import annotations

from collections.abc import Iterable, Mapping
from dataclasses import dataclass, field

import numpy as np
import pandas as pd

from assetman.indicator import Indicator
from assetman.strategy import Data

KINDS = ("regular_bull", "hidden_bull", "regular_bear", "hidden_bear")
BULL = ("regular_bull", "hidden_bull")
BEAR = ("regular_bear", "hidden_bear")
PRICE = ("high_low", "close")


@dataclass
class DivergenceResult:
    """Output of `Divergence.compute`; every frame is on data.index x data.symbols.

    events[indicator][kind]  bool: that indicator's divergence of that kind fired on this bar
    counts[kind]             int: running count of indicators diverging (see module doc)
    bull / bear              int: the same over the watched bullish / bearish kinds
    """

    events: dict[str, dict[str, pd.DataFrame]]
    counts: dict[str, pd.DataFrame]
    watched: tuple[str, ...] = field(default=KINDS)

    def count(self, kinds: Iterable[str]) -> pd.DataFrame:
        kinds = list(kinds)
        out = sum((self.counts[k] for k in kinds), start=0 * self.counts[KINDS[0]])
        return out.astype(int)

    @property
    def bull(self) -> pd.DataFrame:
        return self.count(k for k in BULL if k in self.watched)

    @property
    def bear(self) -> pd.DataFrame:
        return self.count(k for k in BEAR if k in self.watched)


class Divergence:
    """Price-vs-indicator divergence across any set of indicators.

        div = Divergence([RSI(), MACDHist(), OBV()], regular=True, hidden=False)
        res = div.compute(data)
        entries = res.bull >= 2

    `indicators` is a list (labelled by each indicator's name) or a mapping
    label -> indicator (for e.g. two RSIs with different windows).
    """

    def __init__(
        self,
        indicators: Iterable[Indicator] | Mapping[str, Indicator],
        *,
        left: int = 5,
        right: int = 5,
        min_gap: int = 5,
        max_gap: int = 60,
        match_window: int = 3,
        price: str = "high_low",
        regular: bool = True,
        hidden: bool = True,
    ):
        if isinstance(indicators, Mapping):
            self.indicators = dict(indicators)
        else:
            self.indicators = {}
            for ind in indicators:
                if ind.name in self.indicators:
                    raise ValueError(
                        f"indicator {ind.name!r} given twice; pass a mapping to label them"
                    )
                self.indicators[ind.name] = ind
        if not self.indicators:
            raise ValueError("divergence needs at least one indicator")
        if left < 1 or right < 1:
            raise ValueError("pivot left and right must be >= 1")
        if not 1 <= min_gap <= max_gap:
            raise ValueError(f"need 1 <= min_gap <= max_gap, got {min_gap}, {max_gap}")
        if match_window < 0:
            raise ValueError("match_window must be >= 0")
        if price not in PRICE:
            raise ValueError(f"price must be one of {PRICE}, got {price!r}")
        if not (regular or hidden):
            raise ValueError("watch regular divergences, hidden ones, or both")
        self.left, self.right = left, right
        self.min_gap, self.max_gap = min_gap, max_gap
        self.match_window = match_window
        self.price = price
        self.watched = tuple(
            k
            for k in KINDS
            if (regular and k.startswith("regular")) or (hidden and k.startswith("hidden"))
        )

    def warmup(self) -> int:
        """Indicator warmup plus room for two pivots and their confirmation."""
        ind = max(i.warmup() for i in self.indicators.values())
        return ind + self.left + self.max_gap + self.right + self.match_window

    def compute(self, data: Data) -> DivergenceResult:
        values = {label: ind(data) for label, ind in self.indicators.items()}
        lows = data.low if self.price == "high_low" else data.close
        highs = data.high if self.price == "high_low" else data.close
        n = len(data.index)
        events = {
            label: {k: np.zeros((n, len(data.symbols)), dtype=bool) for k in KINDS}
            for label in values
        }
        counts = {k: np.zeros((n, len(data.symbols)), dtype=int) for k in KINDS}
        for px, bull in ((lows, True), (highs, False)):
            price_piv = _pivots(px, self.left, self.right, low=bull)
            ind_piv = {
                label: _pivots(v, self.left, self.right, low=bull) for label, v in values.items()
            }
            regular, hidden = (
                ("regular_bull", "hidden_bull") if bull else ("regular_bear", "hidden_bear")
            )
            for c, sym in enumerate(data.symbols):
                price_p = price_piv[sym]
                pv = px[sym].to_numpy(dtype=float)
                fires: dict[str, list[tuple[int, int]]] = {
                    regular: [],
                    hidden: [],
                }  # (pivot k, bar)
                for label, v in values.items():
                    ipiv = ind_piv[label][sym]
                    iv = v[sym].to_numpy(dtype=float)
                    m = _match(price_p, ipiv, self.match_window)
                    for k in range(1, len(price_p)):
                        q, p, mq, mp = price_p[k - 1], price_p[k], m[k - 1], m[k]
                        if not self.min_gap <= p - q <= self.max_gap or mq < 0 or mp <= mq:
                            continue
                        price_lower = pv[p] < pv[q]
                        price_higher = pv[p] > pv[q]
                        ind_lower = iv[mp] < iv[mq]
                        ind_higher = iv[mp] > iv[mq]
                        if bull:
                            kind = (
                                regular
                                if price_lower and ind_higher
                                else (hidden if price_higher and ind_lower else None)
                            )
                        else:
                            kind = (
                                regular
                                if price_higher and ind_lower
                                else (hidden if price_lower and ind_higher else None)
                            )
                        if kind is None:
                            continue
                        bar = max(p, mp) + self.right
                        events[label][kind][bar, c] = True
                        fires[kind].append((k, bar))
                # running counts per price pivot, until its window ends or the next one confirms
                for kind, fs in fires.items():
                    for k, bar in fs:
                        end = price_p[k] + self.right + self.match_window
                        if k + 1 < len(price_p):
                            end = min(end, price_p[k + 1] + self.right - 1)
                        counts[kind][bar : end + 1, c] += 1
        frame = lambda a: pd.DataFrame(a, index=data.index, columns=data.symbols)  # noqa: E731
        return DivergenceResult(
            events={label: {k: frame(a) for k, a in ev.items()} for label, ev in events.items()},
            counts={k: frame(a) for k, a in counts.items()},
            watched=self.watched,
        )


def _pivots(x: pd.DataFrame, left: int, right: int, low: bool) -> dict[str, np.ndarray]:
    """Bar positions of pivot lows (or highs) per column, ascending. A pivot at p is
    the extreme of bars [p - left, p + right], strictly beyond bars p+1..p+right,
    and is confirmed at bar p + right."""
    roll = x.rolling(left + right + 1)
    after = x.rolling(right)
    cand = x.shift(right)
    if low:
        mask = (cand == roll.min()) & (cand < after.min())
    else:
        mask = (cand == roll.max()) & (cand > after.max())
    return {c: np.flatnonzero(mask[c].to_numpy()) - right for c in x.columns}


def _match(price_p: np.ndarray, ind_p: np.ndarray, window: int) -> np.ndarray:
    """For each price pivot, the matching indicator pivot position (-1 if none):
    the nearest at or before it within `window` bars, else the first after it
    within `window` bars."""
    out = np.full(len(price_p), -1, dtype=int)
    if len(ind_p) == 0:
        return out
    before = np.searchsorted(ind_p, price_p, side="right") - 1
    for k, p in enumerate(price_p):
        b = before[k]
        if b >= 0 and p - ind_p[b] <= window:
            out[k] = ind_p[b]
        elif b + 1 < len(ind_p) and ind_p[b + 1] - p <= window:
            out[k] = ind_p[b + 1]
    return out
