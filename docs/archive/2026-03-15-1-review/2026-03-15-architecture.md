# Architecture Reviewer — 2026-03-15

## Review Status: APPROVED WITH CONDITIONS

---

## Executive Summary

The architecture is well-conceived, internally consistent across its core hot path, and demonstrates strong engineering discipline: layer isolation is enforced at the Maven compile boundary, the single-writer rule is respected per instrument, persistence correctness is rigorously specified, and the HA design for the matching layer is production-grade.

The conditions for approval address the following gaps: (1) the sequencer is an unmitigated SPOF in Topology B/C — its active-passive HA is described in prose but has no dedicated feature, no defined failover RTO, and no acceptance criteria; (2) there is a correctness race on the RFQ engine backpressure path that could stall the matching thread; (3) authentication and authorization are not specified beyond a note that auth is out of scope, but the admin API and operator endpoints represent an unguarded attack surface; (4) the versioning strategy for the external FIX API is explicitly marked "not yet documented"; (5) several significant architectural decisions are made inline in feature documents rather than as ADRs.

None of the findings are "wrong" in the sense of being unsound; the issues are primarily gaps, under-specified edge cases, and missing governance artifacts. The HIGH findings must be resolved before any Topology B or C deployment.

---

## Config Key Gaps (from first-pass review)

**C-01** — `market.metrics.reporting-interval-seconds` (architecture.md §5.9) vs `market.metrics.reporting-interval-ms` (Feature 010 config table). Wrong unit, different key name.

**C-02** — `market.metrics.latency-window-size` described as "seconds" in architecture.md §5.9 but "sample count" in Feature 010 config table. Mutually exclusive semantics.

**C-03** — `market.rfq.processor-pool-size` (java-conventions.md Allocation Appendix) vs `market.rfq.max-concurrent-rfqs` (architecture.md §5.10 and Feature 011 config table). Two names for the same `RfqProcessor` pool.

**C-04** — `market.session.reference-price.store-type` default is `NONE` in architecture.md §5.3 and `FILE` in Feature 009 config table. Contradicts ADR 012.

**C-05** — `market.persistence.recovery-timeout-seconds` present in Feature 009 config table but absent from architecture.md §5.9.

**C-06** — `market-admin` depends on `market-api` + `market-transport` per build-and-test.md but this exception is not documented in the constitution or any ADR (unlike `market-sequencer`).

**C-07** — Stop cascade depth unbounded in any document. No worst-case bound or termination proof stated.

**C-08** — `RfqEvent` domain model (7 types) vs api-contracts.md wire codes (6 types): no explicit domain-model-to-wire-type mapping table.

**C-09** — `market.codec.type=TEXT` + `market.rfq.enabled=true` combination not rejected by startup validator; no documented constraint.

---

## Findings — Full Review

### AR-01 — MEDIUM — Topology

**Documents:** `architecture.md §2`, `ADR-010`, `sequencer/overview.md`, `feature/012-matching-ha`

The architecture specifies that the sequencer "may have an active-passive standby" — this is not binding. There is no dedicated feature document, no acceptance criteria, no defined failover RTO for the sequencer, and no heartbeat protocol specification. Feature 012 only references sequencer failover in passing (RU-10, RU-11). The hint `market.sequencer.ha.failover-buffer-seconds` implies a known failover window but the mechanism is not end-to-end specified.

**Fix:** Create Feature 015b (or extend ADR-010) with: a binding requirement for sequencer active-passive standby in Topology B/C; a defined failover RTO (e.g., ≤ 5 s); acceptance criteria; and a validation that `failover-buffer-seconds × peak-commands-per-second ≤ MPSC queue capacity`.

---

### AR-02 — LOW — Topology

**Documents:** `architecture.md §2`, `ADR-004`, `transport/overview.md`

No specification of which Spring profile names map to which transport/codec combinations for Topology C specifically. `TopologyBCConfiguration` is shared between B and C with no documented mechanism to select SocketTransport vs. HighPerfTransport within that profile.

**Fix:** Document the profile strategy explicitly — either three profiles (`topology-a/b/c`) with distinct `@Configuration` classes, or document the `@ConditionalOnProperty` chain within `TopologyBCConfiguration`.

