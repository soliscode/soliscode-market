# Design Review: Synthesis — 2026-05-04

> Synthesised from: 2026-05-04-auction.md, 2026-05-04-fix.md, 2026-05-04-pretrade.md, 2026-05-04-consistency.md, 2026-05-04-architecture.md, 2026-05-04-latency.md, 2026-05-04-persistence.md, 2026-05-04-marketdata.md

## Synthesis Report — 2026-05-04

Reviews synthesised: auction, fix, pretrade, consistency, architecture, latency, persistence, marketdata
Reviewers: 8 | Blocking issues: 0 | Conditions: 47 | Clusters identified: 9 | Compound risks: 4

---

## Overall Review Status: APPROVED WITH CONDITIONS

All eight individual reviews returned APPROVED WITH CONDITIONS. No reviewer raised a blocking issue, but four cross-cutting clusters touch foundational components (validation reject codes, AuctionPendingQueue partition semantics, uncross algorithm correctness, GTC EOD policy) and warrant resolution before /implement to avoid mid-implementation redesign.

---

## Tier 1 — Act Before Implementation

**[T1-1] OrdRejReason values disagree across requirements, design, tech-design, and code sketch**
- Reviewers: auction (C3), fix (C1, C2, A-1), pretrade (C1, C2), consistency (C1, Inconsistency 2), architecture (C5), persistence (notes only)
- Root cause: Three competing reject codes (`OrdRejReason=8`, `=11`, `=2`) appear across documents for the same set of WIRE-2 / OT-1 / OT-2 violations, and the FIX 4.4 standard semantics for value 8 (StaleOrder) and value 11 (vendor-extension UnsupportedOrderCharacteristic) do not match the rejection text being emitted.
- Symptoms:
  - requirements.md WIRE-2 / OT-1 / OT-2: `OrdRejReason=8` for all coherence + price-presence
  - design.md error table: `OrdRejReason=11` for OrdType/TIF incoherence, `=2` for LOO/MOO/MOC/LOC price presence
  - tech-design error table: `=11` for incoherence, `=2` for price presence
  - tech-design `PreTradeValidator` code: mixes `=8` and `UNSUPPORTED_ORDER_CHARACTERISTIC` (=11); price-presence branches return strings without setting `out.reason` at all
  - test-design uses `=8`, so tests will fail against any implementation that follows design.md/tech-design
  - fix-reviewer notes value 8 is FIX 4.4 `StaleOrder` semantically, value 11 is QFJ-extension; phase rejections more correctly use `=4` (TooLateToEnter)
- Recommended action: Pick one canonical mapping in requirements.md (the authoritative source per consistency-reviewer) and propagate through design.md error table, tech-design error table, the `PreTradeValidator` code sketch (setting `out.reason` on every rejection branch including the four price-presence paths), and api-contracts.md OrdRejReason table. If `=8` is retained, document the venue-specific semantic override; otherwise switch to `=4` for phase/freeze rejections and a venue-defined value for coherence violations.

**[T1-2] AuctionPendingQueue partition + drain semantics are ambiguous and demonstrably broken as written**
- Reviewers: auction (C1, Gap 1, Algorithm "FIFO at drain"), pretrade (C5), consistency (C2, C4, Inconsistency 3), architecture (C3, C7), latency (C1, C2, C3, Risk A), persistence (C4, Gap 3), marketdata (Cross-Feature 2)
- Root cause: requirements.md QUE-1 says "partitioned internally" with independent drain; ADR 018 says single structure discriminated per-entry; tech-design TD-3 shows a single `Long2ObjectHashMap`; tech-design TD-10 then describes drain as iterate-and-re-add-skipped, which mutates the map mid-`forEach` and clears closing-bound entries during an opening drain.
- Symptoms:
  - `drain(Consumer)` is total-clear yet skipped entries are re-added via `add` during iteration → undefined behaviour with Agrona `forEach`
  - `Long2ObjectHashMap` iteration is hash-order, not insertion-order, violating Rule QUE-2 FIFO guarantee
  - Hash-order also breaks replay determinism (persistence Gap 3): rebuilt queue may iterate in a different order than the original
  - Initial capacity unspecified → potential rehash allocation on hot path
  - "Temporary `ArrayList<OrderEntry>` allocated once per `InstrumentProcessor` (a long-lived field)" is self-contradictory
  - Test design assumes a partition-aware `add`/drain API not present in tech-design
  - Cancel routing TD-9 (queue-first lookup) becomes ambiguous when STAGED-during-PRE_CLOSE routes directly to BOOK
