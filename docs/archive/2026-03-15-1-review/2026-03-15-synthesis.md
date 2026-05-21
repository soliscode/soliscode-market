# Design Review Synthesis — 2026-03-15

---

## Overall Verdict

**APPROVED WITH CONDITIONS**

The design corpus is production-grade in depth and breadth: the core execution path (FIX session, CLOB matching, pre-trade validation, persistence, market data, RFQ, and HA) is comprehensively specified with no outright correctness blockers in the primary execution path. However, ten issues across persistence, market data, architecture, and consistency domains are serious enough to produce data corruption, election failure, runtime ambiguity, or wrong-module implementation if not resolved before code is written. Additionally, the configuration schema is fragmented across multiple documents with key-name conflicts and mismatched defaults that would cause operator misconfiguration in production. Implementation may not begin until all Tier 1 items are resolved. The Tier 2 items should be cleared in the same documentation pass to prevent implementation ambiguity surfacing mid-sprint.

---

## Overall Review Status by Domain

| Domain | Reviewer File | Status | Blocking Issues | Conditions |
|--------|--------------|--------|-----------------|------------|
| Matching Algorithm | 2026-03-15-matching.md | APPROVED WITH CONDITIONS | 0 | 6 (market order storage key, IOC collar report, FIX 4.4 ExecType=W, cancel/replace LimitPx AC, SMP N-order cancel, FOK/sweep consistency) |
| FIX Protocol | 2026-03-15-fix.md | APPROVED WITH CONDITIONS | 0 | 7 (OrdRejReason conflict, QuoteRejectReason FIX 4.4 verification, OrdStatus=5 disclosure, HandlInst rejection code, TransactTime staleness, gap-fill timeout doc, RejReason naming) |
| RFQ Workflow | 2026-03-15-rfq.md | APPROVED WITH CONDITIONS | 0 | 10 (W-3/Eager-EXPIRED precedence, inbound QuoteRespType=5 rejection spec, state diagram missing arc, COUNTERED per-dealer state, negotiation timer backstop, counter quantity validation, RF-6 scope, window-close race, AUTO_BEST + W-2, TE-7 content) |
| Pre-Trade Validation | 2026-03-15-pretrade.md | APPROVED WITH CONDITIONS | 0 | 11 (stop-order locate/wash-trade bypass, ClOrdID registry durability, ParticipantRegistry deletion, OrdRejReason D-1 contradiction, P-AGG-1 stop price note, HALTED/SUSPENDED distinction, RF-N-4 rationale, MiFID II clock source, RF-5 zero-price guard, BOTH-mode size limits, rejected NOS ClOrdID intent) |
| Low-Latency Design | 2026-03-15-latency.md | APPROVED WITH CONDITIONS | 0 | 8 (stop fan-out latency profile, ArrayDeque pool sizing, queue sizing rationale, SPSC overflow behavior, lock contention budget, ClOrdID map growth bound, FOK traversal bound, CancelAll bound) |
| Persistence and Recovery | 2026-03-15-persistence.md | APPROVED WITH CONDITIONS | 2 blocking (C-02 duplicate sequence assignment; XF-04 session watermark path conflict) | 5 additional conditions |
| Market Data | 2026-03-15-marketdata.md | APPROVED WITH CONDITIONS | 3 blocking (C-1 CancelAll contradiction; C-2 lease key conflict; C-3 RFQ trade print unspecified) | 4 additional conditions |
| Feature Completeness | 2026-03-15-completeness.md | APPROVED WITH CONDITIONS | 0 | 6 (Feature 010 thin ACs, Features 013/015 thin designs, Feature 020 crash recovery AC, Features 023/024 cross-refs, partial reads of 021/027/011/016) |
| Consistency | 2026-03-15-consistency.md | APPROVED WITH CONDITIONS | 5 blocking (B-1 RFQ pool config key/default conflict, B-2 pool exhaustion rejection text, B-3/B-4 wrong module for command log, B-5 InstrumentStateStore 6 vs 10 states) | 17 additional conditions |
| Architecture | 2026-03-15-architecture.md | APPROVED WITH CONDITIONS | 0 | 9 (config key conflicts, store-type default, missing recovery-timeout, market-admin layer violation, stop cascade unbounded, RfqEvent wire mapping, TextCodec+RFQ constraint, NFR gaps) |

---

## Tier 1 — Must Fix Before Implementation

Issues that are BLOCKING or HIGH severity and would cause runtime failures, data corruption, security holes, or significant implementation ambiguity if not resolved. These must be fixed before any implementation work begins.

---

**T1-01 — Sequencer passive standby resumes from SequenceNumberStore, not log tail (duplicate sequence assignment)**

Domain: Persistence

Feature 012 Rule RU-10 states the passive standby "reads `SequenceNumberStore` to determine last assigned sequence number." P-12 and ADR 010 establish the log tail as authoritative. If the store lags the log tail (the normal case after a hard crash), the standby will re-assign sequence numbers already present in the log. The matching layer's idempotency guard will discard re-applied commands, but new commands would collide with existing log entries, corrupting the command log and producing duplicate fills.

Source: persistence review C-02; persistence review XF-03; architecture review §HA assessment.

Recommended fix: Rewrite Feature 012 Rule RU-10: "On lease acquisition, the passive sequencer reads the Chronicle Queue log tail as the authoritative last-assigned sequence number. `SequenceNumberStore` is a consistency sentinel only: if store value > log tail, emit WARN and resume from log tail + 1. Resume assignment from log tail + 1."

---

**T1-02 — Session watermark file path conflict between Feature 009 and Feature 014 (session layer reads stale watermark on restart)**

Domain: Persistence

Feature 009 config table specifies default path `{session-log-dir}/session_event_watermark` for key `market.persistence.session-event-watermark-path`. Feature 014 SL-02 specifies `{market.persistence.session-log-dir}/watermark.dat`. These are different filenames; only one can exist on disk. On a session-layer restart, the code referencing the other filename reads a non-existent or stale file: it either misses fills (watermark too new) or re-delivers fills (watermark too old), causing duplicate `ExecutionReport` delivery or a gap in order state reconstruction.

Source: persistence review XF-04; persistence review CG-02.

Recommended fix: Align both documents to a single canonical path. Adopt `{market.persistence.session-log-dir}/session_event_watermark.dat` in both Feature 009 config table and Feature 014 SL-02. Update `MarketConfigValidator` to assert that the configured path matches the runtime file.

---

**T1-03 — CancelAll BookChanged trigger: internal contradiction in Feature 006 design.md (per-cancel vs. coalesced)**

Domain: Market Data

Feature 006 design.md contains a direct internal contradiction. The "Derivation Notes" table states: "CancelAll coalesces — individual cancels suppress BookChanged; a single BookChanged is emitted per instrument after all cancels complete." The "BookChanged Trigger Conditions" table states: "CancelAll command — Yes (per cancel event) — Each cancelled order triggers its own BookChanged." These two behaviors produce fundamentally different subscriber experiences: the per-cancel path emits O(N) intermediate snapshots at disconnect time; the coalesced path emits 1. Implementors have no single authoritative source.

Source: market data review C-1; market data review Gap 1.

Recommended fix: Correct the Trigger Conditions table row to read: "CancelAll command — Yes (single event per instrument after all cancels) — Individual cancels suppress BookChanged; a single BookChanged is emitted per instrument after all orders for that instrument are cancelled." Feature 008 (Cancel-on-Disconnect) is authoritative and confirms coalescing; cite it as the cross-reference.

---

