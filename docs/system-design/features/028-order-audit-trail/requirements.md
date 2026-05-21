# Feature 028 — Order Audit Trail: Requirements

> See [design.md](design.md) for design decisions and approach.

---

## Derivation Notes

| Decision | Choice | Rationale |
|----------|--------|-----------|
| Timestamp capture layer(s) | Two canonical timestamps: session-layer receipt timestamp (nanosecond wall clock at FIX message parse) and matching-layer execution timestamp (nanosecond wall clock at the point the matching engine applies the command) | A single receipt timestamp cannot prove when matching occurred; a single execution timestamp cannot satisfy FIX session-layer receipt requirements of CAT and MiFID II RTS 25. Two timestamps give regulators both the client-facing and exchange-internal timing. |
| Clock source for nanosecond timestamps | Nanotime anchor pattern: wall-clock align by anchoring `System.nanoTime()` against `System.currentTimeMillis()` at capture time; refresh the anchor periodically to bound drift. Add a configuration option to switch to a JNI-based `clock_gettime(CLOCK_REALTIME)` source for strict MiFID II RTS 25 compliance in Topology C production deployments. | Works on any hardware without JNI, satisfying the majority of deployment targets. The JNI option is an opt-in upgrade path for regulatory environments that require provably wall-clock-aligned nanosecond precision. |
| Audit record schema | One row per lifecycle event (event-per-row): `(orderId, seqNo, eventType, receiptTimestampNs, executionTimestampNs, price, quantity, ...)`. Append-only writes, naturally idempotent. | Aligns with CAT submission format and handles partial fills cleanly. Each row is self-contained, idempotent on replay, and naturally auditable. Avoids the concurrency complexity of updating an existing row when fill state changes. |
| Scope of lifecycle stages | Externally-visible FIX execution report events only: ExecType New, PartialFill, Fill, Cancelled, Expired, Rejected, Replace. System-internal transitions that produce execution reports (stop trigger re-entry, iceberg refill, GTD expiry, CoD cancel, kill switch cancel) are included because they generate execution reports. No new event types required; reuses existing MatchingEvent stream with timestamp enrichment. | Regulators require records for every event that produces an execution report to a client. Internal transitions not visible to clients are out of scope, keeping the schema minimal and deterministic. |
| Timestamp propagation channel | Add `receiptTimestampNs` field to `MatchingCommand` (and its encoding), increasing `MatchingCommand` from 72 to 80 bytes. The matching layer includes the session-layer receipt timestamp in the `MatchingEvent` it emits, producing a single coherent audit record with both timestamps. | Propagating via `MatchingCommand` is the only mechanism that preserves causal alignment: the receipt timestamp is recorded at the session layer and flows forward through the sequencer log, guaranteeing that the matching layer can pair it with the execution timestamp it generates independently. No additional transport channel is required. |

---

## Rules

### Rule AT-1 — Receipt Timestamp Capture

The session layer captures a nanosecond-precision wall-clock timestamp (`receiptTimestampNs`) at the moment a FIX message is fully parsed and validated. This timestamp is captured before any pre-trade check or command encoding. It must be captured once per inbound FIX message; it is not regenerated at any later stage.

`receiptTimestampNs` is included in every `MatchingCommand` produced from that FIX message. For synthetic commands (e.g., GTD expiry, CoD cancel, kill switch cancel, stop trigger conversion) that originate in the matching layer rather than from a client FIX message, `receiptTimestampNs` is set to the nanosecond wall-clock time at which the matching layer generates the synthetic command. This preserves the two-timestamp invariant for all audit record types.

### Rule AT-2 — Execution Timestamp Capture

The matching layer captures a nanosecond-precision wall-clock timestamp (`executionTimestampNs`) immediately before it begins applying a command (i.e., before calling the matching engine's `submit()` or the order manager's cancel/replace logic). This timestamp is associated with every `MatchingEvent` produced from that command.

`executionTimestampNs` must be a single timestamp per command, even if the command produces multiple fill events (e.g., a multi-level sweep). All fill events from the same sweep share the same `executionTimestampNs`.

### Rule AT-3 — Timestamp Propagation