---

### AR-03 — LOW — Topology

**Documents:** `CLAUDE.md`, `ADR-001`

CLAUDE.md lists `market-rfq` as depending only on `market-api`, but the RFQ engine uses `MpscArrayQueue` and `SpscArrayQueue` from JCTools (a `market-transport` dependency). If `market-rfq` depends directly on `market-transport` for queue types, the layer isolation law is violated.

**Fix:** Clarify in `build-and-test.md` that `market-rfq` has zero compile dependency on `market-transport`; all queue injection is performed by `market-app`.

---

### AR-04 — HIGH — Threading

**Documents:** `rfq/overview.md §5`, `ADR-009`, `feature/011-rfq-engine`

The RFQ timer thread signals window-close events "via a dedicated queue" to `RfqCommandConsumer`. The capacity and overflow policy of this internal timer signal queue are not specified. If the timer signal queue fills because the consumer is busy, the timer thread is either blocked (violating the non-blocking requirement) or drops signals (leaving RFQ sessions hung in OPEN state indefinitely). `PerQuoteExpiryMonitor` firing on many short-expiry quotes could flood the queue — an unbounded allocation risk.

**Fix:** Specify the timer signal queue as a `SpscArrayQueue` of fixed size; define overflow policy (drop-with-counter — a late timer fire is recoverable); confirm timer thread never blocks on offer. Add an AC: "timer signal queue full: window-close signal dropped; consumer processes it on next poll cycle; no window hangs indefinitely."

---

### AR-05 — MEDIUM — Threading

**Documents:** `feature/009-persistence/design.md §Snapshot`, `ADR-002`

The two-phase snapshot design is correct in principle. However, the design describes `SnapshotIoThread` as "polls `snapshotReady`" without specifying whether the read is volatile. If the field is plain, the JVM may cache the value and never observe the true state.

Java's memory model guarantees that a volatile write to `snapshotReady` establishes happens-before for all prior `UnsafeBuffer` writes — but only if `SnapshotIoThread` reads `snapshotReady` with a volatile load.

**Fix:** Explicitly state that `snapshotReady` is a `volatile boolean` field and that `SnapshotIoThread` reads it with a volatile load.

---

### AR-06 — MEDIUM — Threading

**Documents:** `kill-switch/design.md`, `feature/020-kill-switch`

The "block-then-cancel" two-step protocol (KS-14) requires the block in the session layer to be fully visible to all session threads before the admin process sends the sequencer command. `KillSwitchRegistry.block()` adds to a `ConcurrentHashMap` key set and returns immediately. A session thread that entered `isBlocked()` before the ConcurrentHashMap update can submit one more order after the block was called. This order arrives at the sequencer before or after the `KILL_SWITCH_*` command depending on queue ordering.

**Fix:** Document this window explicitly as an accepted risk. The sequencer's FIFO ordering bounds the window and the kill switch cancels all resting orders after the command is applied.

---

### AR-07 — LOW — Threading

**Documents:** `feature/016-market-phases-auctions/design.md`

No specification documents what happens if stop triggers fire during the same sweep that also fires a circuit breaker. Stop-trigger check runs after `submit()` returns, before the circuit breaker transition is processed. Synthetic stop commands submitted in this window run before the INTRADAY_AUCTION transition is applied.

**Fix:** Add a rule to Feature 016: "Stop triggers from the circuit-breaker-triggering sweep are processed before the INTRADAY_AUCTION transition command is applied."

---

### AR-08 — HIGH — HA

**Documents:** `feature/012-matching-ha/design.md`, `ADR-011`

The `eventSeqNo` dedup guard (P-17) depends on `lastProcessedEventSeqNo` being correctly initialized before the new primary starts pushing events to session SPSC queues. This initialization happens during session-layer catch-up (Feature 014, SL-03 step 4). There is no explicit synchronization guarantee between matching-layer lease acquisition and session-layer catch-up completion. If the new primary starts pushing events to SPSC queues while session catch-up is still running, `lastProcessedEventSeqNo` may not yet be primed and duplicate events will pass through.

