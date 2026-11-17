# Feature 028 — Order Audit Trail: Design

> See [requirements.md](requirements.md) for rules and acceptance criteria.

---

## Summary

Feature 028 introduces a nanosecond-precision order audit trail that captures every externally-visible order lifecycle event and writes it as an append-only record to a relational audit store. Two canonical timestamps are captured per event: `receiptTimestampNs` at the session layer when a FIX message is fully parsed, and `executionTimestampNs` at the matching layer when the command begins to be applied. Both timestamps propagate through the system via the `MatchingCommand` and `MatchingEvent` streams; the `AuditEventConsumer` assembles the complete audit record from the `MatchingEvent` without any side-channel lookup for matching-layer events. Session-layer rejections that never reach the matching layer are emitted by the session layer directly to a shared MPSC rejection log (Topology B/C) or an in-memory queue (Topology A), ensuring every inbound FIX message leaves an audit record regardless of outcome. Audit records are written in configurable batches with a single transactional watermark commit per batch. The design is a direct extension of the watermark-driven catch-up infrastructure established in Feature 015.

---

## As built (T-0307, ADR 049 §4, §9)

What the venue writes today is **audit trade records**, not the order lifecycle trail this design
describes. `AuditEventConsumer` (built but never started, its source empty) is replaced by one
recorder thread (`audit-consumer`) that writes one record per side of every trade:

- **What is recorded:** order-book fills (ExecType 1, 2), busts (7) and corrections (8), and the two
  legs of every RFQ trade (RFQ is in scope for trade records). Each record names its mechanism
  (`ORDER_BOOK` or `RFQ`), ExecType, the trade id both sides share (the fill id, a correction's own
  id, or the RFQ trade id), the fill a bust or correction names, the order (an RFQ leg: the RFQ),
  account, instrument, side, price, quantity, cumulative and leaves quantity, transact time,
  trading date, and the source (0 matching, 15 RFQ) and position it was read from.
- **Where it reads, by topology.** Topology B tails queues on disk with a durable position:
  matching's event log (or, for the orchestrated `audit` role, the matching transport's Chronicle
  events queue) and the RFQ event journal. Topologies A and C are fed by the session process's
  pollers through a bounded, pre-allocated feed (`market.audit.feed-capacity`, default 65,536) that
  drops and counts when full, so the order path never waits; a crash loses what it still holds.
  Durable audit in Topology C is #367.
- **One recorder per venue:** `market.audit.record` (default `true`); the orchestrator sets it so
  that exactly one process records.
- **Where it writes:** with persistence and a database, the `market_trade_records` table (columns
  added by migration V15), each record and its source's position in one transaction, so a replay
  writes nothing twice; else daily files `{market.eod.output-dir}/audit/trades-<date>.log` (CSV)
  with the position in `position-<source>` after each flushed batch, so a crash can repeat one
  batch's lines, each naming its position. A failed write is retried; the position never passes it.
- **First start:** a source with no kept position starts at its queue's end; trades from before the
  upgrade are not recorded.

Order lifecycle records (New, Cancelled, Rejected, Replace, the session-layer rejection log, the
receipt and execution timestamps as audit fields) remain as designed below and are not built.

## Scope

### In Scope

- Capture and propagation of `receiptTimestampNs` (session layer) and `executionTimestampNs` (matching layer) for every `MatchingEvent`
- Addition of `receiptTimestampNs` and `clOrdId` fields to `MatchingCommand`, increasing the payload from 72 to 80 bytes (timestamp) + 64 bytes (clOrdId string, variable-length off-hot-path for audit use only)
- Clock source abstraction: nanotime anchor pattern (default) and JNI `CLOCK_REALTIME` (opt-in)
- Nanotime anchor background refresh and drift bounding
- `AuditEventConsumer` draining the matching-layer `EventLog` (one tailer per shard) and the MPSC session-layer rejection log in a single cooperative round-robin loop
- Audit record construction and batch write to the `audit_order_events` table
- Per-source watermark stored in the same database transaction as the batch insert
- Idempotent upsert on `(shard_id, event_seq_no)` to absorb replay re-delivery
- Session-layer rejection emission via MPSC rejection log (Topology B/C) or in-memory queue (Topology A), using `shard_id = -1` and a per-process monotonic counter
- `RECOVERY_FENCE` orphan-range skipping (per Feature 009 Rule P-19)
- Trade bust and correction audit records (TradeBust, TradeCorrect) with `bustOrCorrectionRef` and `operatorId`
- Kill switch and cancel-on-disconnect `cancelReasonCode` derivation
- Stop-trigger two-record sequence (stop acceptance New + converted-order New)
- Iceberg refill synthetic New records
- Compliance mode startup validation (`MIFID2_RTS25`, `CAT`)
- Gap detection job for compliance modes
- Audit store schema (`audit_order_events` table and `audit_watermarks` table)
- Regulatory compliance configuration: `market.audit.compliance-mode`, `market.audit.clock.source`, `market.audit.clock.anchor-refresh-interval-ms`

