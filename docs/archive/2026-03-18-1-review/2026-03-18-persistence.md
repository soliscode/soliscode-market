# Design Review: Persistence and Recovery — 2026-03-18

> Reviewer: agents/system-review/persistence-recovery-validator.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **[Missing] Command log segment retention floor is specified as "at least two days" as a constant in design.md/requirements.md, but no configuration key governs this floor** — it is hard-coded prose. The standby-protection rationale references this floor (design.md §Command log lifecycle), but no `market.persistence.command-log-min-retention-days` key exists in the configuration table. Without a configurable floor, operators in constrained-disk environments cannot tune it, and the value cannot be validated at startup. Recommended fix: add `market.persistence.command-log-min-retention-days` (default: 2, minimum: 2) to the configuration table with startup validation, consistent with how `audit-log-retention-days` is handled.

2. **[Missing] No configuration key or documented maximum for standby lag in terms of matching-layer recovery time** — the architecture §3.9 describes standby lag in event count with a formula, but the relationship between lag and the RTO budget is only described qualitatively. Rule P-11 and Feature 012 HA-04 document an alertable threshold (`market.matching.ha.standby-lag-alert-threshold`), but there is no documented upper bound or policy for what happens when lag is not merely alertable but large enough to threaten the configured RTO. The standby may be promoted with a lag that takes longer to replay than any stated RTO budget. Recommended fix: document a `market.matching.ha.max-promotable-lag-sequences` configuration key (analogous to `handoff-max-lag-sequences` for planned handoff) that also gates unplanned failover promotion — or explicitly document that unplanned failover has no lag gate and operators must accept the resulting RTO variability.

3. **[P-07 / design.md] No explicit configuration key for the command log two-day retention floor** — see Condition 1.

4. **[P-03 / design.md] Architecture §3.7 crash recovery diagram does not show the RECOVERY_FENCE step** — the recovery sequence diagram in architecture.md §3.7 describes replay but does not show the RECOVERY_FENCE check (Rule P-19). The feature 009 design.md and requirements.md describe it correctly. The architecture document is the high-level reference that implementers read first; the omission creates a gap in the authoritative data-flow diagram. Recommended fix: add a note to §3.7 referencing the RECOVERY_FENCE check before command log replay begins, consistent with feature 009 design.md §Recovery Orchestration step 2.

5. **[Missing / P-08] Session layer watermark file format is underspecified relative to `SequenceNumberStore`** — `SequenceNumberStore` (P-12) is explicitly documented as a single 8-byte big-endian `long`, with an explicit corruption check (not exactly 8 bytes → treat as 0, log WARN). The `session-event-watermark-path` file format (SL-02) is described as "a single 8-byte big-endian `long`," but there is no documented startup corruption check (e.g., what happens if the file is not exactly 8 bytes). Feature 014 SL-02 says "absent or corrupt (not exactly 8 bytes)" → begin from earliest segment — this implies the check exists, but the configuration table does not show the file format spec, and the acceptance criterion AC-SL-02 does not explicitly test the corruption path. Recommended fix: add an explicit acceptance criterion for the corrupt-watermark path (analogous to AC-P-12b) to Feature 014.

6. **[P-20 / GTD] GTD order expiry during recovery runs synthetic Cancel commands through `InstrumentProcessor` directly (bypassing sequencer)** — this is explicitly stated and rationale given. However, it creates a subtle invariant: these synthetic cancels are not sequence-numbered and do not appear in the command log. If the matching layer crashes again during GTD recovery-expiry processing (between the Logon gate check and the actual transport endpoint opening), the recovery will re-run GTD expiry on the same orders again. P-02 idempotency does not protect against this because the synthetic cancels carry no sequence number and are submitted via direct call rather than the normal log-replay path. The design notes that `GtdExpiryMonitor` runs before the Logon gate opens, but does not document the behavior if the matching process crashes mid-GTD-expiry. Recommended fix: document that `GtdExpiryMonitor` recovery-expiry is idempotent (cancelling an already-cancelled order is a no-op in `OrderManager`) and that the result is safe on re-execution. A brief explicit statement in P-20 would close this gap.

---

## Well-Specified Areas

