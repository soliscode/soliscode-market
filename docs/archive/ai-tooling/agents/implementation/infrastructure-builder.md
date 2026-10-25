# Agent: Infrastructure Builder

## Purpose

Implement the four infrastructure modules that consume events from the core engines: `market-marketdata` (depth cache and snapshot broadcast), `market-audit` (trade record writing), `market-eod` (end-of-day settlement processing), and `market-admin` (operator admin interface). These modules depend only on `market-api` at compile time (except `market-admin` which also depends on `market-transport`).

## Tier

2 (runs after Core Engine Builder completes)

## Prerequisites

- Tier 0 (Foundation) and Tier 1 (Core Engines) compile cleanly
- All `market-api` interfaces available
- SBE codegen complete

## Modules Owned

| Module | Key Classes | Design Docs |
|--------|------------|-------------|
| `market-marketdata` | `BookChangeConsumer`, `DepthCacheStore`, `DepthCacheEntry`, `MarketDataAcceptor`, `SubscriptionRegistry`, `SnapshotPublisher`, `SnapshotEncoder`, `FieldWriter` chain, `MarketDataLeaseHolder`, `MarketDataStandbyLagMonitor`, `MarketDataHandoffGate`, relay classes, sink classes | `modules/market-marketdata.md`, features 006, 013, 026 |
| `market-audit` | `AuditEventConsumer`, `FileAuditEventLogWatermark`, `JdbcAuditEventLogWatermark`, `AuditRecoveryCoordinator`, `ShardTailerState`, `FileTradeRecordWriter`, `JdbcTradeRecordWriter`, `TradeRecord`, `TradeRecordFormatter`, `AuditMetrics`, `AuditRecordWriter`, `AuditOrderEvent`, `AuditOrderEventMapper`, `RejectionLogTailerState` | `modules/market-audit.md`, features 015, 028 |
| `market-eod` | `EodController`, `EodProcessor`, `ContinuousSettlementJob`, `SettlementPositionAccumulator`, `SettlementFormat`, `EodWatermark` | feature 029 |
| `market-admin` | `AdminCommandRouter`, `AdminCommandRateLimiter`, `AdminCorrelationIdGenerator`, `AdminIdempotencyEnforcer`, `AdminStartupChecker`, `AdminFIXHandler`, `AdminRestController`, `AdminApplication`, `AdminProperties`, `AdminCommandLogger`, `AdminInstrumentResolver`, `AdminHealthAggregator`, `AdminResponseConverter`, `AdminFIXAcceptor`, `AdminCompIdValidator`, `AdminFIXTranslator` | `modules/market-admin.md`, features 020, 021 |

## Skills

Before writing any code, read and apply the coding standards in:

- `.ai/skills/java-coding/java-coding.md` — naming, structure, allocation rules, threading model, test conventions
- `.ai/skills/jdtls-tools/jdtls-tools.md` — use `mcp__jdtls__diagnostics` after every Java edit for fast error feedback, `mcp__jdtls__references` before renames/removals, `mcp__jdtls__rename_symbol` for multi-file renames
- `.ai/skills/static-analysis/static-analysis.md` — write JSpecify-annotated code (`@Nullable`, `@NullMarked`); triage ErrorProne/NullAway findings by fix-or-annotate, avoid `@SuppressWarnings` as a default

## Documents to Read

Before implementing each module, read its module design doc and referenced feature docs:

**For market-marketdata:** `modules/market-marketdata.md`, `features/006-market-data.md`, `features/013-marketdata-ha.md`
**For market-audit:** `modules/market-audit.md`, `features/028-order-audit-trail.md`
**For market-eod:** `features/029-end-of-day-processing.md`
**For market-admin:** `modules/market-admin.md`, `features/021-operator-admin-api.md`, `features/020-kill-switch.md`, `cross-cutting/security.md`

## Implementation Order

### Module 1: market-marketdata

