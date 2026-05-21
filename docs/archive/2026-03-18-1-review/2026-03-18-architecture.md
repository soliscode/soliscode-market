# Design Review: System Architecture — 2026-03-18

> Reviewer: agents/system-review/architecture-reviewer.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **C-01 — Shutdown sequence ordering for RFQ timer thread not fully consolidated.** The graceful shutdown drain order (§3.14) states that the RFQ timer thread must stop before the RFQ MPSC queue is declared drained, but the 14-step diagram labels RFQ timer shutdown only in prose notes rather than as a numbered step with explicit ordering relative to the GTD monitor stop. A future implementer may apply GTD and RFQ timer shutdown interchangeably; the document should surface the RFQ timer as step 2a (concurrent with the GTD monitor stop) in the diagram.

2. **C-02 — CI pipeline not documented.** `build-and-test.md §4` explicitly states "Not yet documented." NFR N-06 (testability) and success criteria SC-11 (log events for key decisions) presuppose a repeatable test execution environment; CI pipeline gap is acceptable at this design phase but must be closed before any topology B/C release.

3. **C-03 — No explicit HA design for the Sequencer active-passive pair in the presence of split-brain during Chronicle Queue I/O pause.** The `market.sequencer.lease-check-on-write` config key and the fencing-on-write invariant are documented. However, there is no documented bound on how long a JVM GC pause or OS scheduling delay can cause the write check to be skipped (i.e., a window exists between the lease check passing and the `appender.writeDocument()` call completing). ADR-010 defers this as accepted risk (P-12); it should be stated explicitly as a known residual risk item in the HA section of the architecture document rather than only in the ADR.

4. **C-04 — No explicit data flow for multi-dealer quote update path (allow-dealer-quote-update=true).** The RFQ end-to-end flow (§3.17) covers the primary path and dealer PASS / requester cancel. Dealer quote replacement triggers a distinct `QuoteStatus` state transition and must update `RfqProcessor` state; this sub-flow is not documented as a sequence diagram or prose. Sufficient to add a prose note; a full diagram is not required.

5. **C-05 — `audit-log-retention-days` type field has a formatting error in the config schema table.** Architecture §5.9 shows `market.persistence.audit-log-retention-days` with two pipe-separated type fields (`positive integer (minimum: 2)` and `7`) in the same cell, breaking the table format. This must be corrected before the schema is used as a source-of-truth for config validation.

---

## Layer Isolation Assessment

**Status: PASS**

The Maven module dependency graph enforces the layer isolation law at compile time. All business-logic modules (`market-session`, `market-matching`, `market-rfq`) depend solely on `market-api`. No FIX, transport, or codec types cross into the matching layer. The sole documented exception — `market-sequencer` depending on `market-transport` — is justified by ADR-010 (Chronicle Queue is the sequencer log implementation) and is stated explicitly in both `build-and-test.md` and `architecture.md §3`.

`market-admin` depending on both `market-api` and `market-transport` is similarly justified (admin messages are SBE-encoded on the same transport layer) and is consistent with the layer isolation law (admin does not depend on any business-logic module).

`market-app` is the sole DI wiring point; `@ConditionalOnProperty` guards ensure optional sinks and metrics backends are not instantiated unless configured. The constitution's prohibition on framework annotations in `market-session`, `market-matching`, and `market-rfq` is enforced by the module graph (those modules have no Spring dependency path).

No circular dependencies are visible in the module graph.

---

## Threading Model Assessment

**Status: PASS WITH MINOR GAPS**

Ten distinct thread types are identified and documented: session order-entry, sequencer, matching pool, session market-data, market data consumer, audit consumer, snapshot I/O, metrics reporter, GTD expiry monitor, RFQ command consumer, and RFQ timer. Thread ownership of every shared data structure is specified. Matching thread idle strategy selection (BusySpinIdleStrategy for Topology B/C, SleepingIdleStrategy for A) is correctly tied to topology configuration.

Queue overflow policies for all five named queues are explicitly documented with the policy rationale and client-visible consequences (§4.1).

**Minor gap:** The `BookChanged` buffer pool overflow policy (pool exhaustion) is referenced with a cross-reference to §3.6 but the pool exhaustion consequence — stale `DepthCache` until the pool refills — is documented in the market data feature requirements as an accepted caveat with no circuit breaker. Architecture §4.1 should note this explicitly in the queue overflow table rather than relying on a cross-reference.

The shutdown drain order (§3.14) is well-specified with explicit ordering rules and covers all ten thread types. The RFQ timer thread stop ordering gap is noted under Condition C-01.

---

## Data Flow Coverage

**Status: PASS WITH MINOR GAPS**

Explicitly documented flows: new limit order no match (3.1), full match (3.2), order cancel (3.3), cancel/replace (3.3a), stop order activation (3.4), cancel-on-disconnect (3.5), market data subscription (3.6), crash recovery (3.7), periodic snapshot (3.8), matching rolling update planned/unplanned (3.9), RFQ rolling update (3.10), market data rolling update (3.11), session recovery and quiescence-gated planned shutdown (3.12), audit recovery (3.13), graceful shutdown drain (3.14), IOC partial fill and FOK (3.15), GTD expiry Topology A and B/C (3.16), RFQ end-to-end (3.17), reference price cold start (3.18), OrderContextStore two-phase rebuild (3.19).

