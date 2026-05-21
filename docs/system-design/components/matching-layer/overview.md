# Matching Layer (market-matching) — Overview

> Responsibilities, boundaries, and interfaces for the Matching Layer.

---

## 1. Responsibility

Owns the order book, stop list, and matching engine. Single-threaded per instrument. Allocation-free hot path. Tails the sequencer's durable command log and produces matching events to per-session SPSC queues.

## 2. Interfaces

### Provided

| Interface | Description |
|-----------|-------------|
| `MatchingEngine` | CLOB matching engine implementation (price-time priority) |
| `MatchingEvent` producer | Sends fill/status events to per-session SPSC queues |
| `BookChanged` producer | Sends book-changed events to off-critical-path queues for market data |
| `PriceReference` producer | Sends price reference events to off-critical-path queues |
| Event log (Topology B/C) | Durably logs every produced event for crash recovery and audit |
| Order book snapshots (Topology B/C) | Periodic snapshots of order book and stop list state |

### Consumed

| Interface | Provider | Description |
|-----------|----------|-------------|
| `SequencerLogTransport` | Sequencer | Tails the sequencer's durable command log; applies `SequencedCommand`s in strict sequence order |
| Matching-layer lease | External lease service | In Topology B/C: determines whether this process routes events (primary) or discards them (standby) |

## 3. Boundaries

- **Owns:** Order book state, stop list, order lifecycle (New to Working to Done), matching logic, event production, event log (Topology B/C), order book snapshots
- **Does not own:** `clOrdId`, account, text, or any FIX-specific fields (those live in `OrderContext` in the session layer); command sequencing (owned by the sequencer); FIX protocol handling

## 4. Internal Structure

| Component | Responsibility |
|-----------|---------------|
| `MatchingThreadPool` | Fixed-size pool; assigns each instrument: `instrumentId % poolSize` |
| `MdSbeInstrumentRouter` | Routes decoded commands from inbound transport to the owning `InstrumentProcessor` |
| `InstrumentProcessor` | Single-threaded owner of all mutable state for one or more instruments |
| `OrderManager` | Maintains order lifecycle state; owns stop list; tracks `sessionId` to `[orderId]` for cancel-on-disconnect |
| `ClobMatchingEngine` | `MatchingEngine` implementation; price-time priority CLOB with configurable behaviours |
| `StopList` | Indexed by trigger price; checked after every fill; stop states: `RESTING` to `TRIGGERED_PENDING` to `REMOVED`; in primary role: submits synthetic commands and advances to `REMOVED` on submission; in standby role: advances to `TRIGGERED_PENDING` only, waits for synthetic command to arrive in sequencer log before advancing to `REMOVED` |
| `EventLogWriter` | Appends each produced event to Chronicle Queue after production; no-op in Topology A |
| `WatermarkStore` | Reads/writes last confirmed sequencer-log position to a metadata file |
| `SnapshotWriter` | Periodically serialises order book and stop list; records sequencer position in header |
| `SnapshotLoader` | On startup: loads latest valid snapshot per instrument |
| `SequencerLogReplayer` | On startup: replays sequencer log from snapshot position via `SequencerLogTransport`; skips already-applied commands |
| `LeaseHolder` | In Topology B/C: acquires and heartbeats the matching-layer lease; determines whether this process routes events (primary) or discards them (standby) |

## 5. Key Invariants

- No heap allocation per order on the matching thread (pool pre-allocated at startup)
- No internal locking on any instrument state (single-threaded access guaranteed by `InstrumentProcessor`)
- `submit()` result list is a pre-allocated reusable field; cleared on entry, added to during the sweep
- After every `submit()` call, the engine verifies the book is not crossed; throws `IllegalStateException` immediately if violated
- In Topology B/C (standby role): commands from the sequencer log are applied and order book is maintained up-to-date; produced events are written to the local event log and routed to a null SPSC sink (no session-layer delivery) until the lease is acquired; triggered stops are marked as `TRIGGERED_PENDING` rather than submitting synthetic commands
- In Topology B/C (standby startup): outbound `Transport<MatchingEvent>` connections to all session layer endpoints are pre-established at startup, before the lease is held; on promotion these connections are already open and require no setup delay
- In Topology B/C (on lease acquisition): synthetic commands are submitted to the sequencer for any stops still in `TRIGGERED_PENDING` state; if the primary had already submitted them before crashing, the `OrderManager` state machine rejects the duplicate (order already `Working` or later) — making the recovery idempotent

## 6. Dependencies

| Dependency | Type | Notes |
|-----------|------|-------|
| `market-api` | Compile | Domain types and interfaces (`MatchingEngine`, `MatchingCommand`, `MatchingEvent`) |
| Chronicle Queue | Runtime | Topology B/C: event log, snapshot persistence, sequencer log tailing |

---

**Key Classes:** See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) §2 (market-matching).

**CLOB Matching Engine:** See [../../features/001-clob-matching-engine/requirements.md](../../features/001-clob-matching-engine/requirements.md) for rules, edge cases, and acceptance criteria.