**T1-04 — Market data HA etcd lease key path inconsistency (HA election never resolves)**

Domain: Market Data / Architecture

The component overview (`docs/system-design/components/market-data/overview.md`) specifies etcd lease key `market/marketdata/lease`. Feature 013 requirements specify `market/market-data/lease` (with a hyphen). These are distinct etcd key paths. At runtime, the primary and standby would campaign against different keys; neither would see the other as a peer, the election would never resolve, and either both or neither would believe they hold the lease. This is a split-brain failure mode.

Source: market data review C-2; completeness review C-6.

Recommended fix: Align both documents to `market/market-data/lease` (consistent with the `market.market-data.*` config namespace convention). Perform a global grep for `market/marketdata/` to catch any other occurrences.

---

**T1-05 — RFQ trade print delivery path from RFQ engine to market data layer unspecified**

Domain: Market Data / RFQ

Feature 011 Rule MD-3 states that RFQ executions emit `RfqTradeEvent` to the market data layer for `LAST_TRADE` updates. Feature 006 design specifies only CLOB `MatchingEvent` fills as the source of `DepthCache.lastPx`/`lastQty`. For any instrument configured with `tradingMode=RFQ`, no CLOB fills ever occur, so `DepthCache.lastPx` and `lastQty` remain permanently zero. All market data subscribers receive incorrect last-trade data for RFQ instruments, and the `LAST_TRADE` field group is entirely wrong.

Source: market data review C-3; market data review Gap 3.

Recommended fix: Extend Feature 006 design to specify: (a) the transport mechanism from the RFQ engine to the market data layer (dedicated SPSC queue, or shared fill queue with a discriminator field); (b) the mapping from `RfqTradeEvent` fields to `DepthCache.lastPx` and `lastQty`; (c) whether `SESSION_STATS.totalVolume` is updated from RFQ fills. Cross-reference this in Feature 011 Rule MD-3.

---

**T1-06 — CommandLogWriter/SequencerLogReplayer placed in wrong module in build-and-test.md (wrong-module implementation risk)**

Domain: Consistency / Architecture

`docs/tech-design/reference/build-and-test.md` §2 states that `CommandLogWriter`, `EventLogWriter`, `SnapshotWriter`, `SnapshotLoader`, `CommandLogReplayer`, and `WatermarkStore` "live inside `market-matching`." This directly contradicts ADR 010, which establishes the sequencer (not the matching layer) as the sole writer of the command log. `java-conventions.md` correctly names these classes `SequencerLogWriter` and `SequencerLogReplayer` and places them in `market-sequencer`. An implementor following `build-and-test.md` as the primary reference would write command-log I/O in `market-matching`, violating ADR 010 and the layer isolation laws.

Source: consistency review B-3; consistency review B-4.

Recommended fix: Replace the relevant paragraph in `build-and-test.md` §2 with: "Command log I/O (`SequencerLogWriter`, `SequencerLogReplayer`) lives in `market-sequencer`. Matching-layer persistence (`EventLogWriter`, `SnapshotWriter`, `SnapshotLoader`, `WatermarkStore`) lives in `market-matching`." Ensure class names match `java-conventions.md` exactly.

---

**T1-07 — InstrumentStateStore documented with 6 states in Feature 004 design.md; domain model and Feature 016 define 10 (undefined behavior for 4 trading states)**

Domain: Consistency / Pre-Trade

`docs/system-design/features/004-pre-trade-checks/design.md` derivation note states: "Six states (CONTINUOUS, PRE_OPEN, HALTED, SUSPENDED, CLOSING_AUCTION, CLOSED) in `InstrumentStateStore`." The authoritative domain model and Feature 016 define ten states, adding OPENING_AUCTION, INTRADAY_AUCTION, PRE_CLOSE, and POST_CLOSE. A `PreTradeValidator` implemented to the Feature 004 derivation note will not handle the four missing states. The behavior is undefined: either all orders are rejected during these phases (over-rejection) or validation is bypassed (under-rejection). Feature 016 has 42 ACs covering these states.

Source: consistency review B-5; pre-trade review (trading mode / instrument state coverage).

Recommended fix: Update the Feature 004 derivation note to reference the full 10-state model from `domain-model.md` and Feature 016. Add a table explicitly mapping each of the 10 states to the pre-trade rules that apply (or do not apply) during that phase.

---

**T1-08 — RFQ processor pool: two config key names with 16x different defaults**

Domain: Consistency / Architecture / RFQ

The config key controlling `RfqProcessorPool` size is `market.rfq.max-concurrent-rfqs` (default 1024) in `architecture.md`, `java-conventions.md` module table, and `components/rfq/overview.md`, but `market.rfq.processor-pool-size` (default 64) in `java-conventions.md` Allocation Appendix and Feature 011 design.md. An implementor reading different documents will inject a different config key or wire the pool to the wrong parameter. At 64 vs 1024, this is a 16x capacity difference; at peak RFQ load the pool exhausts and rejects valid RFQs.

Source: consistency review B-1; architecture review C-03.

Recommended fix: Standardize on `market.rfq.max-concurrent-rfqs` with a single canonical default. Update Feature 011 design.md text and JDBC seed, `java-conventions.md` Allocation Appendix, and all other occurrences to this one key name. Choose and document the default value explicitly (1024 is appropriate for a production system; 64 is appropriate for single-host dev; make the distinction explicit with a topology-qualified default table).

---

**T1-09 — RFQ pool exhaustion rejection text differs across three documents (observable API inconsistency)**

Domain: Consistency / RFQ

When `RfqProcessorPool` is exhausted on a `NEW_RFQ` command, the FIX outbound `Text` field of the `QuoteRequestReject` is: `"RFQ capacity exceeded"` in `rfq/overview.md`, `"RFQ capacity limit reached"` in Feature 011 design.md, and unspecified in `java-conventions.md`. The rejection text is part of the observable client-facing FIX API. Client certification harnesses and OMS parsers that key on this string would fail intermittently depending on which document the implementor followed.

Source: consistency review B-2.

Recommended fix: Pick one canonical string (e.g., `"RFQ capacity exceeded"`), update the other two documents to match, and add an AC to Feature 011 specifying the exact text.

---

**T1-10 — market-admin module transport coupling undocumented: layer isolation law violation or missing ADR**

Domain: Architecture

Architecture.md and the constitution state that `market-sequencer` is the only documented exception to the layer isolation law (domain modules must not depend on `market-transport`). `build-and-test.md` module graph shows `market-admin` depends on `market-api` + `market-transport`, making it a second exception. This exception has no rationale, no ADR, and no acknowledgment in the constitution. An implementor treating `market-transport` as off-limits to admin code (consistent with the stated law) would design the admin module incorrectly; an implementor following `build-and-test.md` silently would violate the constitution's single-exception rule.

Source: architecture review C-06; consistency review C-12.

Recommended fix: Either (a) write a new ADR documenting the `market-admin` transport coupling with explicit rationale (admin module requires direct Chronicle Queue or TCP access for operator commands), or (b) redesign the admin module to interface with `market-transport` only through `market-api` interfaces, eliminating the exception. Update the constitution and architecture.md to reflect whichever path is chosen.

---

**T1-11 — SMP CANCEL_BOTH missing from Feature 006 BookChanged trigger table (stale book depth published)**

Domain: Market Data

The Feature 006 BookChanged trigger table lists `CANCEL_RESTING` as a trigger (resting order removed → BookChanged emitted) but omits `CANCEL_BOTH`. For `CANCEL_BOTH`, the resting order is removed from the book, changing visible depth at that price level. If no BookChanged is emitted, all market data subscribers retain a phantom resting order at the cancelled price level until the next unrelated book event. For thinly traded instruments this phantom can persist indefinitely.

