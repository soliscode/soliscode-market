# Feature 006 — Market Data: Requirements

> Design, tasks, and progress are [MISSING - NEEDS AUTHORING].
> Source: requirements D-01..D-05 from `docs/archive/design/01-overview.md`.
> For warm standby and rolling update requirements, see [../013-marketdata-ha/requirements.md](../013-marketdata-ha/requirements.md).

---

## Market Data Requirements

| ID | Requirement |
|----|-------------|
| D-01 | Market data is served on a **separate TCP port** from order entry |
| D-02 | Publish `MarketDataSnapshotFullRefresh` (MsgType=W) after each book change |
| D-03 | Snapshot includes up to `market.market-data.depth` price levels per side (bids descending, asks ascending) for the requested symbol; if fewer levels are available than `depth`, only the available levels are published |
| D-04 | Subscribers request data via `MarketDataRequest` (MsgType=V); unsubscribe via `MarketDataRequest` with SubscriptionRequestType=Disable |
| D-05 | Market depth is a server-wide setting (`market.market-data.depth`, positive integer, default 1); all subscribers receive the same depth; FIX tag 264 `MarketDepth` in inbound `MarketDataRequest` is acknowledged but ignored |
| D-06 | Snapshot body (`Symbol`, `NoMDEntries`, entry fields) is encoded once per book change; per-session FIX framing (`BeginString`, `BodyLength`, `MsgSeqNum`, `SenderCompID`, `TargetCompID`, `SendingTime`, `CheckSum`) is applied at write time |
| D-07 | Snapshot fan-out to subscribers is performed by a configurable I/O thread pool (`market.market-data.io-threads`, default 1); subscribers are partitioned across I/O threads by round-robin |
| D-08 | If a subscriber's socket is not writable, the pending snapshot is retained; a newer snapshot for the same instrument overwrites (coalesces) the unwritten one; one slow subscriber must not delay delivery to other subscribers |
| D-09 | When a single market-data process is insufficient, the system scales via a fan-out relay tree: a primary process encodes snapshots once and publishes pre-encoded bodies to N stateless relay processes, each serving a partition of subscribers; relay processes handle only FIX framing and socket I/O |
| D-10 | The relay topology is used only in multi-process mode (Topology B/C); in single-process mode (Topology A) the in-process I/O thread pool handles all subscribers directly |
| D-11 | The set of fields included in each snapshot is configurable at startup via `market.market-data.fields`; the field set is fixed for the lifetime of the process; no per-message branching occurs on the hot path |
| D-12 | Available field groups: `DEPTH` (always enabled — price, quantity, side per level), `ORDER_COUNT` (number of orders per level, tag 346), `LAST_TRADE` (last trade price and quantity, MDEntryType=2), `TRADING_STATUS` (current trading phase, tag 326), `SESSION_STATS` (session high, low, open, close prices and total traded volume) |
| D-13 | `LAST_TRADE` and `SESSION_STATS` are sourced from fill events; `TRADING_STATUS` and `SESSION_STATS` reset/close logic are sourced from instrument state-change events; all are independent of the `BookChanged` event path |
| D-14 | Session statistics (`highPx`, `lowPx`, `totalVolume`) reset at the start of each trading session; `openPx` is set to the first fill price of the session; `closePx` is set at the closing auction or end of continuous trading |
| D-15 | Market data snapshots can be captured to a time-series database via a pluggable `TimeSeriesSink` interface; capture is off the critical path (async SPSC queue to a dedicated sink thread); the market-data thread never blocks on sink writes |
| D-16 | Sink implementations are loaded via Spring Boot auto-configuration; only the module on the classpath is instantiated; no database-specific code in `market-marketdata` or `market-app` |
| D-17 | Three sink implementations are provided: QuestDB (ILP, embedded-testable), TimescaleDB (JDBC, Testcontainers), InfluxDB OSS v2 (HTTP, Testcontainers) |
| D-18 | The sink thread uses a `BatchingTimeSeriesSink` wrapper that flushes on count threshold (`batch-size`) or time threshold (`flush-interval-ms`), amortising per-write overhead |
| D-19 | When the sink SPSC queue is full, the data point is dropped and a counter incremented; when `sink.enabled=false`, no queue or thread is created (zero overhead) |
