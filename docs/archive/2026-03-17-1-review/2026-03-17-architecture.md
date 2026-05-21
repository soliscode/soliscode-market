# Design Review: System Architecture — 2026-03-17

> Reviewer: agents/system-review/architecture-reviewer.md

## Review Status: APPROVED WITH CONDITIONS

---

## Conditions

1. **Pre-trade check feature spec partially unread** — `004-pre-trade-checks/requirements.md` exceeded the read limit; only the first 100 lines were reviewed. Conditions 1a–1c below are contingent on the full spec being consistent with what was read.

   - **1a.** Confirm that `LastTradePriceCache` and `BestPriceCache` are populated before any pre-trade checks execute at cold start (guarded by `RecoveryHealthIndicator` or a separate pre-trade readiness gate).
   - **1b.** Confirm that the price band check explicitly documents behavior for the first trade in an instrument's lifetime (no prior last-trade price exists in the cache).
   - **1c.** Confirm that pre-trade `max-order-value` checks use the same fixed-point representation as `MatchingCommand` (scaled integers, no floating point) to avoid rounding discrepancy between the session layer and matching layer.

2. **RFQ feature spec partially unread** — `011-rfq-engine/requirements.md` was read only through line 80. Conditions 2a–2b are contingent on the remainder being consistent.

   - **2a.** Confirm that the RFQ timer thread is explicitly listed in the drain sequence and that its shutdown precedes the RFQ MPSC queue drain declaration.
   - **2b.** Confirm that `RfqCommand.venueType` field (CLOB vs RFQ) is present in the SBE schema and that `LastTradePriceCache` segmentation by venue is enforced at the field level.

3. **`market-admin` HA gap** — `market-admin` embeds in `market-app` (Topology A) and is listed as depending on `market-api` and `market-transport`, but no failover or lease model is described for the admin port in Topology B/C. A deployed standby `market-app` process must not accept admin commands while in passive state. The fencing mechanism for the admin port must be documented.

4. **`OrderContextStore` compaction strategy selection** — P-16 documents two options (Option A: market-close; Option B: periodic for 24/7 markets) but does not specify which is the default or how the operator selects between them. A config key (e.g., `market.session.context-log-compaction-strategy`) must be defined and added to `MarketConfigValidator`.

5. **Drop copy session FIX port** — The API contracts document specifies port C for `TradeCaptureReport (AE)`, but no config key for the drop copy port is present in the config schema table (§5). A `market.drop-copy.port` key must be added.

6. **`audit-log-retention-days` startup validation lower bound** — The framework-patterns document states a minimum of 2 days is validated at startup. This constraint is not present in the config schema table (§5.8) and is not listed under `MarketConfigValidator` startup constraints. It must be added to both.

7. **`recovery-timeout-seconds` scope ambiguity** — The config key is documented, but the scope is not explicit: does it govern only matching-layer snapshot+replay, or also `OrderContextStore` rebuild, event log catch-up, and RFQ engine replay? Each recovery phase must either share this timeout or have an independent config key; the architecture must state which.

8. **Aeron multicast dependency version pinning** — Aeron appears in Topology C transport (`BookChangedLogTransport`) and is referenced in the dependency management document, but no Aeron version is pinned in the dependency table. Given Aeron's binary compatibility sensitivity (client and media driver versions must match exactly), a specific version must appear in `dependency-management.md` and the Maven BOM.

---

## Layer Isolation Assessment

**Overall verdict: Compliant by design; one latent risk identified.**

| Module | Depends On | Framework Imports | Assessment |
|--------|-----------|-------------------|------------|
| `market-api` | none | none (annotation-free by law) | Correct. All domain types, interfaces, and value objects live here. |
| `market-transport` | market-api | none in domain; SBE in codec impl | Correct. SBE encoder/decoder classes confined here. |
| `market-session` | market-api only | none | Correct. No Transport or Codec imports at compile time. QuickFIX/J injected by `market-app`. |
| `market-sequencer` | market-api, market-transport | none | Correct as documented exception (ADR 010). Chronicle Queue wrap is the only justified violation of strict isolation. |
| `market-matching` | market-api only | none | Correct. No Transport/Session imports. |
| `market-rfq` | market-api only | none | Correct. |
| `market-marketdata` | market-api only | none | Correct. |
| `market-audit` | market-api only | none | Correct. |
| `market-app` | all modules | Spring Boot, Spring DI | Correct. Only permitted location for `@Configuration`, `@Bean`, `@ConditionalOnProperty`. |
| `market-admin` | market-api, market-transport | none in domain | Correct. Admin command types in api; admin transport in transport. |
| Sink modules | market-marketdata | Spring auto-config | Correct. Each sink uses `@ConditionalOnProperty` in its own auto-configuration class. |
| Metrics modules | market-api | Micrometer, Spring auto-config | Correct. Registry beans created in backend module's auto-configuration. |

