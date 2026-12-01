# Feature 009 — Persistence and Crash Recovery: Requirements

> See [design.md](design.md) for design decisions and approach.
> See also: [../../system/decisions/005-persistence-recovery.md](../../system/decisions/005-persistence-recovery.md)
> For warm standby and rolling update requirements, see [../012-matching-ha/requirements.md](../012-matching-ha/requirements.md).

---

## Rules

### Rule P-01 — Durable Command Log

The **sequencer** assigns a monotonic sequence number to every `MatchingCommand` and appends the resulting `SequencedCommand` to a durable command log before the matching layer receives it; the log survives both sequencer and matching process restarts.

### Rule P-02 — Idempotent Replay

The matching layer tracks the last-applied sequence number; on replay it skips any command whose sequence number is <= last-applied, making replay idempotent regardless of how many times a command appears in the log.

**Edge case — crash during recovery:** recovery applies the commands to fresh in-memory state, so a crash during recovery leaves nothing applied twice: the next start rebuilds again from the snapshot and the log. The events recovery itself writes (P-04) carry their commands (P-03), so the next recovery takes them as written.

### Rule P-03 — Each Event Says Which Command Wrote It

*(T-0404. Until T-0210 this rule was a watermark file of `lastAppliedCommandSeqNo` and `eventLogSafePosition`; T-0210 removed it, and recovery now starts from the venue snapshot, P-05.)*

Every event-log record carries the sequence number of the command that wrote it and the record's index within that command (from 0). Only the events the command itself determines are counted: those its application makes on every instrument it reaches, in order, a fan-out command's acknowledgement included. Events a replay of the command would not make again carry no command: an instrument's state announcement (made inside a command when the command creates the instrument), its best prices, a standby's promotion output, and an event written by another thread (an administrative bust or correction). The recovery fence (P-19) carries the last command recovery applied.

A record written before T-0404 has neither field; readers that do not use them are unaffected (they come last in the record).

### Rule P-04 — Durable Event Log

The matching layer appends every produced `MatchingEvent` to a durable event log; this log is the authoritative source for the `market-audit` module and for the session layer's reports (ADR 045). A command is written to the command log (P-01) before it is applied, and its events are appended as it is applied, so a process that stops in between leaves a command in the command log whose events are not all in the event log. Recovery writes them (T-0404):