`receiptTimestampNs` is carried as a field in `MatchingCommand`, flowing through the sequencer log to the matching layer. The sequencer treats the field as opaque payload and does not modify it. The matching layer copies `receiptTimestampNs` from the `MatchingCommand` into every `MatchingEvent` it emits for that command. The `AuditEventConsumer` reads both timestamps from the `MatchingEvent` when constructing the audit record.

### Rule AT-4 — Clock Source: Nanotime Anchor (Default)

In all topologies, the default clock source for both `receiptTimestampNs` and `executionTimestampNs` uses the nanotime anchor pattern:

1. At the time of each timestamp capture, read `System.currentTimeMillis()` (wall clock, millisecond resolution) and `System.nanoTime()` (monotonic, nanosecond resolution) within the same observation.
2. The nanosecond wall-clock estimate is: `wallClockNs = currentTimeMillis × 1_000_000 + (nanoTime − anchorNanoTime)`, where `anchorNanoTime` is the `System.nanoTime()` value recorded during the most recent anchor refresh.
3. The anchor is refreshed at a configurable interval (`market.audit.clock.anchor-refresh-interval-ms`). Each refresh updates `anchorNanoTime` and the corresponding `anchorWallMs`. Between refreshes the monotonic offset is used to interpolate nanosecond timestamps from the millisecond wall clock, bounding drift to at most one anchor refresh interval.

### Rule AT-5 — Clock Source: JNI CLOCK_REALTIME (Optional, Topology C)

When `market.audit.clock.source=JNI_CLOCK_REALTIME`, the clock implementation calls `clock_gettime(CLOCK_REALTIME)` via JNI for both receipt and execution timestamps. This produces a timestamp directly anchored to the system real-time clock without drift accumulation between anchor refreshes.

The JNI clock source is the recommended configuration for Topology C production deployments requiring strict MiFID II RTS 25 compliance. When this option is absent or set to `NANOTIME_ANCHOR`, the default nanotime anchor pattern is used.

### Rule AT-6 — Audit Record Format

Each audit record contains the following fields. Field names are domain terms; wire encoding is defined in the tech-design:

| Field | Description |
|-------|-------------|
| `orderId` | Server-assigned order identity (signed 64-bit integer) |
| `seqNo` | Sequencer-assigned monotonic sequence number of the `MatchingCommand` that produced this event |
| `eventSeqNo` | Matching event log position of this event (zero in Topology A where no event log exists) |
| `eventType` | The execution type of this event: New, PartialFill, Fill, Cancelled, Expired, Rejected, Replace, TradeBust, TradeCorrect |
| `receiptTimestampNs` | Nanosecond wall-clock timestamp at session-layer FIX message parse (or synthetic command generation) |
| `executionTimestampNs` | Nanosecond wall-clock timestamp at matching-layer command application onset; zero when the event was produced entirely in the session layer (i.e., rejections that never reached the matching layer) |
| `instrumentId` | Integer instrument identifier |
| `side` | Buy or Sell |
| `fillPrice` | Fill price (fixed-point × 10,000); zero for non-fill events |
| `fillQuantity` | Fill quantity; zero for non-fill events |
| `leavesQuantity` | Remaining open quantity after this event |
| `cumulativeQuantity` | Total filled quantity to date after this event |
| `sessionId` | Session identity (upper 16 bits of `orderId`) |
| `clOrdId` | Client-assigned order identity at the time of the event (sourced from `OrderContext` in the session layer; populated by the audit consumer when session-layer context is available) |
| `accountId` | Integer account identity; zero if no account |
| `cancelReasonCode` | Cause code for Cancelled events: CLIENT_REQUEST, COD, GTD_EXPIRY, KILL_SWITCH, STOP_TRIGGER, IOC_RESIDUAL, FOK_RESIDUAL, MARKET_ORDER_NO_LIQUIDITY, COLLAR_BREACH, AUCTION_CANCEL, SMP_CANCEL, BUST; zero for non-cancel events |
| `bustOrCorrectionRef` | For TradeBust and TradeCorrect event types: the `eventSeqNo` of the original fill event being reversed or corrected; zero otherwise |
| `operatorId` | For TradeBust and TradeCorrect events: the operator identity string from the admin command; empty otherwise |

Records are written in strictly append-only fashion. No existing record is modified or deleted.

### Rule AT-7 — Covered Lifecycle Events

An audit record is written for every `MatchingEvent` with the following execution types:

