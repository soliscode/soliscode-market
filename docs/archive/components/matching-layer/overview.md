# Component: Matching Layer (market-matching)

> Owns the order book, stop list, and matching engine. Single-threaded per instrument. Allocation-free hot path.

## Responsibilities

- Tail the sequencer's durable command log via `SequencerLogTransport`; apply `SequencedCommand`s in strict sequence order
- Route each command to the `InstrumentProcessor` that owns the target instrument
- Execute the order lifecycle (New → Working → Done) via `OrderManager`
- Execute matching via the `MatchingEngine` interface (CLOB is the first implementation)
- Manage the stop list; check triggers after every fill; in primary role: re-submit triggered stops as synthetic commands (assigned a sequence number by the sequencer before re-entry); in standby role: mark triggered stops as `TRIGGERED_PENDING` and suppress submission — the primary's synthetic commands arrive in the sequencer log and advance each stop to `REMOVED` when applied
- Produce `MatchingEvent`s: send fill/status events to per-session SPSC queues; send `BookChanged` and `PriceReference` events to off-critical-path queues
- In Topology B/C: durably log every produced event; write periodic order book snapshots; replay from the sequencer log on restart
- In Topology B/C (standby role): apply commands from the sequencer log and maintain an up-to-date order book; discard produced events (route to null sink) until the lease is acquired; mark triggered stops as `TRIGGERED_PENDING` rather than submitting synthetic commands
- In Topology B/C (standby startup): pre-establish outbound `Transport<MatchingEvent>` connections to all session layer endpoints at startup, before the lease is held; on promotion these connections are already open and require no setup delay
- In Topology B/C (on lease acquisition): submit synthetic commands to the sequencer for any stops still in `TRIGGERED_PENDING` state; if the primary had already submitted them before crashing, the `OrderManager` state machine rejects the duplicate (order already `Working` or later) — making the recovery idempotent

## Hot-Path Invariants

- No heap allocation per order on the matching thread (pool pre-allocated at startup)
- No internal locking on any instrument state (single-threaded access guaranteed by `InstrumentProcessor`)
- `submit()` result list is a pre-allocated reusable field; cleared on entry, added to during the sweep
- After every `submit()` call, the engine verifies the book is not crossed; throws `IllegalStateException` immediately if violated

## Component Breakdown

| Component | Responsibility |
|-----------|---------------|
| `MatchingThreadPool` | Fixed-size pool; assigns each instrument: `instrumentId % poolSize` |
| `MdSbeInstrumentRouter` | Routes decoded commands from inbound transport to the owning `InstrumentProcessor` |
| `InstrumentProcessor` | Single-threaded owner of all mutable state for one or more instruments |
| `OrderManager` | Maintains order lifecycle state; owns stop list; tracks `sessionId → [orderId]` for cancel-on-disconnect |
| `ClobMatchingEngine` | `MatchingEngine` implementation; price-time priority CLOB with configurable behaviours |
| `StopList` | Indexed by trigger price; checked after every fill; stop states: `RESTING` → `TRIGGERED_PENDING` → `REMOVED`; in primary role: submits synthetic commands and advances to `REMOVED` on submission; in standby role: advances to `TRIGGERED_PENDING` only, waits for synthetic command to arrive in sequencer log before advancing to `REMOVED` |
| `EventLogWriter` | Appends each produced event to Chronicle Queue after production; no-op in Topology A |
| `WatermarkStore` | Reads/writes last confirmed sequencer-log position to a metadata file |
| `SnapshotWriter` | Periodically serialises order book and stop list; records sequencer position in header |
| `SnapshotLoader` | On startup: loads latest valid snapshot per instrument |
| `SequencerLogReplayer` | On startup: replays sequencer log from snapshot position via `SequencerLogTransport`; skips already-applied commands |
| `LeaseHolder` | In Topology B/C: acquires and heartbeats the matching-layer lease; determines whether this process routes events (primary) or discards them (standby) |

## Key Classes

See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) §2 (market-matching).

## CLOB Matching Engine

See [../../features/001-clob-matching-engine/requirements.md](../../features/001-clob-matching-engine/requirements.md) for rules, edge cases, and acceptance criteria.
