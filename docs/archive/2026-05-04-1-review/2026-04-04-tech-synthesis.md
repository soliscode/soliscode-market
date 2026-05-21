## Tech Review Synthesis Report — 2026-04-04

Reviews synthesized: `2026-04-04-tech-traceability.md`, `2026-04-04-tech-module-dependency.md`, `2026-04-04-tech-serialization.md`, `2026-04-04-tech-conventions.md`, `2026-04-04-tech-concurrency.md`, `2026-04-04-tech-wiring.md`, `2026-04-04-tech-test-coverage.md`, `2026-04-04-tech-api-impl.md`
Reviewers: 8 | Blocking issues: 12 | Conditions: 35 | Clusters identified: 10 | Compound risks: 4

---

## Overall Review Status: BLOCKED

Three reviewers (serialization, wiring, api-impl) returned BLOCKED status. Multiple compound risks reinforce the blocking assessment.

---

## Tier 1 — Act Before Implementation

**[T1-1] MatchingCommand and MatchingEvent SBE schemas are undersized — audit fields missing**
- Reviewers: serialization (B-1, B-2), traceability (conditions 3, 4), conventions (condition 6)
- Root cause: Feature 028 expanded both messages with audit-enrichment fields (`receiptTimestampNs`, `executionTimestampNs`, `clOrdId`) but `serialization.md` was never updated.
- Symptoms:
  - Serialization: `MatchingCommand` SBE blockLength=72 vs system spec 144 bytes
  - Serialization: `MatchingEvent` SBE blockLength=52 vs system spec 136 bytes
  - Traceability: `serialization.md` contradicts `api-contracts.md` on both sizes
  - Conventions: Feature 028 classes (`NanosecondClock`, `AuditOrderEvent`, etc.) absent from `java-conventions.md`
- Recommended action: Update `serialization.md` SBE schemas for both messages to match `api-contracts.md`. Add all Feature 028 classes to `java-conventions.md` and module class inventories.

---

**[T1-2] BustCorrectionEvent has no SBE definition and no traceability entry**
- Reviewers: serialization (B-3), traceability (condition 5)
- Root cause: Feature 022 defined `BustCorrectionEvent` (168 bytes, eventType=4) but it was never added to the serialization layer or traceability table.
- Symptoms:
  - Serialization: No SBE message, no templateId, no encoder/decoder
  - Traceability: Missing from `traceability.md` outbound messages table
  - Serialization (C-1): eventType=4 conflict between BustCorrection (system spec) and PhaseChange (tech design)
- Recommended action: Add SBE message definition (templateId=9). Resolve eventType value assignments with `api-contracts.md` as authority. Add to traceability table.

---

**[T1-3] AdminCommand/AdminResponse SBE schemas incompatible with system spec**
- Reviewers: serialization (B-4, B-5), wiring (B-2)
- Root cause: Admin message SBE schemas were written against an early draft and never reconciled with the final system specification.
- Symptoms:
  - AdminCommand `parameter` field is int32 in SBE, int64 in spec (silent truncation)
  - AdminResponse uses variable-length payload in SBE, fixed 280 bytes in spec (framing incompatibility)
  - AdminResponse field ordering inverted
  - `AdminTransportConfig` record missing host/port fields for Topology B/C
- Recommended action: Rewrite both SBE schemas to match system spec. Expand `AdminTransportConfig` with the 8 missing host/port fields from Feature 021.

---

**[T1-4] MatchingAdminCommandHandler and MarketDataAdminCommandHandler do not exist**
- Reviewers: wiring (B-1), api-impl (COND-1)
- Root cause: Admin command routing design references handler classes that were never defined in any module.
- Symptoms:
  - Wiring: Topology A admin wiring fails at startup — `NoSuchBeanDefinitionException`
  - API-impl: `AdminCommandRouter` sends query commands (types 20-22) to matching via undefined handler
  - API-impl: `SessionAdminCommandHandler` fencing not described
- Recommended action: Define `MatchingAdminCommandHandler` in `market-matching` and `MarketDataAdminCommandHandler` in `market-marketdata`. Add both to class inventories. Document fencing for `SessionAdminCommandHandler`.

---

**[T1-5] InstrumentProcessor and AdminCommandProcessor bean methods missing**
- Reviewers: wiring (B-3)
- Root cause: `MatchingConfiguration` describes wiring intent but omits the `@Bean` factory methods.
- Symptoms:
  - `MdSbeInstrumentRouter` receives `List<InstrumentProcessor>` by injection with no provider
  - `AdminCommandProcessor` has no bean definition