**Fix:** Add a requirement that the new primary does not route events to session SPSC queues until it receives a session-layer-ready signal, OR verify and document that session catch-up always completes before the new primary's starting event position (which holds if the session watermark is always ≥ the new primary's starting log position). State this invariant explicitly.

---

### AR-09 — MEDIUM — HA

**Documents:** `feature/012-matching-ha/design.md §Planned Handoff`, `ADR-011`

During planned handoff, the primary "processes all commands up to the current sequencer log tail." But between drain completion and lease release (steps 2–4), new commands continue arriving from session threads. This is a TOCTOU: after the primary declares "no TRIGGERED_PENDING stops remain," a new stop order can arrive and trigger immediately.

**Fix:** Specify handoff sequence number N as the tail at moment the operator initiates handoff; primary drains only to N, not a moving tail. State this explicitly in RU-02.

---

### AR-10 — MEDIUM — HA

**Documents:** `feature/013-marketdata-ha/design.md §Unplanned Failover`

Step 5 of market-data unplanned failover: "subscriber address discovery is an infrastructure concern, outside scope." Without a concrete VIP or service-discovery mechanism, the market-data HA design does not achieve the availability NFRs it claims for Topology C.

**Fix:** Add minimum specification: Topology B — standby binds the same local address after lease acquisition. Topology C — document one concrete supported mechanism (etcd service record updated by lease watcher, or Kubernetes Service). Mark as deployment requirement.

---

### AR-11 — LOW — HA

**Documents:** `feature/014-session-ha/requirements.md §SL-02`, `feature/009-persistence`

`SessionEventLogWatermark` is fsynced after each event batch, taking 50–200 µs per fsync. If the session layer processes individual events (not batches), this introduces a periodic latency spike on the session thread for every fill event under load.

**Fix:** Document the batching strategy: write the watermark once per drain cycle (after all pending SPSC queue events are processed), not after each individual event.

---

### AR-12 — HIGH — Backpressure

**Documents:** `api-contracts.md §BookChanged`, `ADR-007`, `feature/006-market-data/design.md`

The default `BookChanged` buffer pool size is 4 per instrument. With 10,000 orders/second, 10 µs matching cycles, and 1 ms market-data consumer cycles, a pool of 4 is at the margin. No tuning formula, no sizing guidance, and no alert for chronic pool starvation are documented. If the pool stays chronically exhausted, `DepthCache` permanently drifts from actual book state for all subscribers.

**Fix:** Document pool-size tuning formula: `min_pool ≥ (matching-thread-cycle-µs × book-change-rate) / market-data-consumer-cycle-µs`. Add an alertable metric for consecutive pool-exhaustion events on a single instrument (distinct from the simple dropped counter).

---

### AR-13 — MEDIUM — Backpressure

**Documents:** `feature/009-persistence/design.md §Chronicle Queue`

Disk-full during active trading causes `EventLogWriter.append()` to throw `IOException`, which triggers FATAL + process exit → unplanned failover. The standby's disk must have sufficient space. This dependency is not documented.

**Fix:** Add an alertable metric for command log and event log disk usage. Alert at 75%, page at 90%. Document that both primary and standby must have ≥ `audit-log-retention-days × daily-log-volume` free disk.

---

### AR-14 — LOW — Backpressure

**Documents:** `feature/006-market-data/requirements.md §D-08`, `ADR-007`

Subscriber partitioning across I/O threads is round-robin. A slow subscriber on I/O thread 0 affects co-tenanted fast subscribers' write latency even with coalescing, because the I/O thread still attempts socket writes to the slow subscriber each cycle. No slow-subscriber expiry (disconnect after N consecutive drops) is specified.

**Fix:** Document slow-subscriber expiry as a known v1 limitation, or add a configurable `max-coalesced-drops` threshold before disconnect.

---

### AR-15 — MEDIUM — Ordering

**Documents:** `domain-model.md §PriceReference`, `feature/009-persistence §Event Dedup`

