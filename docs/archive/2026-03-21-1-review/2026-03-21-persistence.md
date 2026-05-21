# Design Review: Persistence and Recovery — 2026-03-21

> Reviewer: agents/system-review/persistence-recovery-validator.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **[P-21 missing] Planned handoff watermark consistency** — Rule P-21 (AC-P-21) asserts that after promotion the standby's watermark position matches the primary's last written `lastAppliedCommandSeqNo`. The requirements document does not specify how the standby's in-memory watermark transitions to durable storage at the moment of lease acquisition, nor whether `WatermarkStore` is fsynced before the standby begins producing live events. Without this, a crash of the newly promoted primary immediately after promotion (before processing its first new command) could leave a stale watermark, causing orphan event log entries to be written without a `RECOVERY_FENCE` guard on the next restart. Recommended fix: add an explicit step to the standby promotion sequence requiring that the standby fsync its `WatermarkStore` before emitting any live event.

2. **[P-14 / RU-07 gap] TRIGGERED_PENDING synthetic command idempotency scope for cascading stops** — Rules P-14 and RU-07 state that duplicate synthetic commands for `TRIGGERED_PENDING` stops are idempotent by the `OrderManager` state machine, but do not address whether cascade effects (a triggered stop producing a fill that triggers a second stop) are recovered correctly. Recommended fix: clarify in Rule P-14 that synthetic commands are submitted only for entries in `TRIGGERED_PENDING` state, and that cascade effects from those commands are handled by the normal stop trigger path; stops in `RESTING` state at lease acquisition are unaffected.

3. **[P-03 gap] Watermark coverage across multi-instrument matching process** — Rule P-03 defines a single `WatermarkStore` file for the matching process, but snapshot files are per-instrument. For a matching process handling multiple instruments, the requirements do not specify whether the watermark records the minimum `lastAppliedCommandSeqNo` across all `InstrumentProcessor` instances or whether all instruments advance in lockstep. Recommended fix: explicitly state that all `InstrumentProcessor` instances in a shard advance in lockstep (single matching thread per shard owns all instruments), making the watermark always coherent with all instrument snapshots.

4. **[P-07 config gap] No explicit risk statement for command log retention floor vs. standby offline duration** — Rule P-07a documents Risk R-007 for the event log (standby offline > `audit-log-retention-days`). An equivalent risk statement is absent for the command log retention floor (`command-log-min-retention-days` default 2 days). A standby offline for more than 2 days cannot replay and must rebuild from snapshot — this condition is neither logged nor alertable. Recommended fix: add a risk statement to Rule P-07 parallel to R-007, and specify either a configuration key or a standby diagnostic log message when the standby attempts to open a Chronicle Queue tailer at a trimmed position.

---

## Well-Specified Areas

**Command log ownership and write ordering (P-01, P-12, ADR-010):** The sequencer-as-sole-writer invariant is unambiguously stated across the constitution, architecture, ADR-005, ADR-010, and Feature 009. The WAL ordering invariant (Chronicle Queue append before `SequenceNumberStore` update) and the etcd lease fencing-on-write mechanism are precisely specified and cross-referenced across all relevant documents.

**Idempotent replay (P-02):** The `seqNo <= last-applied` skip guard is consistently stated in Rule P-02, the recovery orchestration design, Feature 012 AC-RU-10, and confirmed in architecture §3.7. The guard is correctly scoped to produce no event log writes for skipped commands.

**Watermark two-value semantics and RECOVERY_FENCE (P-03, P-19):** The recognition that `lastAppliedCommandSeqNo` alone is insufficient, the introduction of `eventLogSafePosition` as the second watermark value, and the `RECOVERY_FENCE` sentinel together form a complete and internally consistent solution to the mid-command crash problem. Acceptance criteria AC-P-19a through AC-P-19e cover clean shutdown, crash mid-sweep, and audit-consumer-already-advanced cases.

**Event log integrity (P-04):** Events appended during recovery replay preserve a complete audit trail. The RECOVERY_FENCE guard for the audit consumer eliminates duplicate trade records. The `BookChanged` WARN-drop policy (not FATAL) is correctly differentiated from durable logs.