1. It reads the event log back from its tail to the last record that says how far its commands' events go (P-03): the last counted record gives the last command `L` with events and how many of them, `k`, were written; a fence (P-19) says every command up to the one it names has its events.
2. It replays the commands before `L` without writing events (state only), then command `L` with its events written except the first `k`, which the log holds, then every later command with its events written, all before the fence.
3. Before writing the rest of `L`, it checks that the last event it makes again is the one the log holds (its type, order, exec type, fill id, quantities). If not, or if `L` makes fewer than `k` events, nothing more of `L` is written (WARN): a decision that reads the clock (an auction deadline, a circuit breaker's window) may come out otherwise on replay, and replay is exact only for decisions that don't.

So every command in the command log has its events in the event log exactly once, the ones written before the stop not again. Where the event log is not the journal the session layer reads (ADR 045: `ROLE_DRIVEN` with persistence), or the process does not hold the matching lease, recovery replays without writing, and says (WARN) which commands' events are lost. A log whose tail was written before T-0404 is replayed without writing once (WARN).

### Rule P-05 — Periodic Snapshots

The matching layer writes a snapshot of each instrument's order book and stop list at a configurable interval; each snapshot records the sequencer-log position at the time it was taken.

**Phase 2 failure (normal operation):** if the background `SnapshotIoThread` encounters a disk error during snapshot write, it logs WARN, releases the snapshot buffer back to the pool, does not notify the log-trimmer, and retries at the next scheduled snapshot interval. Not notifying the log-trimmer ensures that command log segments are never trimmed against a snapshot that was never successfully written.

**Phase 2 failure during graceful shutdown:** if `SnapshotIoThread` encounters a disk error while completing the terminal shutdown snapshot, it logs WARN, does not notify the log-trimmer, and exits without retry. The process proceeds to the next shutdown step (async log flush) without waiting for a successful snapshot. Command log retention ensures recovery remains possible from the command log; the failed shutdown snapshot is not used.

### Rule P-06 — Snapshot Recovery

On restart, the matching layer loads the latest valid snapshot for each instrument and replays commands from the sequencer log starting at the snapshot's recorded sequencer position; if no snapshot exists, replay begins from the start of the log.

### Rule P-07 — Log Segment Deletion

After a snapshot is confirmed valid, sequencer log segments whose end position precedes the snapshot position are eligible for deletion; the audit/event log has an independent configurable retention period.

### Rule P-07a — Audit Consumer Watermark Guard for Event Log Segment Deletion

No event log segment is deleted before **both** of the following conditions are satisfied:

(a) The segment's age exceeds `market.persistence.audit-log-retention-days`.
(b) The audit consumer watermark has advanced past the segment's end position (i.e. all fill events in the segment have been committed to the trade record store).

If condition (a) is met but condition (b) is not (i.e. the audit consumer is offline or lagging), the log-trimming job must **not** delete the segment. Instead it emits a `WARN` identifying the segment, the audit consumer's last-known watermark, and the gap in events.

If the audit consumer has been offline long enough that the un-deletable segments accumulate for more than `market.persistence.audit-offline-max-hours` beyond their age threshold, the log-trimming job emits `FATAL` and exits. An operator must intervene; a regulatory record-keeping gap must never be created silently.

**Rationale:** `audit-log-retention-days` is chosen to keep event log segments available long enough for the audit consumer to process them. If the audit consumer is offline for longer than the retention period, age-based deletion would permanently erase unread audit data — a regulatory compliance failure. The two-condition guard ensures deletion never races ahead of the audit consumer.

### Rule P-07b — Standby Watermark Guard for Command Log Segment Deletion (Topology B only)

No command log segment is deleted before **both** of the following conditions are satisfied:

(a) The segment's age exceeds `market.persistence.command-log-min-retention-days`.
(b) The standby's `lastAppliedCommandSeqNo` has advanced past the segment's end sequence number. *(Not built: the standby watermark file this read went with P-03's watermark, T-0210, and no segment is deleted today: the command log is kept in full.)*

If condition (a) is met but condition (b) is not (i.e. the standby is offline or lagging), the log-trimming job must **not** delete the segment. Instead it emits a `WARN` identifying the segment, the standby's last-known `lastAppliedCommandSeqNo`, and the gap.

If condition (b) cannot be satisfied for more than `market.persistence.standby-max-lag-days` (default: same value as `command-log-min-retention-days`) beyond the age threshold, the log-trimmer emits `WARN` and **proceeds with deletion anyway** — a standby offline beyond the combined window is considered degraded and will require a manual snapshot-based resync on restart. This is a `WARN`, not `FATAL`: the primary's correctness is unaffected; only standby incremental recovery capability is impacted.

**Topology B only.** This rule applies only in Topology B (single machine, multiple processes), where the primary and standby share the same filesystem and the standby's watermark file is readable at a known local path. `market.persistence.standby-watermark-path` is required when `market.matching.topology=B` and is silently ignored in Topology A or C.

**Asymmetry with P-07a:** Rule P-07a uses FATAL when its guard cannot be satisfied because deleting unread audit data is a regulatory compliance failure. Rule P-07b uses WARN + proceed because the consequence is operational only — the standby must rebuild from a snapshot; the primary is unaffected. This asymmetry is intentional.

**Topology C accepted risk:** In Topology C (separate machines), the standby's watermark file is on a different host and is not accessible to the log-trimmer without a reverse-channel protocol. Rule P-07b therefore does not apply in Topology C. The two-day floor (`command-log-min-retention-days`) is the sole guard. Operators deploying Topology C must size `command-log-min-retention-days` ≥ their expected maximum planned standby outage duration plus one day of margin. `MarketConfigValidator` emits a WARN at startup if `market.matching.topology=C` and `command-log-min-retention-days < 3`.

### Rule P-08 — Session Layer Persistence

> **Note:** Feature 014 Rules SL-01..SL-05 are the authoritative specification for session-layer persistence and recovery. Rule P-08 is a summary only and may lag the authoritative source. Refer to [../014-session-ha/requirements.md](../014-session-ha/requirements.md) for normative requirements.

The session layer persists the `OrderContext` store to a Chronicle Queue append log; on restart the store is fully rebuilt by replaying the log (hard requirement -- partial recovery is not acceptable); in addition, the session layer catches up on fills from the matching-layer event log from its last watermark position before accepting Logon requests (see [../014-session-ha/requirements.md](../014-session-ha/requirements.md) SSL-01..SL-04).

### Rule P-09 — Topology Applicability

Persistence is active only in Topology B (multi-process, single machine) and Topology C (multi-machine); Topology A (single process) remains fully in-memory.

### Rule P-10 — Recovery Time Target

The system targets recovery fast enough that FIX clients experience only a brief TCP disconnect and reconnect via standard FIX sequence-number resynchronisation; the session layer gates new Logon requests until the matching layer signals recovery is complete if replay takes longer than expected.

### Rule P-11 — Standby Log Tailing

In Topology B/C, the standby matching process continuously tails the sequencer log via `SequencerLogTransport`; it maintains a complete, up-to-date order book, writes all produced events to its local event log, and routes events to a null SPSC sink (no session-layer delivery) until it acquires the matching-layer lease. Writing to the local event log during standby operation ensures event log continuity across failover: events for commands applied during the standby window are present in the standby's local event log and fully available to the session layer and audit consumer after promotion. Because the matching engine is deterministic, the standby's event log is a byte-identical replica of the primary's.

### Rule P-12 — Sequencer Sequence Number Persistence

The sequencer persists the last-assigned sequence number in a `SequenceNumberStore` metadata file as a fast-startup cache. **Write order is: Chronicle Queue append first, then `SequenceNumberStore` update.** This guarantees the store can lag the log but can never lead it.

**File format:** a single 8-byte big-endian `long` (the last assigned sequence number). Written via `FileChannel.write()` followed by `FileChannel.force(true)` (explicit fsync) **on graceful shutdown only** — not per-command. The file is located at `market.persistence.sequence-number-store-path` (default: `{command-log-dir}/seqno.dat`). If the file is absent on startup, the sequencer treats the stored value as 0 (no prior sequence number) and reads the authoritative value from the Chronicle Queue log tail. If the file is not exactly 8 bytes (corrupt or truncated write), the sequencer logs a WARN, treats the stored value as 0, and uses the log-tail value.

**This write is not on the per-command hot path.** A per-command fsync at typical sequencer throughput (10,000+ commands/second) would add 500 ms–2,000 ms of blocking I/O per second and catastrophically violate the N-01 latency budget. No per-command fsync is needed: the authoritative sequence number is always recoverable from the Chronicle Queue log tail, and Chronicle Queue's page-cache durability is sufficient for process-crash recovery (R-006). On crash recovery, the sequence number is read directly from the log tail — the `SequenceNumberStore` is a fast-startup optimisation only and may lag the log tail after an unclean shutdown.

On restart, the sequencer reads the sequence number from the tail of the Chronicle Queue log (the `seqNo` field of the last appended `SequencedCommand` entry) — this is the authoritative restart position. The `SequenceNumberStore` is read as a consistency check only: if the stored value exceeds the log-tail value, this indicates an interrupted append (the process crashed between writing the store and completing the log append); the sequencer logs a WARN and uses the log-tail value. The sequencer resumes appending from `logTailSeqNo + 1`.

**Fsync policy and RPO:** Chronicle Queue uses page-cache-only writes (no explicit per-entry fsync). On a process crash (JVM termination, SIGKILL), the page-cache is intact and the log is fully durable. On a machine crash (kernel panic, power loss), the last page-cache flush interval of writes (typically ≤30s on Linux) may be lost. This is an explicitly accepted risk (R-006); operators requiring zero RPO on machine crash should configure the OS for synchronous writes or use a persistent memory device.

### Rule P-18 — Topology C: Event Log Relay

In Topology B (single machine), the session layer and audit consumer access the matching layer's event log directly as a local Chronicle Queue tailer — both processes share the same filesystem.

In Topology C (multi-machine), the event log files reside on the matching layer's host. Consumers on remote hosts (session layer, audit consumer) cannot open Chronicle Queue files via `FileChannel` across the network. Access is mediated by a dedicated `EventLogRelayServer` component hosted by the matching layer process.

**`EventLogRelayServer`** is a background thread on the matching layer that:
1. Maintains a Chronicle Queue tailer on the local event log per shard.
2. Listens on a configurable TCP endpoint (`market.persistence.event-log-relay.port`).
3. Accepts point-to-point connections from session and audit consumers.
4. On each connection, reads a `(shardId, startPosition)` request and streams `MatchingEvent` entries from `startPosition` to the current log tail, then continues in live-tail mode until the consumer disconnects.
5. Is stateless — it carries no consumer state; any consumer may reconnect at any position.

**Both primary and standby run the relay:** In Topology C, `EventLogRelayServer` starts on application startup for both the primary and standby matching processes. Both have access to the same local Chronicle Queue files (both are tailing the sequencer log from startup). When the standby promotes to primary, its relay continues running without interruption — there is no failover window during which the relay is unavailable.

**Host discovery via etcd:** In Topology C, `EventLogRelayTransport` does not read a static `event-log-relay.host` config key. Instead, it reads the active relay address from etcd at connection time using a well-known key (`/market/{shard}/relay-address`), populated by the matching layer process when it starts. On promotion, the new primary writes its own address to that key before opening its relay listen socket. Consumers that lose their connection to the old primary's relay reconnect by reading the etcd key and connecting to the new address. This uses the same etcd cluster already required for matching-layer lease management (ADR-011, ADR-013).

**Why point-to-point (not Aeron MDC multicast):** catch-up replay requires per-consumer positioning — each consumer has a different watermark value as its start position. Multicast delivers to all subscribers at the same position; it cannot serve different consumers from different historical positions simultaneously. Point-to-point TCP is the correct topology for this use case. See ADR-013 for the full options analysis.

**`EventLogRelayTransport`** is the consumer-side `Transport` implementation used by the session layer (`ExecutionReportBuilder`) and audit consumer (`AuditEventConsumer`) in Topology C. It replaces the local `ChronicleQueueTailer` without changing any of the consumer code: both implement the same tailer interface. In Topology B the local tailer is used; in Topology C the relay transport is selected by `market.topology=multi-machine`.

**Recovery startup failure behaviour:** if `EventLogRelayServer` is unreachable at session or audit startup, the consumer logs WARN, retries with bounded exponential backoff (`backoff-initial-ms` doubling up to `backoff-max-ms`), and keeps `RecoveryHealthIndicator` PENDING. No catch-up proceeds until the relay is available. This is a deliberate safety gate — bypassing recovery to avoid the relay would produce incorrect dedup guards and missing fill reports. `MarketConfigValidator` emits a WARN at startup when `backoff-max-ms × 2 > market.session.recovery-timeout-seconds` (when non-zero), because that configuration risks the session process timing out before achieving a second retry.

**Mid-stream partition behaviour:** if the relay connection drops while the session layer is already in live-tail mode (recovery complete, Logon gate open), `EventLogRelayTransport` reconnects silently using the last acknowledged event's Chronicle Queue index as the handshake start position. The `RecoveryHealthIndicator` is **not** moved back to PENDING during the reconnect window; the Logon gate remains open and client FIX sessions are not disconnected. Fill events in-flight at the time of disconnection are re-delivered from the new connection; `eventSeqNo` dedup (Rule P-17) discards any duplicates. If the reconnect window exceeds `backoff-max-ms × 5` (default 25 seconds at the 5 s cap), the indicator moves to DEGRADED and a WARN metric is emitted; client sessions remain connected.

**v1 scope note:** `EventLogRelayServer` is specified here for documentation completeness and to unblock Topology C design. Its implementation is a v1 deliverable for any deployment requiring Topology C. Topology B deployments (single-machine multi-process) are unaffected and require no relay.

### Rule P-13 — Standby Pre-Established Connections

In Topology B/C, the standby matching process pre-establishes outbound `Transport<MatchingEvent>` connections to all session layer endpoints at standby startup; on lease acquisition no connection setup is required and event routing begins immediately.

### Rule P-14 — Stop Order Trigger During Standby

In Topology B/C, stop orders whose trigger condition is met while the process is in standby role are held in `TRIGGERED_PENDING` state; on lease acquisition the new primary submits synthetic commands for all `TRIGGERED_PENDING` stops before processing further sequencer log entries; duplicate synthetic commands (from a crashed primary that had already submitted them) are made idempotent by the `OrderManager` state machine.

**Cascade behaviour:** Synthetic commands are only re-submitted for stops in `TRIGGERED_PENDING` state at recovery time. Cascade effects from those synthetic commands (i.e., further stop triggers that result from the re-submitted market or limit orders filling) are handled by the normal stop trigger path (Rule F-13 in Feature 007) rather than by direct recovery replay. The recovery step submits one synthetic command per `TRIGGERED_PENDING` stop; subsequent cascades proceed as they would in normal operation.

**TRIGGERED_PENDING stops and standby crash:** `TRIGGERED_PENDING` stops survive a standby crash via event log replay. On standby promotion, the new primary replays the event log from the last known watermark; stop orders in `TRIGGERED_PENDING` state are reconstructed by replaying the `STOP_TRIGGERED` event that preceded the crash. No separate stop-list persistence file is required.

### Rule P-15 — Reference Price Persistence

The session layer persists per-instrument last-trade reference prices (both CLOB and RFQ venue slots) to durable storage at market close and graceful shutdown; on startup these prices are loaded into `LastTradePriceCache` before the event-log catch-up phase, providing a cold-start fallback for the price-protection collar (R9), pre-trade price band (P-3), notional check (N-1), and stop-price sanity (C-1); the storage backend is `FILE` or `JDBC`, selected by `market.session.reference-price.store-type`; this persistence is independent of `market.persistence.enabled` and is active in all topologies including Topology A (see [ADR 012](../../system/decisions/012-reference-price-persistence.md)).

> **Operator requirement — corporate action price adjustment:** Operators must clear `ReferencePriceStore` for instruments subject to corporate actions that materially change the instrument price (e.g., stock split, rights issue, dividend adjustment) before market open. Failure to do so may cause stale reference prices to trigger false price-band rejections (P-3) or false stop-price sanity failures (C-1) in the post-action trading session. The admin API (Feature 021) provides a `DELETE /admin/reference-price/{instrumentId}` endpoint for this purpose.

### Rule P-16 — OrderContext Log Compaction

The `OrderContextStore` Chronicle Queue append log must be compacted to prevent unbounded replay time. Compaction is triggered by one of two mechanisms, selected automatically based on whether a scheduled trading close is configured (P-16a), and writes a binary `OrderContextSnapshot` file from which replay begins on next restart (P-16b).

**P-16a — Trigger selection** (controlled by `market.session.context-log-compaction-strategy`):
- `MARKET_CLOSE` (default, Option A — EOD truncation): compaction is triggered by `TradingScheduler` at market close, after all EOD `CancelAll` processing is complete. Requires `market.pre-trade.trading-hours.close` to be configured; `MarketConfigValidator` rejects the combination where `trading-hours.close` is absent.
- `PERIODIC` (Option B — periodic snapshot): compaction is triggered by a timer at `market.session.order-context.snapshot-interval-seconds`; use for 24/7 markets where no scheduled market close exists.

**P-16b — Snapshot content:**
- Option A snapshot contains only TERMINAL entries within the last `market.session.clordid-dedup-window-hours` hours (for `ClOrdID` D-1 duplicate detection); no live orders (all cancelled by EOD `CancelAll`).
- Option B snapshot contains all live `OrderContext` entries plus TERMINAL entries within the D-1 window.

**P-16c — Log segment deletion:**
- Option A: all Chronicle Queue log segments are deleted after snapshot fsync; log starts fresh for the next trading day.
- Option B: Chronicle Queue log segments whose end position predates both the snapshot position and the D-1 window boundary are eligible for deletion.

**P-16d — Recovery:** on restart, `OrderContextStore` loads the latest valid `OrderContextSnapshot`, verifies its CRC32, and replays only Chronicle Queue log entries after the snapshot's recorded log position. If no valid snapshot exists, replay begins from the start of the log (degraded mode).

### Rule P-17 — MatchingEvent Dedup on SPSC Hot Path

Every `MatchingEvent` carries a monotonically increasing `eventSeqNo` field equal to its Chronicle Queue index in the matching event log. `EventLogWriter` assigns this value immediately after each append (P-17a).

The session layer maintains a per-shard `lastProcessedEventSeqNo` in memory. On receiving any `MatchingEvent`, if `event.eventSeqNo <= lastProcessedEventSeqNo[shard]`, the event is silently discarded and `session.event.duplicate.total` is incremented (P-17b). This guard eliminates duplicate `ExecutionReport` delivery to FIX clients after an unplanned matching-layer failover.

In Topology A (no event log), `eventSeqNo` is set to 0 and the guard is disabled (P-17c). On session layer restart, `lastProcessedEventSeqNo` is initialised to the `eventSeqNo` of the last event processed during event-log catch-up before the FIX acceptor opens (P-17d).

### Rule P-19 — RECOVERY_FENCE: The End of Recovery

*(T-0404. Until T-0210 the fence bounded an "orphan" range of a partly executed command's events, read from P-03's watermark, for readers to skip, and recovery wrote that command's events again after it. Nothing ever skipped the range, and T-0210 removed the watermark.)*

At the end of every recovery (Topology B/C), after the events it wrote (P-04), the matching layer appends a `RECOVERY_FENCE` record: event type -1, every field 0, the marker text `RECOVERY_FENCE` as its ClOrdID, and as its command (P-03) the last command recovery applied. The events before it are the previous run's and those recovery wrote for it; the events after it are this run's.

**P-19a — No orphan range.** The events a command wrote before a stop are kept and are not written again; recovery writes only the rest (P-04). Readers skip nothing: the session layer and audit read the recovered events as they read live ones.

**P-19b — Kill-switch blocks.** Kill-switch blocks are not persisted across a restart, so a reader projecting them (the event feed's kill-switch projection) clears them at a fence.

**P-19c — The next recovery.** A recovery reading the log back (P-04) that meets a fence before any counted record knows every command up to the one the fence names has its events: it writes the events of every later command.

**P-19d — Topology A:** no event log, no fence.

### Rule P-20 — GTD Order Expiry During Recovery

After snapshot load and command log replay complete, and before the Logon gate opens, `GtdExpiryMonitor` must cancel all GTD orders whose `expireAt` timestamp has elapsed by the time recovery finishes. This step runs as part of the matching-layer recovery sequence, after `RecoveryHealthIndicator` transitions to `RECOVERED` but before the transport endpoint is opened to new commands.

For each such order, `GtdExpiryMonitor` submits a synthetic `Cancel` command directly to `InstrumentProcessor` (bypassing the sequencer, since no sequence assignment is needed for recovery-time expiry). The resulting `ExecType=Expired` events are appended to the matching-layer event log and routed through the normal event path. The session layer processes these via event log catch-up (SL-03 in Feature 014), stores the `ExecutionReport` messages in the order-entry engine's archive (the QFJ message store before the Artio migration), and delivers them to reconnecting clients via `ResendRequest`.

**GTD recovery expiry idempotency:** GTD recovery expiry is idempotent: cancelling an already-cancelled GTD order during recovery is a no-op in `OrderManager`. No spurious `ExecType=Expired` events are produced for orders already in a terminal state. This guarantee allows the recovery expiry step to run without first checking whether the order was cancelled or filled during the crash window.

**Rationale:** A GTD order whose expiry time passed during a matching-layer outage would otherwise survive recovery as a live resting order — eligible to match against new counterparty orders after the Logon gate opens. This is a silent correctness defect: the order's time-in-force semantics are violated. Expiring these orders in the recovery window, before any new commands are accepted, preserves correct order lifecycle semantics without requiring client interaction.

**Topology A:** `GtdExpiryMonitor` operates in-memory in Topology A; no recovery expiry step is needed because Topology A has no persistent state to recover.

**As implemented (T-0236).** The step runs in the session layer, which is where a good-till-date order's expiry time is kept (`OrderContextStore`), not in the matching-layer recovery sequence:

- **When.** In `SessionContextRecoveryHook`, after `OrderContextRecovery` has replayed the order-context log, run the event-log catch-up and checked for moved participants (T-0182, ADR 052), and after RFQ's catch-up and the fills' last-trade updates, and before `ArtioMarketAcceptor.setRecoveryComplete()` opens the Logon gate.
- **What.** Every recovered good-till-date order is registered with `GtdExpiryMonitor` again. For each one whose expiry has passed on the venue clock, the monitor sends the ordinary per-order `Cancel` through the normal command path (the sequencer included, so the expiry is in the command log like any other), not a command injected past the sequencer.
- **The gate.** The acceptor refuses logons ("overdue good-till-date orders are being expired") from before the recovery flag is set until the matching engine has answered each of those cancels. The hold is installed before the flag is set, so there is no moment at which a logon is taken while such an order is still open.
- **One step (T-0251).** The orders are registered and the overdue ones taken out and marked as holding logons in one step, under the monitor's lock (`GtdExpiryMonitor.recover`). The monitor's own thread is already running at this point. Before T-0251 the orders were registered first and the overdue ones looked for afterwards, and that thread could take an overdue order in between: its expiry was sent, but logons were not held for it, so the gate could open before the expiry was confirmed. It was seen once, in a system suite run on 2026-10-13.
- **A refused cancel releases the hold.** If the matching engine refuses the cancel because the order is no longer open, there is nothing to wait for. If it refuses because cancels are frozen (a halt, an auction's cancel freeze), the order is retried as for a running venue (Feature 004 Rule TIF-2) and logons are not held for it: a halted venue must still take logons.
- **Idempotent.** A recovered order that is no longer open in the book is answered with a refusal, not a second `Expired`.
- **A missed close (T-0242).** Besides the orders already past their expiry, the step expires each order of an instrument that is outside its trading hours at that moment and whose expiry falls before the instrument's next open (Feature 004 Rule TIF-2): the close that would have expired it happened while the venue was down. Logons are held for these too.
- **Delivered to the participant when it logs on (T-0237).** The owner cannot be logged on at this point. Its `Expired` report goes to its order-entry session held offline (`OfflineSessions`: at start-up the venue holds each participant's current session that its engine knows, before the acceptor is bound). Artio numbers the report there and keeps it in the order-entry engine's archive. When the participant logs on without starting afresh (Feature 014 Rule 1, "Sequence numbers and missed reports"), its numbers continue, it sees the gap, and its `ResendRequest` fetches the report with its original `ExecID`. For the numbers to survive the restart, the session state must be kept: `market.persistence.session-path`, a directory of the session process's own. A participant that logs on with `ResetSeqNumFlag=Y`, or at `MsgSeqNum=1`, starts afresh and gives the report up; it finds the order gone (a cancel request for it is rejected as unknown).

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-P-01 | Sequencer assigns monotonic sequence numbers; command log survives process restart | Integration |
| AC-P-02 | Replay skips commands with seqNo <= last-applied | Unit |
| AC-P-03 | Each event-log record carries the command that wrote it and its index within the command; events a replay would not make again, and other threads' events, carry no command (`EventLogWriterStampTest`) | Unit |
| AC-P-04 | Event log contains every MatchingEvent produced; audit consumer can tail independently | Integration |
| AC-P-04b | A command logged before a stop with none, or some, of its events written has the rest written by recovery, each once, in order: a sweep, a fan-out command, a command creating an instrument, a second stop during recovery, a snapshot newer than the last command with events, the first command after a clean restart (`MissingEventsRecoveryTest`); its reports reach the participant after the restart (`MissingEventsRestartSystemTest`) | Integration, System |
| AC-P-19 | Recovery ends with a `RECOVERY_FENCE` naming the last command applied; a later recovery that meets it first writes the events of every command after it | Integration |
| AC-P-05 | Snapshots written at configured interval; record sequencer-log position | Integration |
| AC-P-06 | Recovery loads latest valid snapshot and replays from recorded position | Integration |
| AC-P-07 | Log segments before confirmed snapshot position are eligible for deletion; retention floor of two days maintained | Integration |
| AC-P-07a | Event log segment is not deleted until both age > audit-log-retention-days AND audit consumer watermark has advanced past it | Integration |
| AC-P-07b | If audit consumer watermark has not advanced past an age-eligible segment, log-trimmer emits WARN and does not delete | Integration |
| AC-P-07c | If un-deletable segments persist beyond audit-offline-max-hours, log-trimmer emits FATAL and exits | Integration |
| AC-P-07d | Topology B: command log segment age-eligible for deletion but standby's `lastAppliedCommandSeqNo` has not advanced past the segment's end sequence number — log-trimmer emits WARN and does not delete the segment | Integration |
| AC-P-07e | Topology B: command log segment whose standby lag has exceeded `standby-max-lag-days` beyond the age threshold — log-trimmer emits WARN and deletes the segment; standby is treated as degraded and will require snapshot-based resync | Integration |
| AC-P-08 | Session layer OrderContext log replayed fully on restart; partial recovery rejected | Integration |
| AC-P-09 | Topology A: no Chronicle Queue opened; no persistence files created | Unit |
| AC-P-10 | FIX clients reconnect via standard sequence-number resynchronisation after recovery | Integration |
| AC-P-11 | Standby tails sequencer log; maintains up-to-date order book; writes events to its local event log; routes events to null SPSC sink (no session-layer delivery) | Integration |
| AC-P-12 | Sequencer resumes from log-tail seqNo + 1 after restart; if SequenceNumberStore > log tail, WARN is logged and log tail is used | Integration |
| AC-P-12a | SequenceNumberStore file is a single 8-byte big-endian long; written on graceful shutdown only (not per-command); on crash, the sequence number is recovered from the Chronicle Queue log tail, which is the authoritative source | Unit |
| AC-P-12b | Absent or corrupt (not exactly 8 bytes) SequenceNumberStore: WARN logged; stored value treated as 0; log-tail value used | Integration |
| AC-P-13 | Standby pre-establishes outbound Transport connections at startup | Integration |
| AC-P-14 | TRIGGERED_PENDING stops submitted on lease acquisition; duplicates handled idempotently | Integration |
| AC-P-15 | Reference prices persisted at market close; loaded on startup before event-log catch-up | Integration |
| AC-P-16a | When `trading-hours.close` is configured, compaction is triggered at market close (Option A); all log segments deleted after snapshot fsync | Integration |
| AC-P-16b | When no `trading-hours.close` is configured, compaction is triggered at `order-context.snapshot-interval-seconds` (Option B); only segments before D-1 boundary are deleted | Integration |
| AC-P-16c | Option A snapshot contains only TERMINAL entries within D-1 window; no live orders | Unit |
| AC-P-16d | Option B snapshot contains all live orders plus TERMINAL entries within D-1 window | Unit |
| AC-P-16e | On restart with a valid snapshot, replay begins from snapshot log position; replay time is bounded to at most one compaction interval of events | Integration |
| AC-P-16f | Corrupt or missing snapshot: next-oldest attempted; if none valid, full log replay from start | Integration |
| AC-P-17a | Every MatchingEvent carries eventSeqNo equal to its Chronicle Queue index; assigned by EventLogWriter after append | Unit |
| AC-P-17b | Session layer discards any MatchingEvent with eventSeqNo <= lastProcessedEventSeqNo[shard]; increments duplicate counter | Unit |
| AC-P-17c | Topology A: eventSeqNo = 0; dedup guard disabled | Unit |
| AC-P-17d | On session layer restart, lastProcessedEventSeqNo initialised from last event log catch-up position before acceptor opens | Integration |
| AC-P-17e | After unplanned matching-layer failover, no duplicate ExecutionReports delivered to FIX clients | Integration |
| AC-P-18a | Topology C: EventLogRelayServer streams MatchingEvent entries from any requested startPosition to the current log tail and into live-tail mode | Integration |
| AC-P-18b | Topology C: consumer reconnect after relay interruption re-sends its watermark position and resumes without duplicating or skipping events | Integration |
| AC-P-18c | Topology C: relay unavailability at consumer startup keeps RecoveryHealthIndicator PENDING; no catch-up proceeds without relay; Logon gate remains closed | Integration |
| AC-P-18d | Topology B: local Chronicle Queue tailer is used directly; EventLogRelayServer is not started | Unit |
| AC-P-20a | After recovery completes and before the Logon gate opens, all GTD orders whose `expireAt` has elapsed receive `ExecType=Expired` events appended to the event log | Integration |
| AC-P-20b | GTD expiry events generated during recovery are kept in the order-entry engine's archive and delivered to reconnecting clients via `ResendRequest` (T-0237; see Rule P-20, as implemented) | Integration |
| AC-P-20c | No expired GTD order appears as a resting order in the recovered order book when the Logon gate opens | Integration |
| AC-P-21 | On planned handoff, the standby's last applied seqNo at promotion time equals the primary's last log entry seqNo at handoff point N; no commands are replayed that were already applied by the primary | Integration |

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.topology` | `single-process`, `multi-process-single-machine`, `multi-machine` | `single-process` | Determines whether persistence is active |
| `market.persistence.enabled` | boolean | `false` (Topology A), `true` (Topology B/C) | Explicit persistence toggle |
| `market.persistence.command-log-dir` | directory path | required (Topology B/C) | Sequencer command log directory |
| `market.persistence.command-watermark-path` | — | — | **Retired** (T-0210 removed the watermark, T-0404 rewrote P-03): not read. Recovery starts from the venue snapshot, and the event log's records say which command wrote them. |
| `market.persistence.watermark-shared-filesystem-acknowledged` | — | — | **Retired** with `command-watermark-path`: not read. |
| `market.persistence.sequence-number-store-path` | file path | `{command-log-dir}/seqno.dat` | Path to the `SequenceNumberStore` file; single 8-byte big-endian `long`; written on graceful shutdown only (not per-command); consistency sentinel only — authoritative restart value is the Chronicle Queue log tail |
| `market.persistence.event-log-dir` | directory path | required (Topology B/C) | Matching event log directory |
| `market.persistence.session-log-dir` | directory path | required (Topology B/C) | Session OrderContext log directory |
| `market.persistence.session-event-watermark-path` | file path | `{session-log-dir}/session_event_watermark.dat` | Path to the durable `SessionEventLogWatermark` file; records the last matching-layer event log position fully processed by the session layer; used to determine event-log catch-up start position on session layer restart |
| `market.session.event.watermark.max-batch-events` | positive integer, 10–50,000 | 500 | Maximum events processed since the last watermark fsync before forcing a commit. Bounds the number of events re-processed (and `ExecutionReport`s re-stored in the QFJ `FileStore`) on session layer crash. At 10,000 events/s this produces 20 fsyncs/second with ~0.2% session thread overhead. `MarketConfigValidator` rejects values below 10 and above 50,000. See Feature 014 Rule SL-02. |
| `market.session.event.watermark.max-lag-ms` | positive integer, 50–30,000 | 250 | Maximum wall-clock time in milliseconds between watermark fsyncs. Ensures the watermark advances during low-throughput periods when the event count threshold would not fire. Only active below 2,000 events/s at the default 500-event threshold. `MarketConfigValidator` rejects values below 50 and above 30,000. See Feature 014 Rule SL-02. |
| `market.persistence.snapshot-dir` | directory path | required (Topology B/C) | Snapshot file directory |
| `market.persistence.snapshot-interval-seconds` | positive integer | 300 | Interval between snapshot triggers |
| `market.persistence.snapshot-buffer-bytes` | positive integer | (computed at startup) | Per-instrument snapshot buffer size in bytes; defaults to `pool-size × bytes-per-order-state + stop-list-pool-size × bytes-per-stop-entry + header`; startup validation rejects values below the computed minimum |
| `market.persistence.snapshot-max-consecutive-skips` | positive integer | 5 | Maximum consecutive snapshot trigger skips before a WARN is emitted; a skip occurs when `SnapshotIoThread` has not finished the previous snapshot when the next trigger fires |
| `chronicle.queue.fsync` | boolean | `false` | When `true`, Chronicle Queue calls `FileChannel.force(false)` after every append to the command log and event log, guaranteeing durability on machine crash at the cost of 50–200 µs per append. When `false` (default), durability relies on OS page-cache writeback; a machine crash may lose the last few unflushed entries. Relevant to the RPO trade-off documented in R-006 (hardware crash) and NFR N-11. Enable only when the deployment RPO budget is tighter than a single OS writeback interval (~30 s on most Linux defaults). Not applicable in Topology A (no Chronicle Queue). |
| `market.persistence.event-log-relay.port` | integer | 7321 | TCP port `EventLogRelayServer` listens on (Topology C only; not started in Topology B) |
| `market.persistence.event-log-relay.host` | String | deprecated (Topology C) | **Deprecated — superseded by etcd-based discovery (Rule P-18).** In Topology C, `EventLogRelayTransport` reads the active relay address from etcd key `/market/{shard}/relay-address` at connection time; this static key is ignored by the runtime. Unused in Topology A/B. Retaining the key in config has no effect but emits a startup WARN: `'market.persistence.event-log-relay.host is set but ignored in Topology C; relay address is discovered via etcd key /market/{shard}/relay-address'`. |
| `market.persistence.event-log-relay.connect-timeout-ms` | positive integer | 5000 | Per-attempt TCP connection timeout for relay consumers; on timeout, WARN is logged and retry begins with backoff |
| `market.persistence.event-log-relay.backoff-initial-ms` | positive integer | 100 | Initial reconnect backoff interval for relay consumers; doubles on each failed attempt up to `backoff-max-ms` |
| `market.persistence.event-log-relay.backoff-max-ms` | positive integer | 5000 | Maximum reconnect backoff cap for relay consumers; with initial=100 and factor=2 the sequence is 100, 200, 400, 800, 1600, 3200, 5000, 5000, … — 6 retry attempts in the first ~10 s. `MarketConfigValidator` emits WARN when `backoff-max-ms × 2 > market.session.recovery-timeout-seconds` (non-zero). |
| `market.persistence.audit-log-retention-days` | positive integer ≥ 2 | 7 | Event log segment retention period; segments are not deleted until both this age is exceeded AND the audit consumer watermark has advanced past them (Rule P-07a). **Minimum value: 2.** `MarketConfigValidator` rejects values below 2 at startup. Rationale: at least 2 days of event log segments must be retained to ensure that a restarting session layer (which may need to catch up from a watermark up to 24 h old) always has log segments available for replay. |
| `market.persistence.command-log-min-retention-days` | positive integer (minimum: 2) | 2 | Minimum number of days to retain command log segments. Segments cannot be trimmed below this floor even when snapshots make older segments redundant. Startup validation rejects values below 2. |
| `market.persistence.standby-watermark-path` | filesystem path | required in Topology B | Path to the standby matching process's P-03 watermark file. Read by the log-trimmer to enforce the standby watermark guard (Rule P-07b). Required when `market.matching.topology=B`; ignored in Topology A/C. |
| `market.persistence.standby-max-lag-days` | positive integer | same as `command-log-min-retention-days` | Maximum days the standby's command log consumption may lag before the log-trimmer treats the standby as degraded and proceeds with deletion despite condition (b) of Rule P-07b not being met. Emits WARN before deleting. |
| `market.persistence.audit-offline-max-hours` | positive integer | 24 | Additional hours beyond the age threshold that the log-trimmer tolerates an offline audit consumer before emitting FATAL and exiting (Rule P-07a) |
| `market.rfq.recovery-timeout-seconds` | positive integer (0 = unlimited) | 0 | **Not built: refused at start-up until RQ-10 (#310)** (T-0304). Maximum time in seconds the RFQ engine waits for command log replay to complete during crash recovery. On expiry the RFQ process logs FATAL and exits. 0 = unlimited (RFQ engine waits indefinitely). Analogous to `market.persistence.matching-recovery-timeout-seconds`; see [Feature 011 configuration table](../011-rfq-engine/requirements.md) for full specification. |
| `market.persistence.matching-recovery-timeout-seconds` | integer (0 = unlimited) | 0 | Maximum seconds allowed for **matching-layer cold-start recovery only**: `SnapshotLoader` snapshot load + RECOVERY_FENCE check + `SequencerLogReplayer` command log replay. Clock starts when `SnapshotLoader` begins. On expiry the matching process logs FATAL and exits. Does **not** cover: session-layer `OrderContextStore` rebuild; session-layer event log catch-up; or RFQ engine replay (see `market.session.recovery-timeout-seconds` and `market.rfq.recovery-timeout-seconds`). **Cross-layer note:** if this timeout fires and the matching process exits, the session layer (which is blocked on the matching-layer `RECOVERED` signal per AC-SL-17) will hang until `market.session.recovery-timeout-seconds` expires. If `session.recovery-timeout-seconds = 0` (unlimited), the session layer stalls indefinitely with no operator alert. `MarketConfigValidator` emits a WARN for this combination at startup (see startup validation). Recommended: `market.session.recovery-timeout-seconds >= matching-recovery-timeout-seconds + 60`. **Deprecated alias:** `recovery-timeout-seconds` is a deprecated alias for `market.recovery.timeout-seconds`, which is itself a deprecated alias for this key (`market.persistence.matching-recovery-timeout-seconds`). Both aliases are accepted; if both `market.persistence.matching-recovery-timeout-seconds` and a deprecated alias are present, `market.persistence.matching-recovery-timeout-seconds` takes precedence. The alias `recovery-timeout-seconds` will be removed in v2.0. |
| `market.session.clordid-dedup-window-hours` | positive integer | 24 | How many hours of TERMINAL entries are retained in the OrderContext snapshot for `ClOrdID` duplicate detection; increase for D-2 or longer dedup requirements |
| `market.session.context-log-compaction-strategy` | `MARKET_CLOSE`, `PERIODIC` | `MARKET_CLOSE` | Selects the `OrderContextStore` compaction trigger: `MARKET_CLOSE` = triggered by `TradingScheduler` at market close (Option A; requires `market.pre-trade.trading-hours.close`); `PERIODIC` = triggered by a timer (Option B; for 24/7 markets). `MarketConfigValidator` rejects a config where `trading-hours.close` is absent and strategy is `MARKET_CLOSE`. |
| `market.session.order-context.snapshot-interval-seconds` | positive integer | 3600 | Compaction interval when `context-log-compaction-strategy=PERIODIC`; ignored when strategy is `MARKET_CLOSE` |
| `market.session.reference-price.store-type` | `FILE`, `JDBC` | `FILE` | Reference price persistence backend |

## Edge Cases

- `audit-log-retention-days` must be ≥ 2; `MarketConfigValidator` rejects values below 2 at startup with a descriptive error message. Rationale: at least 2 days of event log segments must be retained to ensure that a restarting session layer (which may need to catch up from a watermark up to 24 h old) always has log segments available for replay.
- **Cross-layer recovery timeout trap:** `MarketConfigValidator` emits a WARN at startup when `market.persistence.matching-recovery-timeout-seconds > 0` AND `market.session.recovery-timeout-seconds = 0`. Warning message: "`market.persistence.matching-recovery-timeout-seconds` is set to `{N}s` but `market.session.recovery-timeout-seconds` is `0` (unlimited). If matching-layer recovery exceeds `{N}s`, the matching process will exit but the session layer will block indefinitely waiting for the RECOVERED signal with no timeout. Recommended: set `market.session.recovery-timeout-seconds >= matching-recovery-timeout-seconds + 60` (i.e. >= `{N+60}s`)."
- **Cross-layer validation — RFQ window vs. recovery timeout:** `MarketConfigValidator` emits a WARN at startup if the RFQ engine's window timeout (`market.rfq.quote-window.max-timer-seconds`; `window-timeout-max-seconds` is refused at start-up, T-0304; the check itself is not built) exceeds the persistence recovery timeout (`market.recovery.timeout-seconds`). An RFQ window that outlasts a recovery timeout could produce phantom open windows after a restart.
- Topology A: all persistence calls are no-ops; no Chronicle Queue opened; `RecoveryHealthIndicator` reports `UP` immediately
- Corrupt snapshot file: CRC32 verification fails; next-oldest snapshot attempted; if no valid snapshot exists, replay begins from start of command log
- Append failure on command log, event log, or OrderContext log: FATAL + process exit (gap would violate correctness)
- Append failure on BookChanged log: WARN + drop event + increment counter (derived data; market data consumer re-derives on restart)
- Sequencer restart: reads log tail as authoritative last-assigned seqNo (see P-12); `SequenceNumberStore` is consistency sentinel only; WARN if store > log tail; resumes from logTailSeqNo + 1
- Standby promoted to primary: submits `TRIGGERED_PENDING` stops before processing further log entries; duplicate commands handled idempotently
- Recovery takes longer than expected: session layer gates new Logon requests until matching layer signals `RECOVERED`
- Retention floor: at least two days of command log segments kept regardless of snapshot age
- **Topology C — standby offline > retention floor (accepted risk):** In Topology C, Rule P-07b does not apply (standby watermark is on a separate host). If the standby is offline for longer than `command-log-min-retention-days`, command log segments it has not yet consumed may be deleted. On restart, the standby cannot recover incrementally and requires a manual snapshot-based resync from the primary. Operators deploying Topology C must size `command-log-min-retention-days` ≥ their maximum expected standby outage duration plus one day. `MarketConfigValidator` emits WARN at startup if `topology=C` and `command-log-min-retention-days < 3`. This is a declared v1 limitation for Topology C.

**Manual recovery (corrupt snapshot + trimmed log):** If all snapshot files are corrupt (CRC32 failures on all) AND the earliest retained command log segment begins after position 0 (earlier segments were deleted by the retention policy), the matching process logs FATAL and exits — automatic recovery is impossible.

**Operator runbook — recovery from backup (preferred path):**

1. Identify the oldest valid snapshot from backup storage by running checksum verification (`ChronicleQueueIntegrityChecker --verify-snapshot`) against each candidate snapshot file.
2. Verify command log integrity from the backup snapshot's `lastAppliedSeqNo` forward: `ChronicleQueueIntegrityChecker --from-seqno <lastAppliedSeqNo> --log-dir <command-log-dir>`. All segments from that position to the current log tail must be intact.
3. Restore the snapshot file to `snapshot-dir`.
4. Manually reset `SequenceNumberStore` to the snapshot's `lastAppliedSeqNo`. *(There is no `WatermarkStore` to reset since T-0210; the event log's records say which command wrote them, P-03.)*
5. Restart the process — recovery proceeds from the restored snapshot position.

**Operator runbook — clean-state reset (last resort, when no valid recovery path exists):**

If no backup snapshot is available and there is no valid command log path, the operator must accept complete state loss:

1. Stop the matching process.
2. Reset `SequenceNumberStore` to 0 (overwrite the file with a single 8-byte big-endian `0L`).
3. Discard all corrupt snapshot files from `snapshot-dir`. *(The former step, resetting `WatermarkStore`, went with it in T-0210.)*
4. Restart the process — the system will begin from a clean state with no resting orders.

**Consequences of the clean-state reset procedure:** all in-flight orders are lost. The session layer will receive cancellation notifications for any orders it held context for via Cancel-on-Disconnect (CoD) processing on client reconnect (Feature 008). Operators must notify all connected sessions that in-flight orders should be treated as cancelled and resubmitted. Regulatory reporting must record the gap; audit staff must be notified.

## Phase 10 Test Coverage

Phase 10.1 system testing (Implementation Gap Plan Phase G) is **complete** as of 2026-04-28. All persistence production classes (`SequencerLogReplayer`, `EventLogWriter`, `SnapshotWriter`, `SnapshotLoader`, `WatermarkStore`, `BookChangedLogWriter`, `SequenceNumberStore`) are implemented. *(As of 2026-04-28. T-0210 replaced `SnapshotWriter`, `SnapshotLoader` and `WatermarkStore` with venue snapshots; T-0404 added the event log's command stamp, P-03.)* The [`TopologyBSystemTest`](../../../../market-test-support/src/main/java/com/soliscode/market/test/TopologyBSystemTest.java) harness is fully wired. [`PersistenceRecoverySystemTest`](../../../../market-system-tests/src/test/java/com/soliscode/market/systemtest/PersistenceRecoverySystemTest.java) runs two scenarios (`shouldRecoverRestingOrdersAfterRestart`, `shouldRecoverAndMatchAfterRestart`) that verify persistence wiring in-process. Full context-restart recovery (stop → restart with same Chronicle dirs → reconnect FIX clients → verify recovered orders) is deferred to a future integration test requiring a two-context harness. `SequencerLogWriterReplayTest` remains unwritten; it is unblocked now that `SequencerLogReplayer` exists.

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [007 -- Stop Order Trigger](../007-stop-order-trigger/) | TRIGGERED_PENDING stops submitted on lease acquisition |
| [008 -- Cancel-on-Disconnect](../008-cancel-on-disconnect/) | CoD Cancelled ExecutionReports stored in QFJ FileStore for gap-fill replay |
| [010 -- Observability](../010-observability/) | Snapshot completion logged as structured event; append failure counters exposed as metrics |
| [012 -- Matching HA](../012-matching-ha/) | Warm standby lease acquisition and failover protocol |
| [014 -- Session HA](../014-session-ha/) | Session layer catch-up on fills from event log |