`BestPriceCache` may be stale after unplanned failover. After failover, re-emitted `PriceReference` events with `eventSeqNo` ≤ `lastProcessedEventSeqNo` are discarded by the dedup guard. Orders submitted in the window before the new primary emits fresh price references may pass price-band checks they should fail.

**Fix:** Document as accepted risk: "`BestPriceCache` may be stale for up to one matching cycle after unplanned failover. The price-band check is a best-effort pre-trade gate, not a correctness guarantee." Alternatively, add a `PriceReference` snapshot emission on lease acquisition.

---

### AR-16 — LOW — Ordering

**Documents:** `feature/005-fix-session/requirements.md §S-02`, `feature/014-session-ha`

If the QFJ `FileStore` is lost after fill-during-outage sequence numbers are allocated, clients cannot recover fills via gap-fill. This failure mode is undocumented.

**Fix:** Document: "If QFJ FileStore is lost, affected sessions must be reset and clients must re-establish positions via back-office reconciliation."

---

### AR-17 — MEDIUM — Startup/Shutdown

**Documents:** `feature/009-persistence/design.md §Recovery`, `application/overview.md`, `feature/014-session-ha`

`RecoveryHealthIndicator` must gate logon on both matching-layer RECOVERED and session-layer RECOVERED simultaneously. This compound condition is not explicitly specified in any single document.

**Fix:** In `application/overview.md`, document that `RecoveryHealthIndicator` is a composite condition. Add a startup sequence diagram showing both indicators and the final logon gate.

---

### AR-18 — MEDIUM — Startup/Shutdown

**Documents:** `feature/014-session-ha/design.md §Graceful Shutdown`, `feature/009-persistence §Snapshot`

Ordering between session-layer shutdown (FIX Logout + CoD + watermark) and matching-layer snapshot is unspecified. If the snapshot is taken before CoD CancelAll events are processed, the snapshot contains cancelled orders. If the log is then trimmed based on snapshot position, the CancelAll commands may be deleted before the next replay (after a >2-day shutdown).

**Fix:** Specify that the matching-layer snapshot fires only after all CoD CancelAll events have been fully applied. The session layer must wait for SPSC queue drain confirmation before recording the watermark.

---

### AR-19 — MEDIUM — NFRs

**Documents:** `constitution.md §3`, `feature/009-persistence §Latency Budget`

NFR N-01 (≤ 1 ms) is scoped to Topology A only. No NFR is stated for Topology B/C. The throughput benchmark AC-CLOB-21 tests only the CLOB engine in isolation, not the full Topology B pipeline.

**Fix:** Add a Topology B latency NFR (e.g., "p99 ≤ 500 µs on a single host under rated throughput"). Add a Topology B end-to-end throughput benchmark AC covering the full pipeline (FIX decode → sequencer → matching → event log → FIX encode).

---

### AR-20 — LOW — NFRs

**Documents:** `constitution.md §3 N-09`, `ADR-006`

Log4j2 async appender is allocation-free for message passing, but string concatenation in log message construction still allocates. No convention specifies that matching-thread log calls must use parameterized logging (`logger.debug("Fill {} at {}", ...)`) not string concatenation.

**Fix:** Add to java-conventions.md: matching-thread log calls must use parameterized logging and check `isDebugEnabled()` before constructing messages.

---

### AR-21 — HIGH — SPOF

**Documents:** `ADR-010`, `sequencer/overview.md`, `feature/012-matching-ha`

The sequencer is an architectural SPOF in Topology B/C. The standby is described with "may have" — not binding. Without a standby, sequencer failure leaves the system accepting no new orders (MPSC queues fill, then reject) with an unbounded RTO.

The etcd dependency is a second SPOF: if etcd crashes (without taking the machine), the standby cannot acquire the lease. This case is acknowledged but has no stated RTO.

**Fix:** Make sequencer active-passive standby mandatory in Topology B/C with RTO ≤ 5 s (see AR-01). For etcd: document minimum required configuration per topology; add an AC for etcd-unavailability alerting within 30 s.

---

### AR-22 — MEDIUM — SPOF

**Documents:** `architecture.md §2`, `feature/015-audit-ha`