Source: market data review C-4.

Recommended fix: Add to the BookChanged trigger table: "SMP CANCEL_BOTH — Yes — Resting order removal triggers BookChanged as a regular cancel would; CANCEL_AGGRESSIVE correctly omits a BookChanged because the book is unchanged."

---

**T1-12 — metrics config key name and unit conflict across architecture.md and Feature 010**

Domain: Architecture / Consistency

`architecture.md` §5.9 documents two metrics config keys with names and semantics that conflict with Feature 010's config table: (1) `market.metrics.reporting-interval-seconds` (architecture) vs `market.metrics.reporting-interval-ms` (Feature 010) — same concept, different unit, different key name; (2) `market.metrics.latency-window-size` described as "seconds" (architecture) vs "sample count" (Feature 010) — mutually exclusive semantics. A developer reading one document and an operator reading the other would configure different keys, leaving one unrecognized and the other at its hardcoded default.

Source: architecture review C-01; architecture review C-02.

Recommended fix: Produce a single canonical config reference (flat YAML schema or authoritative table in `build-and-test.md`). Resolve to: `market.metrics.reporting-interval-ms` (milliseconds, consistent with Spring Boot convention); `market.metrics.latency-window-size` as "sample count" (integer). Update architecture.md §5.9 to match. Add a config validation test.

---

**T1-13 — reference-price store-type default: `NONE` in architecture.md vs `FILE` in Feature 009 (mandatory feature silently disabled)**

Domain: Architecture / Persistence

Architecture.md §5.3 sets `market.session.reference-price.store-type` default to `NONE`. Feature 009 config table sets it to `FILE`. ADR 012 requires the reference price store to be active in all topologies including Topology A. `NONE` disables it entirely. An operator (or CI environment) running with architecture.md as the config reference would start the system with reference price persistence silently disabled, causing all stop-price validation and collar reference price lookups to operate without a cold-start fallback value.

Source: architecture review C-04; persistence review XF-01.

Recommended fix: Change architecture.md §5.3 to default `FILE`. Add a `MarketConfigValidator` startup check that rejects `store-type=NONE` unless an explicit `reference-price.disabled=true` operator override is set, with a prominent WARN log explaining the consequence.

---

## Tier 2 — Should Fix Before Implementation

Important gaps that are medium-to-high severity: documentation gaps that would cause implementation ambiguity, missing cross-references, thin acceptance criteria coverage, config key inconsistencies that would cause wrong behavior if not resolved.

---

**T2-01 — Held market order storage key encoding: market orders at price=0 sort worst in SortedLongKeyMap**

Domain: Matching

Feature 001 Rule R8 states held market orders are "treated as if priced better than any limit," but no document specifies how they are stored. The bid-side key is `Long.MAX_VALUE - price`; for price=0 (market), key = `Long.MAX_VALUE`, which sorts last in ascending order — the worst bid, not the best. The likely correct design uses a separate pre-allocated FIFO `ArrayDeque` per side.

Source: matching review Gap 1; matching review Condition 5.

Recommended fix: Add to Feature 001 design.md under "Implementation Approach": "Held market orders are not stored in the `SortedLongKeyMap`. Each side maintains a separate pre-allocated `ArrayDeque<OrderEntry>` (`heldBuyMarketOrders`, `heldSellMarketOrders`) that is drained before the bid/ask maps during matching."

---

**T2-02 — Market-vs-market fill price: no explicit rule preventing two unpriced orders from matching**

Domain: Matching

Feature 001 Rule R3 states fill price = resting order's limit price. If an aggressive market order encounters a held resting market order, neither has a limit price. The behavior is undefined; Rule R3 cannot be applied. The likely intended behavior (no fill; both rest until a limit order provides the price) is not stated anywhere.

Source: matching review Contradiction C1; matching review Gap 4.

Recommended fix: Add to Feature 001 Rule R8 edge cases: "An aggressive market order that encounters a held resting market order on the opposite side cannot determine a fill price. Market-vs-market fills are deferred; the engine never matches two unpriced orders against each other."

---

**T2-03 — FOK dry-run collar reference price may diverge from live-sweep collar reference**

Domain: Matching

Rule R9 states the collar is evaluated per fill during a live sweep. Rule FOK-6 states the dry-run applies the collar filter. If `reference=LAST_TRADE`, fills during the live sweep update `LastTradePriceCache`, potentially shifting the collar band. The dry-run used a static reference; the live sweep may reject a fill the dry-run accepted, making the FOK guarantee (dry-run predicts live sweep exactly) incorrect.

Source: matching review Contradiction C2.

Recommended fix: Add to Rule FOK-4 and edge cases: "The collar reference price is captured once at the start of the FOK dry-run and held fixed for both the dry-run and the entire live sweep. The reference price is not re-evaluated per fill during a FOK live sweep."

---

**T2-04 — Cascade execution report ordering: original sweep fills vs. cascade trigger reports not explicitly ordered**

Domain: Matching

The cascade ordering is defined for within-cascade sequence (New(A)→Fills(A)→New(B)→Fills(B)) but the relationship between the original sweep's remaining fill reports and the first cascade trigger reports is not stated explicitly. The design.md intent (`checkTriggers` runs after the full sweep) implies correct ordering, but it is not stated as a guarantee.

Source: matching review Contradiction C3.

Recommended fix: Add to Feature 007 design.md: "The trigger `ExecType=New` and fill reports for all cascade stops are always emitted after all fill reports from the original aggressive sweep."

---

**T2-05 — OrdRejReason for HandlInst violation: Feature 005 uses 0, api-contracts.md uses 11**

Domain: FIX Protocol

Feature 005 Rule F-01 specifies `OrdRejReason=0` for an invalid `HandlInst`. `api-contracts.md` specifies `OrdRejReason=11 (UnsupportedOrderCharacteristic)`. These are different rejection codes. A client's OMS or compliance system keyed on the rejection code would see inconsistent behavior depending on which code path is actually implemented.

Source: FIX review Condition C-5; FIX review Gap 1.

Recommended fix: Reconcile to `OrdRejReason=11 (UnsupportedOrderCharacteristic)` in both documents. This is the semantically correct FIX 4.4 value.

---

**T2-06 — OrdRejReason for D-1 duplicate ClOrdID: two tables within pre-trade requirements contradict each other**

Domain: Pre-Trade Validation

Rule D-1 text and the primary mapping table both specify `OrdRejReason=6 (Duplicate Order)`. A secondary reference table in the same requirements.md shows `OrdRejReason=0` for D-1. This is an internal document contradiction; the implemented value will vary by which table an engineer happens to consult.

Source: pre-trade review C-4.

Recommended fix: Remove or correct the secondary table to `OrdRejReason=6`. Add a consolidation note pointing to the primary mapping table as authoritative.

---

**T2-07 — TransactTime staleness validation has no documented threshold or rejection code**

Domain: FIX Protocol

`api-contracts.md` states `TransactTime` "validated for staleness" but specifies no threshold (e.g., ±2 minutes) and no rejection code. Implementors have no basis for choosing a threshold, and different implementations may choose values that differ by orders of magnitude. MiFID II RTS 25 implies tight bounds for algorithmic trading.

Source: FIX review Condition C-6.

