# Design Review: System Architecture — 2026-03-24

> Reviewer: agents/system-review/architecture-reviewer.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

**1. [Checklist §2 — Module Dependency Graph] `market-admin` dependency on `market-transport` is not listed in the CLAUDE.md module table.**
The build-and-test.md graph correctly shows `market-admin → market-api, market-transport`. However the CLAUDE.md "Planned Module Structure" table lists only the nine primary modules and omits `market-admin` entirely. This causes onboarding confusion for agents that read only CLAUDE.md. Recommended addition: add a `market-admin` row to the CLAUDE.md module table.

**2. [Checklist §2 — Module Dependency Graph] `market-admin` dependency scope not fully stated relative to isolation law.**
Build-and-test.md §2 states `market-admin` depends on `market-api` and `market-transport` and "does not depend on any business-logic module — consistent with the layer isolation laws." That sentence is the only place this is stated; it is not reinforced by the constitution's isolation law section (§4) or ADR-001. Recommended addition: add a note to `constitution.md §4` or ADR-001 that the admin module is a second permitted exception (alongside the sequencer) to the rule that production modules depend only on `market-api`.

**3. [Checklist §2 — Module Dependency Graph] `market-session` uses Chronicle Queue but Chronicle Queue is declared as a dependency of `market-matching` and `market-sequencer` only.**
`dependency-management.md §1` states Chronicle Queue is "an optional dependency of `market-matching`; present at runtime only in Topology B/C." `build-and-test.md §§ Persistence Modules` confirms that `OrderContextStore` persistence log in `market-session` "follows the same Chronicle Queue pattern." The dependency table does not list `market-session` as a Chronicle Queue module. Recommended fix: add a row or note to the dependency table indicating `market-session` also has an optional Chronicle Queue dependency for `OrderContextStore` persistence.

**4. [Checklist §3 — Topology Completeness] Transport type for each topology not explicitly mapped in a single reference.**
Architecture §6 (Transport × Codec matrix) lists transport × codec compatibility but does not state "Topology A → `IN_PROCESS`, Topology B → `SOCKET` or `HIGH_PERF`, Topology C → `HIGH_PERF`" in one place. Framework-patterns.md and build-and-test.md each contain fragments. A consolidated topology → transport → codec → persistence mapping table does not exist. Recommended addition: add a one-row-per-topology summary table in architecture §2 or §6 explicitly mapping each topology to its valid transport(s), codec(s), persistence state, and whether `CommandLogWriter` is active.

**5. [Checklist §3 — Topology Completeness] Topology A sequencer clarification gap.**
Architecture §2 states the sequencer is embedded in-process as "a trivial sequence-number counter with no separate thread and no durable log." The constitution (§2) confirms `CommandLogWriter` is a no-op in Topology A. ADR-010 and the sequencer overview confirm this. However the config schema (§5.2) lists `market.sequencer.drain-timeout-ms` without noting it is a no-op in Topology A, and `market.sequencer.lease-check-on-write` has a required=`true` constraint with an explicit "startup error if `false` and topology is B or C" but no equal and opposite note saying these keys are simply ignored in Topology A. Recommended addition: add a "Topology A: ignored" annotation to sequencer config keys that are no-ops in single-process mode.

**6. [Checklist §3 — Topology Completeness] RFQ process placement in multi-process topologies not stated.**
Architecture §3.17 and ADR-009 state the RFQ engine is a separate module (`market-rfq`). Architecture §4 (threading model) describes an `RFQ Command Consumer` thread and an `RFQ Timer` thread but does not state whether these run in the same OS process as the session layer or as a dedicated `market-rfq` process in Topology B/C. The rolling update section (§3.10) treats the RFQ engine as having its own sequencer, standby, lease, and process lifecycle — implying a dedicated process — but this is never stated explicitly in §2 (Deployment Topologies). Recommended addition: state in §2 that in Topology B/C the RFQ engine runs as a dedicated process with its own sequencer, lease, and standby, and clarify which config profile activates it.

**7. [Checklist §4 — Threading Model] Metrics Reporter thread access to counters: single-writer invariant implicit, not stated.**
Architecture §4 (`metricsReporter`) states the reporter "reads off-heap counter slots from all layers (volatile-safe reads)." Framework-patterns.md §4 (Agrona) documents the `setCounterValue` / `getCounterValue` volatile protocol with a note "Single-writer per counter slot: the matching thread writes, the reporter thread reads." However the constitution's anti-patterns section and the threading model diagram do not call out that off-heap counters must be single-writer. This is documented at the implementation level but not at the architecture level. Recommended addition: add a note to architecture §4 or the constitution's layer isolation section that each Agrona counter slot is written by exactly one thread (single-writer invariant) and read by the reporter.

