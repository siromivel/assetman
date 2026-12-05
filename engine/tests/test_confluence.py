"""The confluence strategy: rules, combining, validation, canonical params, equivalences."""

import pandas as pd
import pytest

from assetman import api
from assetman.data import DURATION, synthetic_ohlcv
from assetman.strategies import Confluence, DonchianBreakout, MACrossover, RSIReversion
from assetman.strategies.confluence import RULES
from assetman.strategy import Data, check_lookahead, declared_params, evaluate

DAY = DURATION["1d"]


def data(n=600, syms=("A", "B", "C")):
    return Data({s: synthetic_ohlcv(s, "1d", n) for s in syms}, DAY)


def one(sym="A", n=600):
    return Data({sym: synthetic_ohlcv(sym, "1d", n)}, DAY)


# ── causality ───────────────────────────────────────────────────────────────


@pytest.mark.parametrize("rule", list(RULES))
def test_every_rule_alone_is_causal(rule):
    s = Confluence(rules=rule, trend_window=50)
    d = data()
    check_lookahead(s, d, evaluate(s, d), checkpoints=8)


@pytest.mark.parametrize(
    "params",
    [
        {"rules": "rsi,macd,obv", "enter_min": 2, "exit_min": 2},
        {"rules": "rsi,macd", "require": "trend", "enter_min": 2, "trend_window": 50},
        {"rules": "stoch,cci,donchian,ma_cross", "require": "obv", "enter_min": 1, "exit_min": 3},
        {"rules": "macd,ma_cross", "require": "trend,rsi", "trend_ma": "ema", "ma_kind": "ema"},
    ],
)
def test_combinations_are_causal(params):
    s = Confluence(**params)
    d = data()
    check_lookahead(s, d, evaluate(s, d), checkpoints=8)


# ── combining ───────────────────────────────────────────────────────────────


def _states(s, d):
    return {n: RULES[n].states(s, d) for n in s.listed()}


def test_votes_and_requirements_combine_as_documented():
    from assetman.strategies.base import position_from_signals

    s = Confluence(
        rules="rsi,macd,stoch", require="trend", enter_min=2, exit_min=2, trend_window=50
    )
    d = one()
    st = _states(s, d)
    bull = sum(st[n][0].astype(int) for n in ("rsi", "macd", "stoch"))
    bear = sum(st[n][1].astype(int) for n in ("rsi", "macd", "stoch"))
    expected = position_from_signals((bull >= 2) & st["trend"][0], bear >= 2)
    pd.testing.assert_frame_equal(s.target(d), expected)


def test_require_gates_entries_but_does_not_vote_or_exit():
    d = one()
    free = Confluence(rules="macd").target(d)
    gated = Confluence(rules="macd", require="trend", trend_window=50).target(d)
    assert (gated <= free).all().all(), "a gate only removes entries"
    assert gated.to_numpy().sum() < free.to_numpy().sum()
    up = RULES["trend"].states(Confluence(trend_window=50), d)[0]
    entered = gated & ~gated.shift(1, fill_value=False)
    assert not (entered & ~up).any().any(), "every entry happens while the trend is up"


def test_and_and_or():
    d = one()
    either = Confluence(rules="macd,ma_cross", enter_min=1, exit_min=2).target(d)
    both = Confluence(rules="macd,ma_cross", enter_min=2, exit_min=2).target(d)
    assert (both <= either).all().all()
    assert both.to_numpy().sum() < either.to_numpy().sum()


# ── equivalence with existing strategies ────────────────────────────────────


def test_donchian_rule_matches_donchian_breakout():
    d = data()
    s = Confluence(rules="donchian", donchian_entry=30, donchian_exit=12)
    pd.testing.assert_frame_equal(evaluate(s, d), evaluate(DonchianBreakout(entry=30, exit=12), d))


@pytest.mark.parametrize("kind", ["sma", "ema"])
def test_ma_cross_rule_matches_ma_crossover_from_the_first_cross(kind):
    d = data()
    ours = evaluate(Confluence(rules="ma_cross", ma_fast=15, ma_slow=40, ma_kind=kind), d)
    theirs = evaluate(MACrossover(fast=15, slow=40, ma=kind), d)
    for sym in d.symbols:
        changed = theirs[sym].diff().fillna(0) != 0
        assert changed.any()
        first = changed.idxmax()
        pd.testing.assert_series_equal(ours[sym].loc[first:], theirs[sym].loc[first:])


def test_rsi_rule_uses_the_same_rsi_as_rsi_reversion():
    d = one()
    s = Confluence(rules="rsi", rsi_window=10, rsi_buy=35.0, rsi_sell=60.0)
    theirs = evaluate(RSIReversion(window=10, entry_below=35.0, exit_above=60.0), d)
    pd.testing.assert_frame_equal(evaluate(s, d), theirs)


# ── validation ──────────────────────────────────────────────────────────────