- Recommended action: Add `@Bean` methods to `MatchingConfiguration` for `InstrumentProcessor` instances (one per shard) and `AdminCommandProcessor`.

---

**[T1-6] Sequenced-path admin INVALID_STATE silently swallowed**
- Reviewers: api-impl (BLOCK-1)
- Root cause: The sequencer returns `OK` upon logging a command, before the matching layer applies it. If matching rejects the state transition, no feedback channel exists to relay `INVALID_STATE` to the operator.
- Symptoms:
  - AC-AD-16 and AC-AD-27 require `INVALID_STATE` response but design cannot produce it for sequenced commands
- Recommended action: Decide between (a) `OK` means "sequenced, not yet applied" with ACs updated accordingly, or (b) add pre-validation in the sequencer. Option (a) is simpler and consistent with existing sequencer design.

---

**[T1-7] Kill switch two-step flow missing from data flows**
- Reviewers: api-impl (BLOCK-2)
- Root cause: The `BLOCK_TARGET` step (Rule KS-14) is absent from kill switch data flow diagrams. Only the single `KILL_SWITCH_SESSION` command to the sequencer is shown.
- Symptoms:
  - Missing `correlationId` generation for the two-step sequence
  - Missing audit log entries for the BLOCK_TARGET step
- Recommended action: Expand kill switch data flows to show both steps with separate correlationIds and audit entries.

---

**[T1-8] AdminResponseStatus has no RATE_LIMITED value for HTTP 429**
- Reviewers: api-impl (BLOCK-3)
- Root cause: Rule AD-17 specifies HTTP 429 for rate limit exceeded, but the `AdminResponseStatus` enum has no value that maps to 429. `AdminCommandRateLimiter` misuses `BAD_REQUEST`.
- Symptoms:
  - `AdminResponseConverter` cannot produce HTTP 429
  - AC-AD-43 expects 429 but design cannot deliver it
- Recommended action: Add `RATE_LIMITED` (value 8) to `AdminResponseStatus` with HTTP 429 mapping.

---

**[T1-9] Mutable POJO classes defined in two modules simultaneously**
- Reviewers: module-dependency (condition 2), conventions (condition 1)
- Root cause: `MutableMatchingCommand`, `MutableMatchingEvent`, `MutableBookChanged`, and `MutablePriceReference` are defined in both `market-matching` and `market-transport`.
- Symptoms:
  - Module-dependency: Duplicate class at runtime
  - Conventions: Violates "no two classes share the same simple name across modules" rule
- Recommended action: Designate `market-transport` as canonical location. Remove from `market-matching`. Update all references.

---

**[T1-10] RfqCommand SBE schema omits quoteType field**
- Reviewers: serialization (B-6)
- Root cause: `cross-cutting/serialization.md` lists `quoteType` (uint8, offset 5) but canonical `serialization.md` omits it.
- Symptoms:
  - Inter-document inconsistency creates encoder/decoder drift
- Recommended action: Add `quoteType` (uint8, id=13, offset=5) to canonical RfqCommand SBE schema.

---

## Tier 2 — Resolve Before Feature Complete

**[T2-1] AuditConfiguration.tradeRecordWriter() is topology-blind**
- Reviewers: wiring (B-4)
- Root cause: Always constructs `TradeRecordWriter` (an interface) unconditionally instead of selecting topology-specific implementation.
- Recommended action: Add topology-conditional bean selection (`FileTradeRecordWriter` for A, `JdbcTradeRecordWriter` for B/C).

---

**[T2-2] DuplicateEventFilter injection target and Topology A safety undocumented**
- Reviewers: wiring (B-5)
- Root cause: Bean created unconditionally but consumer class never named.
- Recommended action: Document injection target. Confirm null-safe or no-op behavior in Topology A.

---

**[T2-3] LeaseConfiguration listed in inventory but does not exist**
- Reviewers: wiring (B-6)
- Root cause: Stale inventory entry. Lease beans are actually spread across multiple topology-specific configurations.
- Recommended action: Remove `LeaseConfiguration` from inventory or consolidate.

---

**[T2-4] Chronicle Queue as compile dependency in market-session**
- Reviewers: module-dependency (condition 3)
- Root cause: `EventLogCatchUpReader` uses `ExcerptTailer` at source level but module doc says "runtime dependency."
- Recommended action: Document as compile-scope exception (analogous to ADR 010) or move `EventLogCatchUpReader` to `market-transport`.

---