**8. [Checklist §4 — Threading Model] Thread count ceiling not documented.**
Architecture §4 lists every thread type. There is no statement of the total maximum thread count for a process in any topology, and no note about how thread count scales with shard count or session count. NFR N-01 implies bounded latency requires bounded thread count. Recommended addition: add a subsection to §4 documenting the thread count formula per process per topology (e.g., `1 sequencer + M matching + 1 market-data + 1 audit + 1 snapshot I/O + 1 metrics + 1 async log + N session + 1 GTD + 1 RFQ consumer + 1 RFQ timer = …`) and a note that thread count grows linearly with session count.

**9. [Checklist §5 — Data Flow Completeness] FIX-to-command translation for admin commands not reflected in `market-session` class table.**
Architecture §3.5b shows an `AdminTransport → AdminCommandHandler → matching-layer MPSC` path for admin commands. The `market-session` class table lists `AdminCommandHandler` and `SessionAdminCommandHandler` as separate classes. ADR-009 does not address admin. The data flow diagram at §3.5b uses `templateId=7` for admin commands. However the api-contracts.md section on `AdminCommand` is only partially shown. This creates a gap: it is unclear whether the admin command wire format is complete and whether all admin `commandType` values are defined. Recommended action: confirm that `api-contracts.md` has a complete `AdminCommand` field table with all supported `commandType` values, and cross-link from §3.5b.

**10. [Checklist §6 — NFR / SC Traceability] SC-11 throughput benchmark design not linked from the architecture.**
Constitution SC-10 ("throughput ≥10,000 matched orders/second verified by benchmark") is satisfied by a JMH benchmark described in build-and-test.md §1 (`java -jar benchmarks.jar`). Architecture §4.2 provides a per-stage latency budget. However there is no architecture-level statement linking the benchmark design to SC-10/SC-11, and no description of the benchmark methodology (order type mix, instrument count, single-threaded vs multi-threaded, warm-up required). Feature 001 Rule AC-CLOB-21 states the criterion is "throughput ≥10,000 on a single thread" — consistent but not cross-referenced from the architecture. Recommended addition: add a one-paragraph benchmark methodology note to architecture §4.2 or build-and-test.md referencing the benchmark JAR, the required warm-up, and the single-thread criterion from AC-CLOB-21.

**11. [Checklist §6 — NFR / SC Traceability] SC-13 / N-08 — `ClOrdID` deduplication module ownership stated in java-conventions.md but not in architecture.**
Architecture §4 and §5 do not mention `ClOrdIdRegistry` or `ClOrdID` deduplication. The session-layer class table in java-conventions.md mentions `OrderContextStore` carries the secondary index `clOrdId → orderId` and that config key `market.session.clordid-dedup-window-hours` controls retention. This is implementation-level coverage, but SC-13 ("ClOrdID deduplication") is a success criterion with no architectural traceability entry. Recommended addition: add a line to architecture §3 or the success criteria trace in constitution §6 explicitly naming `OrderContextStore` as the dedup store and the session layer as the owner.

**12. [Checklist §6 — NFR / SC Traceability] SC-16 — maximum dealers per RFQ is documented but only in config, not as an explicit architectural constraint.**
Constitution SC-16 states "maximum number of dealers per RFQ documented." The config schema (§5.10) lists `market.rfq.max-dealers` with a recommended range of 5–10. The feature 011 requirements do not repeat this as a rule. There is no architectural statement (e.g., as an invariant in domain model or constitution) that bounds the dealer count. Recommended addition: add a domain-level rule in the RFQ section of domain-model.md or feature 011 requirements stating the configurable upper bound and its relationship to pool sizing.

**13. [Checklist §7 — API Contract Completeness] `BookDelta` event wire format not defined in api-contracts.md.**
Architecture §3.6a introduces `BookDelta` (type prefix `0x01`) as a new event type alongside `BookChanged` for the incremental market data feed (Feature 026). The architecture references `design.md` for the incremental feed. `api-contracts.md` defines `BookChanged` but contains no `BookDelta` field table. This is a gap in the wire format contracts. Recommended addition: add a `BookDelta` event section to `api-contracts.md` with the full field layout, level delta encoding (`ADD/MODIFY/DELETE`), and `RptSeq` field documentation.