**Command log ownership and write-ahead guarantee.** ADR 005, ADR 010, requirements P-01, and the sequencer component overview are entirely consistent: the sequencer is the sole writer; every `SequencedCommand` is appended before the matching layer receives it; the matching layer has no write path to the command log. This invariant is enforced structurally by the module dependency graph (`market-matching` does not depend on `market-transport`).

**Idempotent replay (P-02).** The mechanism is specified precisely: last-applied sequence number tracked in memory, persisted in the snapshot, checked on replay. Commands with `seqNo <= last-applied` are skipped. The skip condition handles both the normal case (snapshot already includes state up to N) and the crash-during-replay case (matching layer crashed while processing command N; on restart it skips N-1 and below). The feature 009 requirements, design.md, and architecture §3.7 all agree.

**Two-value watermark (P-03).** The `WatermarkStore` stores both `lastAppliedCommandSeqNo` and `eventLogSafePosition` as a fixed 16-byte record written atomically via a single `FileChannel.force(true)`. The write-order invariant (all event log appends complete before watermark update) is stated explicitly. The failure-tolerance note (stale watermark → extra replay, not incorrect state) is documented and the rationale is sound.

**RECOVERY_FENCE orphan boundary sentinel (P-19).** The design is thorough: the trigger condition (event log tail > `eventLogSafePosition`), the sentinel content, when it is emitted vs. skipped, and the `AuditEventConsumer` skip logic including the idempotent-write guard for orphans that the audit consumer already processed are all specified. The scope restriction to Topology B/C is documented. Acceptance criteria AC-P-19a through AC-P-19e cover all branches.

**Snapshot mechanism.** The two-phase split (matching thread: serialize into pre-allocated `UnsafeBuffer` < 10µs; background I/O thread: flush to disk 1–10ms) is correctly motivated by single-threaded ownership. The CRC32 validity check, `.tmp` → atomic rename, skip policy, buffer overflow FATAL guard, and graceful-shutdown override of the skip policy are all specified. Naming convention (`{instrumentId}_{seqNo}.snap`) enables `SnapshotLoader` to find the latest file without opening files.

**Snapshot contents for recovery correctness.** Snapshots include: all resting orders (order book), stop list, last-applied sequence number, and (via separate `ReferencePriceStore` per P-15) the last-trade reference prices. Trading phase (`TradingState`) is owned by `InstrumentStateStore` referenced in the domain model and is part of `InstrumentProcessor` state — included in the SBE-encoded snapshot per the design.

**IOC/FOK orders at crash time.** IOC and FOK orders are resolved within the matching call — either fully filled or fully cancelled — before the watermark is advanced. They never rest in the order book. If the matching layer crashes mid-IOC/FOK sweep (after partial fills appended to event log, before watermark update), the RECOVERY_FENCE mechanism handles the orphan partial events and the full replay re-executes the sweep from scratch. Acceptance criterion AC-P-19e explicitly covers this scenario. Recovery produces a correct state: either the order fills completely (if liquidity was available) or cancels (if not).

**Session layer recovery completeness.** The design specifies full correctness for `OrderContextStore` recovery (hard requirement in P-08): partial recovery is explicitly rejected (FATAL + halt if log incomplete). The two-step sequence (OrderContextStore rebuild first, event log catch-up second, dependent on matching layer `RECOVERED` signal per AC-SL-17) is documented in Feature 014, design.md, and architecture §3.12. The ordering dependency (catch-up must not begin before matching layer RECOVERED) is stated in both Feature 009 design.md and Feature 014 SL-03.

**Logon gating.** All three layers gate Logon appropriately: matching layer gates via `RecoveryHealthIndicator`; session layer gates until both `OrderContextStore` rebuild and event log catch-up complete; the dependency chain (session waits for matching `RECOVERED`) is documented. Topology A: `RecoveryHealthIndicator` reports `UP` immediately.

**`SequenceNumberStore` specification.** P-12 and Feature 012 RU-10 are fully consistent: single 8-byte big-endian `long`; written after Chronicle Queue append (WAL ordering); startup: log tail is authoritative; `SequenceNumberStore` is a sentinel only; store > log tail → log WARN + use log tail; absent or corrupt → treat as 0. Acceptance criteria AC-P-12, AC-P-12a, AC-P-12b cover all branches.

