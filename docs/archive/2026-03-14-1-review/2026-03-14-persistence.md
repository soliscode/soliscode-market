# Design Review: Persistence & Recovery — 2026-03-14

> Reviewer: agents/system-review/persistence-recovery-validator.md

I now have all the information needed to produce the comprehensive review report. Let me compile my findings:

---

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **[Missing] Sequencer-to-SequenceNumberStore consistency gap** — There is no documented invariant or startup check to reconcile the `SequenceNumberStore` metadata file against the actual tail position of the command log Chronicle Queue. If the sequencer crashes between writing to the log and persisting the store, the store's recorded value is stale and resume-from-N+1 will re-assign a sequence number that is already in the log, violating the gap-free guarantee. Recommended fix: on sequencer startup, read the Chronicle Queue tail position as well as the store value and resume from `max(store_value, log_tail_position) + 1`; document this as the authoritative restart rule in P-12 and ADR 010.

2. **[Missing] Session-layer watermark durability specification** — Rule P-08 and SL-02 both state the event log watermark is persisted, and `SessionEventLogWatermark` is named in the session-layer component overview. However, neither Feature 009 nor Feature 014 documents the physical format of this watermark (file path, update frequency, fsync policy, failure-mode on write failure). SL-02 says "updated and persisted after each event batch" but the failure-mode policy (FATAL vs. WARN vs. silently skip) is not specified. If the watermark write fails silently, recovery will re-process already-delivered fills and potentially issue duplicate `ExecutionReport`s to FIX clients — violating correctness. Recommended fix: add a failure-mode row for the `SessionEventLogWatermark` to the failure-mode table in Feature 009's design.md (analogous to the Chronicle Queue append failure rows). Specify the physical format and path alongside the OrderContext snapshot format.

3. **[Missing] Standby log-trimming guard** — Rule P-07 and the design.md specify that command log segments are eligible for deletion after a snapshot is confirmed valid and their end position is before the snapshot's recorded sequence position. The design also includes a "retention floor of two days." However, there is no documented guard ensuring that segments not yet consumed by the standby process are protected from deletion. In a Topology B/C deployment where the standby has fallen significantly behind (e.g., just deployed, loading snapshot), the log-trimming job could delete segments the standby has not yet applied. The standby's `SequencerLogReplayer` would then encounter a gap and is documented to exit with FATAL. The two-day retention floor provides an implicit guard, but there is no explicit invariant linking the standby's current tail position to the deletion eligibility check. Recommended fix: document the retention floor as the explicit guard for the standby case; add a statement that the two-day floor is chosen to be larger than any expected standby recovery time; reference this in both Feature 009 and Feature 012.

4. **[Missing] Session-layer watermark before earliest retained event log segment** — Feature 014 (edge case table) notes: "Log ERROR with gap range; resume from earliest available; fills in the gap are absent from QFJ MessageStore; affected clients cannot retrieve those fills via ResendRequest." This edge case is present in the requirements document but no corresponding monitoring counter, alert specification, or operator remediation procedure is documented. The event log retention period is 7 days by default, while the max session-layer recovery time target (P-10) is unquantified (stated only as "a brief TCP disconnect"). If the session layer is down for more than 7 days, fills are permanently lost from the QFJ message store. Recommended fix: add a configuration note documenting that `audit-log-retention-days` must exceed the maximum tolerable session-layer outage duration; add an observable metric or alert for the gap condition.

5. **[Missing] Recovery timeout / maximum recovery declaration** — Rule P-10 specifies only that recovery is "fast enough for FIX clients to experience a brief TCP disconnect." AC-P-10 verifies this by integration test. Neither Feature 009 nor the configuration table documents a `recovery-timeout` configuration key — a maximum wall-clock time after which the system declares recovery failed and alerts the operator. The checklist item for this is explicitly listed as "Recovery timeout (maximum time before the system declares recovery failed)" in the configuration completeness section. Recommended fix: add `market.persistence.recovery-timeout-seconds` to the Feature 009 configuration table with a documented default and behaviour on timeout (emit alert, do not open matching transport, require operator intervention).

