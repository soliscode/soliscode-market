# Design Review: Persistence and Recovery — 2026-04-02

> Reviewer: agents/system-review/persistence-recovery-validator.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **[Feature 012 Rule 4 / P-12 inconsistency — SequenceNumberStore fsync policy]** Feature 012 Rule 4 line 55 states `SequenceNumberStore` is "written via `FileChannel.force(true)` after each Chronicle Queue append," directly contradicting Feature 009 Rule P-12 which specifies it is written on graceful shutdown only (not per-command). The Feature 012 text is the stale version that a prior review cycle (archived under `docs/archive/2026-03-24`) identified as erroneous and catastrophic in terms of latency (50–200 µs per command on the sequencer hot path). Correct Feature 012 Rule 4 to match P-12: write on graceful shutdown only; log tail is the authoritative restart source.

2. **[Missing — Topology C WatermarkStore shared-filesystem requirement not enforced at startup]** The `market.persistence.command-watermark-path` config note documents that in Topology C the path must be on a shared filesystem accessible by both primary and standby. However, there is no documented `MarketConfigValidator` check that rejects misconfigured single-host paths in Topology C. If the watermark file is on a local path unreachable by the standby, promotion-time watermark writes (HA-05 / Rule 1 of Feature 012) fail silently or with an `IOException` at runtime. Add startup validation that warns or errors when `market.topology=multi-machine` and `command-watermark-path` does not appear to be a network path or when `standalone-watermark-shared` is not acknowledged.

3. **[Missing — Session layer `EventLogCatchUpReader` orphan-range skipping (P-19e) not cited in Feature 014 acceptance criteria]** Rule P-19e item 5 specifies that `EventLogCatchUpReader` must skip orphan range `[eventLogSafePosition, RECOVERY_FENCE_index)` during event log catch-up to prevent orphan partial-fill `ExecutionReport` messages from entering the QFJ message store and being delivered to reconnecting clients. This requirement is referenced across P-19e and AC-P-19f in Feature 009, but Feature 014's acceptance criteria table does not contain a corresponding entry. AC-SL-03 only says "session layer processes all MatchingEvents from last watermark" — it does not mention the `RECOVERY_FENCE` skip behaviour. Without an explicit AC in Feature 014, the implementation test coverage for this correctness invariant is fragmented. Add an AC-SL-nn entry to Feature 014 covering `RECOVERY_FENCE` skip during catch-up, pointing to P-19e and AC-P-19f as the authoritative spec.

4. **[Missing config key — `market.persistence.event-log-relay.host` obsoleted by etcd discovery but static key still in config table]** Rule P-18 states that in Topology C, `EventLogRelayTransport` does *not* read a static `event-log-relay.host` config key — it reads the active relay address from etcd at connection time. However, the Feature 009 configuration table still lists `market.persistence.event-log-relay.host` as "required (Topology C)" with no note that it is deprecated or superseded by etcd discovery. Operators reading the config table will configure a static host key that is silently ignored by the runtime. Resolve by either: (a) removing the static key from the config table and documenting the etcd key (`/market/{shard}/relay-address`) as the discovery mechanism, or (b) retaining the static key as a fallback with a clear precedence note (etcd wins; static key used only when etcd is unavailable).

---

## Well-Specified Areas

**Command log write-ahead guarantee and ownership:** ADR 005 and ADR 010 are fully consistent. The sequencer is the sole writer; every `SequencedCommand` is appended before the matching layer receives it; write-order invariant (Chronicle Queue append precedes `SequenceNumberStore` update) is stated in both ADR 010 and P-12 and reflected in AC-P-12a/b.

**Idempotency (P-02):** The idempotency guard — skip commands with `seqNo <= lastAppliedCommandSeqNo` — is clearly specified, covers nested crash-during-recovery scenarios, and is backed by AC-P-02. The two-value watermark (P-03) with atomic `FileChannel.force(true)` write is well-specified, including the second write site at standby promotion (HA-05) and the interaction between per-command WARN-and-continue failure and promotion-time FATAL.

**RECOVERY_FENCE sentinel (P-19):** Exceptionally thorough. Covers when to emit, content, audit consumer behaviour including idempotent writes for orphan-derived trade records already in the store, IOC/FOK full re-execution contract (including FOK dry-run re-execution), and topology scoping. The five invariants of P-19e form a complete correctness argument. The matching between Rule P-03 write order invariant and P-19b clean-watermark path is sound.

**Snapshot mechanism:** The two-phase split (matching thread serializes, background I/O thread flushes), CRC32 validation, atomic rename (`.tmp` → live), skip policy on I/O thread backlog, and Phase 2 disk-error handling (WARN + release buffer + no log-trimmer notification) are all specified at implementation level. Buffer overflow guard (defence-in-depth check on every SBE write offset) is documented. Shutdown snapshot behaviour (normal skip policy suspended) is specified.