| ExecType | Description | Notes |
|----------|-------------|-------|
| New | Order accepted and resting or immediately executed | Includes stop order acceptance, iceberg acceptance |
| PartialFill | Partial fill from matching | Includes stop trigger partial fill, iceberg clip fill |
| Fill | Full fill from matching | |
| Cancelled | Order cancelled for any reason | Reason encoded in `cancelReasonCode` |
| Expired | GTD order expired | |
| Rejected | Order rejected before or during matching | `executionTimestampNs` is zero if rejection occurred before the command reached the matching layer |
| Replace | Cancel/replace accepted | |
| TradeBust | Operator-initiated trade bust (Feature 022) | References original fill via `bustOrCorrectionRef` |
| TradeCorrect | Operator-initiated trade correction (Feature 022) | References original fill via `bustOrCorrectionRef` |

The audit layer does not add new event types. All covered events are produced by the existing `MatchingEvent` stream with timestamp enrichment.

### Rule AT-8 — Rejected Orders Without Execution Timestamps

Orders rejected entirely within the session layer (pre-trade check failure before the `MatchingCommand` is forwarded to the sequencer) do not reach the matching layer and therefore have no `executionTimestampNs`. For these events, `executionTimestampNs` is recorded as zero in the audit record, and `seqNo` is recorded as zero. `receiptTimestampNs` must still be recorded; it is the only timestamp available for session-layer rejections.

The session layer is responsible for emitting an audit event directly for session-layer rejections (i.e., without routing through the matching layer). The format is identical to AT-6 with `executionTimestampNs=0` and `seqNo=0`.

### Rule AT-9 — Storage Durability (Topology B/C)

In Topology B/C, `AuditEventConsumer` tails the matching-layer event log (the `EventLog`, per Feature 015) via an independent tailer per matching shard. The audit layer maintains a durable watermark per shard recording the event log position of the last audit record successfully written to the audit store.

The watermark is updated and persisted atomically after each record write (or batch of records). On restart, the audit layer resumes tailing from the last committed watermark. All events that occurred during the outage are processed in order; no event is silently omitted.

Audit records are written using an idempotent upsert keyed on `(shardId, eventSeqNo)`. Re-delivery of an already-committed event is silently discarded.

### Rule AT-10 — Storage Durability (Topology A)

In Topology A, `AuditEventConsumer` drains an in-memory queue. No watermark or durable catch-up is provided. Audit record durability is not required in the single-process topology.

### Rule AT-11 — Audit Store Schema

The audit store is an append-only relational table with the following logical schema:

```
audit_order_events (
  shard_id              integer        NOT NULL,
  event_seq_no          bigint         NOT NULL,
  order_id              bigint         NOT NULL,
  seq_no                bigint         NOT NULL,
  event_type            varchar(20)    NOT NULL,
  receipt_timestamp_ns  bigint         NOT NULL,
  execution_timestamp_ns bigint        NOT NULL,
  instrument_id         integer        NOT NULL,
  side                  char(1)        NOT NULL,
  fill_price            bigint         NOT NULL,
  fill_quantity         bigint         NOT NULL,
  leaves_quantity       bigint         NOT NULL,
  cumulative_quantity   bigint         NOT NULL,
  session_id            integer        NOT NULL,
  cl_ord_id             varchar(64),
  account_id            integer        NOT NULL,
  cancel_reason_code    varchar(40),
  bust_correction_ref   bigint         NOT NULL,
  operator_id           varchar(64),
  PRIMARY KEY (shard_id, event_seq_no)
)
```

Session-layer-only events (Rule AT-8) use `shard_id = -1` and `event_seq_no` assigned from a per-process monotonic counter. This ensures a unique primary key without colliding with matching-shard event log positions.

### Rule AT-12 — Off-Critical-Path Guarantee

The audit consumer runs on a dedicated thread (or process, in Topology B/C). It must not share a thread with the matching engine, session layer, or market data layer. The matching layer enqueues `MatchingEvent`s to the audit consumer via the same off-critical-path mechanism as the market data layer: an independently drained log or queue with drop-on-full semantics toward the audit consumer. The matching thread is never blocked waiting for the audit consumer.

### Rule AT-13 — Completeness in Topology B/C

