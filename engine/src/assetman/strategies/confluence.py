"""Confluence: combine indicator rules by vote, optionally gated by required rules."""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass
from typing import Any

import pandas as pd

from assetman.indicators.library import CCI, EMA_SETTLE, OBV, RSI, MACDHist, Stochastic
from assetman.strategies.base import moving_average, position_from_signals
from assetman.strategy import Data, Param, Strategy, declared_params

MA_KINDS = ["sma", "ema"]


@dataclass(frozen=True)
class Rule:
    """A rule's params (by strategy param name), its bullish/bearish states on every
    bar, and the history it needs. `states` returns (bullish, bearish) bool frames."""

    params: tuple[str, ...]
    states: Callable[[Confluence, Data], tuple[pd.DataFrame, pd.DataFrame]]
    warmup: Callable[[Confluence], int]
    check: Callable[[Confluence], str | None] = lambda s: None


def _ma_warmup(window: int, kind: str) -> int:
    # An EMA never fully forgets its seed; give it a few windows, as the library does.
    return window * EMA_SETTLE if kind == "ema" else window


def _above_below(a: pd.DataFrame, b: pd.DataFrame) -> tuple[pd.DataFrame, pd.DataFrame]:
    return a > b, a < b


def _order(lo: str, hi: str) -> Callable[[Confluence], str | None]:
    def check(s: Confluence) -> str | None:
        a, b = getattr(s, lo), getattr(s, hi)
        return f"{lo} ({a}) must be smaller than {hi} ({b})" if a >= b else None

    return check


def _trend(s: Confluence, d: Data):
    return _above_below(d.close, moving_average(d.close, s.trend_window, s.trend_ma))


def _ma_cross(s: Confluence, d: Data):
    fast = moving_average(d.close, s.ma_fast, s.ma_kind)
    return _above_below(fast, moving_average(d.close, s.ma_slow, s.ma_kind))


def _rsi(s: Confluence, d: Data):
    r = RSI(window=s.rsi_window)(d)
    return r < s.rsi_buy, r > s.rsi_sell


def _macd(s: Confluence, d: Data):
    # The histogram is MACD minus its signal line: positive iff MACD is above it.
    hist = s.macd_indicator()(d)
    return hist > 0, hist < 0


def _stoch(s: Confluence, d: Data):
    k = Stochastic(k=s.stoch_k, smooth=s.stoch_smooth)(d)
    return k < s.stoch_buy, k > s.stoch_sell


def _cci(s: Confluence, d: Data):
    c = CCI(window=s.cci_window)(d)
    return c < -s.cci_level, c > s.cci_level


def _obv(s: Confluence, d: Data):
    # OBV's level depends on where history starts, but OBV minus its moving average
    # doesn't: the offset cancels once the window is full.
    obv = OBV()(d)
    return _above_below(obv, moving_average(obv, s.obv_window))


def _donchian(s: Confluence, d: Data):
    # Channels exclude the current bar, as in donchian_breakout.
    upper = d.high.rolling(s.donchian_entry).max().shift(1)
    lower = d.low.rolling(s.donchian_exit).min().shift(1)
    return d.close > upper, d.close < lower


RULES: dict[str, Rule] = {
    "trend": Rule(
        ("trend_window", "trend_ma"),
        _trend,
        lambda s: _ma_warmup(s.trend_window, s.trend_ma),
    ),
    "ma_cross": Rule(
        ("ma_fast", "ma_slow", "ma_kind"),
        _ma_cross,
        lambda s: _ma_warmup(s.ma_slow, s.ma_kind),
        _order("ma_fast", "ma_slow"),
    ),
    "rsi": Rule(
        ("rsi_window", "rsi_buy", "rsi_sell"),
        _rsi,
        lambda s: RSI(window=s.rsi_window).warmup(),
        _order("rsi_buy", "rsi_sell"),
    ),
    "macd": Rule(
        ("macd_fast", "macd_slow", "macd_signal"),
        _macd,
        lambda s: s.macd_indicator().warmup(),
        _order("macd_fast", "macd_slow"),
    ),
    "stoch": Rule(
        ("stoch_k", "stoch_smooth", "stoch_buy", "stoch_sell"),
        _stoch,
        lambda s: Stochastic(k=s.stoch_k, smooth=s.stoch_smooth).warmup(),
        _order("stoch_buy", "stoch_sell"),
    ),
    "cci": Rule(("cci_window", "cci_level"), _cci, lambda s: CCI(window=s.cci_window).warmup()),
    "obv": Rule(("obv_window",), _obv, lambda s: s.obv_window + 1),
    "donchian": Rule(
        ("donchian_entry", "donchian_exit"),
        _donchian,
        lambda s: max(s.donchian_entry, s.donchian_exit) + 1,
    ),
}


def _names(value: str) -> list[str]:
    return [n.strip() for n in value.split(",") if n.strip()]


