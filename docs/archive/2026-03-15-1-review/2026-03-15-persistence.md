# Persistence and Recovery Validator Review — 2026-03-15

## Review Status: APPROVED WITH CONDITIONS

---

## Conditions

**C-01 — WatermarkStore fsync policy not specified**
`SessionEventLogWatermark` (SL-02) specifies explicit `force(true)`. The matching-layer `WatermarkStore` (P-03) has no stated fsync policy. Add to P-03: "WatermarkStore writes are page-cache-only (no fsync); idempotency guard (P-02) compensates for any watermark lag on machine crash."

**C-02 — Sequencer passive standby restart reads `SequenceNumberStore` only, not log tail**
RU-10 (Feature 012) says the passive standby "reads `SequenceNumberStore` to determine last assigned sequence number." P-12 and ADR 010 define the log tail as authoritative. If a passive sequencer reads only the store (which may lag the log tail), it could re-assign sequence numbers already in the log, creating duplicate sequence assignments. Rewrite RU-10 to use the P-12 procedure: read log tail as authoritative; treat store as consistency check only; WARN if store > log tail; resume from `logTail + 1`.

**C-03 — Audit consumer watermark guard for event log deletion is not a formal rule**
The design prose states that an event log segment is eligible for deletion only after the audit consumer's watermark has advanced past it, but no formal rule captures this. If the audit layer is offline for more than `audit-log-retention-days`, age-only deletion could permanently erase unread audit data. Elevate to a named rule (e.g., P-07a): "No event log segment is deleted before both (a) its age exceeds `audit-log-retention-days` AND (b) the audit consumer watermark has advanced past it."

**C-04 — Snapshot buffer size validation formula does not pin SBE schema sizes**
`MarketConfigValidator` checks `snapshot-buffer-bytes >= (pool-size × bytes-per-order-state + ...)` at startup, but the per-entry SBE sizes are not documented in the system design. Add a note to P-05: "The computed minimum must be re-validated whenever the SBE OrderBook or StopList schema changes."

**C-05 — Session layer catch-up start ordering relative to matching layer RECOVERED signal not specified**
Feature 014 SL-04 gates Logon but not the start of event-log catch-up. Clarify in SL-03 or the design: does the session layer wait for the matching layer's RECOVERED signal before beginning catch-up, or may catch-up run concurrently with matching-layer recovery? The event log is append-only and replay does not re-append events, so no correctness risk — but the catch-up completion position determines the initial `lastProcessedEventSeqNo`, which must be correct. Document the intended ordering explicitly.

---

## Well-Specified Areas

- **Command log integrity (P-01, P-12, ADR 010):** Write-before-store invariant, WARN-on-inconsistency, FATAL-on-append-failure, Chronicle Queue `DAILY` roll cycle.
- **Idempotent replay (P-02, P-03):** Watermark file, `max(snapshot, watermark) + 1` replay start, per-command `seqNo <= last-applied` skip guard.
- **Snapshot mechanism (P-05, P-06):** Two-phase split (serialization on matching thread < 10 µs, I/O on background thread). Volatile flag memory-model guarantee, CRC32 validity check, atomic rename, buffer-overflow guard with FATAL exit, skip policy, and graceful-shutdown synchronous flush.
- **Event log integrity (P-04):** Matching layer as sole writer; FATAL-on-append-failure; separation of retention from command log.
- **Session layer recovery (P-08, P-16, P-17, Feature 014):** Full-correctness requirement, Logon gating, `SessionEventLogWatermark` with explicit fsync, event dedup guard (P-17) via `eventSeqNo`.
- **OrderContext log compaction (P-16):** Dual-mode trigger (Option A / Option B); segment deletion boundary precisely specified.
- **Warm standby (P-11, P-13, P-14, Feature 012):** Log-as-replication-channel; pre-established outbound connections; `TRIGGERED_PENDING` idempotency; planned handoff (RU-02 clearing TRIGGERED_PENDING before lease release).
- **Log trimming (P-07):** Two-day retention floor; deletion trigger after confirmed snapshot flush.
- **Topology A no-op (P-09):** All persistence paths replaced with no-ops; `RecoveryHealthIndicator` reports UP immediately.
- **Reference price persistence (P-15, ADR 012):** Independent of `market.persistence.enabled`; write triggers correctly ordered; fallback chain integration.
- **Graceful shutdown drain order (architecture §3.14):** Correctly ordered: GTD monitor stopped before MPSC drain, matching threads drain before audit/market-data, synchronous final snapshot flush.