In Topology B/C the matching-layer event log (`EventLog`) acts as a durable buffer between the matching layer and the audit consumer. Events are not lost during audit consumer downtime as long as the event log retention period has not expired. On audit consumer restart, it resumes from its watermark and processes all buffered events in log order. This guarantees exactly-once delivery to the audit store (watermark + idempotent upsert).

### Rule AT-14 — Multi-Shard Audit Consumption

In Topology B/C with multiple matching shards, `AuditEventConsumer` maintains one independent `EventLog` tailer and one watermark per shard. All shards are consumed by the same process instance. Audit records from different shards are written to the same audit store table, distinguished by `shard_id`.

### Rule AT-15 — Regulatory Compliance Mode

When `market.audit.compliance-mode=MIFID2_RTS25`, the following additional constraints apply:

1. The clock source must be set to `JNI_CLOCK_REALTIME` or the operator is warned at startup that the nanotime anchor may not satisfy RTS 25 precision requirements.
2. The anchor refresh interval (`market.audit.clock.anchor-refresh-interval-ms`) must be ≤ 1000 ms; the process warns and refuses to start if this constraint is violated while compliance mode is active and the nanotime anchor clock is selected.
3. The audit store must not have any gaps in `event_seq_no` per shard at EOD. A gap-detection job runs at configurable interval and logs `ERROR` with the shard and range if a gap is detected.

When `market.audit.compliance-mode=CAT`, the same constraints apply with respect to timestamp precision, but clock source is not mandated.

When `market.audit.compliance-mode=NONE` (default), no additional constraints are imposed.

### Rule AT-16 — Anchor Refresh and Drift Bound

The nanotime anchor is refreshed by a background thread at `market.audit.clock.anchor-refresh-interval-ms` intervals. If an anchor refresh fails (e.g., the background thread is delayed), the previously cached anchor remains in use. The maximum clock drift between two anchored observations is bounded by the anchor refresh interval.

At anchor refresh, the background thread records both a new `System.currentTimeMillis()` and a new `System.nanoTime()` atomically (within a single synchronized window) and publishes the updated anchor via a volatile write. Timestamp-capture code reads the anchor via a volatile read. No lock is held during timestamp capture itself.

### Rule AT-17 — Trade Bust and Correction Audit Records

When an operator initiates a trade bust (Feature 022), the audit consumer writes a TradeBust record for each affected order, referencing the `eventSeqNo` of the original fill record via `bustOrCorrectionRef`. The `operatorId` field is populated from the admin command.

When an operator initiates a trade correction, the audit consumer writes a TradeCorrect record similarly. The original fill record is never modified or deleted.

### Rule AT-18 — Kill Switch Cancellation Records

Orders cancelled by a kill switch command (Feature 020) produce `ExecType=Cancelled` `MatchingEvent`s in the normal matching event stream. The audit consumer writes a Cancelled record for each such order with `cancelReasonCode=KILL_SWITCH`. No special handling is required at the matching layer; the `cancelReasonCode` is derived from the command type (`KILL_SWITCH_SESSION`, `KILL_SWITCH_FIRM`, or `KILL_SWITCH_ACCOUNT`) when mapping the `MatchingEvent` to an audit record.

### Rule AT-19 — Query and Access

The audit store must support the following query patterns at minimum:

1. All events for a given `orderId`, ordered by `event_seq_no` ascending.
2. All events for a given `instrumentId` and time window (using `execution_timestamp_ns` for matching-layer events, `receipt_timestamp_ns` for session-layer-only events), ordered by timestamp ascending.
3. All events of a given `eventType` within a time window.
4. Lookup of a specific event by `(shard_id, event_seq_no)` (primary key).

No real-time query API is provided in v1. All access is direct to the audit store (relational database).

### Rule AT-20 — Log Replay Safety

During matching-layer crash recovery (Feature 009), the audit consumer must not re-write records that were already committed before the crash. The idempotent upsert on `(shard_id, event_seq_no)` absorbs re-delivered events without error. The audit consumer's watermark is updated only after a successful write; events between the watermark and the log tail are replayed from scratch on restart.

The `RECOVERY_FENCE` marker in the event log (Feature 009 Rule P-19) bounds the orphan event range from a partial prior execution. The audit consumer skips events with `event_seq_no` falling in the orphan range (between `eventLogSafePosition` and the RECOVERY_FENCE index) as these represent partially-applied commands that were re-applied after recovery and will appear again at their correct post-fence positions.

