# Design Review: Persistence and Recovery — 2026-03-17

> Reviewer: agents/system-review/persistence-recovery-validator.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **[P-03, Watermark ownership gap]** The watermark file (`WatermarkStore`) is referenced and used during recovery (replay begins at `max(snapshot, watermark) + 1`) but its write failure policy is not documented in the persistence feature. The design documents FATAL-on-failure for the session layer's `SessionEventLogWatermark` (Feature 014 SL-02), but there is no equivalent durability/failure-mode policy statement for `WatermarkStore` itself in the matching layer documentation. A stale matching-layer watermark at restart could cause already-applied commands to be re-submitted to `InstrumentProcessor`, relying solely on the per-command `seqNo <= last-applied` idempotency guard to absorb them. The guard is present (P-02), so this is not a correctness gap, but the write policy is underspecified relative to the detail level of every other durable file. Recommended fix: add a one-line write failure policy for `WatermarkStore` (consistent with the event log policy: FATAL + exit, or at minimum a WARN and reliance on P-02 idempotency), and document the fsync/no-fsync choice.

2. **[P-07, Standby watermark guard missing for command log trimming]** Rule P-07 states that log segments before the latest confirmed snapshot are "eligible for deletion" and the design specifies a "retention floor of at least two days" as the implicit standby guard. However, there is no explicit documented mechanism to prevent the log-trimmer from deleting a segment that the standby has not yet consumed, if the two-day floor has elapsed. The two-day floor is described as an operational sufficiency assumption rather than a monitored invariant. If a standby restarts cold after two days and the segments it needs have been deleted, it cannot replay from the snapshot position. Recommended fix: document whether the standby's current tail position is tracked and consulted by the log-trimmer (analogous to the audit consumer watermark guard in P-07a), or explicitly accept the two-day floor as the sole protection and document it as risk R-007.

3. **[P-08 / SL-03, Ordering dependency on matching-layer RECOVERED signal underspecified in Feature 009]** Feature 014 (SL-03 and AC-SL-17) correctly specifies that event log catch-up must not begin until the matching layer emits its `RECOVERED` signal. This dependency is stated in the Feature 014 document but is absent from the Feature 009 design document's recovery orchestration section, which describes the session layer recovery sequence without referencing the dependency on the matching layer's readiness. This is a cross-feature consistency gap that could mislead an implementer reading Feature 009 in isolation. Recommended fix: add a note in Feature 009's session-layer recovery subsection cross-referencing AC-SL-17 and stating that catch-up is blocked until `RecoveryHealthIndicator = RECOVERED` on the matching layer.

4. **[Missing, IOC/FOK crash-time handling]** The design specifies that IOC/FOK orders are "resolved entirely within a single matching call" with no resting state, and the snapshot contains only resting orders and the stop list. However, there is no documented policy for the case where the matching process crashes during the matching call for an IOC/FOK order (between receiving the command and completing all fill event production). Because the command is logged before processing (P-01), it will be replayed on recovery. The idempotency guard (P-02) handles re-execution if last-applied covers it, but if the crash occurred mid-sweep, the last-applied watermark may not have advanced past this command. The replay will re-execute the IOC/FOK sweep, which is correct for the order book state but would re-produce fill events that may already have been appended to the event log. The event log dedup guard (P-17) on the session layer SPSC addresses live duplicates after failover, but it does not address the matching-layer event log itself containing duplicate entries from two separate partial runs of the same command. Recommended fix: document whether the event log is authoritative-append-only (any partial event sequence from a mid-crash command is superseded by the full event sequence from replay), or document that the matching layer skips event log appends for already-applied seqNos during replay (which is the correct answer but is not explicitly stated).

---

## Well-Specified Areas

**Command log ownership and write-ahead guarantee.** ADR 005, ADR 010, Rule P-01, and the architecture document all consistently state that the sequencer is the sole writer of the command log, that every `SequencedCommand` is appended before the matching layer receives it, and that this is a hard invariant enforced at the layer isolation level. The "never write to the command log from the matching layer" law appears both in the constitution's anti-patterns section and in the ADR.

**Sequence number store design.** Rule P-12 is exceptionally thorough: it specifies the file format (single 8-byte big-endian long), the write ordering invariant (Chronicle Queue append before store update), the fsync mechanism (`FileChannel.force(true)`), and all three corruption cases (absent file, truncated file, store value exceeds log tail). The same specification is consistently reproduced in Feature 012 Rule 4 (sequencer HA) and AC-RU-10. There is no ambiguity in the restart-point determination algorithm.