Recommended fix: Add to `api-contracts.md`: the staleness threshold (e.g., `|TransactTime - serverTime| > market.session.transact-time-tolerance-ms`), the default tolerance value, and the `OrdRejReason` code on rejection (suggest `OrdRejReason=99` with `Text="TransactTime outside tolerance"`).

---

**T2-08 — W-3 + Eager EXPIRED precedence unresolved**

Domain: RFQ

The W-3 rule states the window remains open until the requester acts. The "Eager EXPIRED" rule fires when all dealers reach a terminal state before the requester acts. These two rules are in tension with no explicit precedence statement. An implementor reading W-3 first might hold the session open indefinitely; reading Eager EXPIRED first might close it prematurely.

Source: RFQ review Condition C-1; RFQ review Gap 1.

Recommended fix: Add to Feature 011 W-3: "The Eager EXPIRED rule applies in all window strategies, including W-3. If all dealers reach a terminal per-dealer state before the requester acts, the RFQ immediately transitions to `EXPIRED` regardless of the W-3 window being open."

---

**T2-09 — COUNTERED per-dealer state not defined: dealer state during a counter round is unspecified**

Domain: RFQ

During NEGOTIATING, the system counters a specific dealer. No per-dealer state represents "targeted by a counter, awaiting dealer response." The FIX reference defines `COUNTERED`. Without this state, implementors must infer the dealer's state during the counter round, creating inconsistency in per-dealer state transitions, timeout handling, and CoD behavior during negotiation.

Source: RFQ review Condition C-4; RFQ review per-dealer state machine table.

Recommended fix: Add `COUNTERED` to the per-dealer states table in Feature 011 domain model: "Dealer has received a counter from the requester; transitions to `ACTIVE_TRADEABLE` on reply, or to the appropriate terminal state on RFQ expiry, cancellation, or dealer CoD."

---

**T2-10 — NEGOTIATING → QUOTES_PRESENTED arc missing from the canonical RfqSession stateDiagram**

Domain: RFQ

The transition `NEGOTIATING → QUOTES_PRESENTED` when a dealer responds to a counter is fully specified in the NEG rule and confirmed by AC-RFQ-43, but the canonical stateDiagram in `domain-model.md` omits this arc. The state diagram is the authoritative reference for state machine implementation; an implementor consulting only the diagram would not implement this transition.

Source: RFQ review Condition C-3; RFQ review state machine table.

Recommended fix: Add arc to `domain-model.md` stateDiagram: `NEGOTIATING --> QUOTES_PRESENTED : dealer updates quote`.

---

**T2-11 — RF-6 RFQ open-reference check: scope is OPEN only; Q-S-1 accepts Quotes in OPEN or NEGOTIATING**

Domain: RFQ / Pre-Trade

RF-6 checks the `ActiveRfqSet` for `OPEN` state only. Q-S-1 in the engine accepts dealer Quotes in both `OPEN` and `NEGOTIATING`. If `ActiveRfqSet` only tracks `OPEN`-state RFQs, dealer Quotes arriving while the session is in `NEGOTIATING` could fail RF-6, causing legitimate counter-response quotes to be rejected at the pre-trade layer.

Source: RFQ review Condition C-7; RFQ review Gap 7.

Recommended fix: Clarify RF-6: "An RFQ is considered open for quoting when its session state is `OPEN` or `NEGOTIATING`. The `ActiveRfqSet` tracks both states."

---

**T2-12 — Stop-triggered orders bypass SS-1 (locate) and WT-1 (wash-trade): missing from Known Limitations table**

Domain: Pre-Trade Validation

The Known Limitations table correctly notes that N-3, N-4, SS-2, A-1, and N-1 do not re-apply at trigger time. Two additional obligations are not listed: SS-1 (short-sell locate — a stop-sell-short can trigger after the locate has expired) and WT-1 (firm-level wash trade — a resting stop may trigger against a same-firm order entered after stop submission). These are real regulatory and risk gaps with real-world consequences (Reg SHO delivery failure; missed wash-trade detection).

Source: pre-trade review C-1.

Recommended fix: Add both to the Known Limitations table. For SS-1: "Operators must cancel stop-sell-short orders when a locate is revoked." For WT-1: "Mitigation: configure `self-match-prevention-key=FIRM` in the matching layer."

---

**T2-13 — ClOrdID registry durability after session-layer restart not specified**

Domain: Pre-Trade Validation

Rule D-1 states the registry persists across reconnects. If the session process crashes in Topology B/C and restarts, `OrderContextStore` may be empty. A client reconnecting without `ResetSeqNumFlag=Y` could reuse a ClOrdID that was accepted in the previous session lifetime without triggering D-1 duplicate detection.

Source: pre-trade review C-2.

Recommended fix: Add an explicit statement to Feature 004: either "D-1 is backed by the `OrderContextStore` which is rebuilt from the session event log on restart (durable)" or "D-1 deduplication is session-process-lifetime only; a crash and restart without `ResetSeqNumFlag=Y` clears the registry — declared v1 limitation."

---

**T2-14 — Stop cascade work is unbounded per matching thread cycle: no documented depth limit or termination proof**

Domain: Architecture / Latency

Architecture.md §3.4 documents that `StopList.checkTriggers()` is called after each fill, and triggered stops are re-submitted as synthetic commands on the same matching thread. No document states the maximum cascade depth per drain cycle, nor provides the termination proof by price monotonicity. This is an accepted limitation in v1 per the latency review, but the worst-case latency profile (N stops sharing a trigger price, or a cascade chain) has no documented bound. Feature 007 mentions a `stop-cascade-depth-limit` config key (default 8) but this governs chain depth, not fan-out.

Source: architecture review C-07; latency review UW-1.

Recommended fix: Add to both architecture.md §3.4 and Feature 007 design.md: (a) a `## Worst-Case Latency Profile` section covering fan-out N at a single trigger price, expected matching-thread latency for N=50 and N=500, and the interaction between fan-out and cascade depth; (b) the termination proof or a termination-by-config statement; (c) the `stop-trigger-fan-out-limit` planned config key for v2.

---

**T2-15 — market-admin missing from CLAUDE.md module table and components/_index.md**

Domain: Consistency

`CLAUDE.md` module table and `components/_index.md` both omit `market-admin`. The module exists in `build-and-test.md` with a defined dependency graph and responsibility. New contributors reading CLAUDE.md first (as instructed) would be unaware of this module.

Source: consistency review C-12; architecture review C-06.

Recommended fix: Add `market-admin` to the CLAUDE.md module table with its responsibility ("Admin API: operator commands, kill-switch, config reload, health endpoints") and its dependency on `market-api` + `market-transport` (pending T1-10 ADR decision). Update `components/_index.md` similarly.

---

**T2-16 — Broken relative paths in three tech-design reference files (`../../design/system/` does not exist)**

Domain: Consistency

`java-conventions.md`, `build-and-test.md`, and `framework-patterns.md` all contain relative links using the prefix `../../design/system/`, which resolves to `docs/design/system/` — a directory that does not exist. The correct prefix from `docs/tech-design/reference/` is `../../system-design/system/`. All three links are dead; engineers following them encounter 404s.

Source: consistency review C-13; consistency review Broken References list.

Recommended fix: Replace `../../design/system/` with `../../system-design/system/` in all three files. Run a global search for `../../design/` to catch any other stale references.

---

**T2-17 — MatchingCommand SBE schema in framework-patterns.md missing `displayQuantity` field (64-byte encoding instead of 72)**

Domain: Consistency