**14. [Checklist §7 — API Contract Completeness] RfqEvent type code `QuoteRequestBroadcast=1` vs. `DEALER_INVITED` naming inconsistency.**
`api-contracts.md` §RfqEvent lists event type `1=QuoteRequestBroadcast`, while `domain-model.md §4` lists the same event as `RfqEvent (DEALER_INVITED)` and java-conventions.md (in the features) uses both names. The domain model and the wire format use different names for the same event. This is a naming inconsistency that could cause confusion during implementation. Recommended fix: align the names — either adopt `DEALER_INVITED` in both the wire contract and the domain model, or explicitly note in api-contracts.md that `QuoteRequestBroadcast=1` corresponds to the domain `DEALER_INVITED` event.

**15. [Checklist §8 — Configuration Schema Completeness] `market.pre-trade.kill-switch.*` configuration keys are absent.**
The constitution (§2) and architecture (§3.5a) describe the kill switch as a first-class feature, and `KillSwitchRegistry` and `KillSwitchNotifier` are listed in java-conventions.md. However the config schema (§5 architecture) does not contain any `market.pre-trade.kill-switch.*` or `market.admin.kill-switch.*` keys. It is unclear whether the kill switch state is purely runtime (operator-driven via admin API) or requires any static config. Recommended addition: document what (if any) config keys govern kill-switch behaviour (e.g., whether auto-reset is supported, notification FIX message settings), or explicitly note that kill switch is runtime-only and no static config is required.

**16. [Checklist §8 — Configuration Schema Completeness] Order audit trail configuration keys not in config schema.**
Constitution §2 lists the order audit trail as in-scope (nanosecond timestamps, CAT/MiFID II) with a `market.audit.enabled` flag implied by api-contracts.md. Architecture §5 config schema does not include a `market.audit.*` block (enabled, log path, retention). Recommended addition: add a `market.audit.*` configuration block to architecture §5 documenting at minimum `market.audit.enabled` and the audit log path.

**17. [Checklist §9 — Operational Readiness] Startup ordering between processes not documented for Topology B/C.**
Architecture §3.7 (crash recovery) and §3.14 (graceful shutdown drain order) are well-specified. However there is no corresponding "startup ordering" document for Topology B/C stating whether the sequencer must be up before the session layer starts accepting FIX connections, or whether a session layer can buffer commands if the sequencer is temporarily unavailable. Framework-patterns.md shows `@Retryable` transport reconnection but does not define the full startup sequence. Recommended addition: add a §3.7a or annotation in §3.7 that describes the required startup ordering: sequencer process must be reachable before session layer opens FIX port (or document the retry/buffering policy for sequencer unavailability at session layer startup).

**18. [Checklist §9 — Operational Readiness] FIX session reconnect behaviour beyond Cancel-on-Disconnect not described for sequencer outage.**
Architecture §3.9a documents sequencer failover client-visible gap ("up to lease TTL of order acceptance disruption"). Architecture §3.12 covers session layer crash recovery. However there is no data flow documenting how FIX clients reconnect after a sequencer outage — specifically, whether in-flight commands that were sent to the session layer but not yet sequenced are re-submitted by the client or silently dropped. Recommended addition: add a note to §3.9a specifying what happens to session-layer commands that were in the inbound MPSC queue when the sequencer went down — are they replayed, dropped with a rejection, or buffered?

---

## Layer Isolation Assessment

**Verdict: STRONG — fully enforced at compile time with two documented exceptions.**

The five-layer isolation law is well-specified in constitution §4, ADR-001, and enforced by the Maven module graph. `market-session` and `market-matching` depend only on `market-api`. The two documented exceptions — `market-sequencer` depends on `market-transport` (ADR-010, explicitly justified), and `market-admin` depends on `market-transport` (build-and-test.md §2) — are both structurally sound. The RFQ engine is correctly placed in `market-rfq` as a separate module depending only on `market-api`, with no dependency on `market-matching`. The `PreTradeValidator` lives in `market-session` and accesses only session-layer caches (`LastTradePriceCache`, `BestPriceCache`) for price band checks; it does not reach into matching-layer state. No shared mutable state spans layers. The sole minor gap is that `market-admin`'s isolation exception is not explicitly acknowledged in the constitution or ADR-001 (Condition 2 above).

---

## Threading Model Assessment