**Log lifecycle and retention guards:** P-07 (snapshot-gated command log deletion), P-07a (two-condition guard for event log: age AND audit consumer watermark), P-07b (Topology B standby watermark guard with WARN+proceed asymmetry), and the Topology C accepted-risk gap are all fully documented with escalation paths (WARN → FATAL for P-07a, WARN → delete for P-07b). The two-day retention floor rationale is stated.

**Session layer recovery (P-08, SL-01..SL-05):** Full replay from log start enforced as a hard requirement; partial recovery rejected. Dual-threshold watermark fsync (batch-events OR wall-clock) with FATAL on failure eliminates stale-watermark duplicate-fill risk. Ordering dependency (event log catch-up after matching RECOVERED signal, AC-SL-17) is specified in both Feature 014 and Feature 009 design. Logon gate conditions are explicit and enumerated in architecture §3.7.2.

**Warm standby and failover:** P-11 specifies standby writes events to its local event log (byte-identical replica) and routes to null SPSC sink; P-13 (pre-established connections); P-14 (TRIGGERED_PENDING stops + idempotent synthetic command submission); HA-05 (promotion-time WatermarkStore fsync before opening transport endpoint). Unplanned failover "no lag gate" design decision is explicitly documented with its RTO formula and standby lag alert threshold. Topology C accepted risk for standby offline beyond retention floor is declared.

**Event dedup (P-17):** Mechanism (Chronicle Queue index as `eventSeqNo`, in-memory `lastProcessedEventSeqNo` per shard, O(1) comparison per event, restart initialization from catch-up tail) is complete. Interaction with RECOVERY_FENCE (`RECOVERY_FENCE` does not update `lastProcessedEventSeqNo`) is specified in the design doc.

**GTD expiry during recovery (P-20):** Correctly positioned in recovery sequence (after replay, before transport opens). Idempotency (no-op for already-terminal orders) documented. Rationale (silent correctness defect without this step) explicit.

**OrderContext log compaction (P-16):** Both Option A (EOD) and Option B (periodic) triggers specified, snapshot content for each defined, segment deletion eligibility for each defined, recovery path (from snapshot or from log start in degraded mode) specified, CRC32 validation included.

**Topology A no-op confirmation:** Fully specified. NoOp implementations listed, no persistence config required, `RecoveryHealthIndicator` returns UP immediately, state loss on restart documented as R-016, risk entry present.

**Configuration completeness:** The configuration table is comprehensive. All eleven checklist keys are present: command log directory, event log directory, session log directory, roll cycle (DAILY, documented in design), segment size (default block size documented), fsync policy (documented per use case), snapshot interval, snapshot directory, event log retention, recovery timeout, and OrderContextStore log path. Validator bounds and startup rejection conditions are specified for the most critical keys.

**Cross-feature consistency (ADR 005 / Feature 009 / Feature 012 / Feature 014):** Ownership (sequencer owns command log, matching owns event log) is consistent across all four documents. Feature 012 warm standby tailing and TRIGGERED_PENDING semantics match P-11 and P-14. Feature 014 SL-01..SL-04 and P-08 are consistent; P-08 explicitly defers to Feature 014 as authoritative. Architecture §3.7 startup order and gate conditions match §3.7.2 and the session layer overview.

**Risk register:** R-005 (Chronicle Queue append failure), R-006 (hardware crash RPO), R-012 (snapshot serialization pause), R-014 (session layer crash), and R-016 (Topology A state loss) all have persistence-related entries. The risk register is adequate for the persistence domain.

---

## Gaps Found

**Gap 1 — Feature 012 Rule 4 / P-12 SequenceNumberStore fsync policy inconsistency**
- Rule ID: P-12 vs. Feature 012 Rule 4 (line 55)
- Scenario: An implementor reads Feature 012 Rule 4 directly and implements per-command `FileChannel.force(true)` on the `SequenceNumberStore` file. At 10,000 commands/second that adds 500–2,000 ms of blocking I/O per second to the sequencer hot path, catastrophically violating N-01.
- Risk: Performance failure; the N-01 1 ms latency NFR becomes unachievable by an order of magnitude.
- Fix: Update Feature 012 Rule 4 line 55 to read: "written on graceful shutdown only (not per-command); the log tail is the authoritative restart source." Refer to P-12 for full specification without re-stating conflicting text.