@pytest.mark.parametrize(
    "params, message",
    [
        ({"rules": "rsi,nope"}, r"unknown rules \['nope'\]; available: \['trend', 'ma_cross'"),
        ({"rules": "rsi", "require": "vibes"}, r"unknown rules \['vibes'\]"),
        ({"rules": "rsi,macd,rsi"}, r"rules lists \['rsi'\] more than once"),
        ({"rules": "rsi", "require": "trend,trend"}, r"require lists \['trend'\] more than once"),
        (
            {"rules": "rsi,trend", "require": "trend"},
            r"\['trend'\] listed in both rules and require",
        ),
        ({"rules": ""}, "rules must list at least one rule"),
        ({"rules": " , "}, "rules must list at least one rule"),
        ({"rules": "rsi", "enter_min": 2}, r"enter_min \(2\) exceeds the 1 voting rules"),
        ({"rules": "rsi", "require": "macd", "exit_min": 2}, r"exit_min \(2\) exceeds"),
        (
            {"rules": "ma_cross", "ma_fast": 50},
            r"ma_cross: ma_fast \(50\) must be smaller than ma_slow",
        ),
        (
            {"rules": "macd", "macd_fast": 30},
            r"macd: macd_fast \(30\) must be smaller than macd_slow",
        ),
        ({"rules": "rsi", "rsi_buy": 70.0}, r"rsi: rsi_buy \(70.0\) must be smaller than rsi_sell"),
        (
            {"rules": "rsi", "require": "stoch", "stoch_sell": 10.0},
            r"stoch: stoch_buy .* stoch_sell",
        ),
    ],
)
def test_validation(params, message):
    with pytest.raises(ValueError, match=message):
        Confluence(**params)


def test_unlisted_rules_settings_are_not_checked():
    # A sweep over an unused rule's params must not reject cells it would collapse.
    assert Confluence(rules="rsi", ma_fast=60, macd_fast=30).canonical_params()["ma_fast"] == 20


# ── canonical params ────────────────────────────────────────────────────────


def test_every_param_belongs_to_one_rule_or_to_combining():
    combining = {"rules", "require", "enter_min", "exit_min"}
    owned = [k for r in RULES.values() for k in r.params]
    assert len(owned) == len(set(owned))
    assert set(owned) | combining == set(declared_params(Confluence))


def test_canonical_params_ignore_order_and_unused_settings():
    a = Confluence(rules="rsi, macd", require="trend", rsi_window=10, cci_window=30, ma_fast=5)
    b = Confluence(rules="macd,rsi", require="trend", rsi_window=10, stoch_k=7)
    canon = a.canonical_params()
    assert canon == b.canonical_params()
    assert canon["rules"] == "macd,rsi" and canon["require"] == "trend"
    assert canon["rsi_window"] == 10, "a listed rule's settings are kept"
    assert canon["cci_window"] == 20 and canon["ma_fast"] == 20, "unlisted ones reset"
    assert api.canonical_changes(a) == {"rules": "macd,rsi", "cci_window": 20, "ma_fast": 20}
    gated = Confluence(rules="rsi", require="obv,trend", obv_window=5).canonical_params()
    assert gated["require"] == "obv,trend" and gated["obv_window"] == 5, "required rules count"


def test_defaults_are_canonical():
    assert api.canonical_changes(Confluence()) == {}


# ── warmup ──────────────────────────────────────────────────────────────────


def test_warmup_is_the_largest_listed_rules():
    assert Confluence(rules="rsi").warmup() == 70  # 5 x 14, as rsi_reversion
    assert Confluence(rules="macd").warmup() == 26 * 3 + 9  # the library's MACD warmup
    assert Confluence(rules="rsi,macd", require="trend").warmup() == 200
    assert Confluence(rules="obv", require="trend", trend_ma="ema").warmup() == 600
    assert Confluence(rules="donchian", donchian_entry=30).warmup() == 31


# ── listing and runs ────────────────────────────────────────────────────────


def test_listed_and_described():
    assert "confluence" in api.list_strategies()
    d = next(x for x in api.describe_strategies() if x["name"] == "confluence")
    assert d["kind"] == "signal"
    names = {p["name"] for p in d["params"]}
    assert {"rules", "require", "enter_min", "exit_min", "trend_window", "donchian_exit"} <= names
    assert all(p["type"] in ("string", "integer", "number") for p in d["params"])


def test_runs_offline():
    r = api.run_backtest(
        {
            "strategy": "confluence",
            "symbols": ["A", "B"],
            "offline": True,
            "start": "2021-06-01",
            "params": {"rules": "rsi,macd", "require": "trend", "enter_min": 1, "trend_window": 50},
        }
    )
    assert r["metrics"]["trades"] > 0
    assert r["bias"]["lookahead"]
    assert r["spec"]["params"]["rules"] == "macd,rsi"
