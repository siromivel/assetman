# assetman platform - v0 spec

Status: Draft | Target: v0 implementation | Owner: Levi

## 1. Why

Initially: Need for a flexible backtesting system that can handle more complex strategies across multiple time intervals and desire for better automation to test different assets/portfolios across various tickers and/or strategies.
Eventual desire is for a platform that can manage strategies from ideation/implementation/testing through to execution and performance tracking. This functionality is already available elsewhere in pieces or in paid platforms but
a robust, trustworthy 1-stop-shop is hard to find.

## 2. Goals (v0)

1. A backtesting framework for strategies and portfolios covering equities and crypto assets.
2. The framework should provide a reasonable API and MCP so that it can be stitched into other services and/or used agentically
   (like some future execution engine built in Go or Rust) easily.
3. The framework exposes a CLI.
4. A web UI where test results can be viewed:
  a. A user should be able to choose a strategy from a list
  b. A user should be able to enter parameters and tickers to test the strategy with.
  c. A user will be presented with a results view after a strategy is run.
  d. A user can view a list of past runs and view results. This list should be deduplicated to save on storage.
5. Data should be ingested and stored locally to save on external API requests and to improve performance.
  a. Should be built as an ETL process where the external data are pulled and transformed into our internal/a reasonably optimized data format
     and stored locally in files/an object store and/or some type of database system.
  b. Should be extensible such that new data sources can be added to the system in a standard way, probably involving writing some serializer for each new data feed.
  c. Should include a dead-letter queue so that recurring issues in data streams can be investigated.

## 3. Non-goals (v0)

- Execution engine: while this is an eventual goal, for v0 we can ignore it.

## 4. Architecture

<db>-<api>-<clients(CLI, web, other API integration, MCP?)>