The `MatchingCommand` SBE schema example in `framework-patterns.md` lists fields `templateId` through `minQuantity` but omits `displayQuantity` (iceberg display clip size, 8 bytes, id 13). `api-contracts.md` includes it in the canonical field table. The schema example produces a 64-byte message. Iceberg orders encoded with this schema are missing the `displayQuantity` field entirely; the matching engine would treat all iceberg orders as having `displayQuantity=0`.

Source: consistency review C-14.

Recommended fix: Add `displayQuantity` (blockLength field id 13, uint64, 8 bytes) to the schema example in `framework-patterns.md`. Verify total blockLength = 72 bytes as stated in `api-contracts.md`.

---

**T2-18 — RfqEvent domain-model-to-wire-type mapping table absent (7 domain types, 6 wire types)**

Domain: Architecture / RFQ

The domain model defines 7 `RfqEvent` types including `QUOTE_REJECTED` as a distinct type. `api-contracts.md` defines 6 `RfqEvent` templateId values, merging `QUOTE_REJECTED` into `QuoteStatusUpdate` via the `status` field. The consolidation is sound in principle but there is no explicit mapping table analogous to the ExecType FIX ↔ SBE table. An implementor encoding `RfqEvent` types has no authoritative reference for the `QUOTE_REJECTED` mapping.

Source: architecture review C-08.

Recommended fix: Add an `RfqEvent Domain-Model-to-Wire-Type Mapping` table to `api-contracts.md`, following the format of the ExecType table. For each domain event type, specify the wire templateId, the discriminating field value, and any notes.

---

**T2-19 — TextCodec + RFQ enabled simultaneously: undocumented invalid combination**

Domain: Architecture

TextCodec is specified to support only `MatchingCommand`, `MatchingEvent`, `BookChanged`, and `PriceReference`. RFQ commands use `RfqCommand` and `RfqEvent` types. The behavior when `market.codec.type=TEXT` and `market.rfq.enabled=true` are set simultaneously is undocumented. The combination would likely produce a `ClassCastException` or silent RFQ drop at runtime.

Source: architecture review C-09.

Recommended fix: Add a startup validation constraint: "If `market.codec.type=TEXT` and `market.rfq.enabled=true`, `MarketConfigValidator` must reject the configuration at startup with message: `TEXT codec does not support RFQ; set market.codec.type=SBE or disable market.rfq.enabled`." Document the constraint in Features 005 and 011.

---

**T2-20 — Feature 013 (Market Data HA) and Feature 015 (Audit HA) have thin design files: no sequence diagrams, no config defaults**

Domain: Completeness

Feature 013 has no sequence diagram for standby promotion, no config defaults table, and the Topology C unplanned-failover edge case has no AC. Feature 015 has a minimal design.md with no config table, and the rolling-update catch-up (AU-06) has no AC verifying no duplication on restart. Both features are dependencies for production HA operation.

Source: completeness review C-2.

Recommended fix: Before Feature 013 implementation: add a promotion sequence diagram, a config defaults table, and AC-13-XX covering standby picks up SPSC feed mid-stream without duplicating or dropping a `BookChanged`. Before Feature 015 implementation: add a config table and AC-15-XX verifying catch-up duration bound and no duplication after rolling restart.

---

**T2-21 — Feature 020 (Kill Switch) crash recovery behavior: in-memory registry, no AC for post-crash block state**

Domain: Completeness

`KillSwitchRegistry` is explicitly in-memory. No AC covers what happens to active blocks after a session-layer crash and restart. Operators may assume blocks survive a restart (persistent kill switch); implementors may assume they do not. The operational risk: a kill switch applied during a market incident is silently cleared on restart, and the blocked session reconnects.

Source: completeness review C-3.

Recommended fix: Add AC-KS-XX: "If the session layer restarts without `ResetSeqNumFlag=Y`, active kill-switch blocks are [not present / re-applied from durable store — decision required]. Document the chosen behavior and the operator workflow for re-applying blocks post-crash."

---

**T2-22 — Instrument trading-state check missing from RFQ validation sequence (HALTED instrument accepts QuoteRequest)**

Domain: Pre-Trade Validation

Rule 1 (29-step sequence) checks instrument trading state (step 3) for NOS/cancel/replace only. A `QuoteRequest` on a `HALTED` or `SUSPENDED` instrument would pass RF-1 (mode check) without hitting I-1 (instrument state). The RFQ workflow would open and invite dealers on a halted instrument.

Source: pre-trade review IR-6.

Recommended fix: Add an instrument-state check to the RFQ validation sequence between RF-1 and RF-2: "If instrument state is HALTED or SUSPENDED, reject `QuoteRequest` with `QuoteRequestReject`, `QuoteRequestRejectReason=99`, `Text='Instrument not available for trading'`."

---

**T2-23 — Session catch-up start ordering relative to matching layer RECOVERED signal not specified**

Domain: Persistence

Feature 014 SL-04 gates Logon on catch-up completion but does not specify whether catch-up begins before or after the matching layer emits its RECOVERED signal. The initial value of `lastProcessedEventSeqNo` depends on which events are in the log at catch-up start time. If catch-up starts before the matching layer has replayed its snapshot and command log, the session layer's `lastProcessedEventSeqNo` may not reflect fills produced during recovery replay.

Source: persistence review C-05; persistence review GAP-04.

Recommended fix: Add to SL-03 or Feature 014 design: "Session-layer catch-up begins only after the matching layer has emitted the RECOVERED signal. The RECOVERED signal guarantees the event log contains all fills up to the last applied command sequence number."

---

**T2-24 — Audit consumer watermark guard for event log segment deletion is informal prose, not a named rule**

Domain: Persistence

The design prose states that an event log segment is eligible for deletion only after the audit consumer watermark has advanced past it, but this is not captured as a named rule. If the audit layer is offline for more than `audit-log-retention-days`, age-based deletion could permanently erase unread audit data — a regulatory record-keeping failure.

Source: persistence review C-03.

Recommended fix: Elevate to a named rule P-07a: "No event log segment is deleted before both (a) its age exceeds `audit-log-retention-days` AND (b) the audit consumer watermark has advanced past it. If the audit consumer is offline and the age threshold is reached, emit WARN and do not delete; emit FATAL after [configurable] additional hours."

---

**T2-25 — SequenceNumberStore file format and write atomicity not specified**

Domain: Persistence

The session watermark file is precisely specified (8-byte big-endian `long`, `FileChannel.force(true)`). The `SequenceNumberStore` has no equivalent specification. Without knowing the file format and write atomicity mechanism, two different implementations of the sequencer could write incompatible formats, making standby promotion from one code version to another fail.

Source: persistence review GAP-07; persistence review CG-03.

Recommended fix: Add to Feature 009 or Feature 012: "`SequenceNumberStore` format: single 8-byte big-endian `long` (last assigned sequence number); written via `FileChannel.force(true)` after each update. Config key `market.persistence.sequence-number-store-path`, default `{command-log-dir}/seqno.dat`."

---

**T2-26 — Event log access mechanism for Topology C not specified**

Domain: Persistence

In Topology C, the session layer runs on a different host from the matching layer. Feature 009 and Feature 014 both reference reading the matching layer's event log, but the mechanism for cross-host access (NFS mount, TCP endpoint, Aeron stream) is not described. This is a real implementation gap for Topology C: the session layer cannot access a local file on the matching host.

Source: persistence review GAP-05.

Recommended fix: Add to the Topology C section of architecture.md or Feature 014: specify the cross-host event log access mechanism (e.g., a dedicated `EventLogRelayServer` that serves the event log over an Aeron MDC subscription) with its transport parameters and failure behavior.