**Minor gaps:**

- Dealer quote update path (multi-round dealer quoting) is not a separate flow — see Condition C-04.
- Iceberg/hidden order replenishment is in scope (referenced in constitution) but has no dedicated sequence diagram. The matching engine flow (3.2) covers the visible portion; replenishment is an internal matching layer concern and does not require a cross-layer diagram.
- Drop copy flow (TradeCaptureReport port C) is mentioned in the config schema and API contracts but has no sequence diagram showing Port C delivery. The path is straightforward (audit consumer → drop-copy session thread → FIX client) but is worth a brief diagram given it is a separate FIX acceptor port.

---

## NFR and Success Criteria Gaps

**Status: PASS WITH MINOR GAPS**

| NFR / SC | Coverage | Finding |
|----------|----------|---------|
| N-01 (≤1 ms round-trip, Topology A loopback) | Documented in §4.2 with per-stage latency budget table. ZGC required for B/C. | COVERED |
| N-02 (100k orders/s steady throughput) | Not explicitly budgeted; design choices (lock-free queues, SBE, pool allocation) support it. | NOT EXPLICITLY TESTED — acceptable at design phase; must be confirmed by JMH benchmarks before production release |
| N-03 (allocation-free hot path) | Allocation contract documented in java-conventions.md per thread type. `ALLOCATE` explicitly prohibited as pool-exhaustion policy. | COVERED |
| N-04 (≤10 ms GC pause p99) | ZGC mandated for Topology B/C with explicit flag set. Topology A: any GC acceptable. | COVERED |
| N-05 (no crossed book) | Feature 001 Rule 10 mandates invariant check after every `submit()`. ADR-003 documents the design decision. | COVERED |
| N-06 (testability via InProcessTransport seam) | `InProcessTransport` documented as the test seam. H2 test-scope only. | COVERED |
| N-07 (instrument add via config only) | Architecture explicitly states "adding instruments = config change only". | COVERED |
| N-08 (pluggable MatchingEngine interface) | `MatchingEngine` interface in `market-api`; Feature 001 Rule 13 prohibits multiple implementations. | COVERED |
| N-09 (structured JSON Lines logging) | Confirmed in Feature 010 AC-OB-09. | COVERED |
| N-10 (operator kill switch ≤1 s) | Kill switch mentioned in scope; no dedicated flow or latency bound documented. | MINOR GAP — should document the kill switch signal path and the ≤1 s bound in a dedicated flow or feature requirements |
| SC-1..SC-17 | All traced to feature requirements and/or architecture flows. SC-16 (strategy swap via config restart) explicitly documented in §5.10. | COVERED |

---

## Configuration Schema Gaps

**Status: PASS WITH ONE FORMATTING DEFECT**

The config schema (§5.1–§5.11) is comprehensive. All major subsystems have dedicated sections. All keys referenced in feature requirements have corresponding schema entries.

**Defect (Condition C-05):** `market.persistence.audit-log-retention-days` row in §5.9 has a malformed table cell — the `Type` and `Default` columns appear to be merged into one pipe-delimited cell. This is a documentation defect; the semantic meaning (minimum 2, default 7, startup validation) is clear from the prose, but the table is not machine-parseable as written.

**Minor observations (not blocking):**

- `market.transport.high-perf.*` transport-specific keys (Aeron endpoint, stream IDs for Topology C) are not listed in §5.7. The `HIGH_PERF` enum value is documented but its sub-keys are absent from the schema table. This should be added.
- `market.persistence.event-log-relay.*` keys (host, port for EventLogRelayServer in Topology C) are referenced in §3.12 and Feature 009 P-18 but are not listed in the §5.9 config table. Should be added.
- `market.market-data.sink.*` keys (sink type, enabled) are mentioned in `build-and-test.md` but are not in the §5.9 table. Should be consolidated into the schema section.

---

## High Availability Assessment

**Status: PASS WITH DOCUMENTED RESIDUAL RISK**

**Sequencer HA:** Active-passive with Chronicle Queue as the durable command log. Fencing-on-write invariant (`lease-check-on-write`) prevents the former primary from writing duplicate sequence numbers. Failover bound = etcd lease TTL (recommended 10 s). Chronicle Queue append failure causes immediate FATAL termination (correctness-over-availability, P-12). The residual split-brain risk between lease check and `writeDocument()` completion is accepted (Condition C-03).

**Matching layer HA:** Warm-standby with active-passive lease via etcd. Standby tails sequencer log continuously. Planned handoff is zero-client-interruption; unplanned failover bounds client disconnect to etcd TTL. `TRIGGERED_PENDING` stop orders are handled idempotently on standby promotion. Standby lag is bounded and observable via admin API.

**RFQ engine HA:** Same three-phase protocol as matching layer; independent sequencer log and lease key. Timer state is preserved by re-arming from absolute epoch timestamps in the log. No timer loss or double-fire on failover.