**Snapshot mechanism (P-05, P-06):** The two-phase split (serialization < 10 µs on matching thread, I/O 1–10 ms on background thread) is well-motivated. The per-instrument `UnsafeBuffer` sizing with startup validation, CRC32 validity check, atomic rename pattern, fallback to next-oldest snapshot, and `matching.snapshot.skips.total` counter are all fully specified.

**Session layer recovery (P-08, SL-01 through SL-05):** Full `OrderContextStore` reconstruction is required (partial recovery explicitly rejected). The `SessionEventLogWatermark` FATAL-on-fsync-failure policy and the AC-SL-17 ordering dependency (catch-up blocked until matching `RECOVERED`) together prevent duplicate `clOrdId` acceptance, `pendingReplace` guard misfires, and duplicate `ExecutionReport` delivery.

**Log lifecycle and trimming (P-07, P-07a):** The two-condition guard (age AND audit consumer watermark) for event log segment deletion is correctly specified. The WARN-on-lagging-consumer and FATAL-on-extended-offline behaviours prevent silent regulatory compliance failures.

**Event dedup on SPSC hot path (P-17):** Chronicle Queue index as dedup key is sound (monotonically increasing, unique per shard, one integer comparison per event, zero allocation). Restart initialisation of `lastProcessedEventSeqNo` from the catch-up end position closes the post-restart dedup window.

**OrderContext log compaction (P-16):** The dual-strategy design (Option A for scheduled markets, Option B for 24/7) is well-scoped. `MarketConfigValidator` rejection of `MARKET_CLOSE` without `trading-hours.close` prevents silent misconfiguration.

**Topology C Event Log Relay (P-18):** The relay server's stateless design allows reconnection at any position. `RecoveryHealthIndicator PENDING` on relay unavailability is the correct safety gate.

**GTD expiry during recovery (P-20):** The specification that `GtdExpiryMonitor` runs after command log replay but before the Logon gate, with no-op idempotency for already-cancelled orders, correctly prevents GTD orders from surviving their expiry window through a crash.

**Configuration completeness:** The Feature 009 configuration table is detailed: all non-obvious parameters have defined defaults, valid ranges, startup validation notes, and rationale. `MarketConfigValidator` rejections are specified for `audit-log-retention-days < 2`, `command-log-min-retention-days < 2`, absent `quiescence.min-quiet-seconds` in Topology B/C, and the `MARKET_CLOSE`/no-trading-hours combination.

---

## Gaps Found

### Gap 1 — Standby `WatermarkStore` fsync at lease acquisition (P-21, potential orphan exposure)

**Rule:** P-21 / AC-P-21
**Scenario:** Standby promotes to primary after unplanned failover. Its in-memory watermark is correct (all entries applied), but `WatermarkStore` on disk may lag by up to one command cycle. If the new primary crashes before processing its first new command, the stale on-disk watermark causes the next recovery to see orphan event log entries without a valid `RECOVERY_FENCE` bound.
**Risk:** Audit consumer processes un-fenced orphan events, producing duplicate trade records without the P-19 skip protocol in effect.
**Recommended fix:** Require the standby to fsync `WatermarkStore` with the final applied position before the transport endpoint opens at lease acquisition.

### Gap 2 — Cascading stop trigger recovery path ambiguity (P-14)

**Rule:** P-14, RU-07
**Scenario:** Stop A in `TRIGGERED_PENDING`; the primary crashed before the cascade to stop B could be evaluated. After promotion, standby submits synthetic command for A; resulting fill triggers B normally via the standard stop trigger path. Functionally correct, but the design does not explicitly state this. An implementer could double-submit synthetic commands by separately detecting that B should have been triggered.
**Recommended fix:** Rule P-14 should explicitly state that synthetic commands are limited to `TRIGGERED_PENDING` entries and that cascade effects are handled by the normal stop trigger path at execution time.

### Gap 3 — Session event watermark fsync frequency unspecified (SL-02)

**Rule:** SL-02
**Scenario:** At 10,000 events/second, fsyncing after every individual event adds 50–200 µs per event on NVMe. If batching is too coarse, a session layer crash mid-batch causes all events in the batch to be re-processed, generating duplicate `ExecutionReport` entries in the QFJ message store.
**Risk:** Duplicate fill delivery to FIX clients via `ResendRequest` if batch size is large.
**Recommended fix:** Specify maximum batch size and maximum wall-clock interval between watermark fsyncs. Add a `session.event.watermark.lag.events` metric.