---

## Gaps Found

**GAP-01 (C-01) — WatermarkStore fsync policy undocumented:** No correctness risk (P-02 compensates) but creates implementation ambiguity.

**GAP-02 (C-02) — Sequencer passive standby reads store not log tail:** Could produce duplicate sequence assignments. **Highest priority fix.**

**GAP-03 (C-03) — Audit consumer watermark guard informal:** Extended audit outage + age-based deletion = permanent audit data loss.

**GAP-04 (C-05) — Session catch-up start ordering relative to RECOVERED signal:** Low risk (event log is append-only) but ambiguous for the `lastProcessedEventSeqNo` initial value.

**GAP-05 — Event log access mechanism for Topology C not specified:** Session layer is on a different host from the matching layer's event log files. NFS mount? TCP endpoint? Aeron stream? Not described. This is a potential blocking issue for Topology C implementation.

**GAP-06 — Recovery timeout interaction with warm standby promotion undocumented:** If `recovery-timeout-seconds` FATAL fires, the standby acquires the lease and begins from its current tail — potentially behind the primary's crash point. Add a note to P-10 / Feature 012.

**GAP-07 — `SequenceNumberStore` file format and write atomicity not specified:** The session watermark file is specified as 8-byte big-endian `long` with `FileChannel.force(true)`. The `SequenceNumberStore` has no equivalent specification. Specify format and atomic write mechanism.

---

## Cross-Feature Inconsistencies

**XF-01 — P-15 implies reference price persistence always active; ADR 012 defaults to `store-type = NONE`; Feature 009 config table defaults to `FILE`**
The Feature 009 config table and ADR 012 contradict each other on the default value. Align to `NONE` (ADR 012 is authoritative for backward compatibility).

**XF-02 — Architecture §3.7 crash recovery diagram shows sequencer reading `SequenceNumberStore` only**
Diagram omits the log-tail-as-authoritative step from P-12. Update diagram to show: log tail first, store as consistency sentinel, WARN if store > log tail.

**XF-03 — Feature 012 RU-11 does not address C-02/GAP-02 duplicate sequence assignment**
If passive sequencer resumes from a store-derived value < log tail, the matching layer's idempotency guard discards already-applied commands but new commands would collide with existing log entries. Cross-reference the C-02 fix in Feature 012.

**XF-04 — Session watermark file path: Feature 009 vs. Feature 014 use different filenames — potential blocking issue**
Feature 009: `market.persistence.session-event-watermark-path`, default `{session-log-dir}/session_event_watermark`.
Feature 014 SL-02: `{market.persistence.session-log-dir}/watermark.dat`.
Different filenames. One would be stale on restart. Session layer would either miss fills (reads stale watermark) or re-process fills (watermark too old). **Must be aligned to a single canonical path before implementation.**

---

## Configuration Gaps

**CG-01 — No minimum retention floor documented for event log:** If `audit-log-retention-days < 2`, event log segments needed by a restarting session layer may be deleted. Add minimum 2-day floor or startup validation.

**CG-02 — Session watermark path conflict (XF-04 above):** Must be resolved.

**CG-03 — No configuration key for `SequenceNumberStore` file path:** Implied to be in `command-log-dir` but not explicit. Add `market.persistence.sequence-number-store-path` with default `{command-log-dir}/seqno.dat`.

**CG-04 — `market.persistence.recovery-timeout-seconds` default = 0 (unlimited); no production guidance:** Document what a reasonable value is (e.g., "2× average snapshot load + replay time at peak log volume").

**CG-05 — No configuration for `SequencerLogReplayer` batch size or poll timeout during recovery:** Implementation-level but affects RTO. Note as future observability gap.