### Out of Scope

- Real-time query API — v1 access is direct to the relational audit store (Rule AT-19)
- Trade record store schema for fill records beyond the audit trail — see Feature 015
- Matching-layer event log format, ownership, and Chronicle Queue configuration — see Feature 009
- Session-layer order-context store persistence — see Feature 009 (Rule P-08)
- Drop copy FIX sessions — see Feature 019
- End-of-day position and settlement records — see Feature 029
- RFQ lifecycle audit records — RFQ events do not produce `MatchingEvent` execution reports and are out of scope for this feature (RFQ trade legs are recorded as audit trade records since T-0307; the RFQ lifecycle is not)

---

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| Session-layer rejection channel in Topology B/C | **C: Single shared MPSC rejection log** — all session processes append to one shared Chronicle Queue (or equivalent) rejection log. The audit consumer has exactly one additional tailer for all session-layer rejections, regardless of how many session processes are deployed. | Scales to any number of session processes without adding tailers to the audit consumer's round-robin loop. Maintains single-writer semantics on the audit store watermark for session-layer events. Avoids O(N-sessions) complexity at the audit consumer. |
| `clOrdId` enrichment source | **A: Session layer encodes `clOrdId` into the matching event log** — the session layer adds `clOrdId` as an enrichment field in `MatchingCommand` (alongside `receiptTimestampNs`). The audit consumer reads `clOrdId` directly from the `MatchingEvent` stream, producing self-contained CAT-compliant records without any side-channel lookup. | Preserves causal alignment: `clOrdId` is paired with the command at the point of submission, flows through the sequencer log as opaque payload, and arrives at the audit consumer already associated with its event. Eliminates any race between order context teardown and audit consumption. String overhead (≤ 64 bytes per event) is acceptable off the hot path. |
| Watermark commit granularity | **B: Per-batch transaction** — accumulate up to `batch-size` records (or until `flush-interval-ms` elapses), then commit all INSERTs and the watermark UPDATE in a single database transaction. | Re-delivery of up to `batch-size` records on restart is safe because of the idempotent upsert on `(shard_id, event_seq_no)`. Batching reduces per-event JDBC overhead significantly at high throughput while keeping watermark lag bounded. |
| Audit consumer threading model | **A: Single audit consumer thread** — one thread drains all sources (matching `EventLog` tailers per shard + MPSC session-layer rejection log) in a single cooperative round-robin loop. One database connection, one watermark per source. | Consistent with the Feature 015 threading model. Eliminates cross-thread coordination within the audit consumer. One database connection simplifies transaction management and connection pool sizing. A single round-robin loop provides natural backpressure-free operation — all sources are polled without blocking. |
| Timestamp capture layers | **Two canonical timestamps** — `receiptTimestampNs` at session-layer FIX message parse and `executionTimestampNs` at matching-layer command application onset. | A single receipt timestamp cannot prove when matching occurred; a single execution timestamp cannot satisfy FIX session-layer receipt requirements of CAT and MiFID II RTS 25. Both are required for full regulatory coverage. |
| Clock source | **Nanotime anchor pattern (default) with optional JNI `CLOCK_REALTIME`** — the anchor pattern works on any hardware without JNI. The JNI option is an opt-in for Topology C production deployments requiring strict MiFID II RTS 25 compliance. | Satisfies the majority of deployment targets without native library dependencies. The JNI path is an upgrade without changing business logic. |
| Audit record schema | **Event-per-row, append-only** — one row per lifecycle event on `(shard_id, event_seq_no)` primary key. | Aligns with CAT submission format. Handles partial fills cleanly. Each row is self-contained, idempotent on replay, and naturally auditable. Avoids concurrency complexity of updating existing rows. |
| Session-layer rejection `shard_id` | **`shard_id = -1`** with a per-process monotonic counter for `event_seq_no`. | Guarantees a unique primary key without colliding with matching-shard event log positions, which use non-negative shard identifiers. |

