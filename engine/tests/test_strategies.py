import numpy as np
import pytest

from assetman.data import synthetic_prices
from assetman.strategies import ma_crossover, ma_crossover_sweep


@pytest.fixture
def close():
    return synthetic_prices(n=500, symbols=["A", "B"])


def test_ma_crossover_runs(close):
    pf = ma_crossover(close, fast=10, slow=30)
    tr = pf.total_return()
    assert len(tr) == 2
    assert np.isfinite(tr).all()
    assert (pf.trades.count() > 0).all()


def test_sweep_only_fast_lt_slow(close):
    pf = ma_crossover_sweep(close["A"], windows=[10, 20, 50])
    combos = list(pf.wrapper.columns)
    assert len(combos) == 3  # C(3, 2)
    assert all(fast < slow for fast, slow in combos)