**Gap 2 — Topology C WatermarkStore shared-filesystem dependency not startup-validated**
- Rule ID: P-03 (config note) / Missing startup validation
- Scenario: In Topology C, a new operator follows the default path for `market.persistence.command-watermark-path` (a local directory path). The primary writes the watermark; the standby cannot read it at promotion time and exits FATAL (per P-03 "promotion-time FATAL if watermark unreadable"). This is an avoidable hard failure that should be caught at configuration time, not at promotion time.
- Risk: Operational failure during unplanned failover with no automatic recovery path.
- Fix: Add a `MarketConfigValidator` check: when `market.topology=multi-machine`, emit WARN if `command-watermark-path` appears to be a local path without explicit operator acknowledgement (`market.persistence.watermark-shared-filesystem-acknowledged=true`). Document the etcd-based or NFS-based sharing requirement more prominently in the startup error message.

**Gap 3 — Feature 014 missing AC for EventLogCatchUpReader RECOVERY_FENCE skip**
- Rule ID: P-19e item 5 / AC-P-19f / Missing AC in Feature 014
- Scenario: An implementor implements `EventLogCatchUpReader` (Feature 014) against Feature 014's acceptance criteria only. AC-SL-03 says "processes all MatchingEvents from last watermark" — no mention of `RECOVERY_FENCE`. The orphan-range skip logic is specified only in Feature 009 AC-P-19f and P-19e. Feature 014 is the authoritative specification for session layer behaviour; if it is incomplete, session-layer tests may not cover this path.
- Risk: Orphan partial-fill `ExecutionReport` messages entered into QFJ message store and delivered to reconnecting clients as if they were valid fills. This would represent stale / incorrect fill data delivered over FIX.
- Fix: Add an acceptance criterion to Feature 014 (e.g., AC-SL-18): "During event log catch-up, on encountering a `RECOVERY_FENCE` event, `EventLogCatchUpReader` skips all events in the orphan range `[safePosition, RECOVERY_FENCE_index)` and resumes from `RECOVERY_FENCE_index + 1`; no orphan-derived `ExecutionReport` messages are stored in the QFJ message store."

**Gap 4 — Static `event-log-relay.host` config key documented as required but superseded by etcd discovery**
- Rule ID: P-18 / Configuration table
- Scenario: Feature 009 Rule P-18 specifies etcd-based relay address discovery in Topology C (`/market/{shard}/relay-address`). The config table still lists `market.persistence.event-log-relay.host` as "required (Topology C)." Operators provisioning a Topology C deployment will configure this key; the runtime ignores it and reads from etcd. Silent misconfiguration; if etcd is unavailable at startup, the consumer has no static fallback.
- Risk: Operator confusion; possible missed fallback path; potential for connection failures if etcd is down at consumer startup.
- Fix: Update the config table entry for `market.persistence.event-log-relay.host` to document its relationship to the etcd discovery mechanism — either mark it deprecated (superseded by etcd key `/market/{shard}/relay-address`) or document the fallback precedence rule explicitly.

---

## Cross-Feature Inconsistencies

**Feature 012 Rule 4 vs. Feature 009 Rule P-12 (SequenceNumberStore fsync policy):** This is the primary and only cross-feature inconsistency. Feature 012 Rule 4 (line 55) states the file is "written via `FileChannel.force(true)` after each Chronicle Queue append." Feature 009 Rule P-12 states the write is "on graceful shutdown only — not per-command." ADR 010 is consistent with P-12 (shutdown-only). The Feature 012 text is a stale holdover from before the correction documented in the archived 2026-03-24 review cycle. Feature 009's P-12 is the normative and correct specification; Feature 012 must be updated to match.

All other cross-feature relationships reviewed (ADR 005 ↔ Feature 009, Feature 009 P-11/P-13/P-14 ↔ Feature 012 Rule 1, Feature 009 P-08 ↔ Feature 014 SL-01..SL-05, Feature 014 SL-04 ↔ architecture §3.7.2 gate conditions, Feature 009 P-19e ↔ Feature 014 SL-03 text reference) are consistent.

---

## Configuration Gaps

All primary configuration keys required by the checklist are present in the Feature 009 configuration table. The following minor gaps exist:

**`market.persistence.event-log-relay.host`:** Present in the table as "required (Topology C)" but contradicted by Rule P-18 (etcd-based discovery supersedes static host). Needs clarification of whether it is a deprecated fallback or removed entirely.

**`chronicle.queue.fsync`:** Architecture §3.9 documents this as a general Chronicle Queue capability available for configuration (`chronicle.queue.fsync=true`) but notes it is not enabled by default. This key does not appear in the Feature 009 configuration table. As it represents an operator-accessible durability lever (relevant to the machine-crash RPO documented in R-006 and NFR N-11), it should be added to the configuration table with its default (`false`), valid values (`true`/`false`), and a cross-reference to R-006 and the fsync policy design table in Feature 009.

**`market.persistence.watermark-shared-filesystem-acknowledged`:** This key is referenced under Gap 2 above as a recommended addition for Topology C validation. It does not currently exist; adding it and the corresponding validator check closes Gap 2.