---

## Implementation Approach

- The session layer adds a `receiptTimestampNs` field and a `clOrdId` field to every `MatchingCommand` it produces. For client-originated orders `receiptTimestampNs` is captured at the moment the FIX message is fully parsed and validated, before any pre-trade check. For synthetic commands generated within the matching layer (GTD expiry, CoD cancel, kill switch cancel, iceberg refill, stop trigger conversion), `receiptTimestampNs` is set to the nanosecond wall-clock time at the moment the matching layer generates the synthetic command.
- A clock abstraction with two implementations — nanotime anchor and JNI `CLOCK_REALTIME` — is selected at startup by configuration. The nanotime anchor is refreshed by a dedicated background thread at `market.audit.clock.anchor-refresh-interval-ms`; the current anchor pair is published via volatile write and read lock-free at capture time.
- The sequencer treats both new fields as opaque payload: it does not read, modify, or validate them.
- The matching layer captures `executionTimestampNs` once per command, immediately before applying the command (before calling into the order manager or matching engine). It copies `receiptTimestampNs` and `clOrdId` from the `MatchingCommand` into every `MatchingEvent` it emits for that command. All fill events from a single multi-level sweep share the same `executionTimestampNs`.
- Orders rejected entirely within the session layer (pre-trade check failure before a `MatchingCommand` is produced) are handled separately. The session layer enqueues a structured audit notification directly to the MPSC rejection log (Topology B/C) or in-memory rejection queue (Topology A), carrying all AT-6 fields with `executionTimestampNs = 0`, `seqNo = 0`, and `shard_id = -1`. A per-process monotonic counter provides the `event_seq_no` for uniqueness.
- The `AuditEventConsumer` runs on a single dedicated thread. It maintains a round-robin list of sources: one `EventLog` tailer per matching shard plus one tailer for the MPSC session-layer rejection log. On each iteration it polls each source once without blocking.
- Accumulated records are written in batches. When the batch reaches `market.audit.store.batch-size` or `market.audit.store.flush-interval-ms` elapses, all pending INSERTs and all watermark UPDATEs for the sources that contributed to the batch are committed in a single database transaction.
- All INSERTs use an idempotent upsert on `(shard_id, event_seq_no)`. On restart the consumer reads each source's watermark from `audit_watermarks` and resumes from the next position; re-delivered records are silently discarded by the upsert.
- *(Superseded by T-0404: there is no orphan range, Feature 009 Rule P-19a; the audit consumer skips nothing at a fence.)* On encountering a `RECOVERY_FENCE` sentinel in a matching-layer `EventLog`, the audit consumer identifies the orphan range (between `eventLogSafePosition` and the fence index) and skips events in that range without writing audit records. Events at and after the fence position are processed normally.
- Corrupt `EventLog` entries are handled per the Feature 015 protocol: WARN logged, entry skipped, corrupt-entry counter incremented; FATAL and process exit if the consecutive threshold is exceeded.
- At startup with a compliance mode other than `NONE`, the audit consumer validates clock source and anchor-refresh-interval configuration and refuses to start if constraints are violated.
- A background gap-detection job runs at `market.audit.compliance.gap-check-interval-ms` (active when `compliance-mode` is not `NONE`), querying the audit store for gaps in `event_seq_no` per shard and logging `ERROR` for any gap detected.

---

## Data Flow

### Happy Path: New Order → Fill

```mermaid
sequenceDiagram
    participant FC as FIX Client
    participant SL as Session Layer
    participant SEQ as Sequencer
    participant ML as Matching Layer
    participant EL as EventLog (per shard)
    participant AEC as AuditEventConsumer
    participant DB as Audit Store

    FC->>SL: NewOrderSingle
    Note over SL: parse and validate FIX message,\ncapture receiptTimestampNs (clock abstraction),\nassign orderId, store clOrdId in OrderContext
    Note over SL: encode MatchingCommand with\nreceiptTimestampNs and clOrdId fields
    SL->>SEQ: enqueue MatchingCommand (MPSC)
    Note over SEQ: assign seqNo N,\nappend to command log,\nsequencer treats receiptTimestampNs and clOrdId as opaque
    Note over ML: dequeue (seqNo N),\ncapture executionTimestampNs (clock abstraction),\napply command — order rests in book,\ncopy receiptTimestampNs and clOrdId from command into MatchingEvent
    ML->>EL: append MatchingEvent (ExecType=New) with both timestamps and clOrdId
    ML->>SL: enqueue MatchingEvent to SPSC (execution report path)
    Note over AEC: round-robin poll — EventLog tailer for this shard
    EL->>AEC: deliver MatchingEvent
    Note over AEC: accumulate in batch buffer
    Note over AEC: batch-size reached or flush-interval-ms elapsed
    AEC->>DB: BEGIN — upsert audit_order_events rows and UPDATE audit_watermarks — COMMIT
```