6. **[Missing] Snapshot buffer overflow / oversized book guard** — The design specifies that per-instrument `UnsafeBuffer`s are pre-allocated at startup with size `order-state-pool-size × bytes-per-order-state + stop-list-pool-size × bytes-per-stop-entry + header-overhead`, with an override via `market.persistence.snapshot-buffer-bytes`. However, no failure mode is documented for the case where the actual book state at snapshot time exceeds the pre-allocated buffer (e.g., if pool-size configuration is wrong or a snapshot is triggered before the pool overflow guard fires). Recommended fix: document the behaviour if serialization overflows the `UnsafeBuffer` (FATAL + process exit is the only safe choice) and add a startup validation check that the buffer size is consistent with `order-state-pool-size`.

7. **[P-16] OrderContext snapshot compaction — fsync before log-segment deletion** — The design.md describes Option A and Option B compaction and specifies that segments are deleted "after writing and fsync-ing the snapshot file." P-16c says "all Chronicle Queue log segments are deleted after snapshot fsync." This is correct. However, there is no documented guard for a crash that occurs between the fsync of the snapshot file and the deletion of the log segments. The worst case is that the snapshot is written but the old log segments are not yet deleted — on restart, recovery loads the snapshot and replays post-snapshot log entries normally. This is benign. The converse — segments deleted before snapshot is fsynced — cannot occur because the code specifies delete-after-fsync. But there is also no documented guard for a crash during the segment deletion pass (some segments deleted, others not). Recommended fix: document that segment deletion is idempotent (files already deleted are silently skipped) and that partial deletion is safe because the snapshot covers all state up to its recorded log position.

---

## Well-Specified Areas

**Command log ownership and write-ahead guarantee.** ADR 010, ADR 005, and Feature 009 are unambiguous and consistent: the sequencer is the sole writer of the command log; the matching layer is a pure consumer. The write-ahead guarantee (append before the matching layer receives the command) is stated in ADR 005 and enforced by the Chronicle Queue tailer model. The matching layer's anti-pattern prohibition ("never write to the command log") is stated in the constitution §5.

**Sequencer recovery.** The restart sequence (read `SequenceNumberStore`, resume from N+1) is stated in ADR 005, Rule P-12, and Feature 012 Rule 4 (RU-10), and the architecture diagram §3.7. These are mutually consistent. The sequencer-as-SPOF-mitigation design (no order book state, just a counter and log) is well-reasoned.

**Matching layer recovery orchestration.** The five-step recovery sequence (SnapshotLoader → WatermarkStore → SequencerLogReplayer → InstrumentProcessor → RecoveryHealthIndicator) is documented identically in Feature 009 design.md and architecture §3.7. The idempotency guard (skip seqNo ≤ last-applied) is in Rule P-02 and AC-P-02. The `max(snapshot_position, watermark_position) + 1` replay start is documented in P-03 and the recovery orchestration sequence diagram.

**Snapshot design.** The two-phase split (serialization on matching thread < 10 µs, I/O on background thread) is thoroughly specified with a concrete rationale, skip policy, shutdown override, buffer sizing, naming convention (`{instrumentId}_{seqNo}.snap`), CRC32 validity check, and atomic temp-file rename. The no-block guarantee for the matching thread is preserved in all cases.

**IOC/FOK recovery correctness.** IOC and FOK orders are entirely resolved within a single matching call and produce only terminal events. They cannot appear as resting orders in any snapshot. Rule P-06 (replay from snapshot) therefore automatically handles them correctly — they will not be present in the recovered order book, which is exactly correct.

**Stop order trigger and standby (P-14/HA-03/RU-07).** The `TRIGGERED_PENDING` mechanism is specified with full idempotency guarantees: on lease acquisition the standby submits synthetic commands; if the crashed primary had already submitted them, the `OrderManager` state machine produces a no-op. This is consistent across Feature 009 (P-14), Feature 012 (HA-03, RU-07), the architecture §3.9, and the matching-layer component overview.

**Session layer recovery (P-08/SL-01..SL-05).** The two-phase session recovery (OrderContextStore rebuild + event log catch-up) is specified consistently across ADR 005, Feature 009, Feature 014, and the architecture §3.12. The logon-gating requirement (Logon requests rejected until both phases complete) is stated in SL-04 with an edge case for clients that reconnect early (RejectLogon). The QFJ file-backed session store (SL-05) correctly provides FIX sequence number continuity independent of the domain-level recovery.