**Latent risk — QuickFIX/J version drift:** `market-session` declares QuickFIX/J as a compile-scope dependency for FIX message types. If QuickFIX/J ships a breaking API change to message types, `market-session` will break even though it has no framework imports. Should be noted in `dependency-management.md` under version policy.

---

## Threading Model Assessment

**Overall verdict: Sound. Two lifecycle gaps identified.**

| Thread | Owner Module | Input Source | Output Destination | Shutdown Hook | Gap |
|--------|-------------|-------------|-------------------|---------------|-----|
| Session acceptor thread(s) | market-session (QFJ) | TCP socket | `MpscArrayQueue` | QFJ `Acceptor.stop()` in drain step 1 | None |
| Sequencer thread | market-sequencer | `MpscArrayQueue` | Chronicle Queue (command log) | Drain queue, flush log, release lease | None |
| Instrument processor thread (per shard) | market-matching | `SequencerLogTransport` tailer | `SpscArrayQueue` + `BookChanged` pool | Signal stop, drain events, release lease | None |
| Session outbound thread(s) | market-session | `SpscArrayQueue` (per session) | QFJ outbound (FIX wire) | Stop after acceptor inactive | None |
| RFQ consumer thread | market-rfq | `MpscArrayQueue` (RFQ commands) | `RfqEvent` → session outbound queues | **Gap 1** | Timer thread must stop before queue drain; ordering not enforced by a named coordinator |
| `QuoteWindowManager` timer thread | market-rfq | `ScheduledExecutorService` ticks | `MpscArrayQueue` (timeout events) | Stop before RFQ consumer | **Gap 1**: shutdown ordering stated in §3.14 but not enforced by a named shutdown coordinator |
| Market-data thread | market-marketdata | `BookChanged` pool | FIX port B or `BookChangedLogTransport` | Drain pool to empty | None |
| `GtdExpiryMonitor` thread | market-matching | `ScheduledExecutorService` | Cancellation commands to `InstrumentProcessor` | Stop before matching threads | None |
| Audit consumer thread | market-audit | Async log queue (Log4j2 disruptor) | Audit log / trade record DB | Log4j2 framework handles | None |
| `SnapshotScheduler` thread | market-matching | `@Scheduled` Spring executor | `SnapshotWriter` | **Gap 2** | Spring context close may race with in-progress snapshot; `awaitCurrentSnapshot()` must be in drain sequence before event log is sealed |
| `EtcdLeaseManager` | market-app | etcd heartbeat | Lease grant/revoke signals | Revoke leases before process exit | None |
| `RecoveryHealthIndicator` | market-app | Store rebuild + catch-up complete | Spring Boot health; gates Logon | N/A | None |

**Gap 1 detail:** The architecture drain sequence (§3.14, step 6) states "stop RFQ timer thread before declaring RFQ MPSC queue drained," but there is no named class (e.g., `RfqShutdownCoordinator`) that enforces this ordering. In `market-app`, the `@PreDestroy` method or `ApplicationListener<ContextClosedEvent>` must acquire a shutdown latch from `QuoteWindowManager` before calling the RFQ consumer thread's stop method.

**Gap 2 detail:** `SnapshotScheduler` is a Spring `@Scheduled` bean. Spring's executor is shut down as part of `ApplicationContext` close, which may race with the manual drain sequence in `market-app`'s shutdown hook. An explicit `SnapshotScheduler.awaitCurrentSnapshot()` call must be inserted into the drain sequence before the event log is closed.

---

## Data Flow Coverage

**Overall verdict: All 17 documented flows are internally consistent. Two undocumented flows should be added.**

| Flow | Section | Assessment |
|------|---------|-----------|
| New order (Topology A) | §3.1 | Correct |
| New order (Topology B/C, sequenced) | §3.2 | Correct |
| Cancel order | §3.3 | Correct |
| Cancel-on-disconnect | §3.4 | Correct |
| Partial fill / full fill | §3.5 | Correct |
| Stop order trigger | §3.6 | Correct |
| GTD expiry | §3.7 | Correct |
| Market data broadcast | §3.8 | Correct |
| RFQ lifecycle | §3.9 | Correct |
| RFQ expiry | §3.10 | Correct |
| Pre-trade check rejection | §3.11 | Correct |
| Snapshot (Topology B/C) | §3.12 | Correct |
| Recovery replay (Topology B/C) | §3.13 | Correct |
| Graceful shutdown | §3.14 | Correct |
| Admin command | §3.15 | Correct |
| Drop copy | §3.16 | Correct |
| Event log relay (Topology C) | §3.17 | Correct |