### Session-Layer Rejection (Topology B/C)

```mermaid
sequenceDiagram
    participant FC as FIX Client
    participant SL as Session Layer
    participant RQL as MPSC Rejection Log
    participant AEC as AuditEventConsumer
    participant DB as Audit Store

    FC->>SL: NewOrderSingle
    Note over SL: parse FIX message,\ncapture receiptTimestampNs,\npre-trade check fails (e.g. tick-size violation),\nno MatchingCommand is produced
    Note over SL: assign per-process event_seq_no,\nbuild rejection audit notification:\nshard_id=-1, seqNo=0, executionTimestampNs=0,\nreceiptTimestampNs=captured value, eventType=Rejected
    SL->>RQL: append rejection notification
    SL->>FC: ExecutionReport ExecType=Rejected (FIX)
    Note over AEC: round-robin poll — MPSC rejection log tailer
    RQL->>AEC: deliver rejection notification
    Note over AEC: accumulate in batch buffer
    AEC->>DB: BEGIN — upsert audit_order_events (shard_id=-1) and UPDATE audit_watermarks for rejection source — COMMIT
```

### Audit Consumer Batch Write

```mermaid
sequenceDiagram
    participant EL as EventLog (shards 0..N)
    participant RQL as MPSC Rejection Log
    participant AEC as AuditEventConsumer
    participant DB as Audit Store

    loop Round-robin poll (single thread)
        AEC->>EL: poll shard 0 tailer
        EL->>AEC: event or no data
        AEC->>EL: poll shard 1 tailer
        EL->>AEC: event or no data
        AEC->>RQL: poll rejection log tailer
        RQL->>AEC: notification or no data
    end
    Note over AEC: batch buffer contains M records (M < batch-size),\nflush-interval-ms elapsed
    AEC->>DB: BEGIN
    AEC->>DB: INSERT INTO audit_order_events ... ON CONFLICT (shard_id, event_seq_no) DO NOTHING (x M rows)
    AEC->>DB: UPDATE audit_watermarks SET position=? WHERE shard_id=0
    AEC->>DB: UPDATE audit_watermarks SET position=? WHERE shard_id=1
    AEC->>DB: UPDATE audit_watermarks SET position=? WHERE shard_id=-1
    AEC->>DB: COMMIT
    Note over AEC: watermarks advanced; batch buffer cleared; continue round-robin
```

---

## Error Handling