- Recommended action: Replace TD-3/TD-4 with two explicit `Long2ObjectHashMap` instances (`openingBound`, `closingBound`), each paired with a `LongArrayList` for FIFO insertion order. Provide `addOpening`/`addClosing`/`drainOpening`/`drainClosing`. Pre-size both maps via a new `market.matching.auction.pending-queue-capacity` config key. Pre-allocate the drain `Consumer` lambda as a final field on `InstrumentProcessor`. Update requirements.md QUE-1, ADR 018, tech-design TD-3/TD-4/TD-10, test-design, and the F-009 snapshot/replay note to agree.

**[T1-3] MOO/MOC effective price in uncross algorithm not specified — orders may silently not participate**
- Reviewers: auction (Algorithm Analysis, OT-1 risk), pretrade (Risk on price-band check on LOO/LOC), marketdata (none directly)
- Root cause: MOO/MOC carry `price=0` on the wire and in SBE. The pre-existing `MaxVolumeAuctionStrategy` from F-016 sorts bids descending by price; an MOO buy at `price=0` is the worst-priced bid and would never cross any ask at the clearing price, silently violating Rule OT-1.
- Symptoms:
  - F-035 inherits the F-016 uncross algorithm without specifying MOO/MOC effective-price treatment
  - Pre-trade price-band check (F-004 P-3) and absolute-price-bounds check would also reject `price=0` if applied to MOO/MOC
- Recommended action: Document explicitly in F-035 design.md (and update F-016 `MaxVolumeAuctionStrategy` spec) that MOO/MOC use effective price `Long.MAX_VALUE` (buy) / `Long.MIN_VALUE` (sell) for uncross participation while retaining `price=0` on the wire. Add a derivation note that price-band, absolute-price-bounds, and tick-size checks (F-004 P-1/P-3) do not apply to MOO/MOC. Add an explicit AC + unit test asserting MOO buy crosses at clearing price ≥ 0.

**[T1-4] GTC preservation across EOD contradicts F-029**
- Reviewers: consistency (Inconsistency 1), pretrade (well-specified caveat), persistence (well-specified caveat)
- Root cause: F-035 GTC-3 / AC-043 states GTC is preserved unconditionally across `CANCEL_ALL_DAY`; F-029 EOD-3 makes preservation conditional on `market.sessions.gtc-carry-over=true` (default `false`).
- Symptoms:
  - Under the F-029 default, `GtcPersistenceSystemTest` will fail because GTC is cancelled by `CancelAll(Day)`
  - `cancelAllByTimeInForce(DAY)` correctness depends on which feature owns the policy
- Recommended action: Either (a) set `market.sessions.gtc-carry-over=true` as the test fixture default and explicitly note in F-035 GTC-3 / AC-043 the dependency on F-029's flag (F-029 stays authoritative), or (b) flip the F-029 default to `true` via ADR. Document the chosen path in both F-035 and F-029, update test fixture YAML, and ensure the constitution / architecture config schema reflects it.

**[T1-5] Cross-session GTC ownership re-association is conditional and not testable as written**
- Reviewers: auction (C5), fix (B-4), pretrade (C6), persistence (C2, Gap 2)
- Root cause: TD-17 specifies `OrderContextStore.reassociateBySenderCompID` as conditional on whether `SessionRegistry` regenerates `sessionId`; AC-046 mandates observable re-association behaviour. Within a single JVM, `SessionRegistry` reuses `sessionId`, so the re-association code path is never exercised. Across a JVM restart, the cross-session AC is currently only assigned to Topology A (no persistence), and the AuctionPendingQueue ownership for STAGED orders is not covered by the re-association at all.
- Symptoms:
  - AC-046 may silently pass without exercising the code path
  - STAGED MOO/LOO/MOC/LOC `OrderContext` orphaned across JVM restart → cancel fails with "not found" → phantom resting/queued order
  - No system test for STAGED auction-order recovery across process restart