**Snapshot mechanism.** The two-phase split (matching thread serializes in-place into a pre-allocated `UnsafeBuffer` < 10 µs, background I/O thread flushes to disk 1–10 ms) is fully specified: buffer sizing at startup, overflow guard with FATAL on buffer overrun, skip policy with configurable consecutive-skip threshold and WARN, atomic rename of `.tmp` to live file, CRC32 trailer, graceful-shutdown override of skip policy. The Java Memory Model visibility guarantee (`volatile boolean snapshotReady`, single writer/single reader) is explicitly called out.

**Event log dedup on SPSC hot path (P-17).** The `eventSeqNo` mechanism is specified end-to-end: assignment by `EventLogWriter` after Chronicle Queue append, in-memory per-shard dedup guard in the session layer, Topology A disabling, initialisation from event log catch-up position on restart. The scenario it protects against (standby re-producing events after unplanned failover) is stated clearly.

**Session layer watermark (SL-02).** The `SessionEventLogWatermark` is fully specified: file format (single 8-byte big-endian long), write trigger (after each processed event batch), fsync (explicit `FileChannel.force(true)`), failure policy (FATAL + terminate), corruption handling (absent or non-8-byte: WARN, replay from earliest available segment), and its role in initialising `lastProcessedEventSeqNo` post-restart.

**OrderContext log compaction (P-16).** Both Option A (EOD truncation) and Option B (periodic 24/7 snapshot) are fully specified, including trigger conditions, snapshot content rules, segment deletion eligibility, snapshot file format with magic/CRC32, naming convention, and degraded-mode full replay fallback. The D-1 dedup window interaction is documented.

**Topology A no-op confirmation.** Rule P-09 and the design document both clearly state no Chronicle Queue is opened, no persistence files are created, and `RecoveryHealthIndicator` reports `UP` immediately. This is consistently cross-referenced in the architecture document and component overviews.

**Warm standby via shared sequencer log.** The design correctly observes that no separate replication protocol is needed: the sequencer log is simultaneously the durable record, recovery source, and replication channel. The TRIGGERED_PENDING stop state (P-14) for standby promotion is specified including its idempotency guarantee.

**Event log relay for Topology C (P-18).** The `EventLogRelayServer` and `EventLogRelayTransport` are fully specified: server-side pseudocode, stateless design, per-consumer positioning, TCP vs. Aeron MDC rationale, reconnect behaviour, unavailability safety gate (keeps `RecoveryHealthIndicator` PENDING), and topology-based injection. Acceptance criteria AC-P-18a through AC-P-18d cover all scenarios.

**Failure mode table completeness.** The design's error handling table covers command log append failure (FATAL), event log append failure (FATAL), OrderContext log append failure (FATAL), `SessionEventLogWatermark` fsync failure (FATAL), BookChanged log append failure (WARN + drop), corrupt snapshot (skip, next-oldest), and disk full (treated as append failure). These policies are consistent with the correctness requirements and the audit consumer watermark guard in P-07a.

**Audit consumer watermark guard (P-07a).** The two-condition guard for event log segment deletion (age > retention AND audit consumer watermark advanced past the segment) is fully specified, including the WARN case (age met but audit offline), the FATAL escalation case (offline longer than `audit-offline-max-hours`), the operator intervention requirement, and the regulatory rationale.

---

## Gaps Found

**Gap 1 — [P-03] WatermarkStore write failure policy not documented.**
Scenario: the matching layer crashes while writing the `WatermarkStore` file, leaving it with a stale value. On restart, recovery replays from `max(snapshot, stale_watermark) + 1`, which may re-apply already-applied commands. The per-command idempotency guard (P-02) absorbs these duplicates correctly, so no state corruption occurs. But the write failure policy itself — fsync or no fsync, and what happens if the write fails — is not documented in the matching layer design, unlike every other durable file in the system. This is an underspecification risk rather than a correctness gap because P-02 is the backstop.
Recommended fix: document the `WatermarkStore` write policy (likely "no fsync — same reasoning as command log; process-crash durability is sufficient; P-02 handles any resulting re-replay").

**Gap 2 — [P-07] No explicit standby watermark guard for command log segment deletion.**
Scenario: a warm standby has been offline for more than two days and attempts to restart by loading the latest snapshot and replaying from the snapshot's recorded position. If command log segments covering that position have been trimmed (age > two-day floor, snapshot confirmed valid), the standby's replay will fail with a tailer-past-available-start error.
The two-day floor is stated as the protection mechanism, and it is described as "chosen to exceed the maximum expected standby recovery time." This is an operational assumption rather than a tracked invariant. The P-07a audit consumer guard uses an explicit watermark-based two-condition check; no analogous mechanism exists for the standby's consumption position.
Risk: if the standby is offline for more than two days (unplanned outage, operator oversight), it cannot replay and the operator must redeploy from scratch using a snapshot. This is an operational risk rather than a silent data-loss scenario, but it should be documented explicitly.
Recommended fix: either (a) add a standby watermark file tracking the standby's current sequencer log tail position, consulted by the log-trimmer analogously to the audit consumer watermark, or (b) accept and document the two-day floor as the sole guard with explicit acknowledgement that standby cold-start after >2 days requires snapshot-only recovery (no replay possible from the deleted segments), and designate this as a risk register entry.