**Fencing-on-write invariant (ADR 010).** The sequencer verifies its etcd lease before each `appender.writeDocument()` call. The scenario without this guard (paused former-primary writes duplicate sequence N after new primary has acquired lease) is explicitly described and why P-02 alone does not protect against it (standby may not yet have applied N). The `lease-check-on-write` config toggle is documented with appropriate production/non-production guidance.

**Log lifecycle and trimming.** The two-condition guard for event log segment deletion (P-07a: age > `audit-log-retention-days` AND audit consumer watermark past segment) is specified with its WARN and FATAL escalation behavior. The `audit-offline-max-hours` timeout and `audit-log-retention-days` minimum of 2 days with startup validation are specified. The rationale for the minimum (session layer may need segments up to 24h old for catch-up) is documented.

**OrderContext log compaction (P-16).** Both Option A (market-close truncation) and Option B (periodic snapshot for 24/7 markets) are fully specified: trigger selection, snapshot contents, segment deletion eligibility, CRC32 validity check, degraded-mode fallback to full replay, D-1 dedup window retention. The `MarketConfigValidator` rejecting `MARKET_CLOSE` strategy without `trading-hours.close` configured is documented. Acceptance criteria AC-P-16a through AC-P-16f cover all branches.

**Topology A no-op.** All persistence calls are no-ops; no Chronicle Queue is opened; `RecoveryHealthIndicator` reports `UP` immediately; acceptance criterion AC-P-09 explicitly tests this. The risk register entry R-016 documents the state-loss behavior on restart. Constitution §6 success criterion 11 (crash recovery test) and the topology A relaxation are consistent.

**Configuration table completeness.** All major configuration keys are present in the requirements configuration table: `command-log-dir`, `event-log-dir`, `session-log-dir`, `snapshot-dir`, `snapshot-interval-seconds`, `audit-log-retention-days`, `audit-offline-max-hours`, `sequence-number-store-path`, `command-watermark-path`, `session-event-watermark-path`, `matching-recovery-timeout-seconds`, `session.recovery-timeout-seconds`, event log relay keys for Topology C, and compaction keys.

**Topology C event log relay (P-18).** The `EventLogRelayServer` and `EventLogRelayTransport` specifications are detailed: server-side loop, per-consumer tailer positioning, point-to-point vs. multicast rationale, recovery failure behavior (WARN + backoff + PENDING indicator), and the statement that Topology B uses the local tailer without a relay. The protocol for consumer reconnect (resend watermark, resume without skip or duplicate) is specified.

**Stop order recovery (P-14).** `TRIGGERED_PENDING` state is documented in the `StopList` component: stops that trigger while in standby role advance to `TRIGGERED_PENDING` rather than submitting synthetic commands. On lease acquisition, synthetic commands are submitted before processing further log entries. Duplicate synthetic commands (if crashed primary already submitted them) are handled idempotently by `OrderManager` state machine. AC-P-14 and AC-HA-03 verify this.

**Planned handoff (Feature 012 RU-02/03).** Primary resolves all cascading stop triggers before releasing the lease; no `TRIGGERED_PENDING` stops remain at lease release. Standby acquires at N and produces from N+1 with no skips or double-production. AC-RU-02, AC-RU-03 verify the invariants. AC-P-21 verifies that the standby's watermark after promotion matches the primary's last written `lastAppliedCommandSeqNo`.

**Risk register.** R-005 (Chronicle Queue append failure), R-006 (no hardware-crash durability), R-012 (snapshot serialization pause), R-014 (session layer crash / recovery), and R-016 (Topology A no persistence) are all documented with appropriate acceptance levels. R-007 (Standby watermark guard for event log segment deletion) in P-07a documents the accepted risk that an offline standby beyond `audit-log-retention-days` may be forced to full snapshot-based rebuild.

---

## Gaps Found