- Recommended action: Make `reassociateBySenderCompID` unconditional (no-op when sessionId stable) so it sits in the live code path. Extend it to scan `AuctionPendingQueue` entries, not only `OrderBook`. Add a Topology B/C port of `GtcPersistenceSystemTest` performing a full process restart. Add a STAGED-recovery system test (`stagedAuctionOrder_survivesProcessRestart_when_inAuctionPendingQueue`). Specify TD-17's call-site relative to `EventLogCatchUpReader.catchUp()`.

**[T1-6] `SessionTradingStateCache.getSubPhase()` accessor not documented**
- Reviewers: architecture (C1, C2), pretrade (implicit in C4)
- Root cause: `PreTradeValidator.validateAuctionPhaseAcceptance` reads sub-phase from `SessionTradingStateCache`, but the java-conventions table defines that cache as `ConcurrentHashMap<Integer, TradingState>` with no sub-phase field, no documented event source, and no documented staleness bound.
- Symptoms:
  - Layer-isolation question: which event from the matching layer feeds the sub-phase into the session cache?
  - Cache staleness window unspecified → STRICT validation may admit/reject incorrectly during the window
  - Defence-in-depth `InstrumentProcessor.route()` rejection path semantics depend on this bound
- Recommended action: Document the event (existing `TRADING_STATUS` propagation or a new `STATE_TRANSITION` push), add the sub-phase field to the cache definition in java-conventions, state the staleness upper bound, and confirm the `InstrumentProcessor.route()` defence-in-depth rejection emits the same `OrdRejReason`/Text as the session-layer rejection.

**[T1-7] F-016 prerequisite gaps block end-to-end testability**
- Reviewers: architecture (C6, C8), consistency (broken-references 4), auction (C2 references PH-3/PH-11 contradiction)
- Root cause: F-016 Rule PH-11 has no rows for MOO/LOO/MOC/LOC; F-016 PH-3 vs PH-11 themselves contradict on cancel acceptance during OPENING/CLOSING_AUCTION; and F-016 Phase 6.1 deferral means no production driver emits `STATE_TRANSITION` with `AuctionSubPhase.UNCROSSING`, on which AC-013–AC-038 depend.
- Symptoms:
  - Cancel-during-auction precedence between F-016 frozen-book and F-035 cancel-freeze unspecified
  - System tests for STAGED, freeze, and uncross paths (AC-013–AC-038) cannot be exercised end-to-end against the production pipeline
- Recommended action: Update F-016 PH-11 with the four new order types and the cancel-precedence rule (freeze gate first, then frozen-book gate, with `CxlRejReason=99` and distinct Text for each per fix C6). Add a "Known prerequisites" section to F-035 design.md / test-design listing the F-016 Phase 6.1 production-driver dependency, with either (a) a planned phase-6.1 prerequisite task or (b) an explicit test-double documented for the integration ACs.

---

## Tier 2 — Resolve Before Feature Complete

**[T2-1] BookChanged emission semantics at drain and at residual expiry**
- Reviewers: marketdata (C1, C2, C5, Gap 1, Gap 2)
- Action: Add to QUE-2 that drain emits one `BookChanged` per inserted order (no coalescing); add to POL-3 that each `ExecType=Expired` removal also emits `BookChanged`. Cross-reference F-006 BookChanged trigger table and F-026 IMD-02.

**[T2-2] FIX field completeness on auction-related ExecutionReports**
- Reviewers: fix (C5, A-3, A-4, B-1, B-2, B-3)
- Action: Specify `OrdStatus=Expired` on every residual-expiry ExecutionReport; specify `CumQty`/`LeavesQty=0` per POL-3; specify `OrdStatus` value for freeze-window `OrderCancelReject`; decide whether to emit `ExecType=Restated` at drain-from-queue-to-book (or document silence); ensure `ExecType=F` is replaced with `ExecType=1`/`2` in the STAGED-MOC sequence diagram.