If the audit layer crashes and remains down for longer than `audit-log-retention-days`, fills during the downtime will be permanently lost from the audit record (event log segments deleted). No monitoring alert is specified for audit lag approaching the retention boundary.

**Fix:** Add monitoring requirement: alert when audit watermark falls more than `audit-log-retention-days × 0.5` behind current event log tail. Add AC for restart-and-catch-up without loss.

---

### AR-23 — LOW — SPOF

**Documents:** `constitution.md §2`, `feature/016-market-phases-auctions`

`TradingScheduler` is a Spring `@Scheduled` component. If it shares Spring's default thread pool with other `@Scheduled` tasks and stalls due to a GC pause, state transitions are delayed. For a closing auction, a delayed close-time transition means the auction starts late — a regulatory correctness concern.

**Fix:** Document that `TradingScheduler` runs on a dedicated thread (not the shared Spring scheduler pool). Add startup validation that no other tasks share its thread pool.

---

### AR-24 — HIGH — Security

**Documents:** `constitution.md §2 (Out of Scope)`, `feature/021-operator-admin-api`

The admin API has zero authentication or authorization. Any network-reachable client can issue kill switches, halt all instruments, or override circuit breakers via the REST API. The admin FIX port is presumably accessible on the same network as the order-entry port.

**Fix:** Add minimum security requirement to Feature 021: (a) REST endpoints require mTLS or HTTP Basic over TLS; (b) FIX admin sessions require a distinct CompID pair; (c) all operator commands are logged with requesting identity, timestamp, and parameters. Mark blocking before any non-development deployment.

---

### AR-25 — MEDIUM — Security

**Documents:** `constitution.md §2`, `feature/005-fix-session`

FIX CompID validation provides identity assertion only — it does not authenticate that the connecting party is authorized to act as that CompID. Any network-reachable host can submit orders as any participant. The design relies entirely on network-level access control.

**Fix:** Add a configuration option for IP allowlisting per FIX session (`market.sessions[].allowed-ips`): connections from unauthorized IPs rejected at TCP accept before FIX exchange. Document as recommended production hardening.

---

### AR-26 — LOW — Security

**Documents:** `api-contracts.md §Error Codes`

`OrdRejReason=99` catch-all uses `Text` to return internal system state: `"Price level limit reached"`, `"Order pool exhausted"`. This discloses system capacity information to external participants that could be exploited to probe denial-of-service thresholds.

**Fix:** Audit all `Text` field values in rejection responses. Replace internal-state disclosures with generic messages for external sessions; retain internal detail in operator logs only.

---

### AR-27 — MEDIUM — Missing ADRs

**Documents:** `decisions/_index.md`, `feature/009-persistence`, `feature/014-session-ha`, `feature/020-kill-switch`

Five significant architectural decisions are made inline in feature documents rather than as ADRs:

1. No fsync per Chronicle Queue write (Feature 009) — fundamental risk acceptance affecting all topologies
2. Session layer has no warm standby (Feature 014) — significant availability decision
3. OrderContext log compaction strategy (Feature 009, P-16) — persistence policy
4. RFQ engine isolation from CLOB — separate transport paths, no shared liquidity
5. Kill switch registry not persisted (Feature 020, KS-13) — restart silently unblocks kill-switched participants

**Fix:** Add ADRs 013–017 capturing these five decisions. Content is already present in feature documents; work is reformatting into ADR structure for discoverability.

---

### AR-28 — MEDIUM — Missing ADRs

**Documents:** `constitution.md §2`, `api-contracts.md §5`

API versioning strategy is explicitly documented as "Not yet documented." SBE schema version changes require coordinated rolling upgrades; the custom FIX 4.4 deviations (OrdStatus=5, stop-trigger reporting, HandlInst enforcement) must be disclosed during FIX client certification.

**Fix:** Document versioning strategy for internal (SBE schema) and external (FIX 4.4 deviations). Produce a FIX certification disclosure document covering all non-standard behaviors.

---

### AR-29 — LOW — Missing ADRs

**Documents:** `constitution.md §2`, `feature/028-order-audit-trail/README.md`