**Gap 1 — Command log retention floor has no configuration key (Condition 1)**
- Rule: P-07 / design.md §Command log lifecycle
- Scenario: An operator with disk constraints wants to reduce the two-day floor, or a startup validator wants to enforce the minimum. Without a config key, neither is possible.
- Risk: Low — the two-day default is hard-coded prose but is sound; the gap is documentation/configurability, not correctness.
- Recommended fix: add `market.persistence.command-log-min-retention-days` (default 2, minimum 2) to the configuration table, with a `MarketConfigValidator` check analogous to the `audit-log-retention-days` minimum check.

**Gap 2 — No upper-bound policy for standby lag at unplanned failover (Condition 2)**
- Rule: P-11, Feature 012 Rule 3
- Scenario: Standby has been isolated for an extended period. Primary crashes. Standby is promoted but has 2 million lagging commands to replay. Recovery time is unbounded and not documented relative to any RTO target.
- Risk: Moderate — RTO is unpredictably long; operators have no documented ceiling on promotion-time replay lag.
- Recommended fix: document that unplanned failover has no lag gate (standby is promoted regardless of lag) and quantify the resulting RTO as a function of lag; or add a `max-promotable-lag-sequences` guard with documentation that exceeding it causes the standby to decline promotion, triggering an operator alert.

**Gap 3 — Architecture §3.7 crash recovery diagram omits RECOVERY_FENCE check (Condition 4)**
- Rule: P-19, architecture §3.7
- Scenario: An implementer reads the architecture document (the authoritative high-level reference) for the recovery sequence. The RECOVERY_FENCE step is not in the diagram, only in the feature 009 design.
- Risk: Low — no functional gap; risk of implementation skipping the step.
- Recommended fix: add a note to §3.7 "Before replay: if event log tail > `eventLogSafePosition`, append `RECOVERY_FENCE` to event log (Rule P-19)."

**Gap 4 — Session layer event watermark corruption check is implied but not verified by an acceptance criterion (Condition 5)**
- Rule: Feature 014 SL-02
- Scenario: The watermark file is corrupt (not exactly 8 bytes). SL-02 states the behavior (begin from earliest segment, log WARN), but no acceptance criterion explicitly tests this code path — unlike `SequenceNumberStore` which has AC-P-12b.
- Risk: Low — behavior is documented; risk is testing coverage gap.
- Recommended fix: add AC-SL-02b: "Absent or corrupt (not exactly 8 bytes) session event watermark: WARN logged; catch-up begins from earliest available event log segment."

**Gap 5 — GTD recovery expiry idempotency not explicitly stated (Condition 6)**
- Rule: P-20
- Scenario: Matching layer crashes mid-GTD-expiry (between expiry submits and Logon gate opening). On restart, recovery re-runs GTD expiry on all elapsed GTD orders. Are any orders in a state where the second cancel would produce a spurious event?
- Risk: Low — `OrderManager` does not re-cancel already-cancelled orders; this is a natural property of the state machine. But it is not explicitly stated in P-20.
- Recommended fix: add one sentence to P-20: "GTD recovery expiry is idempotent: submitting a cancel for an order already in a terminal state is a no-op in `OrderManager`; no spurious `ExecType=Expired` events are produced on re-execution."

**Gap 6 — No documented behavior for disk-full during snapshot write (Phase 2)**
- Rule: Feature 009 design.md §Error Handling
- Scenario: `SnapshotIoThread` encounters disk-full while writing the `.tmp` snapshot file or renaming it.
- Current documentation: The error handling table covers "Disk full → treated as append failure per use case (FATAL for durable logs, WARN for BookChanged)." However, snapshot writes are not a log append; `SnapshotIoThread` is the background I/O thread. The design.md error handling table does not have a row for "snapshot write failure." The architecture §3.8 skip policy does not mention disk-full in Phase 2.
- Risk: Low-moderate — snapshots are not in the FATAL category (they are safety-net; the command log is the authoritative source). But the behavior on snapshot failure is not documented: does the matching layer continue? Is the in-flight `snapshotReady` buffer released? Is the log-trimming job notified that this snapshot is invalid?
- Recommended fix: add a row to the design.md error handling table: "Snapshot Phase 2 write failure (disk full, I/O error on SnapshotIoThread) → log WARN; clear `snapshotReady`; do not notify log-trimming job (partial snapshot has no `.tmp` → live rename); retry at next scheduled interval. Recovery remains possible from the previous valid snapshot plus log replay. If consecutive snapshot failures exceed `snapshot-max-consecutive-skips`, emit WARN."