### Rule AT-21 — Session-Layer Rejection Emission

For orders rejected at the session layer before a `MatchingCommand` is produced, the session layer enqueues a lightweight audit notification directly to the audit consumer's inbound channel (separate from the matching event log path). This notification carries all AT-6 fields, with `executionTimestampNs=0`, `seqNo=0`, and `shard_id=-1`. In Topology A, this is an in-memory queue; in Topology B/C, this is a separate per-session lightweight channel to the audit process.

---

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-AT-01 | A new limit order that rests in the book produces one audit record with `eventType=New`, non-zero `receiptTimestampNs`, non-zero `executionTimestampNs`, and correct `orderId`, `seqNo`, `instrumentId` | Integration |
| AC-AT-02 | A partial fill produces one audit record per fill event, each with `eventType=PartialFill`, correct `fillPrice`, `fillQuantity`, `leavesQuantity`, `cumulativeQuantity` for both the aggressor and resting orders | Integration |
| AC-AT-03 | A full fill produces an audit record with `eventType=Fill` and `leavesQuantity=0` | Integration |
| AC-AT-04 | A cancelled order produces an audit record with `eventType=Cancelled` and a non-empty `cancelReasonCode` | Integration |
| AC-AT-05 | A GTD order expired by the matching layer produces an audit record with `eventType=Expired` | Integration |
| AC-AT-06 | An order rejected at the session layer (pre-trade check failure) produces an audit record with `eventType=Rejected`, non-zero `receiptTimestampNs`, `executionTimestampNs=0`, and `seqNo=0` | Integration |
| AC-AT-07 | A cancel/replace accepted by the matching layer produces an audit record with `eventType=Replace` | Integration |
| AC-AT-08 | `receiptTimestampNs` is strictly earlier than `executionTimestampNs` for every order that reaches the matching layer (after accounting for clock noise; tolerance: 1 ms) | Integration |
| AC-AT-09 | All fill events produced by a single multi-level sweep share the same `executionTimestampNs` | Unit |
| AC-AT-10 | In Topology B/C, after an audit consumer restart, all events that occurred during the outage appear in the audit store; none are omitted or duplicated | Integration |
| AC-AT-11 | Re-delivery of an already-committed `(shard_id, event_seq_no)` record is silently discarded (idempotent upsert) | Unit |
| AC-AT-12 | A trade bust (Feature 022) produces a TradeBust audit record with non-empty `bustOrCorrectionRef` pointing to the original fill's `event_seq_no`, and non-empty `operatorId` | Integration |
| AC-AT-13 | A trade correction (Feature 022) produces a TradeCorrect audit record with non-empty `bustOrCorrectionRef`; the original fill record is not modified | Integration |
| AC-AT-14 | Orders cancelled by a kill switch command produce Cancelled audit records with `cancelReasonCode=KILL_SWITCH` | Integration |
| AC-AT-15 | CoD-cancelled orders produce Cancelled audit records with `cancelReasonCode=COD` | Integration |
| AC-AT-16 | Stop-trigger conversion produces two audit records: one New for the stop order acceptance (stop resting in stop list) and one New for the converted order (market or limit), followed by appropriate fill or cancel records | Integration |
| AC-AT-17 | In Topology B/C with multiple matching shards, each shard's events appear in the audit store with their correct `shard_id`; no cross-shard `event_seq_no` collision | Integration |
| AC-AT-18 | Nanotime anchor is refreshed at the configured interval; timestamp drift between consecutive captures does not exceed the anchor refresh interval plus 2 ms tolerance | Unit |
| AC-AT-19 | When `market.audit.clock.source=JNI_CLOCK_REALTIME`, timestamps use `clock_gettime(CLOCK_REALTIME)`; when absent or `NANOTIME_ANCHOR`, timestamps use the nanotime anchor pattern | Unit |
| AC-AT-20 | `market.audit.compliance-mode=MIFID2_RTS25` with nanotime anchor and anchor refresh interval > 1000 ms: process refuses to start with descriptive error | Unit |
| AC-AT-21 | Query by `orderId` returns all lifecycle events for that order in `event_seq_no` ascending order | Integration |
| AC-AT-22 | Query by `instrumentId` and timestamp range returns all events within the range, including session-layer rejections | Integration |
| AC-AT-23 | Audit consumer does not block or slow the matching thread; matching throughput is unaffected by audit consumer backpressure | Integration |
| AC-AT-24 | In Topology B/C, audit consumer watermark survives process restart; after restart the consumer resumes from the watermark position | Integration |
| AC-AT-25 | Orphan events in the matching event log (in the RECOVERY_FENCE range) are skipped by the audit consumer and do not produce duplicate records | Integration |
| AC-AT-26 | An iceberg order's hidden clip refill produces an audit record with `eventType=New` (same `orderId`, representing the refreshed displayed quantity) consistent with the execution report sent to the participant | Integration |
| AC-AT-27 | Event log retention period expiry before audit consumer restart: ERROR logged with gap range; audit consumer resumes from earliest available position; gap is reported | Integration |

