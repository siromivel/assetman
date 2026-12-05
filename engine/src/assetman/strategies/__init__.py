"""Strategy library.

Importing this package registers the built-in strategies (subclasses of
`assetman.strategy.Strategy` register themselves by name) and any user strategies
found in the directories listed in $ASSETMAN_STRATEGY_PATH (os.pathsep-separated;
every *.py file is imported). User strategy files are part of the engine's code
version, so editing one produces new run ids.

`ma_crossover` and `ma_crossover_sweep` are research helpers that build independent
per-column vectorbt portfolios directly (handy in notebooks).
"""

from __future__ import annotations

import importlib.util
import os
import sys
from pathlib import Path

from assetman.strategies.buy_and_hold import BuyAndHold
from assetman.strategies.confluence import Confluence
from assetman.strategies.divergence import DivergenceStrategy
from assetman.strategies.donchian import DonchianBreakout
from assetman.strategies.ma_crossover import MACrossover, ma_crossover, ma_crossover_sweep
from assetman.strategies.momentum import MomentumRotation
from assetman.strategies.rsi_reversion import RSIReversion


def plugin_files() -> list[Path]:
    paths = [p for p in os.environ.get("ASSETMAN_STRATEGY_PATH", "").split(os.pathsep) if p]
    return sorted(f for d in paths for f in Path(d).glob("*.py") if not f.name.startswith("_"))


def load_plugins() -> list[str]:
    """Import user strategy files (idempotent). Returns the module names loaded."""
    loaded = []
    for f in plugin_files():
        mod_name = f"assetman_user_strategies.{f.stem}"
        if mod_name in sys.modules:
            continue
        spec = importlib.util.spec_from_file_location(mod_name, f)
        module = importlib.util.module_from_spec(spec)
        sys.modules[mod_name] = module
        spec.loader.exec_module(module)
        loaded.append(mod_name)
    return loaded


__all__ = [
    "BuyAndHold",
    "Confluence",
    "DivergenceStrategy",
    "DonchianBreakout",
    "MACrossover",
    "MomentumRotation",
    "RSIReversion",
    "load_plugins",
    "ma_crossover",
    "ma_crossover_sweep",
    "plugin_files",
]