**Event dedup on SPSC hot path (P-17).** The mechanism (embed `eventSeqNo` = Chronicle Queue index; in-memory per-shard `lastProcessedEventSeqNo`; discard if `eventSeqNo <= lastProcessed`) is fully specified including: Topology A no-op, restart initialisation from catch-up tail position, hot-path cost (one integer comparison), and scope (only SPSC path — BookChanged excluded). This cleanly solves the duplicate ExecutionReport problem after unplanned failover.

**OrderContext log compaction (P-16).** The Option A (EOD) and Option B (24/7 periodic) compaction paths are well-specified with trigger conditions, snapshot content, segment deletion eligibility, naming convention, CRC32 validation, and degraded-mode fallback (full replay). The D-1 dedup window interacts correctly with both paths.

**Chronicle Queue fsync policy.** The deliberate choice of OS-page-cache-only (no per-write fsync) is clearly justified (process-crash durability is the design requirement; hardware-crash durability is delegated to infrastructure; fsync is incompatible with N-01). Risk R-006 explicitly accepts this. The latency analysis shows the expected critical-path contribution of Chronicle Queue appends (~1-5 µs p99).

**Failure-mode policy.** The FATAL/terminate policy for correctness-critical logs (command, event, OrderContext) vs. WARN/drop for derived data (BookChanged) is specified, justified, and consistent between the design.md table and the error-handling table.

**Topology A no-persistence.** Rule P-09 and AC-P-09 explicitly confirm no Chronicle Queue is opened; `RecoveryHealthIndicator` reports UP immediately; sequence numbers reset on restart; complete state loss is by design and documented in Risk R-016. The no-op replacements (`NoOpEventLogWriter`, `InProcessSequencerTransport`, etc.) are named in the design.

**Log retention and trimming.** The command log two-day retention floor, event log `audit-log-retention-days` retention, and the trigger (confirmed snapshot notification to log-trimming job after SnapshotIoThread completes) are consistently documented across Feature 009 design.md and the architecture.

**Warm standby design.** Rule P-11 (HA-01), P-13 (HA-02), and the architecture §3.9 are consistent: the standby tails the same log independently, maintains an up-to-date order book, routes events to a null sink, and pre-establishes outbound connections at startup. The lag metric and alertable threshold (HA-04) are documented in Feature 012 configuration.

**Planned handoff protocol.** The primary-resolves-all-triggered-stops-before-releasing-lease requirement (RU-02) is critical for correctness (no `TRIGGERED_PENDING` stops remain on lease release) and is consistently specified in Feature 012 Rules 2 and 3, architecture §3.9, and the matching-layer component overview.

---

## Gaps Found

**Gap 1 — Sequencer SequenceNumberStore / log-tail consistency [Rule P-12 / ADR 010]**

- Scenario: sequencer appends `SequencedCommand` with seqNo=N to the log, then crashes before writing N to `SequenceNumberStore`. On restart, store reads N-1, sequencer resumes from N (re-using the sequence number already in the log).
- Risk: gap-free invariant violated (ADR 010 §Consequences: "Sequence numbers are unique, gap-free"). The matching layer on replay would process seqNo=N twice, but the idempotency guard (P-02) would skip the second occurrence — so the book state itself is correct. However the rule states uniqueness, and the duplicate in the log could confuse operators and log analysis tooling. The more severe scenario is: sequencer persists N to the store, then crashes before the log append completes. The log tail is at N-1. The store says N. Resume from N+1. SeqNo N is permanently missing from the log — a true gap.
- Correctness risk: a gap in the command log means a command was accepted by the sequencer (client received no rejection) but was never applied by the matching layer. Data loss.
- Recommended fix: on sequencer startup, derive the effective last-assigned sequence number from `max(SequenceNumberStore value, Chronicle Queue log tail position)`. Document this as the recovery rule in both P-12 and ADR 010.

**Gap 2 — SessionEventLogWatermark failure-mode policy [Rule P-08 / SL-02]**

- Scenario: the session layer processes a batch of fills from the event log, the watermark write to disk fails, and the session layer continues processing. On next restart, the watermark is behind the actual last-processed position. The catch-up phase re-processes already-delivered fills. `ExecutionReportBuilder` writes duplicate entries to the QFJ message store, which FIX clients retrieve via `ResendRequest`, receiving duplicate fill reports.
- Correctness risk: duplicate ExecutionReports to FIX clients violate the exactly-once delivery requirement.
- Note: P-17 / Rule P-17b guards against duplicate MatchingEvents on the SPSC hot path during failover, but that guard relies on `lastProcessedEventSeqNo` being initialised correctly from the watermark during catch-up (P-17d). If the watermark is stale, the initialisation value is wrong, and the dedup guard will not discard events that were already processed in the previous session.
- Recommended fix: add `SessionEventLogWatermark` append failure to the failure-mode table in Feature 009 design.md with policy FATAL + terminate session process; add a monitoring counter for watermark-advance latency; document the physical storage format and path.