**Verdict: STRONG — all threads documented with input/output/lifecycle, two minor gaps.**

Architecture §4 is the most comprehensive threading model section reviewed. Every thread type has its owner module, input trigger, output queue, idle strategy (where applicable), and conditional creation rules documented. The MPSC/SPSC cardinality table (§4.1) correctly matches queue types to producer/consumer counts. Shutdown drain order (§3.14) specifies ordering constraints between threads. The two gaps are: (1) total thread count ceiling is not stated (Condition 8), and (2) the single-writer invariant for Agrona counter slots is only stated at the implementation level (Condition 7). The `BusySpinIdleStrategy` / `SleepingIdleStrategy` selection by topology is documented and tied to N-01.

---

## Data Flow Coverage

**Verdict: STRONG — 19 distinct flows documented, one wire format gap.**

All major order lifecycle paths are covered: new order (match and no-match), cancel, cancel/replace, stop order activation, cancel-on-disconnect, kill switch, market data (snapshot and incremental), crash recovery, periodic snapshot, rolling update for all four layers, IOC/FOK, GTD expiry, RFQ end-to-end, drop copy, reference price cold start, and `OrderContextStore` rebuild. The `BookDelta` wire format is referenced in §3.6a but not defined in `api-contracts.md` (Condition 13). The admin command flow (§3.5b) is documented but the complete `AdminCommand` wire format entry was not verified as fully present. FIX-to-command translation coverage is complete for the order entry path; admin command types are partially covered.

---

## NFR and Success Criteria Gaps

**Verdict: MOSTLY TRACED — three gaps.**

| NFR/SC | Status |
|--------|--------|
| N-03 allocation-free hot path | Covered: constitution §2, architecture §4, ADR-003 |
| N-05 crossed-book invariant | Covered: Feature 001 Rule 10, ADR-003 |
| N-06 layer testability | Covered implicitly: module isolation enforces independent unit testability; no explicit test architecture statement |
| N-07 scalability (adding instruments = config only) | Covered: architecture §2, constitution §2, config §5.2.1 |
| N-08 extensibility via interfaces | Covered: `MatchingEngine`, `Transport`, `Codec`, strategy interfaces all in `market-api` |
| N-09 structured logging | Covered: feature 010 Rule N-09, framework-patterns.md §5 |
| SC-7 market order fill-or-reject | Covered: Feature 001 Rules R8, R9, architecture §3.15 |
| SC-8 Cancel-on-Disconnect | Covered: Feature 008, architecture §3.5 |
| SC-11 throughput benchmark | Partially traced: criterion in Feature 001 AC-CLOB-21, benchmark JAR in build-and-test.md; no cross-link from architecture (Condition 10) |
| SC-12 crash recovery | Covered: architecture §3.7, Feature 009 |
| SC-13 ClOrdID deduplication | Implementation-level coverage only; no architecture-level trace (Condition 11) |
| SC-14 snapshot trigger | Covered: architecture §3.8, config `market.persistence.snapshot-interval-seconds` |
| SC-16 max dealers per RFQ | Config-level only; no architectural constraint statement (Condition 12) |
| SC-17 matching strategy swappable startup-only | Covered: architecture §5.10 note, ADR-009 |

---

## Configuration Schema Gaps

**Verdict: COMPREHENSIVE — two categories missing.**

The config schema in architecture §§5.1–5.11 is very comprehensive. Gaps:
- **`market.audit.*` block** is absent (Condition 16) — `market.audit.enabled` is referenced in api-contracts.md semantics sections but not in the config schema.
- **Kill switch config** is absent (Condition 15) — whether any static config is needed is unclear.
- All other categories from the checklist are present: topology, matching threads, cancel-replace priority, SMP mode, market-order no-liquidity, order entry port, RFQ port, market data port, market data depth, heartbeat interval, cancel-on-disconnect, price band, transact-time tolerance, persistence enabled, snapshot interval, Chronicle Queue directory, metrics sample rate, metrics export interval, and lease management.

---

## High Availability Assessment

**Verdict: STRONG — RPO and RTO patterns well-defined, one residual risk requires monitoring guidance.**