**[T2-5] SPSC outbound queue producer-count invariant ambiguous for CancelAll**
- Reviewers: concurrency (C-1)
- Root cause: Design implies but does not state that each `InstrumentProcessor` writes to its own per-(matching-thread, session) SPSC queue.
- Recommended action: Add explicit note to `concurrency.md` and `architecture.md` confirming the invariant.

---

**[T2-6] ArrayDeque pool exhaustion fallback allocates on hot path**
- Reviewers: concurrency (C-2)
- Root cause: Pool fallback says "allocate on demand" which contradicts N-03 allocation-free guarantee.
- Recommended action: Size pool to `max-price-levels-per-instrument`. Remove fallback allocation. Add startup validation.

---

**[T2-7] Outbound SPSC overflow teardown path not specified**
- Reviewers: concurrency (C-4)
- Root cause: When matching thread's `offer()` returns false, no specification for how the session thread learns about it and initiates FIX Logout.
- Recommended action: Document teardown protocol (dead flag + session-thread detection).

---

**[T2-8] RfqTimerStateTracker handoff memory ordering not specified**
- Reviewers: concurrency (C-5)
- Root cause: T13 writes, T12 reads after lease transition, but no memory-ordering mechanism specified.
- Recommended action: Specify `volatile` flag or atomic collection for the handoff.

---

**[T2-9] Duplicate bean definitions (preTradeValidator, PasswordAuthenticator)**
- Reviewers: wiring (C-1, C-7)
- Root cause: Same beans defined in multiple configuration classes.
- Recommended action: Remove duplicates from `SessionConfiguration`.

---

**[T2-10] Missing config keys in MarketProperties**
- Reviewers: wiring (C-2, C-3, C-8), conventions (conditions 4, 5)
- Root cause: Architecture and module docs reference config keys that have no corresponding `MarketProperties` fields.
- Symptoms:
  - `market.sequencer.*` (6 keys) absent
  - `market.matching.max-price-levels-per-instrument` absent
  - `market.matching.stop-trigger-*` (4 keys) absent
  - `market.transport.in-process.queue-capacity` vs `market.transport.inbound-queue-capacity` naming split
  - `market.session.outbound-queue-size` undocumented
- Recommended action: Add all missing keys to `MarketProperties`. Align naming to majority convention.

---

**[T2-11] No system-tier crossed-book fuzz test (SC-08)**
- Reviewers: test-coverage (C-01)
- Root cause: Constitution SC-08 requires system-tier property-based/fuzz test but only unit-tier tests exist.
- Recommended action: Add `CrossedBookSystemFuzzTest` to `market-system-tests`.

---

**[T2-12] No allocation-free test for session-layer hot path**
- Reviewers: test-coverage (C-03)
- Root cause: NFR N-03 applies to session layer in Topology B/C but no allocation-tracking test exists.
- Recommended action: Add allocation-tracking test for `FIXTranslator.translateNewOrder()` path.

---

**[T2-13] Topology B end-to-end tests deferred**
- Reviewers: test-coverage (C-02)
- Root cause: SC-11/12/13 verified only by in-process integration tests. Real Chronicle Queue + FIX wire tests deferred.
- Recommended action: Schedule Phase 2 system test delivery before production go-live.

---

**[T2-14] AdminHealthAggregator thread pool lifecycle unmanaged**
- Reviewers: api-impl (COND-4)
- Root cause: 4-thread `ExecutorService` not listed in `AdminConfiguration` beans, no shutdown hook.
- Recommended action: Add thread pool bean with `destroyMethod` or document use of shared pool.

---

**[T2-15] SocketAdminTransport timeout semantics ambiguous**
- Reviewers: api-impl (COND-2)
- Root cause: Under lock contention, wall-clock timeout could be 2x `timeout-ms`.
- Recommended action: Specify wall-clock deadline semantics with `tryLock(remainingTime)`.

---

**[T2-16] SbeCodec.encode() allocates UnsafeBuffer per call**
- Reviewers: serialization (C-3)
- Root cause: Per-call `new UnsafeBuffer` on session thread.
- Recommended action: Pre-allocate per-session `UnsafeBuffer` and use `wrap()`.

---

## Tier 3 — Documentation Gaps