**Gap 3 — No explicit standby log-consumption guard in log-trimming [Rule P-07 / P-11]**

- Scenario: snapshot is confirmed valid at seqNo=1,000,000. Log-trimming job deletes segments up to seqNo=1,000,000. Standby process was just deployed and loaded the snapshot at seqNo=800,000; it is replaying from seqNo=800,001. The two-day floor saves it if less than two days of segments were trimmed. However, if the snapshot at 1,000,000 was taken in the last 2 days but the standby loaded an older snapshot (e.g., seqNo=500,000 from 3 days ago) because the newest snapshot was corrupt, the standby needs segments from day 3, which may have been deleted.
- Correctness risk: standby forced to FATAL + exit because it cannot tail from a log position that no longer exists. No correctness violation for the primary (which is live) but HA capability is lost.
- Recommended fix: explicitly document the invariant that the two-day retention floor is chosen to exceed the maximum standby recovery time; add a note that if a snapshot corruption forces replay from an older snapshot, the operator must verify the required log segments are still present.

**Gap 4 — Snapshot buffer overflow not documented as FATAL [Design.md §Snapshot Design]**

- Scenario: `market.persistence.snapshot-buffer-bytes` is not set; buffer is sized to `order-state-pool-size × bytes-per-order-state`. A configuration error causes `order-state-pool-size` to be too small, the pool exhaustion guard fires at `REJECT` policy, new orders are rejected, but existing resting orders already exceed the buffer capacity. At snapshot time, the SBE encoder writes beyond the `UnsafeBuffer` end.
- Correctness risk: corrupted snapshot file (CRC32 will fail, so it will be skipped) or, worse, memory corruption in the JVM if `UnsafeBuffer` writes are unchecked. Recovery would fall back to the next-oldest snapshot or full replay — data is not lost but snapshot-based recovery time bound is broken.
- Recommended fix: add an explicit bounds check before each SBE write in Phase 1; document the failure mode (FATAL + process exit) if bounds are exceeded; add startup validation asserting `snapshot-buffer-bytes >= (order-state-pool-size × max-order-state-size + stop-list-pool-size × max-stop-entry-size + overhead)`.

**Gap 5 — Recovery time budget unquantified [Rule P-10]**

- Scenario: a snapshot at seqNo=N captures the book. One million commands are logged after the snapshot before a crash. Recovery must replay one million commands. With a 300-second snapshot interval at 10,000 commands/second, this is 3 million commands — several minutes of replay at matching-engine speed.
- Correctness risk: none — recovery is correct. But P-10's stated guarantee ("brief TCP disconnect") may not hold for a long replay.
- Condition: this is not a correctness gap but a configuration completeness gap. There is no documented `recovery-timeout-seconds` key; there is no documented maximum recovery time for the matching layer or session layer. The session layer references P-10's wording but neither Feature 009 nor Feature 014 quantifies the expected recovery time in terms of the snapshot interval and throughput.
- Recommended fix: add `market.persistence.recovery-timeout-seconds` to the Feature 009 configuration table; document the formula: `worst-case-replay-time ≈ (snapshot-interval-seconds × max-throughput-commands/sec) / replay-throughput-commands/sec`.

**Gap 6 — Partial segment deletion during compaction (OrderContext) not documented as safe [P-16c]**

- Scenario: Option A or Option B compaction writes the snapshot file (fsynced), then begins deleting Chronicle Queue log segments. The session process crashes after deleting some but not all segments. On restart, `SnapshotLoader` loads the snapshot; the log replay starts at `snapshot.logPosition`. If some post-snapshot segments were also deleted in the crash (unlikely but possible if the deletion pass was not atomic), some post-snapshot entries are missing from the log.
- Correctness risk: incomplete `OrderContext` replay — missing entries from the log. This corresponds to TD-011 in the technical debt register (already noted). The risk is accepted there as a gap to be addressed.
- Condition: this is already tracked in TD-011. The gap is that no `OrderContext` log integrity validation is specified at startup to detect this condition before accepting Logons.
- Recommended fix: add a startup check that verifies the Chronicle Queue log is contiguous from `snapshot.logPosition` to the current tail; if a gap is detected, emit FATAL + halt (rather than silently serving an incomplete store).