---

## Tier 3 — Polish (Before Feature Complete)

Low-severity issues: stale index files, broken links, minor naming inconsistencies, missing rationale notes.

---

**T3-01 — features/_index.md AC counts stale for features 001, 004, 006, 007, 009**

Source: consistency review C-2, C-3, C-4, C-5, C-6.
Fix: Update `features/_index.md` rows: Feature 001 → 27 ACs; Feature 004 → 29 steps, 139 ACs; Feature 006 → D-01..D-20; Feature 007 → F-08..F-15; Feature 009 → P-01..P-17.

---

**T3-02 — features/_index.md missing AC counts for features 005, 006, 007, 008, 009, 010**

Source: consistency review C-7.
Fix: Add AC counts to parent index rows: 005→20, 006→53, 007→19, 008→10, 009→26 (verify against actual rules P-01..P-17), 010→9.

---

**T3-03 — 003/_index.md says FOK Rules 1–5 and AC-FOK-01..14; actual is Rules 1–8 and AC-FOK-01..15**

Source: consistency review C-8.
Fix: Update `003-ioc-fok-orders/_index.md` to FOK Rules 1–8 and total 25 ACs.

---

**T3-04 — 005/_index.md omits Rule S-05 (Sequence Number Reset and ClOrdID Registry)**

Source: consistency review C-9.
Fix: Update to "S-01..S-05."

---

**T3-05 — system/_index.md: architecture.md topology requirements and diagram counts are stale**

Source: consistency review C-10, C-11.
Fix: Update to T-01..T-15; update diagram count to 17.

---

**T3-06 — 004/_index.md derivation count: says 18 rows; actual is 17**

Source: consistency review C-16.
Fix: Correct to 17.

---

**T3-07 — tech-design/_index.md does not index top-level files (concurrency.md, serialization.md, etc.)**

Source: consistency review C-17.
Fix: Add entries for `concurrency.md`, `serialization.md`, `interface-catalog.md`, `traceability.md`, and per-module `.md` files present at the `docs/tech-design/` top level.

---

**T3-08 — sequencer component missing _index.md (navigation inconsistency)**

Source: consistency review Broken References item 4.
Fix: Add `docs/system-design/components/sequencer/_index.md` following the same format as other component index files.

---

**T3-09 — CLAUDE.md main class and run command stale**

Source: consistency review C-1.
Fix: Update CLAUDE.md `mvn exec:java` command from `com.soliscode.Main` to `com.soliscode.MarketApplication`.

---

**T3-10 — Feature 002 design.md cites "FIX Protocol 4.2 conventions" as derivation source**

Source: consistency review C-15.
Fix: Change to "FIX Protocol 4.4 conventions"; add note that the ExecType numeric change from 4.2 to 4.4 is documented in api-contracts.md.

---

**T3-11 — FIX review: OrdRejReason naming inconsistency: "BrokerExchangeOption" vs. "BrokerCredit" for value 0**

Source: FIX review Condition C-3.
Fix: Standardize to "BrokerCredit" (standard FIX 4.4 name) in all occurrences.

---

**T3-12 — FIX review: QuoteRejectReason (tag 300) values 5, 6, 9 not confirmed against FIX 4.4 standard**

Source: FIX review Condition C-4.
Fix: Verify values 5, 6, 9 against the FIX 4.4 specification. Document any that are non-standard as venue extensions.

---

**T3-13 — FIX review: ResendRequest gap-fill timeout relies on QuickFIX/J default; effective value not documented**

Source: FIX review Condition C-7.
Fix: Add an operator-reference note in Feature 005 or api-contracts.md §3 stating the effective QFJ default gap-fill timeout value.

---

**T3-14 — Stop trigger ExecType=New report field values (leavesQty, cumQty) not stated**

Source: matching review Gap 7.
Fix: Add to Feature 007 design.md Execution Report Sequencing table: "`leavesQty = originalQty`, `cumQty = 0` on the trigger ExecType=New report."

---

**T3-15 — FIX 4.4 ExecType=W absence should be documented explicitly in Feature 007 or api-contracts.md**

Source: matching review Condition 3.
Fix: Add a note: "FIX 4.4 sessions do not support ExecType=W (Triggered); the OrdType field change from Stop/StopLimit to Market/Limit in the second ExecType=New report is the protocol-compliant trigger signal."

---

**T3-16 — Missing AC: cancel/replace LimitPx-only change on stop-limit order resets entryNanos**

Source: matching review Condition 4.
Fix: Add AC-ST-20: "Cancel/replace of resting stop-limit order changing only LimitPx (no StopPx, no quantity change) resets entryNanos in both priority modes."

---

**T3-17 — RFQ TE-7 COVER outbound QuoteStatusReport field content not specified**

Source: RFQ review Condition C-10.
Fix: Add to TE-7: "The `QuoteStatusReport` sent to covered dealer echoes `QuoteReqID` and `QuoteID`; `QuoteStatus=16 (Active)`; `Text='Cover'`. No price or quantity fields included."

---

**T3-18 — Pre-trade: HALTED vs. SUSPENDED operational distinction not documented in pre-trade spec**

Source: pre-trade review C-6.
Fix: Add a note under Rule I-1 explaining the operational distinction and clarifying that kill switch (A-1) operates at session/firm level while SUSPENDED is operator-driven at instrument level.

---

**T3-19 — Pre-trade IR-4: stale persisted reference prices on corporate actions not addressed**

Source: pre-trade review IR-4.
Fix: Add an operator requirement note: "Clear `ReferencePriceStore` on corporate actions that materially change instrument price (e.g., stock split, rights issue) to avoid false rejection/acceptance on stop-price validation."

---

**T3-20 — Market data: IOC trigger table description misleading ("final cancel" implied even when no residual)**

Source: market data review C-5.
Fix: Clarify to "each fill triggers BookChanged; the residual cancel (if any) triggers a further BookChanged."

---

**T3-21 — Market data: pool exhaustion → stale snapshot not documented as accepted trade-off**

Source: market data review C-6.
Fix: Add to the pool exhaustion Edge Cases section: "A subscriber who re-subscribes during a pool exhaustion window receives a stale snapshot; lost book changes are not indicated. This is an accepted trade-off against blocking the matching thread."

---

**T3-22 — Latency: queue sizing rationale absent for MpscArrayQueue, SpscArrayQueue, and BookChanged pool**

Source: latency review C-5/C-6.
Fix: Add a `## Queue Sizing Rationale` section to `build-and-test.md` documenting the formula for each queue capacity (burst estimate, session count multiplier, pool size relationship).

---

**T3-23 — Latency: SPSC outbound overflow behavior (drop + increment; no block/spin) not explicitly stated**

Source: latency review R-6.
Fix: Add to architecture.md §4.1 or `java-conventions.md`: "If `SpscArrayQueue.offer()` returns false, the matching thread drops the event, increments the `matchingOutboundDrops` counter, and continues. The matching thread does not spin, yield, or block."

---

**T3-24 — Features 023 (Iceberg) and 024 (MinQty) missing inter-feature cross-references**

Source: completeness review C-4.
Fix: Feature 023 should declare its dependency on Feature 006 for `displayQty` market data publication. Feature 024 should declare its dependency on Feature 016 for the auction uncrossing bypass. Add cross-references to both designs and optionally add cross-feature ACs.

---

**T3-25 — Persistence: event log retention minimum floor not validated (audit log deletion before session catch-up possible)**