| Condition | Detected By | System Action | Actor Sees |
|-----------|-------------|---------------|------------|
| Database connection lost during batch commit | `AuditEventConsumer` — JDBC exception on COMMIT | Transaction rolls back; watermarks not advanced; consumer retries DB connection with exponential backoff; tailers hold position; re-processing on reconnect; idempotent upsert absorbs duplicates | No visible impact to matching or session layers; operator sees ERROR log and backlog growing |
| Single corrupt `EventLog` entry at log tail (crash-truncated write) | `AuditEventConsumer` | WARN logged; entry skipped; consecutive-corrupt counter incremented; continue | Operator sees WARN; one event absent from audit trail; compliance alert if mode is not `NONE` |
| Multiple consecutive corrupt `EventLog` entries exceeding threshold | `AuditEventConsumer` | FATAL logged; process exits; operator must investigate and repair | Audit consumer stops; matching and session layers continue unaffected; gap grows until consumer is restarted |
| `EventLog` retention period expired before audit consumer restart (watermark falls before earliest segment) | `AuditEventConsumer` on startup or tailer position check | ERROR logged with shard, expected position, earliest available position, and gap range; resume from earliest available segment; gap counter incremented; compliance alert if mode is not `NONE` | Operator sees ERROR; events in gap are permanently absent; investigation required |
| Clock anchor refresh fails (background thread delayed) | Anchor background thread — detects no update within threshold | Previously cached anchor remains in use; no action beyond bounded drift up to the refresh interval | Timestamps remain approximately correct; drift bounded by refresh interval |
| `RECOVERY_FENCE` sentinel encountered in `EventLog` | `AuditEventConsumer` during replay | Identifies orphan range between `eventLogSafePosition` and fence index; skips events in that range; continues processing from fence position onward | No duplicate records; no user-visible impact |
| Re-delivery of already-committed `(shard_id, event_seq_no)` on consumer restart | `AuditEventConsumer` — idempotent upsert `ON CONFLICT DO NOTHING` | Record silently discarded; watermark advanced normally | No user-visible impact; no duplicate in audit store |
| Session teardown (CoD) cancellation events arriving after session SPSC is discarded | `AuditEventConsumer` — events arrive from `EventLog` normally | Processed normally; cancel reason code derived from command type (`COD`); written to audit store | Cancelled records appear in audit store even for disconnected sessions |
| Compliance mode `MIFID2_RTS25` with nanotime anchor and refresh interval > 1000 ms | Startup validation in `AuditEventConsumer` | Process refuses to start; descriptive ERROR logged | Operator must correct configuration before the audit consumer will start |
| Compliance mode `MIFID2_RTS25` with nanotime anchor (not JNI) | Startup validation | WARN logged that nanotime anchor may not satisfy RTS 25 precision; process starts | Operator is informed; no forced exit |
| Gap detected in `event_seq_no` per shard by gap-detection job | Background gap-detection job | ERROR logged with shard identity and gap range; compliance alert counter incremented | Operator sees ERROR; no automatic remediation |
| Trade bust processed while audit consumer was down during original fill | `AuditEventConsumer` on restart | Both the original fill event and the TradeBust event are present in the `EventLog`; replayed in order; idempotent upsert handles original fill; TradeBust record written with correct `bustOrCorrectionRef` | Full audit trail intact; no missing or duplicate records |
| `EventLog` tailer for a newly added shard has no `audit_watermarks` row | `AuditEventConsumer` on startup | Treated as new shard; resume from earliest available log segment (position 0); `audit_watermarks` row inserted on first successful commit | No historical events missed unless segment 0 has been trimmed; operator informed via INFO log |

---

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [009 — Persistence and Recovery](../009-persistence/requirements.md) | The matching-layer `EventLog` is the authoritative source for audit events in Topology B/C. The `RECOVERY_FENCE` mechanism (Rule P-19) bounds the orphan event range the audit consumer must skip on recovery. |
| [015 — Audit Layer High Availability](../015-audit-ha/requirements.md) | Feature 015 defines the watermark, tailer, and catch-up recovery model that this feature extends. Feature 028 adds structured lifecycle records and timestamp fields on top of Feature 015's durability infrastructure. |
| [001 — CLOB Matching Engine](../001-clob-matching-engine/requirements.md) | The CLOB engine produces fill events consumed by the audit trail. Fill event granularity (one event per resting order consumed) governs the number of audit records per multi-level sweep. |
| [002 — Order Lifecycle](../002-order-lifecycle/requirements.md) | Order lifecycle state transitions define the set of event types covered by the audit trail. |
| [005 — FIX Session](../005-fix-session/requirements.md) | The session layer is the source of `receiptTimestampNs` and emits audit notifications for session-layer rejections via the MPSC rejection log. |
| [007 — Stop Order Trigger](../007-stop-order-trigger/requirements.md) | Stop trigger events produce two New execution reports (acceptance + trigger conversion), both requiring audit records with appropriate timestamps. |
| [008 — Cancel-on-Disconnect](../008-cancel-on-disconnect/requirements.md) | CoD cancellations produce `ExecType=Cancelled` events requiring audit records with `cancelReasonCode=COD`. |
| [020 — Kill Switch](../020-kill-switch/requirements.md) | Kill switch cancellations produce `ExecType=Cancelled` events requiring audit records with `cancelReasonCode=KILL_SWITCH`. |
| [022 — Trade Bust / Correction](../022-trade-bust-correction/requirements.md) | Trade busts and corrections require TradeBust and TradeCorrect audit records referencing the original fill and recording the operator identity. |
| [023 — Iceberg Orders](../023-iceberg-orders/requirements.md) | Iceberg refill events generate synthetic New commands in the matching layer; the audit trail records these as New events with the original `orderId`. |

---

## Open Questions

None. All design questions were resolved by the pre-decided choices and requirements analysis above.