class Confluence(Strategy):
    """Go long when at least `enter_min` of the voting `rules` are bullish and every
    `require`d rule is too; go flat when at least `exit_min` voting rules are bearish.

    Rules (bullish / bearish): trend (close above / below its moving average),
    ma_cross (fast MA above / below slow), rsi (below rsi_buy / above rsi_sell),
    macd (MACD above / below its signal line), stoch (%K below stoch_buy / above
    stoch_sell), cci (below -cci_level / above cci_level), obv (OBV above / below its
    moving average), donchian (close above the prior donchian_entry bars' highest
    high / below the prior donchian_exit bars' lowest low). Settings of rules that
    aren't listed have no effect.

    An exit needs `exit_min` voting rules bearish on the same bar. Rules that rarely
    agree may never close a position: with rules "donchian,stoch" and exit_min 2, a
    channel breakdown seldom comes with an overbought %K, so the first entry is held
    to the end (one trade, close to buy-and-hold). Check the trade count.

    When a bar has enough votes both ways, the position doesn't change. Mixing rule
    types makes that common: rsi, stoch and cci call a dip bullish (oversold) while
    the trend-following rules call it bearish. To buy dips in an uptrend, put trend
    in `require` rather than letting it vote.
    """

    name = "confluence"
    rules = Param("macd,rsi", doc=f"comma-separated rules that vote: {', '.join(RULES)}")
    require = Param("", doc="comma-separated rules that must all be bullish to enter (no vote)")
    enter_min = Param(1, min=1, doc="enter when at least this many voting rules are bullish")
    exit_min = Param(1, min=1, doc="exit when at least this many voting rules are bearish")

    trend_window = Param(200, min=2, doc="trend: moving-average window (bars)")
    trend_ma = Param("sma", choices=MA_KINDS, doc="trend: simple or exponential moving average")
    ma_fast = Param(20, min=1, doc="ma_cross: fast moving-average window (bars)")
    ma_slow = Param(50, min=2, doc="ma_cross: slow moving-average window (bars)")
    ma_kind = Param("sma", choices=MA_KINDS, doc="ma_cross: simple or exponential moving averages")
    rsi_window = Param(14, min=2, doc="rsi: window (bars)")
    rsi_buy = Param(30.0, min=0.0, max=100.0, doc="rsi: bullish below this")
    rsi_sell = Param(70.0, min=0.0, max=100.0, doc="rsi: bearish above this")
    macd_fast = Param(12, min=1, doc="macd: fast EMA (bars)")
    macd_slow = Param(26, min=2, doc="macd: slow EMA (bars)")
    macd_signal = Param(9, min=1, doc="macd: signal-line EMA (bars)")
    stoch_k = Param(14, min=1, doc="stoch: high-low range window (bars)")
    stoch_smooth = Param(3, min=1, doc="stoch: %K smoothing (bars)")
    stoch_buy = Param(20.0, min=0.0, max=100.0, doc="stoch: bullish below this %K")
    stoch_sell = Param(80.0, min=0.0, max=100.0, doc="stoch: bearish above this %K")
    cci_window = Param(20, min=2, doc="cci: window (bars)")
    cci_level = Param(100.0, min=0.0, doc="cci: bullish below -level, bearish above level")
    obv_window = Param(20, min=1, doc="obv: moving-average window (bars)")
    donchian_entry = Param(20, min=2, doc="donchian: breakout lookback (bars)")
    donchian_exit = Param(10, min=2, doc="donchian: exit lookback (bars)")

    def voting(self) -> list[str]:
        return _names(self.rules)

    def required(self) -> list[str]:
        return _names(self.require)

    def listed(self) -> list[str]:
        return self.voting() + self.required()

    def macd_indicator(self) -> MACDHist:
        return MACDHist(fast=self.macd_fast, slow=self.macd_slow, signal=self.macd_signal)

    def validate(self) -> None:
        voting, required = self.voting(), self.required()
        if not voting:
            raise ValueError("rules must list at least one rule")
        unknown = [n for n in voting + required if n not in RULES]
        if unknown:
            raise ValueError(f"unknown rules {unknown}; available: {list(RULES)}")
        for p, names in (("rules", voting), ("require", required)):
            twice = sorted({n for n in names if names.count(n) > 1})
            if twice:
                raise ValueError(f"{p} lists {twice} more than once")
        both = sorted(set(voting) & set(required))
        if both:
            raise ValueError(
                f"{both} listed in both rules and require; a rule either votes or gates"
            )
        for p in ("enter_min", "exit_min"):
            if getattr(self, p) > len(voting):
                raise ValueError(
                    f"{p} ({getattr(self, p)}) exceeds the {len(voting)} voting rules listed"
                )
        for n in self.listed():
            problem = RULES[n].check(self)
            if problem:
                raise ValueError(f"{n}: {problem}")

    def canonical_params(self) -> dict[str, Any]:
        """Rule order doesn't matter, and settings of unlisted rules have no effect:
        sort both lists and reset those settings to their defaults."""
        out = self.params
        out["rules"] = ",".join(sorted(self.voting()))
        out["require"] = ",".join(sorted(self.required()))
        params = declared_params(type(self))
        listed = set(self.listed())
        for name, rule in RULES.items():
            if name not in listed:
                out |= {k: params[k].default for k in rule.params}
        return out

    def warmup(self) -> int:
        return max(RULES[n].warmup(self) for n in self.listed())

    def target(self, data: Data) -> pd.DataFrame:
        zero = pd.DataFrame(0, index=data.index, columns=data.symbols)
        bull, bear = zero.copy(), zero.copy()
        for n in self.voting():
            up, down = RULES[n].states(self, data)
            bull += up.astype(int)
            bear += down.astype(int)
        entries = bull >= self.enter_min
        for n in self.required():
            entries &= RULES[n].states(self, data)[0]
        return position_from_signals(entries, bear >= self.exit_min)