Source: persistence review CG-01.
Fix: Add startup validation: `audit-log-retention-days` must be >= 2. Document why: event log segments needed by a restarting session layer must remain available.

---

## Cross-Cutting Themes

Issues that appeared in multiple domain reviews and should be addressed together.

---

### Theme A — Configuration Key Fragmentation

Multiple domains flagged config keys that are named inconsistently or have mismatched defaults across documents. These collectively mean that a system configured from any single document will have misconfigured keys from the other documents.

Findings: T1-08 (RFQ pool key name/default, architecture C-03, consistency B-1), T1-12 (metrics interval key name and unit, architecture C-01/C-02), T1-13 (reference-price store-type default, architecture C-04, persistence XF-01), T2-05 (OrdRejReason HandlInst, FIX C-5), T2-06 (OrdRejReason D-1, pre-trade C-4), T2-07 (TransactTime threshold absent, FIX C-6), latency C-3 (ArrayDeque pool size not stated), persistence CG-03 (SequenceNumberStore path not defined).

Combined recommendation: Conduct a single config key audit pass. Produce one canonical config reference as a flat YAML schema or authoritative table in `build-and-test.md`, with one entry per key covering: canonical name, unit, default value (with topology-qualified defaults where they differ), and the owning feature document. All feature documents should reference this table rather than maintaining their own copies. Address T1-08, T1-12, T1-13, T2-07, T2-25, and persistence CG-03 in a single pass.

---

### Theme B — Stop Order Unbounded Work

The stop order cascade and fan-out produce unbounded work on the matching thread under adversarial or misconfigured conditions. This theme appears across three reviewers.

Findings: T2-14 (stop cascade depth not documented, architecture C-07, latency UW-1), matching review Gap 1 (held market order storage), matching review Contradiction C2 (FOK dry-run collar divergence after cascade fills), latency UW-2 (FOK dry-run traversal bound not stated), latency UW-3 (CancelAll O(M) work bound not stated).

Combined recommendation: Add a `## Worst-Case Latency Profile` section to Feature 007 design.md covering: (a) fan-out N at a single trigger price for N=50 and N=500; (b) cascade depth interaction (a fan-out of N stops at depth 1 each triggering further cascades — this interaction is currently unaddressed); (c) `stop-trigger-fan-out-limit` as a planned v2 config key. Add the held market order storage key fix (T2-01) and FOK dry-run collar reference capture (T2-03) to the same documentation pass. State the CancelAll O(M) bound in Feature 008 design.

---

### Theme C — Market Data Correctness Gaps

Three findings across the market data reviewer would produce incorrect or inconsistent data published to subscribers. These must be fixed together as they all concern the `BookChanged` trigger model and the `DepthCache` update pipeline.

Findings: T1-03 (CancelAll BookChanged contradiction), T1-05 (RFQ trade print delivery unspecified), T1-11 (SMP CANCEL_BOTH missing from trigger table), market data C-5 (IOC trigger table wording → T3-20).

Combined recommendation: Conduct a single pass over the Feature 006 BookChanged Trigger Conditions table to resolve T1-03 and T1-11 simultaneously. In the same pass, extend the DepthCache update section to cover the RFQ trade print path (T1-05), and fix the IOC trigger description (T3-20). This ensures the trigger table is internally consistent and complete as a single authoritative reference.

---

### Theme D — Persistence Recovery Correctness

Two findings would produce duplicate sequence assignments or missed fills on recovery. They share the common root cause of under-specified authority for recovery starting positions.

Findings: T1-01 (sequencer passive standby reads store, not log tail), T1-02 (session watermark path conflict), T2-23 (session catch-up start ordering relative to RECOVERED signal), T2-25 (SequenceNumberStore file format not specified), persistence XF-02 (architecture diagram shows store-only recovery path).

Combined recommendation: Fix T1-01 and T1-02 as highest priority (these cause data corruption). Then fix T2-23 and T2-25 in the same persistence documentation pass. Also update the architecture §3.7 crash recovery diagram (persistence XF-02) to show: log tail first, store as consistency sentinel, WARN if store > log tail.

---

### Theme E — Layer Isolation Compliance

Two findings threaten the compile-time module boundary that is a core design law.

Findings: T1-06 (CommandLogWriter in wrong module per build-and-test.md), T1-10 (market-admin transport coupling undocumented), T2-15 (market-admin missing from CLAUDE.md and component index).

Combined recommendation: Resolve T1-10 first (ADR decision on market-admin coupling). Once the architecture decision is made, update T1-06 (build-and-test.md module responsibilities) and T2-15 (CLAUDE.md and component index) together to reflect the authoritative module graph.

---

### Theme F — RFQ State Machine Completeness

Three findings in the RFQ reviewer together leave the NEGOTIATING sub-state machine incomplete for both session-level and per-dealer level.

Findings: T2-08 (W-3 + Eager EXPIRED precedence), T2-09 (COUNTERED per-dealer state missing), T2-10 (NEGOTIATING → QUOTES_PRESENTED arc missing from stateDiagram), T2-11 (RF-6 scope vs. Q-S-1 in NEGOTIATING).

Combined recommendation: Fix all four as a single RFQ state machine documentation pass: add the COUNTERED per-dealer state, add the missing state diagram arc, add the W-3/Eager EXPIRED precedence rule, and update RF-6's scope definition. These four items describe a single continuous workflow and are best reviewed together by the RFQ implementor.

---

### Theme G — Index and Navigation Staleness

Multiple index files contain stale counts and descriptions that would misdirect engineers searching for ACs or rules.

Findings: T3-01, T3-02, T3-03, T3-04, T3-05, T3-06, T3-07, T3-08 (all stale index entries across features/_index.md, system/_index.md, individual feature _index.md files, tech-design/_index.md).

Combined recommendation: Assign a single documentation sprint task to audit and update all `_index.md` files. The consistency reviewer's Stale Index Summary table (consistency review page) is the complete checklist. This is a mechanical task that can be done independently of all other fixes and should not block implementation.

---

## Implementation Readiness Summary