**[T2-3] Freeze-gate latency hygiene**
- Reviewers: latency (C4)
- Action: Short-circuit `isNewOrderFrozen`/`isCancelFrozen` with an `if (newOrderFreezeNanos != 0L || subPhase == COLLECTING || subPhase == UNCROSSING)` guard before calling `System.nanoTime()`, OR explicitly accept the 20–40 ns vDSO cost in the latency budget.

**[T2-4] Residual-expiry sequencing relative to stop-trigger sweep**
- Reviewers: auction (C4)
- Action: Add an explicit sentence to F-035 design.md: `expireResidualAuctionOrders` runs before `checkTriggers()` at `OPENING_AUCTION→CONTINUOUS` so no triggered stop matches against an about-to-expire residual.

**[T2-5] Residual-expiry traversal mechanism + secondary index**
- Reviewers: latency (C5, Risk B)
- Action: Specify `TreeMap.forEach` traversal; consider a secondary auction-only-orderID index populated at acceptance.

**[T2-6] STAGED routing during PRE_CLOSE — queue vs. direct-to-book**
- Reviewers: persistence (Cross-Feature: STAGED routing during PRE_CLOSE)
- Action: Update POL-2 to state explicitly: when the instrument is already in the eligible pre-phase / COLLECTING sub-phase at submission, the order routes directly to `OrderBook` rather than through the queue; align TD-9 cancel-routing lookup order accordingly.

**[T2-7] EOD crash-mid-drain idempotency for `ExecType=Expired`**
- Reviewers: persistence (C3)
- Action: Specify session-layer idempotency on `(clOrdID, execType, execID)` for residual-expiry events written via `EventLogCatchUpReader`, mirroring F-009 P-19c.

**[T2-8] Defence-in-depth STAGED sequenced-then-rejected commands**
- Reviewers: pretrade (C4), architecture (C2)
- Action: Document explicitly that under STAGED, phase-incompatible submissions are sequenced before being rejected at the matching layer, that the sequencer log will contain such commands, and that the `OrdRejReason`/Text differs from session-layer rejection.

**[T2-9] `OrdType=M + TIF=DAY` decode behaviour contradiction**
- Reviewers: pretrade (C3)
- Action: Decide whether `OrdType=M` with non-OPG TIF maps to a regular market order (legacy backwards-compatible decode) or always rejects; update WIRE-1 / WIRE-2 to be self-consistent.

**[T2-10] FIX TIF=5 vs. TIF=7 for "At The Close"**
- Reviewers: fix (A-2, A-5)
- Action: Either switch wire value to `7` (FIX 4.4 standard `AtTheClose`) or document explicitly that this venue uses `5` (FIX 4.4 `GoodTillCrossing` slot) as a venue-specific convention with rationale, and confirm `7` is rejected.

**[T2-11] STAGED-recovery and partition tests**
- Reviewers: pretrade (Gaps), persistence (C2, Gap 2)
- Action: Add `stagedAuctionOrder_survivesProcessRestart_when_inAuctionPendingQueue` and a `cancel-freeze-millis > new-order-freeze-millis` reverse-asymmetry test; add a tick-size LOO test.

**[T2-12] Open-exposure / risk-check accounting for staged auction orders**
- Reviewers: pretrade (Gaps N-1..N-4)
- Action: Specify whether STAGED MOO/LOO/MOC/LOC count toward N-2 open exposure while resting in the AuctionPendingQueue (recommended: yes, mirroring resting-in-book treatment).

---

## Tier 3 — Documentation Gaps