| # | Area | Reviewer(s) | Gap | Recommended Fix |
|---|------|-------------|-----|-----------------|
| T3-1 | `TimeInForce`, `TradingMode` enums | traceability (G-01, G-03) | Exist in code but absent from `java-conventions.md` class table | Add to `java-conventions.md` |
| T3-2 | `ParticipantRole` enum | traceability (G-02) | No Java type in any tech design | Define in `market-api`, add to `java-conventions.md` |
| T3-3 | NFR N-11 (Sequencer Failover) | traceability (G-08) | Not in traceability quality requirements table | Add N-11 row |
| T3-4 | Features 018/022/025/026/028/029 | traceability (G-09) | Shown as incomplete in `traceability.md` and `synthesis.md` but all six exist | Mark as "Complete" |
| T3-5 | `market-eod` module | traceability (G-10), conventions (cond 7) | Module absent from `build-and-test.md` graph and `java-conventions.md` | Add module to both |
| T3-6 | `commandType=9 (EodCut)` | traceability (G-07) | Missing from `api-contracts.md` command type table | Add value 9 |
| T3-7 | Feature 022/025/028/029 new classes | traceability (G-11), conventions (cond 6) | Numerous classes absent from `java-conventions.md` | Propagate all new class definitions |
| T3-8 | `AdminCommandHandler` module attribution | conventions (cond 2) | `market-admin.md` says "defined in market-transport"; should be `market-api` | Correct `market-admin.md` |
| T3-9 | `ObjectPool<OrderState>` naming | conventions (cond 3) | Appendix uses generic name; all other docs use `OrderStatePool` | Update appendix |
| T3-10 | `EmbeddedSequencer` AtomicLong | concurrency (C-3) | Not in shared-state inventory despite being a documented CAS point | Add to inventory |
| T3-11 | Invalid JVM flag `-Djava.lang.Thread.virtual=false` | concurrency (C-6) | Not a recognized JVM property | Remove or replace with comment |
| T3-12 | `AdminCommand`/`AdminResponse` layouts | serialization (C-2) | Absent from `cross-cutting/serialization.md` | Add once B-4/B-5 fixed |
| T3-13 | SBE schema evolution policy | serialization (C-4) | No version increment or backward compatibility rules | Add evolution policy section |
| T3-14 | TextCodec coverage | serialization (C-6) | Covers only 4 of 9 message types | Document limitation or extend |
| T3-15 | BookChanged buffer sizing | serialization (C-7) | `16 + depth*32` (spec) vs `8 + depth*32` (SBE) — sequence number placement unclear | Clarify header vs SBE block |
| T3-16 | `market-admin` constitution text | module-dependency (cond 1) | Constitution says depends on `market-app`; graph shows `market-transport` | Update constitution |
| T3-17 | JDBC scope in `market-audit` | module-dependency (cond 5) | Unclear whether raw `java.sql` or `JdbcTemplate` | Clarify in `market-audit.md` |
| T3-18 | jetcd in `market-rfq` | module-dependency (lib audit) | `LeaseManager` injection path not documented | Document that `market-app` injects interface |
| T3-19 | FIX admin audit source IP | api-impl (COND-3) | REST captures IP; FIX path does not show how | Document peer address extraction |
| T3-20 | `dequeuPool` typo | conventions (cond 8) | Typo in `market-matching.md` line 172 | Fix to `dequePool` |
| T3-21 | `ConditionalOnBean(FirmRegistry.class)` always true | wiring (C-5) | Misleading guard on firm-level risk beans | Replace with meaningful condition |
| T3-22 | `ExecIdGenerator` NPE in Topology A | wiring (C-6) | Reads `persistence().eventLogPath()` unconditionally | Add null guard |
| T3-23 | `fillEventQueue` conditional fragile | wiring (C-4) | Uses `@ConditionalOnExpression` string-contains | Replace with typed condition |

---

## Cross-Cutting Compound Risks

**[CR-1] MatchingCommand/MatchingEvent schema mismatch + missing allocation-free session test = Feature 028 audit trail broken and undetectable**
- Contributing issues: T1-1 (SBE undersized), T2-12 (no session allocation test), T3-7 (Feature 028 classes not in conventions)
- Combined risk: An implementer reads `serialization.md`, allocates 72-byte command buffers, and never discovers the error because (a) the SBE schema compiles cleanly at the wrong size, (b) no allocation test catches the buffer reallocation that would occur if someone manually added the fields, and (c) the new classes are not in the conventions doc to prompt investigation. Feature 028 audit fields silently missing from wire in Topology B/C.
- Assessment: **BLOCKING** — data loss for regulatory audit trail

---

**[CR-2] MatchingAdminCommandHandler missing + AdminHealthAggregator unmanaged thread pool = Admin subsystem startup failure with resource leak**
- Contributing issues: T1-4 (handler classes missing), T2-14 (thread pool lifecycle), T1-3 (AdminTransportConfig incomplete)
- Combined risk: In Topology A, admin wiring fails at startup (missing bean). If partially started, the `AdminHealthAggregator` thread pool has no shutdown hook and leaks threads. In Topology B/C, the `AdminTransportConfig` is also missing host/port fields, compounding the failure. The entire admin subsystem is non-functional across all topologies.
- Assessment: **BLOCKING** — admin API cannot start in any topology

