import json
import math

import pytest

from assetman.api import list_strategies, run_backtest


def test_run_backtest_offline_is_json_safe():
    res = run_backtest(
        {
            "strategy": "ma_crossover",
            "symbols": ["SYN"],
            "offline": True,
            "params": {"fast": 10, "slow": 30},
        }
    )
    json.dumps(res, allow_nan=False)  # must round-trip as strict JSON
    assert set(res) == {"spec", "stats", "equity"}
    assert math.isfinite(res["stats"]["Total Return [%]"])
    assert len(res["equity"]["index"]) == len(res["equity"]["values"]) > 0


def test_unknown_strategy():
    assert "ma_crossover" in list_strategies()
    with pytest.raises(ValueError, match="unknown strategy"):
        run_backtest({"strategy": "nope", "offline": True})