Feature 028 requires nanosecond timestamps for CAT/MiFID II RTS 25 compliance. No clock synchronization mechanism, timestamp source per layer, or monotonicity validation across processes is specified.

**Fix:** Add Feature 028 design section covering: (a) clock source for each stage; (b) clock sync mechanism (PTP hardware timestamping, NTP with bounded offset, or GPS-disciplined reference); (c) how timestamp ordering is enforced between layers.

---

## Summary Table

| ID | Severity | Category | Summary |
|----|----------|----------|---------|
| AR-01 | MEDIUM | Topology | Sequencer standby optional, not required; no RTO defined |
| AR-02 | LOW | Topology | Topology C Spring profile not distinguished from B |
| AR-03 | LOW | Topology | market-rfq JCTools dependency path needs explicit isolation enforcement |
| AR-04 | HIGH | Threading | RFQ timer signal queue capacity and overflow policy unspecified |
| AR-05 | MEDIUM | Threading | Snapshot UnsafeBuffer visibility requires volatile read confirmation |
| AR-06 | MEDIUM | Threading | KillSwitchRegistry race window undocumented |
| AR-07 | LOW | Threading | Circuit breaker + stop trigger ordering within same sweep unspecified |
| AR-08 | HIGH | HA | SPSC dedup guard initialization timing relative to new primary event production |
| AR-09 | MEDIUM | HA | Planned handoff drain-to-tail is TOCTOU with moving tail |
| AR-10 | MEDIUM | HA | Market-data Topology C failover address discovery not specified |
| AR-11 | LOW | HA | SessionEventLogWatermark fsync per event causes unnecessary latency spikes |
| AR-12 | HIGH | Backpressure | BookChanged pool-size default may be too small; no tuning formula |
| AR-13 | MEDIUM | Backpressure | Disk-full triggers FATAL and failover; standby disk capacity not documented |
| AR-14 | LOW | Backpressure | Slow subscriber expiry not specified |
| AR-15 | MEDIUM | Ordering | BestPriceCache staleness window after failover undocumented |
| AR-16 | LOW | Ordering | FileStore loss after fill-during-outage sequence numbers undocumented |
| AR-17 | MEDIUM | Startup/Shutdown | Compound RecoveryHealthIndicator not explicitly specified |
| AR-18 | MEDIUM | Startup/Shutdown | Shutdown snapshot must follow CoD CancelAll; ordering unspecified |
| AR-19 | MEDIUM | NFRs | No Topology B latency/throughput NFR; end-to-end benchmark missing |
| AR-20 | LOW | NFRs | Matching thread log format unspecified; string allocation risk |
| AR-21 | HIGH | SPOF | Sequencer is unmitigated SPOF; etcd single-node is second SPOF in Topology B |
| AR-22 | MEDIUM | SPOF | Audit layer has no HA alert for lag approaching retention boundary |
| AR-23 | LOW | SPOF | TradingScheduler thread isolation not specified |
| AR-24 | HIGH | Security | Admin API has no authentication or authorization |
| AR-25 | MEDIUM | Security | FIX CompID-only auth; no IP allowlisting mechanism |
| AR-26 | LOW | Security | Internal system state disclosed in rejection Text fields |
| AR-27 | MEDIUM | Missing ADRs | 5 significant decisions not captured as ADRs |
| AR-28 | MEDIUM | Missing ADRs | API versioning strategy not documented |
| AR-29 | LOW | Missing ADRs | Clock sync for RTS 25 compliance not specified |

---

## Conditions for Approval

**Must resolve before any Topology B or C deployment:**
1. AR-04 (HIGH): RFQ timer signal queue capacity and overflow policy
2. AR-08 (HIGH): SPSC dedup guard initialization timing relative to new primary
3. AR-12 (HIGH): BookChanged pool-size tuning formula and starvation alert
4. AR-21 (HIGH): Sequencer standby mandatory + etcd availability alerting
5. AR-24 (HIGH): Admin API minimum authentication and audit logging

**Must resolve before external FIX client connects (production certification):**
6. AR-25 (MEDIUM): IP allowlisting per FIX session
7. AR-28 (MEDIUM): API versioning strategy and FIX 4.4 deviation disclosure list