| Feature | Readiness | Blocking Gaps | Notes |
|---------|-----------|---------------|-------|
| 001 — CLOB Matching Engine | Ready with Conditions | T2-01 (market order storage), T2-02 (market-vs-market fill), T2-03 (FOK collar), T2-04 (cascade report ordering) | Core algorithm is sound; documentation gaps only |
| 002 — Order Lifecycle | Ready | None | T3-10 (FIX 4.2 citation) is polish only |
| 003 — IOC/FOK Orders | Ready with Conditions | T2-03 (FOK collar reference) | T2-03 shared with Feature 001 |
| 004 — Pre-Trade Checks | Blocked | T1-07 (6 vs 10 instrument states), T2-06 (OrdRejReason D-1), T2-05 (OrdRejReason HandlInst), T2-12 (stop bypass Known Limitations), T2-13 (ClOrdID registry durability), T2-22 (RFQ instrument state check) | Must resolve T1-07 before writing PreTradeValidator |
| 005 — FIX Session | Ready with Conditions | T2-05 (OrdRejReason HandlInst), T2-07 (TransactTime threshold), T2-19 (TextCodec+RFQ constraint) | No structural blockers |
| 006 — Market Data | Blocked | T1-03 (CancelAll contradiction), T1-05 (RFQ trade print), T1-11 (CANCEL_BOTH missing) | Three correctness blockers in BookChanged model |
| 007 — Stop Order Trigger | Ready with Conditions | T2-14 (cascade latency profile), T3-14, T3-15, T3-16 | Cascade depth limit exists; fan-out profile doc needed |
| 008 — Cancel on Disconnect | Ready with Conditions | T1-03 (shared with Feature 006 — CancelAll coalescing must be consistent) | Functional design sound |
| 009 — Persistence | Blocked | T1-01 (sequencer restart), T1-02 (watermark path), T2-23 (catch-up ordering), T2-24 (audit guard rule), T2-25 (SequenceNumberStore format), T2-26 (Topology C event log access) | Multiple recovery correctness blockers |
| 010 — Observability | Ready with Conditions | T3-22 (queue sizing rationale) | Thin ACs (completeness C-1); not structurally blocking |
| 011 — RFQ Engine | Blocked | T1-05 (RFQ trade print), T1-08 (pool config key), T1-09 (rejection text), T2-08 (W-3/Eager EXPIRED), T2-09 (COUNTERED state), T2-10 (state diagram arc), T2-11 (RF-6 scope), T2-18 (RfqEvent wire mapping), T2-19 (TextCodec+RFQ) | Config and state machine gaps must be resolved before RFQ engine implementation |
| 012 — Matching HA | Blocked | T1-01 (sequencer restart sequence — same root) | Unblock when T1-01 is fixed |
| 013 — Market Data HA | Blocked | T1-04 (lease key), T2-20 (thin design) | Lease key conflict is runtime-fatal |
| 014 — Session HA | Ready with Conditions | T2-23 (catch-up ordering) | Session HA is otherwise complete |
| 015 — Audit HA | Ready with Conditions | T2-20 (minimal design, missing ACs) | Should expand design before implementing |
| 016 — Market Phases/Auctions | Ready | None identified in reviews | Full read not confirmed (completeness C-5) — recommend complete re-read before sprint |
| 017 — Drop Copy | Ready | None | |
| 018 — Pre-Trade Risk Limits | Not Ready | No requirements.md or design.md | Stub only |
| 019 — Fat-Finger Protection | Subsumed | Absorbed into Feature 004 | |
| 020 — Kill Switch | Ready with Conditions | T2-21 (crash recovery AC) | One missing AC; functional design sound |
| 021 — Operator Admin API | Ready with Conditions | T1-10 (market-admin transport coupling needs ADR) | Partial read (completeness C-5) — verify ACs 7–28 |
| 022 — Trade Bust/Correction | Not Ready | No requirements.md or design.md | Stub only |
| 023 — Iceberg Orders | Ready with Conditions | T3-24 (cross-reference to Feature 006) | Functional design sound |
| 024 — Minimum Quantity Orders | Ready with Conditions | T3-24 (cross-reference to Feature 016) | Functional design sound |
| 025 — Peg Orders | Not Ready | No requirements.md or design.md | Stub; depends on 001+004 |
| 026 — Incremental Market Data | Not Ready | No requirements.md or design.md | Stub; depends on 006 |
| 027 — Rate Limiting | Ready with Conditions | None structural | Partial read (completeness C-5) — verify ACs 11–30 |
| 028 — Order Audit Trail | Not Ready | No requirements.md or design.md | Stub; depends on 002+009 |
| 029 — End-of-Day Processing | Not Ready | No requirements.md or design.md | Stub; depends on 002+004+009 |

---

## Recommended Priority Order

### Before Implementation Starts (resolve all Tier 1 issues and critical Tier 2 issues)

1. **T1-01** — Fix Feature 012 Rule RU-10: sequencer passive standby reads log tail, not SequenceNumberStore. Update architecture §3.7 diagram (persistence XF-02). This is the single highest-risk correctness issue.
2. **T1-02** — Align session watermark file path between Feature 009 and Feature 014 to a single canonical filename.
3. **T1-03 + T1-11** — Fix Feature 006 BookChanged trigger table (CancelAll coalescing contradiction and CANCEL_BOTH omission) in one pass. Add IOC trigger clarification (T3-20).
4. **T1-04** — Align market data HA etcd lease key path across component overview and Feature 013. Global grep for `market/marketdata/` to catch all occurrences.
5. **T1-05** — Specify the RFQ-to-market-data trade print delivery path in Feature 006 design. Cross-reference Feature 011 Rule MD-3.
6. **T1-06** — Correct build-and-test.md §2 module responsibility paragraph: CommandLog I/O belongs to market-sequencer, not market-matching. Align class names to java-conventions.md.
7. **T1-07** — Update Feature 004 derivation note to reference the 10-state instrument state model. Add a state-to-rule applicability table.
8. **T1-08 + T1-09** — Conduct config key audit for RFQ pool (settle on `market.rfq.max-concurrent-rfqs`, single default). Fix RFQ pool exhaustion rejection text to one canonical string. Update Feature 011 JDBC seed.
9. **T1-10** — Write ADR for market-admin transport coupling (or remove it). Update constitution, architecture.md, CLAUDE.md, and components index.
10. **T1-12** — Resolve metrics config key name and unit conflict: `reporting-interval-ms` and `latency-window-size` as sample count. Produce the canonical config reference table.
11. **T1-13** — Change architecture.md `store-type` default to `FILE`. Add MarketConfigValidator startup check.
12. **T2-01 + T2-02** — Add held market order storage specification (separate FIFO ArrayDeque) and market-vs-market fill prohibition rule to Feature 001 design.md.
13. **T2-03 + T2-04** — Add FOK dry-run collar reference capture rule and cascade report ordering guarantee to Feature 001/007.
14. **T2-05 + T2-06** — Reconcile both OrdRejReason contradictions (HandlInst → 11; D-1 → 6) in a single pass over api-contracts.md and Feature 004/005.
15. **T2-08 + T2-09 + T2-10 + T2-11** — RFQ state machine pass: COUNTERED per-dealer state, NEGOTIATING→QUOTES_PRESENTED arc, W-3/Eager EXPIRED precedence, RF-6 scope correction.
16. **T2-14** — Add Worst-Case Latency Profile section to Feature 007 for stop fan-out and cascade depth interaction.
17. **T2-19** — Add TextCodec + RFQ invalid combination startup validation constraint to Features 005 and 011.
18. **T2-22** — Add instrument-state check to RFQ validation sequence (between RF-1 and RF-2).

### Before First Sprint Ends (resolve remaining Tier 2 issues)

19. **T2-07** — Add TransactTime staleness threshold and rejection code to api-contracts.md.
20. **T2-12** — Add stop-triggered order SS-1 and WT-1 bypass items to Known Limitations table in Feature 004.
21. **T2-13** — Document ClOrdID registry durability contract (durable or declared v1 limitation).
22. **T2-15 + T2-16** — Update CLAUDE.md and broken relative paths in tech-design reference files in one pass.
23. **T2-17** — Add `displayQuantity` field to framework-patterns.md MatchingCommand SBE schema example.
24. **T2-18** — Add RfqEvent domain-model-to-wire-type mapping table to api-contracts.md.
25. **T2-20** — Expand Feature 013 and Feature 015 design files: sequence diagrams, config tables, targeted ACs.
26. **T2-21** — Add kill-switch crash recovery AC to Feature 020.
27. **T2-23 + T2-24 + T2-25 + T2-26** — Persistence documentation pass: catch-up ordering, audit guard rule P-07a, SequenceNumberStore format, Topology C event log access mechanism.
28. **T2-24** — Elevate audit consumer watermark guard to named rule P-07a.
29. **T3-01 through T3-08** — Index and navigation staleness sweep (mechanical; can be parallelized with other work).
30. **T3-09 through T3-25** — Remaining polish items; assign to documentation sprint concurrent with first implementation sprint.
