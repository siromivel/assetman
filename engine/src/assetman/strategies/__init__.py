"""Strategy library.

Registered strategies map close prices (DataFrame, one column per asset) to a
held-position mask; see `assetman.strategies.base`. `ma_crossover` and
`ma_crossover_sweep` are research helpers that build independent per-column
portfolios directly.
"""

from assetman.strategies.buy_and_hold import buy_and_hold
from assetman.strategies.ma_crossover import (
    ma_crossover,
    ma_crossover_position,
    ma_crossover_sweep,
)

__all__ = ["buy_and_hold", "ma_crossover", "ma_crossover_position", "ma_crossover_sweep"]