**Undocumented flow 1 — Reference price persistence cold-start:** At process startup (Topology B/C), `ReferencePriceStore` is read before the first pre-trade check executes. Described in ADR 012 and pre-trade feature spec but has no numbered flow in architecture §3. Should be added as §3.18.

**Undocumented flow 2 — `OrderContextStore` rebuild on restart:** Two-phase catch-up on restart (store rebuild + event log catch-up gated by `RecoveryHealthIndicator`) is described in `build-and-test.md` but has no numbered flow in architecture §3. Should be added as §3.19.

---

## NFR and Success Criteria Gaps

| NFR | Design Mechanism | Gap |
|-----|-----------------|-----|
| N-01 | Per-stage latency budget; ZGC; BusySpinIdleStrategy; SBE zero-copy | Histogram sampling interval and bucket boundaries not documented. |
| N-02 | JMH benchmarks; InstrumentProcessor sharding | No throughput test in CI. JMH benchmarks run manually. |
| N-03 | Pre-allocated pools; allocation contract appendix | Complete. |
| N-04 | Chronicle Queue fsync; WatermarkStore; SnapshotWriter | Chronicle Queue fsync mode (OS page cache vs. `msync`) not specified. OS crash durability guarantee not documented. |
| N-05 | `recovery-timeout-seconds`; `RecoveryHealthIndicator` | Scope ambiguity (Condition 7). |
| N-06 | `EtcdLeaseManager`; fencing tokens; warm standby | `market-admin` HA not documented (Condition 3). |
| N-07 | QuickFIX/J; `ExecutionReportBuilder` deviations documented | No automated FIX conformance test in CI pipeline. |
| N-08 | Micrometer; Log4j2 async; Spring Boot Actuator | Complete. |
| N-09 | `MarketConfigValidator`; Flyway; `@ConditionalOnProperty` | Subject to Conditions 4 and 6. |
| N-10 | Fencing tokens; `EtcdLeaseManager.fencingToken()` | **Sequencer does not verify its lease before each `appender.writeDocument()` call.** A paused former-primary sequencer may write duplicate sequence numbers after the new primary has advanced. Most significant open gap. |

**Notable SC gap — SC-07 (Cancel-on-Disconnect ≤ 1 s):** QuickFIX/J heartbeat-based TCP drop detection has a minimum detection latency of `HeartBtInt` seconds (typically 10–30 s). The 1 s bound is not achievable with standard FIX heartbeat timers. Either revise SC-07 to a realistic bound (e.g., ≤ `HeartBtInt` + 5 s) or specify an out-of-band TCP keepalive mechanism (`SO_KEEPALIVE`, `tcp_keepalive_time=1`) that achieves sub-second detection independently of FIX heartbeats.

---

## Configuration Schema Gaps

| Key | Current State | Required Change |
|-----|--------------|-----------------|
| `market.drop-copy.port` | Absent from §5 | Add — Condition 5 |
| `market.session.context-log-compaction-strategy` | Absent | Add enum key (MARKET_CLOSE, PERIODIC) — Condition 4 |
| `market.matching.chronicle-queue.fsync-mode` | Absent | Add or document as fixed — NFR N-04 gap |
| `market.sequencer.lease-check-on-write` | Absent | Add or document as always-on — NFR N-10 gap |
| `audit-log-retention-days` | Present in framework-patterns but absent from §5.8 | Add to §5.8 with minimum=2 — Condition 6 |
| `recovery-timeout-seconds` | Present but scope ambiguous | Clarify per-phase vs. global — Condition 7 |

---

## High Availability Assessment

### Sequencer
- **Model:** Active-single per shard (monotonicity requires single writer).
- **Failover:** Lease-based via `EtcdLeaseManager`; standby acquires lease on primary failure.
- **Gap:** Sequencer lease-check-on-write not documented (NFR N-10). Prior primary must be fenced before new primary begins writing; a paused (not dead) prior primary may write duplicate sequence numbers.

### Matching Layer
- **Model:** Active-passive warm standby per shard.
- **Failover:** Passive standby is a Chronicle Queue tailer; applies remaining commands before opening.
- **Gap:** Maximum lag between active and passive standby is not bounded or documented. Worst-case catch-up time must be calculated and included in RTO breakdown.

### RFQ Engine
- **Model:** Active-passive warm standby (same model as matching).
- **Gap:** RFQ command log location not explicitly stated. If the RFQ engine has an independent Chronicle Queue log it must have its own sequencer and lease. If it shares the matching sequencer log, command interleaving must be explicitly documented.