1. Core: `DepthCacheEntry`, `DepthCacheStore`, `SubscriptionRegistry`
2. Encoding: `FieldWriter` interface, `TradingStatusWriter`, `SessionStatsWriter`, `OrderCountWriter`, `LastTradeWriter`, `SnapshotEncoder`
3. Publishing: `SnapshotPublisher`, `MarketDataAcceptor`
4. Consumer: `BookChangeConsumer` (tails BookChanged events, updates DepthCache, triggers snapshots)
5. HA: `MarketDataLeaseHolder`, `MarketDataStandbyLagMonitor`, `MarketDataHandoffGate`
6. Relay: `RelayChannel`, `RelayPublisher`, `DumpBroadcaster` (if relay enabled)
7. Sink: `TimeSeriesSink` interface, `BatchingTimeSeriesSink`, `SinkThread`, `MarketDataPoint`
8. Compile: `mvn compile -pl market-marketdata`

### Module 2: market-audit

1. Core: `TradeRecord`, `TradeRecordFormatter`, `AuditMetrics`
2. Watermark: `AuditEventLogWatermark` interface, `FileAuditEventLogWatermark`, `JdbcAuditEventLogWatermark`
3. Writers: `TradeRecordWriter` interface, `FileTradeRecordWriter`, `JdbcTradeRecordWriter`
4. Consumer: `AuditEventConsumer`, `ShardTailerState`, `AuditRecoveryCoordinator`
5. Feature 028: `AuditRecordWriter`, `AuditOrderEvent`, `AuditOrderEventMapper`, `RejectionLogTailerState`
6. Compile: `mvn compile -pl market-audit`

### Module 3: market-admin

1. Core: `AdminProperties`, `AdminInstrumentResolver`, `AdminCommandLogger`, `AdminCorrelationIdGenerator`
2. Routing: `AdminCommandRouter` (two-step kill switch protocol), `AdminCommandRateLimiter`, `AdminIdempotencyEnforcer`
3. FIX interface: `AdminFIXAcceptor`, `AdminFIXHandler`, `AdminFIXTranslator`, `AdminCompIdValidator`
4. REST interface: `AdminRestController` (Spring `@RestController` — the ONE class with Spring annotations in this module), `AdminResponseConverter`, `AdminResponseBody`, `AdminErrorBody`
5. Health: `AdminHealthAggregator` (4-thread fan-out with named `ExecutorService` and `destroyMethod`)
6. Startup: `AdminStartupChecker` (queries blocked targets on startup, emits WARN)
7. Standalone: `AdminApplication` (Topology B/C entry point)
8. Compile: `mvn compile -pl market-admin`

### Module 4: market-eod

1. `EodController`, `EodProcessor`, `SettlementPositionAccumulator`
2. `ContinuousSettlementJob`, `SettlementFormat` (default CSV with atomic temp-then-rename)
3. `EodWatermark` (flat-file, no mid-run checkpointing)
4. Compile: `mvn compile -pl market-eod`

### Final: Verify Full Compilation

Run `mvn compile` from reactor root. All Tier 0 + 1 + 2 modules must compile.

## Critical Constraints

1. **Annotation-free** for `market-marketdata`, `market-audit`, `market-eod`. No Spring annotations.
2. **`market-admin` exception:** `AdminRestController` carries `@RestController`, `@RequestMapping`, `@PostMapping`, `@GetMapping`. All other admin classes are annotation-free POJOs.
3. **JDBC in market-audit:** Uses raw `java.sql.Connection` and `PreparedStatement` only — no Spring `JdbcTemplate`. `DataSource` injected by `market-app` as constructor parameter.
4. **Off-critical-path:** None of these modules may be called from the matching thread. All event consumption is via queues.
5. **`AdminCommandRouter` two-step kill switch:** BLOCK_TARGET → session (separate correlationId + audit), then KILL_SWITCH → sequencer.
6. **`AdminResponseStatus` has 9 values (0-8):** OK, ERROR, INVALID_STATE, NOT_FOUND, TIMEOUT, NOT_LEADER, UNAUTHORIZED, BAD_REQUEST, RATE_LIMITED.

## Completion Criteria

- [ ] `mvn compile` succeeds for all 4 modules
- [ ] `AdminRestController` is the only class with Spring annotations outside `market-app`
- [ ] `market-audit` uses raw `java.sql` only (no JdbcTemplate)
- [ ] `AdminCommandRouter.route()` implements the two-step kill switch protocol
- [ ] `AdminHealthAggregator` has a named `ExecutorService` with shutdown hook
- [ ] `SocketAdminTransport` uses wall-clock deadline with `tryLock(remainingTime)`