---

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.audit.clock.source` | `NANOTIME_ANCHOR`, `JNI_CLOCK_REALTIME` | `NANOTIME_ANCHOR` | Clock source for nanosecond timestamp capture. `JNI_CLOCK_REALTIME` requires a native library on the classpath. |
| `market.audit.clock.anchor-refresh-interval-ms` | integer ≥ 1 | `100` | Interval in milliseconds between nanotime anchor refreshes. Bounds the maximum clock drift when using `NANOTIME_ANCHOR`. Must be ≤ 1000 when `market.audit.compliance-mode=MIFID2_RTS25` and clock source is `NANOTIME_ANCHOR`. |
| `market.audit.compliance-mode` | `NONE`, `MIFID2_RTS25`, `CAT` | `NONE` | Regulatory compliance mode. Activates additional startup validation and runtime checks. |
| `market.audit.store.batch-size` | integer ≥ 1 | `100` | Number of audit records to accumulate before a batch write to the audit store. Larger values improve throughput at the cost of increased watermark lag. |
| `market.audit.store.flush-interval-ms` | integer ≥ 1 | `50` | Maximum time in milliseconds before a partial batch is flushed to the audit store, even if `batch-size` has not been reached. |
| `market.audit.ha.max-consecutive-corrupt-entries` | integer ≥ 1 | `3` | Number of consecutive corrupt event log entries before FATAL and process exit. |
| `market.audit.compliance.gap-check-interval-ms` | integer ≥ 1 | `60000` | Interval in milliseconds between gap-detection scans (active only when `compliance-mode` is not `NONE`). |
| `market.persistence.audit-log-retention-days` | integer ≥ 1 | required | Event log retention period. Directly bounds the maximum restorable catch-up window for the audit consumer after an outage. |

---

## Edge Cases

- **Orders rejected before sequencing (no `executionTimestampNs`):** Orders that fail pre-trade checks in the session layer never produce a `MatchingCommand` or reach the sequencer. Their audit record has `executionTimestampNs=0` and `seqNo=0`. The session layer emits the audit notification directly. See Rule AT-8 and Rule AT-21.

- **Orders cancelled by kill switch:** The matching layer processes the kill switch command and emits `ExecType=Cancelled` events for each affected resting order. These flow through the standard event log to the audit consumer. `cancelReasonCode=KILL_SWITCH` is derived from the command type. See Rule AT-18.

- **Trade bust interaction:** A bust does not modify the original fill record. The audit consumer writes a new TradeBust record referencing the original. If the audit consumer is restarted between the original fill and the bust, both the original fill and the TradeBust are replayed from the event log and written correctly; the idempotent upsert ensures no duplication. See Rule AT-17.

- **Trade correction interaction:** Identical to the bust case. The original fill record is immutable. The correction is a new record. See Rule AT-17.

- **Clock anchor refresh during high-throughput period:** The anchor is read via volatile load at capture time. A refresh that occurs between two captures on the same matching thread may produce a small discontinuity (the new anchor's wall-clock estimate may differ slightly from the old one). This is expected and acceptable; both timestamps remain monotonically non-decreasing for the purpose of regulatory reporting (the system does not guarantee strict monotonicity of nanosecond timestamps across anchor refreshes, only approximate wall-clock alignment bounded by the refresh interval).

- **Concurrent audit writes from session-layer rejections and matching-layer events:** Session-layer rejections use `shard_id=-1` and a per-process sequence counter; they never collide with matching-layer events keyed on positive `shard_id` values. The audit store's primary key `(shard_id, event_seq_no)` is globally unique by construction.

- **Event log watermark falls before earliest retained log segment:** The audit consumer logs an ERROR with the gap range (shard id and sequence range), resumes from the earliest available log position, and increments a gap counter. The operator is responsible for investigating any missed events. If `compliance-mode` is not `NONE`, the ERROR is also recorded as a compliance alert.

- **Audit consumer restart during matching-layer recovery (Topology B/C):** The matching layer appends a `RECOVERY_FENCE` sentinel to the event log at startup. Events between `eventLogSafePosition` and the fence index are orphans from the prior partial execution. The audit consumer skips this range when it encounters the fence during log replay, preventing duplicate records for commands that were re-executed after recovery. See Rule AT-20.

- **Single corrupt event log entry at the tail (crash-truncated write):** WARN logged, the entry skipped, the corrupt-entry counter incremented. This is expected after a matching-layer crash. The audit consumer continues normally.

- **Multiple consecutive corrupt event log entries:** If the count of consecutive corrupt entries exceeds `max-consecutive-corrupt-entries`, the audit consumer logs FATAL and exits. This indicates systemic corruption beyond a clean tail truncation and requires operator investigation.

- **Session disconnect (CoD) cancels arriving after the session's SPSC queue has been discarded:** These `ExecType=Cancelled` events are routed directly to the off-critical-path audit queue by the matching layer (same as any other matching event). The audit consumer receives and records them normally even though the session layer's SPSC is gone.

- **Iceberg order refill events:** Each iceberg clip refill produces a synthetic NewOrder command inside the matching layer. This command carries `receiptTimestampNs` set to the time the matching layer generates the synthetic command (Rule AT-1). The resulting audit record has `eventType=New` with the same `orderId` as the original iceberg order, allowing reconstruction of the full iceberg lifecycle.

---

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [009 — Persistence and Recovery](../009-persistence/requirements.md) | The matching-layer `EventLog` is the authoritative source for audit events in Topology B/C (per P-04). The `RECOVERY_FENCE` mechanism (Rule P-19) bounds the orphan event range the audit consumer must skip. Event log retention bounds the maximum restorable catch-up window. |
| [015 — Audit Layer High Availability](../015-audit-ha/requirements.md) | Feature 015 defines the watermark, tailer, and catch-up recovery model that Feature 028 extends. Feature 028 adds structured lifecycle records and timestamp fields on top of Feature 015's durability infrastructure. |
| [001 — CLOB Matching Engine](../001-clob-matching-engine/requirements.md) | The CLOB engine produces the fill events (`ExecType` values) consumed by the audit trail. Fill event granularity (one event per resting order consumed) governs the number of audit records per multi-level sweep. |
| [002 — Order Lifecycle](../002-order-lifecycle/requirements.md) | Order lifecycle state transitions (New, PartialFill, Fill, Cancelled, Expired, Rejected, Replace) define the set of event types covered by the audit trail. |
| [005 — FIX Session](../005-fix-session/requirements.md) | The session layer is the source of `receiptTimestampNs` and is responsible for emitting audit notifications for session-layer rejections. |
| [007 — Stop Order Trigger](../007-stop-order-trigger/requirements.md) | Stop trigger events produce two New execution reports (acceptance + trigger conversion), both of which require audit records with appropriate timestamps. |
| [008 — Cancel-on-Disconnect](../008-cancel-on-disconnect/requirements.md) | CoD cancellations produce `ExecType=Cancelled` events that require audit records with `cancelReasonCode=COD`. |
| [020 — Kill Switch](../020-kill-switch/requirements.md) | Kill switch cancellations produce `ExecType=Cancelled` events that require audit records with `cancelReasonCode=KILL_SWITCH`. |
| [022 — Trade Bust / Correction](../022-trade-bust-correction/requirements.md) | Trade busts and corrections require TradeBust and TradeCorrect audit records referencing the original fill and recording the operator identity. |
| [023 — Iceberg Orders](../023-iceberg-orders/requirements.md) | Iceberg refill events generate synthetic New commands in the matching layer; the audit trail records these as New events with the original `orderId`. |