| # | Area | Reviewer(s) | Gap | Recommended Fix |
|---|------|-------------|-----|-----------------|
| D-1 | TimeInForce enum slot collision risk | auction Gap 3 | No comment confirming wire value 2 (OPG) does not collide with any prior internal IOC encoding | Javadoc note on `TimeInForce` enum |
| D-2 | EOD clearing while uncross in progress | auction Gap 2 | QUE-1 doesn't say queue is never cleared mid-uncross | Add one sentence to QUE-1 |
| D-3 | Cancel-precedence text values | fix C6, auction C2 | Distinguish "Auction freeze in effect" vs. "Book frozen during uncrossing" both under `CxlRejReason=99` | Update tech-design error table |
| D-4 | INTRADAY_AUCTION × AuctionPendingQueue | architecture (Missing flows) | Behaviour of opening-bound staged orders during intraday auction not stated | Add data-flow note: orders survive intact |
| D-5 | Snapshot exclusion of AuctionPendingQueue | persistence C1, C5 | F-009 snapshot doc and ADR-018 do not explicitly state exclusion | Add cross-reference paragraph in F-009 + ADR-018 Consequences |
| D-6 | `ExecType=Expired` event-log path | persistence C5 | Inferred via P-04 but not stated in F-035 | Add to F-035 Recovery Notes |
| D-7 | Freeze-window market-data quiescence | marketdata C3, Gap 3 | Not stated that 35=W / 35=X continue normally | Add one sentence to FRZ-1 / FRZ-3 |
| D-8 | D-08a IEP cross-reference to F-035 out-of-scope | marketdata C4, Gap 4 | No back-reference | Parenthetical in F-006 D-08a |
| D-9 | F-034 wire-value table for MOO/CLO | consistency C3 | F-034 §2.1 / §2.2 list `MOO=5` and `CLO=7`, conflicting with F-035 | Update F-034 to align with F-035 authoritative values |
| D-10 | BOARD.md T-0025 stale parenthetical | consistency C5 | "(auction-tifs-and-order-types — to be created)" still present | Strip parenthetical |
| D-11 | ADR 018 broken `_index.md` reference | consistency Broken Refs 1, Stale Index 1 | `docs/system-design/features/035-auction-tifs-and-order-types/_index.md` does not exist | Create file or fix ADR link |
| D-12 | Tech-design references to nonexistent test files | consistency Broken Refs 2 | Possible broken header references | Verify existence; fix or stub |
| D-13 | Test-topology-matrix reference | consistency Broken Refs 3 | Out of scope but referenced | Confirm or remove |
| D-14 | F-016 Phase 6.1 deferral acknowledgement in F-035 test-design | consistency Broken Refs 4 | Should be acknowledged | Add note to F-035 test-design |
| D-15 | TT-1 allocation-counting JVM portability | latency C6 | `ThreadMXBean.getThreadAllocatedBytes` HotSpot-specific | Augment with structural assertion |
| D-16 | `new-order-freeze-millis` 1-hour cap rationale | pretrade Scope Question | Documented as cap; should be policy-explicit | Add policy note |
| D-17 | Architecture §7 config schema | architecture C4 | Three new keys missing | Append to table |
| D-18 | Pool ownership semantics across the four drain call sites | architecture C7 | Not stated | Add paragraph to tech-design Concurrency Notes |
| D-19 | `AuctionPendingQueue` Javadoc on market-data invisibility | auction Risk 3, marketdata Well-spec | "Correct by construction" but not noted in class Javadoc | Add Javadoc note |
| D-20 | F-016 PH-2 / matchingEnabled-gate cross-check | consistency Inconsistency 5 | Internally consistent within F-035; cross-check during implementation | Verification note in design.md |
| D-21 | `auctionUncrossDeadlineNanos` concurrency contract | architecture (Threading Gap) | Volatile vs. sequenced delivery not stated | One-line statement in tech-design |
| D-22 | Operator note linking phase-change events to F-006 D-12 / D-12a | marketdata Configuration | Deployment-experience improvement | Add cross-reference |

---

## Cross-Cutting Compound Risks

**[CR-1] OrdRejReason inconsistency × test-design alignment**
- Contributing issues: T1-1
- Combined risk: Tests follow requirements (`=8`); production code following tech-design / code sketch will emit `=11` or `=2`. Every coherence and price-presence test will fail at first run, and the failures will look like a code bug rather than a doc mismatch — easy to "fix" by changing tests rather than the underlying ambiguity.
- Assessment: HIGH