**Market data HA:** Warm-standby; `DepthCache` is derived state and stays current on the standby continuously. Failover requires subscriber reconnect (subscribers cannot be pre-accepted). First snapshot after failover is accurate.

**Session layer HA:** Fast-restart strategy only (no warm standby). FIX clients always experience disconnect. Event log catch-up ensures no fill loss. `RecoveryHealthIndicator` gates Logon until both phases complete. CoD=false case is explicitly handled.

**Audit layer HA:** Watermark-based catch-up only; no lease, no standby required.

**Gaps:**

- Sequencer active-passive lease key and matching-layer lease key are separate (§5.8). The sequencer's own HA (warm-standby for the sequencer process itself) is not described with the same level of detail as the matching layer HA. The sequencer component overview mentions HA recovery steps but the architecture document does not have a §3.x rolling-update sequence for the sequencer process analogous to §3.9 for matching. This is a documentation gap rather than a design gap.
- `market.persistence.event-log-relay.*` config keys for Topology C EventLogRelayServer are missing from §5.8/5.9 (noted above).

---

## Low Latency Assessment

**Status: PASS**

**Allocation-free hot path:** Enforced by pool allocation (`OrderState` pool per matching thread), SBE flyweight encoders (no heap per encode/decode), JCTools lock-free queues (no allocation on `offer()`/`poll()`). `ALLOCATE` is explicitly prohibited as a pool-exhaustion policy. GTD cancel construction uses a pre-allocated `DirectBuffer` reused on every expiry cycle.

**GC:** ZGC generational mandated for Topology B/C with required JVM flags documented. Heap min=max to prevent resizing pauses. `AlwaysPreTouch` to eliminate page-fault latency. `DisableExplicitGC` to prevent `System.gc()` on the critical path.

**Thread affinity:** Matching thread pinned to isolated CPU core via Agrona `AffinityLock` in Topology B/C. `BusySpinIdleStrategy` eliminates OS scheduler wakeup latency (50–100 µs). CPU isolation via `isolcpus` kernel parameter is documented.

**Warm-up:** 60-second synthetic traffic requirement before admitting live clients. Dedicated WARMUP session excluded from client reporting. JMH benchmark harness for steady-state verification. `RecoveryHealthIndicator` gates production sessions until recovery and warm-up complete.

**Per-stage latency budget:** §4.2 provides estimated p99 contributions per stage for Topology A. Total estimated p99 for a 10-level sweep is 25–75 µs, well within the 1 ms N-01 budget. Topology B/C delta (+Chronicle Queue + IPC hops) estimated at 30–100 µs total.

**Log4j2 async appender:** Calling thread never blocks; LMAX Disruptor-backed internal ring buffer. Off-heap `CountersManager` for hot-path metrics (no `HashMap` or autoboxing on the metrics path).

**Single MatchingEngine implementation constraint** (Feature 001 Rule 13) preserves JIT monomorphic dispatch on the critical path. This is an important low-latency design decision that is correctly enforced at the requirements level.

---

## Design-Level Recommendations

1. **Add EventLogRelayServer config keys to §5.9.** Keys `market.persistence.event-log-relay.host` and `market.persistence.event-log-relay.port` are referenced in §3.12 and Feature 009 P-18 but absent from the config schema table. They should be added with their type, description, and applicability note (Topology C only).

2. **Add HIGH_PERF transport sub-keys to §5.7.** The `HIGH_PERF` enum value implies Aeron stream IDs, endpoint URLs, and multicast group configuration. These should be enumerated in the config schema even if placeholder values.

3. **Add market-data sink config keys to §5.9.** `market.market-data.sink.enabled` and `market.market-data.sink.type` are documented in `build-and-test.md` but absent from the architecture config schema. Consolidate into §5.9 for completeness.

4. **Document the N-10 kill switch signal path.** The kill switch is listed as in-scope in the constitution but has no dedicated flow. Add a brief prose description or sequence diagram: signal source (operator admin API → `AdminCommandHandler`), action (halt matching for one or all instruments, cancel all resting orders via `CancelAll`), and the ≤1 s latency bound.

5. **Add a drop-copy delivery flow.** Port C (`market.drop-copy.port`) is a separate FIX acceptor producing `TradeCaptureReport (35=AE)`. Add a brief sequence diagram or prose note showing the path from matching event → audit consumer → drop-copy session thread → FIX client.

6. **State the GC pause window split-brain risk explicitly in §3.9.** ADR-010 accepts the residual risk that a JVM GC pause can widen the window between the lease check and `writeDocument()`. Surfacing this as a documented known residual risk in the architecture (not just in the ADR) allows operators to understand why `ZGC` sub-millisecond pauses are required even for the sequencer, not just for the matching thread.

7. **Fix the `audit-log-retention-days` table row formatting error** in §5.9 (Condition C-05).

8. **Add sequencer rolling-update sequence analogous to §3.9.** The sequencer process itself has an active-passive pair in Topology B/C but has no documented rolling-update sequence diagram. Adding a §3.x covering sequencer planned-handoff and unplanned-failover would complete the HA picture for all five layers.