### Gap 4 — `SnapshotIoThread` Phase 2 failure during graceful shutdown not explicitly specified

**Rule:** Design §Snapshot Design, graceful shutdown path
**Scenario:** Phase 2 fails (disk full) during the terminal shutdown snapshot. The normal error handling says "WARN + release buffer" but does not specify whether the process exits without notifying the log-trimmer (correct) or whether a second snapshot attempt is made.
**Risk:** Command log segments may be trimmed based on a snapshot that was never successfully written.
**Recommended fix:** Explicitly state that Phase 2 failure during graceful shutdown logs WARN, does not notify the log-trimmer, and exits without retry.

### Gap 5 — Matching and session recovery timeout interaction trap

**Rule:** Configuration notes for `market.persistence.matching-recovery-timeout-seconds`
**Scenario:** `matching-recovery-timeout-seconds` fires, killing the matching process. The session layer, blocked waiting for `RECOVERED`, stalls indefinitely because `market.session.recovery-timeout-seconds` is 0 (unlimited).
**Risk:** Session layer hangs permanently; no operator alert; cluster appears partially alive.
**Recommended fix:** `MarketConfigValidator` should emit a WARN when `matching-recovery-timeout-seconds > 0` and `session.recovery-timeout-seconds = 0`. Recommended guidance: `session.recovery-timeout-seconds >= matching-recovery-timeout-seconds + 60`.

---

## Cross-Feature Inconsistencies

1. **Architecture §3.7 terminology vs. Feature 009 Rule P-19:** The architecture document uses "recovery fence" to refer to the P-02 idempotency skip position. Feature 009 Rule P-19 uses `RECOVERY_FENCE` to mean an event appended to the event log as an orphan-boundary sentinel. These are distinct mechanisms. The architecture document should rename the P-02 concept as "idempotency skip position" or "replay start position" to eliminate ambiguity.

2. **AC-P-21 wording vs. standby promotion protocol:** AC-P-21 says "the standby's watermark position after promotion matches the primary's last written `lastAppliedCommandSeqNo`." There is no protocol by which the primary communicates its watermark value to the standby; the standby infers its effective applied position from its own command application. The criterion should read "the standby's last applied `seqNo` equals the primary's last log entry `seqNo` at handoff point N."

3. **P-08 (Feature 009) vs. SL-01..SL-05 (Feature 014) duplication:** Rule P-08 summarises session layer persistence requirements. Feature 014 restates them with greater precision. Future updates to Feature 014 may not be reflected in P-08. Add a note to P-08 directing readers to Feature 014 SL-01..SL-05 as the authoritative specification.

4. **Rule P-20 (GTD recovery expiry) not cross-referenced from Feature 002:** The synthetic cancel commands produced by `GtdExpiryMonitor` during recovery produce `ExecType=Expired` events defined in Feature 002 Rule 1. Feature 002 should add a cross-reference to Feature 009 Rule P-20 in its edge cases or dependencies section.

5. **`market.rfq.recovery-timeout-seconds` referenced but undefined in Feature 009:** The configuration notes for `market.persistence.matching-recovery-timeout-seconds` reference `market.rfq.recovery-timeout-seconds` as a separate key. This key does not appear in the Feature 009 configuration table. Either add it with its specification, or refer to the feature where it is defined.

---

## Configuration Gaps

1. **No configuration key for session event watermark fsync batch size or interval** — The matching-layer watermark writes after every command (correctly strict). The session-layer watermark writes after "each event batch" with no batch definition.

2. **`market.persistence.event-log-relay.backoff-max-ms` not specified** — Rule P-18 specifies exponential backoff on relay reconnect but not the maximum backoff interval. An unbounded backoff could delay session layer recovery beyond `market.session.recovery-timeout-seconds`.

3. **No standby-offline alert threshold for command log retention** — An explicit `market.matching.ha.max-standby-offline-hours` key (default: `command-log-min-retention-days × 24`) with a WARN on breach would close the R-007 equivalent gap for the command log.

4. **`SnapshotIoThread` thread priority and name not specified** — A starved background I/O thread could cause persistent snapshot skip WARNs without a clear diagnostic path in thread dumps.

5. **`market.rfq.recovery-timeout-seconds` absent from configuration table** — See Cross-Feature Inconsistency 5 above.