---

## Cross-Feature Inconsistencies

No blocking cross-feature contradictions were found. The following minor observations are noted:

**Architecture §3.7 note vs. session-layer recovery requirements:** The architecture notes "if the [OrderContext] log is incomplete, the store starts partial and clients must re-query open orders." This contradicts Rule P-08 ("full correctness, P-08; partial recovery is not acceptable") and SL-01 ("This is a hard correctness requirement — partial recovery is not acceptable"). The architecture note reads as an engineering caveat (TD-011), but the contradiction should be resolved — either the architecture note is removed and replaced with "if the log is incomplete, recovery fails with FATAL" (aligning with P-08), or P-08 is weakened to acknowledge the gap. TD-011 captures this as technical debt (medium priority). This is flagged as a condition, not blocking, because P-08 is the controlling requirement.

**Feature 009 design.md §Recovery Orchestration step 1** says `SequencerLogReplayer` "opens a Chronicle Queue tailer at the snapshot's `seqNo` position." But Rule P-03 and the architecture diagram §3.7 both specify the replay start is `max(snapshot position, watermark position) + 1`. The design.md sequence diagram (§Data Flow) correctly shows the watermark check (`WatermarkStore.read last-applied position`, then `open tailer at max(snapshot, watermark) + 1`). The prose description in the recovery orchestration steps omits the watermark step in step 2. This is a documentation inconsistency (the diagram is correct, the prose step is incomplete) and is flagged as a condition.

**Rule numbering gap in Feature 009 requirements:** Rules are numbered P-01 through P-17 but skip P-16 (which appears below P-17 in document ordering) and have no P-18 or higher. The acceptance criteria table includes AC-P-16a through AC-P-16f and AC-P-17a through AC-P-17e. The numbering order in the document (P-17 appears before P-16) does not match the numerical order. This is a cosmetic/navigational issue only; all rules are present and referenced.

---

## Configuration Gaps

The following persistence-related configuration keys are either missing from the Feature 009 configuration table or underspecified:

| Gap | Status |
|-----|--------|
| Chronicle Queue segment block size (explicitly noted as "default 64 MB, no override needed" in design.md; not a separate config key — acceptable) | Documented, no key needed |
| Roll cycle (`DAILY` for all logs; not a config key — hardcoded by design) | Documented, hardcoded by design |
| fsync policy (documented as OS page-cache only; not a per-key config — single global policy) | Documented, not configurable |
| Snapshot frequency: `market.persistence.snapshot-interval-seconds` | Present in table, default 300 |
| Snapshot directory: `market.persistence.snapshot-dir` | Present |
| Command log directory: `market.persistence.command-log-dir` | Present |
| Event log directory: `market.persistence.event-log-dir` | Present |
| Session OrderContext log directory: `market.persistence.session-log-dir` | Present |
| Event log retention: `market.persistence.audit-log-retention-days` | Present, default 7 |
| **`market.persistence.recovery-timeout-seconds`** | **MISSING** — no timeout for matching-layer recovery; see Condition 5 |
| **`market.persistence.snapshot-buffer-bytes`** | Present in design.md prose but absent from the configuration table |
| **`market.persistence.snapshot-max-consecutive-skips`** | Present in design.md prose and architecture §3.8 but absent from the configuration table |
| `market.session.clordid-dedup-window-hours` | Present |
| `market.session.order-context.snapshot-interval-seconds` | Present |
| `market.session.reference-price.store-type` | Present |
| **SessionEventLogWatermark path / format** | Absent from Feature 009 and Feature 014 configuration tables — `SessionEventLogWatermark` is named in component overview but its persistence location is not a documented configuration key |

The three bolded entries (`recovery-timeout-seconds`, `snapshot-buffer-bytes`, `snapshot-max-consecutive-skips`) are present in design prose but not in the configuration table; they should be added to ensure operators can discover and configure them without reading design prose. The `SessionEventLogWatermark` path should be added as `market.persistence.session-event-watermark-path` or co-located with the session-log-dir with documented naming convention.
