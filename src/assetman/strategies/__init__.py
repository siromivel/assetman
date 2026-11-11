"""Strategy library. Each strategy maps prices -> a vbt.Portfolio."""

from assetman.strategies.ma_crossover import ma_crossover, ma_crossover_sweep

__all__ = ["ma_crossover", "ma_crossover_sweep"]