**[CR-2] AuctionPendingQueue partition defect × replay determinism × FIFO violation × MOC silent loss**
- Contributing issues: T1-2, also persistence Gap 3, marketdata Cross-Feature 2
- Combined risk: A single unresolved data-structure choice produces (a) undefined-behaviour mid-iteration mutation, (b) hash-order FIFO violation contradicting QUE-2, (c) non-deterministic replay (recovery diverges from live), and (d) silent destruction of closing-bound entries when an opening drain fires while MOC/LOC are queued. Any subset of these could ship and pass smoke tests but fail under production load.
- Assessment: BLOCKING (treated as Tier 1 redesign requirement; collectively this is the single most consequential cluster)

**[CR-3] MOO `price=0` × pre-trade price band × uncross sort order**
- Contributing issues: T1-3, pretrade price-band note
- Combined risk: With price-band checks enabled and the unspecified uncross treatment, MOO/MOC orders can be both pre-rejected by P-3 AND, if accepted, silently excluded from the uncross. The order type appears to work in unit tests against the pure matching layer but fails end-to-end on any venue with price bands enabled.
- Assessment: HIGH

**[CR-4] STAGED defence-in-depth path × OrdRejReason ambiguity × sequencer log content**
- Contributing issues: T1-1, T1-6, T2-8
- Combined risk: Under STRICT, session-layer rejection happens early and the sequencer log stays clean. Under STAGED with cache staleness, the matching-layer defence-in-depth path emits a different `OrdRejReason` and Text than the session-layer path — observable only via FIX trace and sequencer-log inspection. Without resolving T1-1 first, the defence-in-depth rejections will be inconsistent, and consumers cannot reliably distinguish a phase rejection from a freeze rejection.
- Assessment: MEDIUM

---

## Coverage Blind Spots

- **RFQ subsystem (`market-rfq`)**: No reviewer covered RFQ. F-035 introduces no RFQ surface, so this is acceptable for this feature, but worth noting that no reviewer would catch an inadvertent RFQ regression.
- **Audit subsystem (`market-audit`)**: No reviewer explicitly covered the audit-log enrichment path for the new order types. Recommend the persistence-recovery reviewer extend its checklist to include audit emissions for new order types in future features.
- **Admin interface (`market-admin`)**: No reviewer covered admin-side observability (e.g., kill-switch interaction with the freeze gate, halt during STAGED queue holding). Likely fine for v1; flag for a future feature that touches admin.
- **Metrics / Micrometer instrumentation**: No reviewer checked whether new metric names or tags should be emitted for AuctionPendingQueue size, drain duration, freeze rejections, or residual expiries. Recommend either the architecture reviewer or a new observability reviewer cover this in future passes.
- **Topology B / standby-side correctness**: Persistence reviewer touched on warm-standby for GTC but did not exercise the AuctionPendingQueue replay on the standby. Recommend extending `persistence-recovery-validator.md` to explicitly cover standby reconstruction of in-memory-only structures.

---

## Individual Review Summary

| Reviewer | Status | Blocking | Conditions | Notes |
|----------|--------|----------|------------|-------|
| auction | APPROVED WITH CONDITIONS | 0 | 5 | Drain partition + MOO uncross price are the load-bearing items |
| fix | APPROVED WITH CONDITIONS | 0 | 6 | OrdRejReason semantics + TIF=5/7 wire choice |
| pretrade | APPROVED WITH CONDITIONS | 0 | 7 | OrdRejReason, drain partition, STAGED recovery test gap |
| consistency | APPROVED WITH CONDITIONS | 0 | 5 | Authoritative source-of-truth resolution required for OrdRejReason and GTC |
| architecture | APPROVED WITH CONDITIONS | 0 | 8 | SessionTradingStateCache sub-phase plumbing + F-016 prerequisites |
| latency | APPROVED WITH CONDITIONS | 0 | 6 | Drain implementation, lambda capture, queue capacity, nanoTime guard |
| persistence | APPROVED WITH CONDITIONS | 0 | 5 | Snapshot/replay coverage of AuctionPendingQueue, FIFO determinism, cross-restart GTC |
| marketdata | APPROVED WITH CONDITIONS | 0 | 5 | BookChanged emission semantics at drain + residual-expiry, freeze quiescence note |