**Gap 3 — [P-06 / missing] IOC/FOK crash during matching call — event log idempotency.**
Scenario: the matching process receives a sequenced IOC/FOK command, begins executing the sweep, appends one or more fill events to the event log, then crashes before completing the sweep and advancing the watermark. On recovery, the command is replayed (watermark has not advanced past it). The replay re-executes the sweep and re-appends fill events to the event log. The event log now contains duplicate entries for the fills that were produced in the partial first run.
The session layer's event dedup guard (P-17, `eventSeqNo`) will correctly discard the duplicate events during live processing after recovery. But the event log itself contains duplicates, which means the audit consumer (tailing the event log independently) would process the same fill twice unless it also implements a dedup guard. There is no documented per-fill dedup mechanism in the audit consumer; it is described as "watermark-based catch-up" with no mention of event-level dedup.
Recommended fix: document whether the matching layer skips event log appends for commands whose seqNo is <= last-applied during replay (which would prevent duplicate event log entries), or document that the audit consumer must apply its own dedup guard using `eventSeqNo` from P-17.

**Gap 4 — [Missing] GTD order expiry at crash time — recovery handling.**
The architecture document notes "orders whose `expireAt` has already passed are expired immediately on recovery" (§3.16). However, neither Feature 009 nor Feature 014 specifies this as a rule. The mechanism — `GtdExpiryMonitor` rebuilding from `OrderContextStore` during event-log catch-up — is described only in the architecture document's notes. There is no acceptance criterion covering GTD expiry-at-recovery in either feature.
Risk: if an implementer reads only the feature documents, this recovery case is invisible. An expired GTD order could survive recovery as a resting order and fill against a new counterparty.
Recommended fix: add a rule and acceptance criterion to Feature 009 (or Feature 014) specifying that GTD orders whose `expireAt` has elapsed are cancelled during the recovery sequence, before the Logon gate opens.

---

## Cross-Feature Inconsistencies

**Inconsistency 1 — Feature 009 recovery orchestration section omits the matching-layer RECOVERED dependency.**
Feature 014 (SL-03, AC-SL-17) specifies that the session layer's event log catch-up must not begin until the matching layer emits its `RECOVERED` signal. Feature 009's recovery orchestration section describes the session layer recovery steps (replay OrderContextStore, then read event log from watermark) without mentioning this ordering constraint. An implementer reading Feature 009 in isolation would miss this sequencing requirement and could produce a session layer that begins event log catch-up before the matching layer has completed its own recovery replay, permanently missing fills that were in the matching layer's in-progress replay at that moment.

**No other material cross-feature inconsistencies were found.** ADR 005 and Feature 009 are consistent on ownership (sequencer owns command log, matching layer owns event log and snapshots). Feature 012 and Feature 009 are consistent on warm standby (P-11 and HA-01), pre-established connections (P-13 and HA-02), and TRIGGERED_PENDING stops (P-14 and HA-03). Feature 014 and Feature 009 are consistent on session layer persistence (P-08 and SL-01..SL-05) and logon gating (P-10 and SL-04).

---

## Configuration Gaps

All material configuration keys are present. The following minor gaps are noted:

| Gap | Detail |
|-----|--------|
| `WatermarkStore` path | No configuration key is documented for the matching-layer `WatermarkStore` file path. The `SessionEventLogWatermark` path has an explicit key (`market.persistence.session-event-watermark-path`) and default. The matching-layer watermark file is described in the design document and architecture but its path or naming convention is never given a configuration key name. |
| `BookChanged` log path (Topology B) | The `BookChangedLogWriter` is documented in the design as a separate Chronicle Queue log, but no configuration key for its directory path appears in the Feature 009 configuration table. All other Chronicle Queue log directories have explicit keys. |
| Chronicle Queue roll cycle | Documented as `DAILY` for all logs in the design document but no configuration key is provided to override this (it is treated as a hard-coded design decision). This is acceptable as a design decision but should be explicitly stated as non-configurable in the configuration table to prevent confusion. |
| `AuditEventLogWatermark` path | The audit consumer watermark is described in architecture §3.13 but does not appear in the Feature 009 configuration table. Its path, format, and fsync policy are not specified in any feature document (referenced to "architecture.md S3.13" in the design out-of-scope note, but §3.13 in architecture.md describes behaviour, not the file specification). |
