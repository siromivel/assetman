"""Command-line entry point: `assetman` / `mise run backtest`."""

from __future__ import annotations

import argparse

from assetman.api import FREQ
from assetman.data import load_prices, synthetic_prices
from assetman.strategies import ma_crossover, ma_crossover_sweep


def main(argv: list[str] | None = None) -> None:
    p = argparse.ArgumentParser(description="Run an MA-crossover backtest.")
    p.add_argument("symbols", nargs="*", default=["SPY"], help="tickers (default: SPY)")
    p.add_argument("--source", default="yahoo", help="data source in the store")
    p.add_argument("--interval", default="1d", help="bar interval")
    p.add_argument("--start", default=None)
    p.add_argument("--end", default=None)
    p.add_argument("--fast", type=int, default=20)
    p.add_argument("--slow", type=int, default=50)
    p.add_argument("--sweep", action="store_true", help="sweep MA windows 10..100 instead")
    p.add_argument("--offline", action="store_true", help="use synthetic GBM prices")
    p.add_argument("--plot", metavar="FILE", help="write an HTML plot (single-column only)")
    args = p.parse_args(argv)

    close = (
        synthetic_prices(symbols=args.symbols)
        if args.offline
        else load_prices(
            args.symbols if len(args.symbols) > 1 else args.symbols[0],
            source=args.source,
            interval=args.interval,
            start=args.start,
            end=args.end,
        )
    )
    if getattr(close, "ndim", 1) == 2 and close.shape[1] == 1:
        close = close.iloc[:, 0]

    freq = FREQ[args.interval]
    if args.sweep:
        pf = ma_crossover_sweep(close, freq=freq)
        returns = pf.total_return().sort_values(ascending=False)
        print("Top 10 parameter combinations by total return:\n")
        print(returns.head(10).to_string(float_format="{:.2%}".format))
        return

    pf = ma_crossover(close, fast=args.fast, slow=args.slow, freq=freq)
    print(pf.stats(agg_func=None) if pf.wrapper.ndim > 1 else pf.stats())

    if args.plot:
        if pf.wrapper.ndim > 1:
            p.error("--plot needs a single symbol")
        pf.plot().write_html(args.plot)
        print(f"\nPlot written to {args.plot}")


if __name__ == "__main__":
    main()