The HA model is sophisticated and consistent:
- Every SPOF has a documented warm-standby pattern (matching layer, sequencer, RFQ engine, market data layer); the session layer intentionally uses fast-restart without standby (documented rationale: FIX client connections are inbound, pre-acceptance impossible).
- Failure detection: etcd TTL lease (default 10s), documented trade-off between TTL and false-failover risk.
- Fencing: `lease-check-on-write` invariant prevents split-brain writes to the command log (ADR-010, sequencer overview §5).
- Crash recovery sequence: complete 9-step sequence in architecture §3.7.
- RPO: command log RPO is OS page-cache flush interval (accepted as R-006, documented in sequencer overview §5); event log RPO for `BookChanged` is identical (page-cache only, acceptable because market data is derived).
- Dual-write anti-pattern: explicitly prohibited in constitution §5 ("Write to the command log from the matching layer" is an anti-pattern).
- Degraded-service modes: audit layer catch-up on restart is documented in §3.13; market data layer first-snapshot accuracy after failover is guaranteed by continuous `DepthCache` tailing (§3.11).

One gap: The standby lag bound formula `RTO ≈ etcd_ttl_seconds + (lag_sequences / replay_throughput)` in architecture §3.9 correctly quantifies failover RTO but does not state the maximum supportable steady-state lag in sequences beyond which the standby must alert. `StandbyLagMonitor` is listed in java-conventions.md but no architecture-level threshold or alerting policy is stated. This is a monitoring guidance gap, not a structural defect.

---

## Low Latency Assessment

**Verdict: STRONG — allocation-free law enforced, all major tactics present.**

- Allocation-free hot path: constitution §2/§5 makes this an architectural law; ADR-003 codifies fail-fast on violation; Feature 001 Rule 11 specifies the pool model; java-conventions.md documents `OrderEntryPool`, `OrderStatePool`, `SortedLongKeyMap`, and buffer pools.
- Single-writer principle: enforced by SPSC outbound queues, single matching thread per instrument, Agrona counter slots.
- Queue cardinality: MPSC for multi-producer inbound (session threads → sequencer), SPSC for single-producer outbound (matching thread → session thread), with documented overflow policies (§4.1).
- Wait strategy: `BusySpinIdleStrategy` (Topology B/C) and `SleepingIdleStrategy` (Topology A) are documented and justified (§4).
- Off-path consumers: market data, audit, and logging are explicitly prohibited from backpressuring the matching thread; overflow policies are all drop-or-reject, not block (§4.1).
- GC: ZGC + `ZGenerational` is the required production GC (build-and-test.md §6), with rationale (sub-1ms pauses). Heap sizing guidance is present.
- Warm-up: warm-up procedure is documented (build-and-test.md §8) including synthetic order flow, duration, and the Logon gate.
- Monomorphic call sites: Feature 001 Rule 13 explicitly documents the single-implementation constraint and the JIT monomorphism rationale.

One minor gap: the `MatchingEngine` interface return contract states the returned list "is a pre-allocated reusable internal list — caller must consume it before the next `submit()` call and must not hold a reference." This is critical for allocation-free correctness, but it is only stated in java-conventions.md and not in the api-contracts or domain model. This creates a risk that a future implementer violating this contract would not be caught at design review.

---

## Design-Level Recommendations

1. **Add a `BookDelta` wire format entry to `api-contracts.md`.** The incremental market data feed (Feature 026) is referenced from architecture §3.6a but the wire format for `BookDelta` (level deltas: ADD/MODIFY/DELETE per price level) is missing from the contracts document. This is the highest-priority gap for any implementer working on Feature 026.

2. **Add a consolidated topology deployment matrix table** (one row per topology, columns: transport, codec, persistence, sequencer mode, RFQ process placement, market-data process placement, admin process placement). This would replace the scattered topology fragments across §2, §6, framework-patterns.md, and build-and-test.md.

3. **Elevate `MatchingEngine.submit()` return contract to api-contracts.md.** The pre-allocated reusable list contract is currently only in java-conventions.md. Moving it to api-contracts.md or the domain model makes it contractually visible at design review time.

4. **Document startup ordering for Topology B/C** (sequencer must be available before session layer opens FIX acceptor, or document the buffering/retry policy). The current `@Retryable` annotation in framework-patterns.md is not a substitute for an architectural statement.

5. **Add `market.audit.*` config block to architecture §5.** At minimum `market.audit.enabled` and audit log path. The current situation where `market.audit.enabled` is referenced in api-contracts.md but not in the config schema creates a silent misconfiguration risk.

6. **Clarify the session-layer in-flight command fate during sequencer outage.** A statement that commands in the MPSC queue are dropped (client must resubmit) — consistent with the P-12 correctness-over-availability trade-off — is implied but not stated explicitly for the session-layer perspective.