### Market-Data Layer
- **Model:** Active-passive; passive standby holds book state but does not broadcast until lease acquired.
- **Gap:** On failover, the new primary must emit a full book snapshot to all subscribers before resuming. "Snapshot-on-failover" is not documented as an explicit HA invariant.

### Session Layer
- **Model:** Stateful recovery via `OrderContextStore` + event log catch-up.
- **Gap:** FIX session reset policy (`ResetOnLogon`) in a failover scenario is not documented. Client MsgSeqNum reconciliation with a new session layer instance must be specified.

### Admin Interface
- **Model:** Embedded in `market-app`. Not documented for Topology B/C.
- **Gap:** See Condition 3. Admin port must be gated by the same lease model as the matching layer.

---

## Low Latency Assessment

### Allocation Strategy
- **Matching thread:** Pre-allocated pools correct; allocation contract appendix thorough.
- **Session thread:** Reused `Message` instance per session; `OrderContext` from `LongHashMap`.
- **RFQ thread:** `RfqProcessor` pool correct.

**Risk 1 — SBE flyweight construction:** SBE flyweight instances must be stored as fields (not constructed per call) in matching-thread and session-thread classes. Allocation contract appendix should explicitly call this out.

**Risk 2 — `LongHashMap` resize on pool misconfiguration:** `MarketConfigValidator` already validates `pool-size ≥ max-resting-orders`, but the error message should cite the allocation risk so operators understand the severity.

**Risk 3 — Log4j2 async back-pressure:** If the audit appender is on the matching thread's logging path and the audit ring buffer fills, Log4j2 may block with default `asyncQueueFullPolicy`. Must be set to `Discard` for any appender on the matching thread's logging path; document in `framework-patterns.md`.

### Threading Model
- `BusySpinIdleStrategy` for matching and sequencer in Topology B/C: correct.
- Thread affinity pinning (`isolcpus`, `taskset`/OpenHFT `AffinityLock`) is referenced in low-latency reference documents but not mandated in architecture or `build-and-test.md`. Must be documented as a Topology B/C deployment requirement.

### Queue Design
- `MpscArrayQueue` (session → sequencer): JCTools MPSC, wait-free producers. Correct.
- `SpscArrayQueue` (matching → session, per session): SPSC correct.
- `BookChanged` pool queue type not explicitly stated in architecture. Should be confirmed as `SpscArrayQueue`.
- Market-data broadcast consumer may stall under slow subscriber TCP back-pressure. Non-blocking write with `offer()` and drop-or-log policy must be documented.

### JVM Decisions
- ZGC generational mode: correct for Topology B/C.
- `-Xms8g -Xmx8g`, `-XX:+AlwaysPreTouch`, `-XX:+DisableExplicitGC`: correct.
- JIT warm-up (60 s at ≥10% peak rate): documented.
- **Missing:** `-XX:+UseNUMA` and `-XX:+UseTransparentHugePages` absent from recommended JVM flags in `build-and-test.md` §6. Should be added with note that NUMA topology must match thread affinity pinning.
- `OrderState` byte footprint not documented explicitly. Required for the heap sizing formula in `build-and-test.md` §6 to be calculable.

---

## Design-Level Recommendations

1. **Add data flows §3.18 and §3.19** to `architecture.md` for reference price cold-start and `OrderContextStore` two-phase rebuild.
2. **Document sequencer fencing invariant** in `sequencer/overview.md` and ADR 010: lease must be verified before each `appender.writeDocument()` call.
3. **Resolve SC-07:** Revise 1 s CoD bound to `≤ HeartBtInt + 5 s` or specify TCP keepalive mechanism.
4. **Add RFQ command log location** to ADR 009: independent Chronicle Queue log or co-located with matching log, with corresponding lease and sequencer specifications.
5. **Document market-data snapshot-on-failover** as an explicit HA invariant: on lease acquisition, emit full `MarketDataSnapshotFullRefresh (W)` to all subscribers before resuming incremental updates.
6. **Document FIX session reset policy on failover** in session layer component overview.
7. **Add thread affinity pinning requirement** to `build-and-test.md` §6 for Topology B/C.
8. **Document `OrderState` byte footprint** in `java-conventions.md` for heap sizing formula.
9. **Add `log4j2.asyncQueueFullPolicy=Discard`** requirement for matching-thread-adjacent appenders to `framework-patterns.md`.
10. **Document Chronicle Queue fsync mode** explicitly with durability semantics (OS crash safety vs. process crash safety).