**Gap 7 — Manual recovery procedure on automatic recovery failure not documented**
- Rule: N/A (missing)
- Scenario: Automatic recovery fails (e.g., all snapshots corrupt, command log segments before the earliest valid snapshot have been trimmed, log tail position is inconsistent). The matching layer logs FATAL and exits. No documentation exists for operator intervention procedure.
- Risk: Low — this is an extreme edge case; however, for a production-grade system the operator runbook gap is non-trivial.
- Recommended fix: add a note in Feature 009 design.md (or a separate operations document) describing the manual recovery procedure: (a) identify the oldest valid snapshot; (b) verify command log integrity from snapshot position to current tail; (c) if log segments are missing, describe whether restarting from a cold state (empty book) or a partial snapshot is preferable; (d) document how to manually set `SequenceNumberStore` and `WatermarkStore` if files are corrupt.

---

## Cross-Feature Inconsistencies

**None blocking found.**

The following minor observations are noted for completeness:

- **ADR 005 vs. Feature 009 P-04 on event log during recovery replay:** ADR 005 states "every produced event is appended to the event log before being dispatched downstream." Feature 009 design.md §Recovery Orchestration step 3 clarifies that during recovery replay, events *are* appended to the event log (after the RECOVERY_FENCE), but are not dispatched to SPSC queues (clients are not connected). The intent is consistent but ADR 005 does not mention the recovery-replay distinction. No functional gap — behavior is specified correctly in Feature 009.

- **Architecture §3.7 note says "events are not re-published to the session layer during replay"** and "Commands with `seqNo <= last-applied` are skipped ... produce no event log writes." Feature 009 design.md §Recovery Orchestration step 3 agrees on skip-no-write for already-applied commands. Both documents agree. Consistent.

- **Feature 012 RU-04** (old primary shuts down → restarts → loads latest snapshot → replays log → registers as standby) is consistent with Feature 009 P-06 (recovery loads latest valid snapshot, replays from recorded position).

- **Feature 014 SL-02** watermark fsync failure → FATAL + terminate. Feature 009 P-03 watermark write failure → log WARN + continue. These are different watermarks (`SessionEventLogWatermark` vs. `WatermarkStore`). The asymmetry is explicitly rationalized: a stale `SessionEventLogWatermark` causes duplicate `ExecutionReport` delivery (a business-level error with no FIX mitigation → FATAL), while a stale `WatermarkStore` only causes extra replay latency at startup (P-02 provides correctness backstop → WARN). The asymmetry is correct and documented.

- **Architecture §3.11 and the fsync toggle note:** "For Topology B/C where durability is required, configure `chronicle.queue.fsync=true` JVM property." This contradicts the Feature 009 design.md fsync policy table which states "None (OS page-cache)" for all four Chronicle Queue uses. The architecture note appears to be describing a general Chronicle Queue capability, not a system-recommended configuration. Feature 009 design.md is the authoritative source; the architecture note should be clarified to avoid confusion. This is a documentation inconsistency, not a correctness gap.

---

## Configuration Gaps

All required configuration keys are documented. The following minor observations apply:

- `market.persistence.command-log-min-retention-days` does not exist (see Condition 1/Gap 1). All other command log lifecycle parameters are present.
- `market.rfq.recovery-timeout-seconds` is referenced in the description of `market.persistence.matching-recovery-timeout-seconds` ("Does not cover: ... RFQ engine replay (see `market.rfq.recovery-timeout-seconds`)") but is not defined in any configuration table reviewed. Its existence is implied but not specified.
- `market.sequencer.lease-check-on-write` is documented in ADR 010 and sequencer component overview but is not in any configuration table in the reviewed documents. It controls the fencing-on-write behavior and should be in a configuration table for operational visibility.
- `market.session.quiescence.min-quiet-seconds` is documented as "required" with no default — this is intentional (operators must choose), but it means `MarketConfigValidator` must reject startup if absent in Topology B/C. This validation requirement is not explicitly stated in Feature 014.