---

**[CR-3] SPSC queue invariant ambiguous + overflow teardown unspecified = Silent session corruption under CancelAll load**
- Contributing issues: T2-5 (CancelAll SPSC ambiguity), T2-7 (overflow teardown path)
- Combined risk: If the one-SPSC-per-(thread, session) invariant is violated during CancelAll fan-out, two matching threads could write to the same SPSC queue (data race). If a queue overflows during this scenario, the fail-fast assertion fires but no teardown protocol exists — the session hangs in an undefined state with no FIX Logout.
- Assessment: **HIGH** — potential data race + session leak under realistic CancelAll workload

---

**[CR-4] ArrayDeque pool fallback allocation + missing max-price-levels config key = Allocation-free guarantee unenforceable**
- Contributing issues: T2-6 (pool fallback allocates), T2-10 (config key missing from `MarketProperties`)
- Combined risk: The pool cannot be correctly sized at startup because the config key `market.matching.max-price-levels-per-instrument` is not in `MarketProperties`. Without a correct cap, the "allocate on demand" fallback activates on the hot path, violating N-03. The allocation is invisible to existing tests because no session-layer allocation test exists (T2-12).
- Assessment: **HIGH** — NFR N-03 violation with no detection mechanism

---

## Coverage Blind Spots

| Area | Description | Recommendation |
|------|-------------|----------------|
| RFQ serialization completeness | No reviewer checked RFQ fields beyond `quoteType`. | **RESOLVED 2026-04-04:** Manual field audit confirmed RfqEvent matches. Added `quoteType` field to `api-contracts.md` RfqCommand table. |
| Market data HA wiring | `MarketDataStandbyLagMonitor` and `MarketDataHandoffGate` beans missing. | **RESOLVED 2026-04-04:** Added both beans to `MarketDataConfiguration` with `@Profile({"topology-b", "topology-c"})` guard. |
| Drop copy wiring | `DropCopyConfiguration` not verified. | **RESOLVED 2026-04-04:** Manual audit confirmed wiring is complete. PASS. |
| Pre-trade risk bean wiring | `PreTradeConfiguration` bean correctness not verified. | **RESOLVED 2026-04-04:** Manual audit confirmed all 18 dependencies satisfied, conditionals correct. PASS. |
| Performance/benchmark design | No reviewer assessed JMH benchmark design or NFR N-02 (latency) target coverage. `ClobMatchingEngineBenchmark` mentioned but not reviewed. | **Acknowledged as v2 scope.** A dedicated performance reviewer agent is not required before v1 go-live. Benchmark design coverage exists at the module level (JMH tests in matching, session, and RFQ test designs). A formal latency-target verification pass is recommended for v2. |
| Feature 029 EOD wiring | `market-eod` module was new and absent from `build-and-test.md`. | **RESOLVED 2026-04-04:** `market-eod` added to `build-and-test.md` module graph. `EodConfiguration` added to `market-app.md` §2 inventory. Manual audit confirmed `EodController` lifecycle is fully documented in Feature 029 tech design. |

---

## Individual Review Summary

| Reviewer | Status | Blocking | Conditions | Notes |
|----------|--------|----------|------------|-------|
| traceability | APPROVED WITH CONDITIONS | 0 | 10 | Stale tracking docs; Feature 028 schema drift is highest impact |
| module-dependency | APPROVED WITH CONDITIONS | 0 | 5 | Mutable POJO duplication is the key structural issue |
| serialization | BLOCKED | 6 | 7 | Most blocking issues of any reviewer; SBE schemas significantly behind system spec |
| conventions | APPROVED WITH CONDITIONS | 0 | 8 | High compliance rate (~98%); issues are propagation gaps, not design flaws |
| concurrency | APPROVED WITH CONDITIONS | 0 | 6 | No data races found; conditions are about documenting invariants and fallback behavior |
| wiring | BLOCKED | 6 | 8 | Admin and matching bean wiring incomplete; many config keys missing |
| test-coverage | APPROVED WITH CONDITIONS | 0 | 3 | Excellent AC coverage (all 29 features); gaps are system-tier and Topology B |
| api-impl | BLOCKED | 3 | 4 | Sequenced-path feedback loop and rate-limit status are architectural gaps |
