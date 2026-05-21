# Feature 009 — Persistence and Crash Recovery: Requirements

> Design, tasks, and progress are [MISSING - NEEDS AUTHORING].
> Source: requirements P-01..P-10 from `docs/archive/design/01-overview.md`.
> See also: [../../system/decisions/005-persistence-recovery.md](../../system/decisions/005-persistence-recovery.md)
> For warm standby and rolling update requirements, see [../012-matching-ha/requirements.md](../012-matching-ha/requirements.md).

---

## Persistence Requirements

| ID | Requirement |
|----|-------------|
| P-01 | The **sequencer** assigns a monotonic sequence number to every `MatchingCommand` and appends the resulting `SequencedCommand` to a durable command log before the matching layer receives it; the log survives both sequencer and matching process restarts |
| P-02 | The matching layer tracks the last-applied sequence number; on replay it skips any command whose sequence number is ≤ last-applied, making replay idempotent regardless of how many times a command appears in the log |
| P-03 | The matching layer maintains a watermark file recording the last successfully processed sequencer-log position; on restart, replay begins at max(snapshot position, watermark position) + 1 |
| P-04 | The matching layer appends every produced `MatchingEvent` to a durable event log; this log is the authoritative source for the `market-audit` module and confirms which commands were fully applied |
| P-05 | The matching layer writes a snapshot of each instrument's order book and stop list at a configurable interval; each snapshot records the sequencer-log position at the time it was taken |
| P-06 | On restart, the matching layer loads the latest valid snapshot for each instrument and replays commands from the sequencer log starting at the snapshot's recorded sequencer position; if no snapshot exists, replay begins from the start of the log |
| P-07 | After a snapshot is confirmed valid, sequencer log segments whose end position precedes the snapshot position are eligible for deletion; the audit/event log has an independent configurable retention period |
| P-11 | In Topology B/C, the standby matching process continuously tails the sequencer log via `SequencerLogTransport`; it maintains a complete, up-to-date order book but routes all produced events to a null sink until it acquires the matching-layer lease |
| P-13 | In Topology B/C, the standby matching process pre-establishes outbound `Transport<MatchingEvent>` connections to all session layer endpoints at standby startup; on lease acquisition no connection setup is required and event routing begins immediately |
| P-14 | In Topology B/C, stop orders whose trigger condition is met while the process is in standby role are held in `TRIGGERED_PENDING` state; on lease acquisition the new primary submits synthetic commands for all `TRIGGERED_PENDING` stops before processing further sequencer log entries; duplicate synthetic commands (from a crashed primary that had already submitted them) are made idempotent by the `OrderManager` state machine |
| P-12 | The sequencer persists the last-assigned sequence number in a `SequenceNumberStore` metadata file; on restart, the sequencer reads this file and resumes appending from last-assigned + 1 |
| P-08 | The session layer persists the `OrderContext` store to a Chronicle Queue append log; on restart the store is fully rebuilt by replaying the log (hard requirement — partial recovery is not acceptable); in addition, the session layer catches up on fills from the matching-layer event log from its last watermark position before accepting Logon requests (see [../014-session-ha/requirements.md](../014-session-ha/requirements.md) §SL-01..SL-04) |
| P-15 | The session layer persists per-instrument last-trade reference prices (both CLOB and RFQ venue slots) to durable storage at market close and graceful shutdown; on startup these prices are loaded into `LastTradePriceCache` before the event-log catch-up phase, providing a cold-start fallback for the price-protection collar (R9), pre-trade price band (P-3), notional check (N-1), and stop-price sanity (C-1); the storage backend is `FILE` or `JDBC`, selected by `market.session.reference-price.store-type`; this persistence is independent of `market.persistence.enabled` and is active in all topologies including Topology A (see [ADR 012](../../system/decisions/012-reference-price-persistence.md)) |
| P-09 | Persistence is active only in Topology B (multi-process, single machine) and Topology C (multi-machine); Topology A (single process) remains fully in-memory |
| P-10 | The system targets recovery fast enough that FIX clients experience only a brief TCP disconnect and reconnect via standard FIX sequence-number resynchronisation; the session layer gates new Logon requests until the matching layer signals recovery is complete if replay takes longer than expected |

