# Design Review: Synthesis — 2026-03-18

> Synthesised from: docs/reviews/2026-03-18-matching.md, docs/reviews/2026-03-18-fix.md, docs/reviews/2026-03-18-rfq.md, docs/reviews/2026-03-18-pretrade.md, docs/reviews/2026-03-18-latency.md, docs/reviews/2026-03-18-consistency.md, docs/reviews/2026-03-18-architecture.md, docs/reviews/2026-03-18-persistence.md, docs/reviews/2026-03-18-marketdata.md, docs/reviews/2026-03-18-completeness.md


## Synthesis Report — 2026-03-18

Reviews synthesised: `docs/reviews/2026-03-18-matching.md`, `docs/reviews/2026-03-18-fix.md`, `docs/reviews/2026-03-18-rfq.md`, `docs/reviews/2026-03-18-pretrade.md`, `docs/reviews/2026-03-18-latency.md`, `docs/reviews/2026-03-18-consistency.md`, `docs/reviews/2026-03-18-architecture.md`, `docs/reviews/2026-03-18-persistence.md`, `docs/reviews/2026-03-18-marketdata.md`, `docs/reviews/2026-03-18-completeness.md`

Reviewers: 10 | Blocking issues: 0 individual | Conditions: 64 total | Clusters identified: 9 | Compound risks: 4

---

## Overall Review Status: APPROVED WITH CONDITIONS

No individual review is BLOCKED. No compound risk is assessed as individually blocking. All ten reviews returned APPROVED WITH CONDITIONS. Two compound risks (CR-1 and CR-2) are assessed HIGH and must be resolved before implementation of their respective subsystems begins; they do not block the entire design but do block implementation of specific components.

---

## Tier 1 — Act Before Implementation

**[T1-1] CancelAll booking-event coalescing contradiction**
- Reviewers: market-data (Condition 4 / Inconsistency 1), architecture (§3.5 cited as authoritative)
- Root cause: Feature 006 design's "BookChanged Trigger Conditions" table directly contradicts both the Derivation Notes in the same file and the architecture §3.5 data flow. Two different behaviours (N events vs. 1 event per instrument per CancelAll) are simultaneously documented.
- Symptoms:
  - market-data Condition 4: trigger table says "each cancelled order triggers its own BookChanged"; derivation notes and architecture say one coalesced event per instrument.
  - Inconsistency 1 in the same review: buffer pool claim count and subscriber delivery semantics differ materially between the two versions.
- Recommended action: Remove the "CancelAll" row from the trigger conditions table in Feature 006 design.md. Add a note directing readers to the Derivation Notes and Feature 008 design for the coalescing behaviour. Confirm the architecture §3.5 prose is the normative statement.

---

**[T1-2] BookChanged event carries no sequence number — breaking format change if deferred**
- Reviewers: market-data (Conditions 1, 5; Gaps 1, 2, 3; Inconsistency 3)
- Root cause: The BookChanged binary event format has no sequence number field. Adding one later requires a breaking wire-format change to a pre-allocated buffer whose size is already specified in api-contracts.md. This must be decided before the SBE schema is finalised and buffers are allocated at startup.
- Symptoms:
  - Condition 1: subscribers cannot detect silent gaps during pool exhaustion.
  - Condition 5: stale DepthCache during pool exhaustion is invisible to subscribers.
  - Gap 1/2: no mechanism for subscriber-side gap detection; MatchingEvent has `eventSeqNo` but BookChanged has nothing.
  - Inconsistency 3: asymmetry with MatchingEvent will cause implementors to add sequence numbers ad hoc without specification.
- Recommended action: Add a per-instrument monotonic `bookChangedSeqNo` (8 bytes) to the BookChanged SBE buffer definition in api-contracts.md now. Encode it as FIX tag 83 (`RptSeq`) in `MarketDataSnapshotFullRefresh`. Document starting value (1), rollover policy, and the subscriber gap-detection contract. If the committee decides not to add the field, add an explicit signed note to api-contracts.md §BookChanged that the omission is intentional with the operational trade-off stated.

---

**[T1-3] Subscriber I/O thread assignment strategy contradiction (D-07 vs. design text)**
- Reviewers: market-data (Condition 3 / Inconsistency 2)
- Root cause: The requirements rule D-07 and acceptance criterion AC-MD-12 specify least-loaded assignment; the design implementation section describes round-robin by subscriber index. These produce different load distributions and different behaviour under uneven subscription rates.
- Symptoms:
  - D-07 and AC-MD-12 say least-loaded with tie-break by lowest thread index.
  - Design's "I/O Thread Pool Fan-Out" section says `subscriber i` is owned by `i % ioThreadCount`.
- Recommended action: Decide which algorithm is authoritative. If least-loaded: update the design section to describe the least-loaded algorithm and remove the round-robin text. If round-robin: update D-07 and AC-MD-12 to match. The decision must be made before the `SubscriptionRegistry` and I/O thread pool are implemented.

---

**[T1-4] Pre-trade AC-PT-106 contradicts Rule N-1 — incorrect test criterion blocks correct implementations**
- Reviewers: pre-trade (Condition 3 / Gap 1)
- Root cause: AC-PT-106 says a market order with collar configured but no reference price is rejected at pre-trade. Rule N-1 step 2 says skip (accept at pre-trade); the matching layer rejects it. AC-PT-57a correctly says "Rule N-1 skipped." The contradictory test criterion will cause a conformant implementation to fail its own test suite, or cause an incorrect implementation (that pre-trade-rejects) to pass.
- Symptoms:
  - AC-PT-106 says `OrdRejReason=3` at pre-trade for no reference price.
  - Rule N-1 step 2 and AC-PT-57a both say skip at pre-trade; rejection happens at the matching layer per Feature 001 Rule 9.
- Recommended action: Correct AC-PT-106 to: "Market order with collar configured but no reference price: Rule N-1 skipped; order forwarded to matching layer. Matching layer rejects with `ExecType=Rejected, Text='No reference price for collar'` per Feature 001 Rule 9." This must be done before implementation of the pre-trade validator to prevent the wrong rejection point being coded.

---

**[T1-5] RF-5 rule note inverts rule IDs for P-1 and P-3 — implementor will skip wrong checks for RFQ quotes**
- Reviewers: pre-trade (Condition 6 / Gap 2)
- Root cause: The note in RF-5 exempting RFQ quotes from price rules mislabels "P-1 (price-band)" and "P-2 (tick-size)" when P-1 is tick-size and P-3 is the price band. An implementor reading the note will apply or skip the wrong validation steps for RFQ quotes.
- Symptoms:
  - Pre-trade Gap 2: note text has P-1 and P-3 descriptions swapped.
- Recommended action: Correct RF-5 note to: "RFQ quotes are exempt from P-1 (tick-size conformance), P-2 (absolute price bounds), and P-3 (price band)." Must be fixed before pre-trade validator implementation.

---

**[T1-6] Stub features blocking tech-design for dependent complete features**
- Reviewers: completeness (Conditions C-01 through C-06)
- Root cause: Seven features have no requirements.md or design.md. Several of these (018, 025) are referenced as insertion points or patterns in already-complete features; their absence will force incomplete stubs during tech-design of the features that depend on them.
- Symptoms:
  - C-01: Feature 018 (Pre-Trade Risk Limits) referenced in Feature 004 as insertion point; unwritten.
  - C-02: Feature 022 (Trade Bust/Correction) referenced in Feature 017 (Drop Copy); unwritten.
  - C-03: Feature 025 (Peg Orders) requires a new InstrumentProcessor pattern (re-evaluation on every BookChanged); currently only P-PEG-1..4 stubs exist in Feature 004.
  - C-04: Feature 026 (Incremental Market Data) deferred by Feature 013 but will require buffer pool redesign when written.
  - C-05: Feature 028 (Order Audit Trail) unwritten; CAT/MiFID II requirements unspecified.
  - C-06: Feature 029 (End-of-Day Processing) unwritten.
- Recommended action: Features 018 and 025 are the highest priority stubs because they modify existing complete components (Feature 004 and the InstrumentProcessor). Write requirements.md for Feature 018 and at minimum a design skeleton for Feature 025 before tech-design of Feature 004 begins. Features 022, 028, 029 can be deferred until after the first implementation pass. Feature 026 can be deferred until Feature 006 is implemented but its buffer format impact must be noted in Feature 006's design.

---

**[T1-7] FIX QuoteRejectReason tag 300 mixes values from tag 658 — implementors will use wrong tag**
- Reviewers: fix (Condition 5)
- Root cause: api-contracts.md §RFQ Key FIX Fields lists `QuoteRejectReason` (tag 300) with values that belong to `QuoteRequestRejectReason` (tag 658). The value `9=NotAuthorizedToQuoteSecurity` is not a standard FIX 4.4 tag-300 value. This will cause wire-level failures if implementors encode the wrong tag.
- Symptoms:
  - FIX Condition 5: value `9` is not defined for `QuoteRejectReason` (tag 300) in FIX 4.4; the standard authorization-failure handling on `QuoteStatusReport` uses `QuoteStatus=5 (Rejected)` without a specific reason code, or `QuoteRejectReason=0 (Other)`.
  - Rule W-1 (RFQ requirements): uses `QuoteRequestReject (35=AG)` as the rejection mechanism for a post-window `Quote (35=S)`, which is also wrong (35=AG is for `QuoteRequest` rejections, not `Quote` rejections).
- Recommended action: (a) Audit the full tag-300 FIX 4.4 enumeration and replace the mislabelled values in api-contracts.md. (b) Correct Rule W-1 to use `QuoteStatusReport (35=AI, QuoteStatus=5, QuoteRejectReason=4 TooLateToEnter)` as the rejection for a post-window Quote. (c) Clearly separate tag-300 and tag-658 enumerations in the api-contracts.md field table. These must be resolved before FIX session layer implementation.

---

**[T1-8] RFQ negotiation-timer expiry state transition ambiguity**
- Reviewers: rfq (Condition 1 / Gap 1 / State Machine ambiguity table)
- Root cause: When the negotiation timer fires, NEG step 6 moves the RFQ to EXPIRED, but the COUNTERED transition table simultaneously reverts the targeted dealer's quote to ACTIVE_TRADEABLE. If other dealers still have ACTIVE_TRADEABLE quotes, the RFQ should transition to QUOTES_PRESENTED (consistent with the dealer-disconnect analogue DC-2 item 4), not EXPIRED. The two rules are contradictory.
- Symptoms:
  - NEG step 6: negotiation timer → EXPIRED unconditionally.
  - COUNTERED state transition table: dealer quote reverts to ACTIVE_TRADEABLE on timer expiry.
  - rfq-lifecycle.md state machine diagram: shows NEGOTIATING → EXPIRED on window expiry but does not distinguish negotiation timer vs. window-timer cases.
  - DC-2 item 4 (dealer disconnect): transitions back to QUOTES_PRESENTED if other quotes remain — logically parallel scenario treated differently.
- Recommended action: Add an explicit rule: "If the negotiation timer fires and ≥1 ACTIVE_TRADEABLE quote exists (including the reverted countered dealer's quote), transition the RFQ to QUOTES_PRESENTED. If zero ACTIVE_TRADEABLE quotes remain, transition to EXPIRED." Update NEG step 6 and the rfq-lifecycle.md state machine diagram accordingly. Must be resolved before RFQ engine implementation.

---

**[T1-9] MatchingCommand wire format not consolidated across Features 023 and 024**
- Reviewers: completeness (Coverage Gap 7)
- Root cause: Feature 023 (Iceberg) grows MatchingCommand from 48 to 56 bytes; Feature 024 (MinQty) adds a further 8 bytes. The SBE schema must reflect the combined 64-byte layout before any tech-design work on the matching layer, sequencer, or any SBE codegen. A divergent intermediate schema will produce incompatible generated code.
- Symptoms:
  - Completeness Gap 7: "The tech-design phase must produce a single canonical MatchingCommand SBE schema from both contributions."
- Recommended action: Produce a single canonical MatchingCommand SBE schema document (in api-contracts.md or a dedicated schema file) showing the combined 64-byte layout with all fields from the base spec plus Iceberg and MinQty extensions. This must exist before tech-design begins for any module that encodes or decodes MatchingCommand.

---

## Tier 2 — Resolve Before Feature Complete

**[T2-1] ExecType ordering guarantees for stop-trigger re-entry and post-replace sweep (matching layer)**
- Reviewers: matching (Conditions 1, 5 / Gaps 1, 5)
- Root cause: Both the stop-trigger re-entry `ExecType=New` and the cancel/replace `ExecType=Replace` lack an explicit sequencing guarantee relative to the fill reports they precede. The intent is unambiguous but not pinned in spec text.
- Symptoms:
  - Matching Condition 1 / Gap 1: stop trigger re-entry `ExecType=New` must be enqueued to the session outbound queue before `submit()` is called for the triggered order.
  - Matching Condition 5 / Gap 5: `ExecType=Replace` must be emitted before fill reports from the post-replace sweep; AC-CLOB-27 describes the fills but not the report sequence.
- Recommended action: Add two explicit sentences to the respective feature documents: (a) "The `ExecType=New` re-entry event is written to the session outbound queue before the triggered order's `submit()` call returns any fill events." (b) "The `ExecType=Replace` report is emitted before any fill reports produced by the post-replace sweep."

---

**[T2-2] `leavesQty`/`cumQty` in collar-halt cancellation report not explicitly specified**
- Reviewers: matching (Condition 2 / Gap 2)
- Root cause: Rule R9 and IOC-3 both say "a single `ExecType=Cancelled`" on collar halt but neither states the `CumQty`/`LeavesQty` values for the partial-fill-then-halt case. The zero-fills case is specified in Rule R9 but the partial-fill case is not.
- Recommended action: Add to Rule R9 and IOC-3: "The `ExecType=Cancelled` report carries `CumQty` = total filled quantity across the sweep to date, `LeavesQty` = original `OrderQty` − `CumQty`, and `OrdStatus=Cancelled`."

---

**[T2-3] FOK `CANCEL_RESTING` dry-run scratch structure not specified — allocation-free compliance unconfirmed**
- Reviewers: matching (Condition 3 / Gap 3)
- Root cause: FOK with `CANCEL_RESTING` requires tracking which same-account resting orders were identified in the dry-run. No structure is specified to carry this set to the live sweep without heap allocation, violating NFR N-03.
- Recommended action: Add to Feature 003 design.md: "The dry-run records the `orderId`s of same-account resting orders to be cancelled in a pre-allocated scratch array on `ClobMatchingEngine`; this array is cleared at the start of each FOK dry-run." Confirm the scratch array is bounded by `max-resting-orders` per instrument.

---

**[T2-4] Rule R3 fill price carve-out for held market orders buried in edge cases**
- Reviewers: matching (Condition 4 / Gap 4 / Contradiction Candidate 1)
- Root cause: Rule R3 unconditionally states "the fill price is always the resting order's limit price" but the held-market-order exception (fill price = arriving order's limit price) is only in an edge case paragraph, not in Rule R3 itself. A reader implementing Rule R3 alone will produce incorrect fills.
- Recommended action: Add to Rule R3: "Exception: when a held market order (HOLD mode, no limit price) is the resting order, the fill price is the arriving order's limit price."

---

**[T2-5] Stop-order-into-HOLD-mode edge case missing from Feature 007**
- Reviewers: matching (Condition 6 / Gap 6)
- Root cause: Feature 001 documents the "aggressive market order meets held resting market order" path but Feature 007 does not cross-reference this for the triggered-stop case, leaving the path undocumented for a reader looking only at stop order behaviour.
- Recommended action: Add a cross-reference in Feature 007 Edge Cases: "A triggered stop-market that enters a HOLD-mode book whose opposite side contains only held market orders follows the same no-liquidity path as Feature 001 Rule R8: the held market orders are skipped, and the no-liquidity config applies."

---

**[T2-6] Cancel/replace of post-trigger partially-filled stop-limit missing AC**
- Reviewers: matching (Condition 7 / Gap 7)
- Root cause: Feature 002 AC-OL-08 covers limit order cancel/replace generally; Feature 002 Rule 8-6 covers cancel of a triggered stop-limit; no AC covers cancel/replace (not just cancel) of a triggered, partially-filled stop-limit order resting as a limit order.
- Recommended action: Add AC-ST-23: "Cancel/replace of a triggered, partially-filled stop-limit order that is now resting as a limit order succeeds: `ExecType=Replace` emitted, order updated at its new position per the active cancel/replace priority mode."

---

**[T2-7] R-2 counter decrement timing not specified**
- Reviewers: pre-trade (Condition 4 / Gap 5)
- Root cause: Rule R-2 does not specify whether the `OpenOrderTracker` count is decremented on receipt of the `MatchingEvent` notification or after the corresponding `ExecutionReport` is dispatched. A concurrent new `NewOrderSingle` on the same session thread could be incorrectly rejected or accepted depending on the ordering.
- Recommended action: Add to Rule R-2: "The resting count is decremented on receipt of the `MatchingEvent` notification (fill, cancel, or expire), before the corresponding `ExecutionReport` is dispatched to the client."

---

**[T2-8] FIX `TransactTime (tag 60)` missing from outbound `ExecutionReport` specification**
- Reviewers: fix (Missing Fields A2)
- Root cause: `TransactTime (tag 60)` is required (Y) per the FIX 4.4 ExecutionReport field table. Feature 002 Rule 5's fill-tracking table does not list it as a required outbound field. Omitting it from the wire will produce a non-compliant FIX message.
- Recommended action: Add `TransactTime (tag 60)` as a required field to Feature 002 Rule 5's execution report field table.

---

**[T2-9] Sequencer active-passive split-brain residual risk not surfaced in architecture**
- Reviewers: architecture (Condition C-03), persistence (risk register entry)
- Root cause: ADR-010 accepts the GC-pause window between lease check and `writeDocument()` as residual risk. The architecture document does not call this out explicitly as a known residual risk for operators; it lives only in the ADR. Operators tuning the sequencer need to understand why ZGC is required even for the sequencer process.
- Recommended action: Add a "Known Residual Risks" item to architecture §3.9 (or a dedicated §HA risk register section) stating: "A JVM GC pause or OS scheduling delay can widen the window between `lease-check-on-write` and `appender.writeDocument()` completion. The accepted mitigation is ZGC with sub-millisecond pause targets on the sequencer process. This residual risk is documented in ADR-010 (P-12)."

---

**[T2-10] Standby lag at unplanned failover has no upper bound or RTO policy**
- Reviewers: persistence (Condition 2 / Gap 2), architecture (HA assessment)
- Root cause: The alertable lag threshold exists but there is no `max-promotable-lag-sequences` gate for unplanned failover. A standby with millions of lagging commands will be promoted regardless, producing an unpredictably long RTO. Operators have no documented ceiling on promotion-time replay lag.
- Recommended action: Either (a) document explicitly that unplanned failover has no lag gate and quantify the resulting RTO as a function of lag, or (b) add a `market.matching.ha.max-promotable-lag-sequences` configuration key that gates unplanned promotion and triggers an alert when the standby declines.

---

**[T2-11] `market.rfq.recovery-timeout-seconds` referenced but never defined in any config table**
- Reviewers: persistence (Configuration Gaps section)
- Root cause: The persistence design cross-references `market.rfq.recovery-timeout-seconds` as governing RFQ engine replay timeout, but no configuration table in any reviewed document defines this key.
- Recommended action: Add `market.rfq.recovery-timeout-seconds` to the Feature 011 or Feature 009 configuration table with type, default, and description.

---

**[T2-12] `market.sequencer.lease-check-on-write` not listed in any configuration table**
- Reviewers: persistence (Configuration Gaps section), architecture
- Root cause: This key controls the fencing-on-write behaviour that prevents split-brain duplicate writes. It is documented in ADR-010 and the sequencer component overview but absent from all configuration schema tables, making it operationally invisible.
- Recommended action: Add `market.sequencer.lease-check-on-write` to the architecture §5.8 (sequencer config) table with type (boolean), default (true), and a note that setting it to false is only appropriate for non-production use.

---

**[T2-13] Drop-copy delivery flow has no sequence diagram**
- Reviewers: architecture (Minor Gap / Recommendation 5)
- Root cause: Port C (`market.drop-copy.port`) is a separate FIX acceptor producing `TradeCaptureReport (35=AE)`. No data flow diagram shows the path from matching event through the audit consumer to the drop-copy session thread.
- Recommended action: Add a brief sequence diagram or prose data-flow note in architecture §3.x showing: matching event → audit consumer → drop-copy session thread → FIX client.

---

**[T2-14] RFQ two-sided quote on a directional RFQ rule not specified**
- Reviewers: rfq (Condition 3)
- Root cause: Rule Q-S-5 rejects a quote on the wrong side but does not specify what happens when a dealer sends both sides for a one-sided RFQ. Real-world convention (Tradeweb, MarketAxess) is to accept the relevant side and ignore the other.
- Recommended action: Add: "For a directional (one-sided) RFQ, two-sided dealer quotes are accepted; only the price field matching the RFQ side is used; the opposite-side price is ignored at the engine level."

---

**[T2-15] AUTO_BEST + W-4 (FIRST_RESPONSE) window interaction not documented**
- Reviewers: rfq (Gap 2)
- Root cause: The design blocks AUTO_BEST + REQUESTER_CLOSE (W-3). It is silent on AUTO_BEST + W-4 (first dealer response closes window), leaving the simultaneous window-close and auto-execution step unspecified.
- Recommended action: Add: "For AUTO_BEST + W-4, receipt of the dealer's Quote triggers (a) window close and (b) AUTO_BEST execution in a single atomic processing step."

---

**[T2-16] WEIGHTED strategy normalization timing not documented for mid-window quote updates**
- Reviewers: rfq (Condition 4)
- Root cause: With `allow-dealer-quote-update=true`, a late large-quantity quote could cause all previously submitted quotes to be re-scored downward on the size dimension under the WEIGHTED strategy. The design does not document whether this is intended.
- Recommended action: Add a note confirming: "WEIGHTED normalization (`normalizedPrice` and `normalizedSize`) is computed once at window close over the final quote set. Mid-window quote updates do not trigger re-scoring."

---

**[T2-17] MarketConfigValidator per-instrument override check for AUTO_BEST + W-3 not explicit**
- Reviewers: rfq (Risk 5)
- Root cause: The validator blocks AUTO_BEST + W-3 at the global level but the validator spec does not explicitly state it must scan all per-instrument overrides against the global execution mode.
- Recommended action: Add to the validator specification: "The AUTO_BEST + REQUESTER_CLOSE validation scans both the global `quote-window-type` and all per-instrument `quote-window-type` overrides."

---

**[T2-18] Session event watermark corruption path has no acceptance criterion**
- Reviewers: persistence (Condition 5 / Gap 4)
- Root cause: Feature 014 SL-02 documents the corrupt-watermark behavior (begin from earliest segment, log WARN) but has no AC for this path, unlike `SequenceNumberStore` which has AC-P-12b.
- Recommended action: Add AC-SL-02b: "Absent or corrupt (not exactly 8 bytes) session event watermark: WARN logged; catch-up begins from earliest available event log segment."

---

**[T2-19] Disk-full during snapshot Phase 2 write has no documented error handling**
- Reviewers: persistence (Gap 6)
- Root cause: The error handling table covers durable-log and BookChanged disk-full cases but has no entry for `SnapshotIoThread` disk-full. The behavior on snapshot failure (does matching continue? is the in-flight buffer released? is the log-trimming job notified?) is undocumented.
- Recommended action: Add a row to the Feature 009 design.md error handling table: "Snapshot Phase 2 write failure: log WARN; release `snapshotReady` buffer; do not notify log-trimmer (no live → rename occurred); retry at next scheduled interval. If consecutive failures exceed `snapshot-max-consecutive-skips`, emit WARN."

---

**[T2-20] A-2 authorization revocation asymmetry between cancel/replace and cancel not documented**
- Reviewers: pre-trade (Condition 2 / Gap 6)
- Root cause: Rule CR-1 says A-2 "always applies" on cancel/replace, and Rule A-2 says revoked authorization does not automatically cancel resting orders. The result is that cancel/replace fails but cancel succeeds — a correct but non-obvious asymmetry that is not called out in Rule A-2.
- Recommended action: Add to Rule A-2: "If a participant's authorization for a symbol is revoked at runtime, an `OrderCancelReplaceRequest` for a resting order on that symbol will be rejected (A-2 re-runs on C/R). An `OrderCancelRequest` for the same order will succeed, as cancels are exempt from A-2."

---

**[T2-21] Stop order re-entry bypass of WT-1 and N-3 at trigger time — explicit decision required**
- Reviewers: pre-trade (Scope Questions)
- Root cause: The design explicitly states that stop orders bypass A-1 on re-entry but does not state whether WT-1 (wash trade prevention) and N-3 (position limits) also apply at trigger time. These validations run at submission; re-running N-3 at trigger time could reject an order that was valid when submitted.
- Recommended action: Add an explicit policy statement: "Stop order re-entry at trigger time bypasses pre-trade validation (A-1, WT-1, N-3, and all other pre-trade rules); the order was fully validated at submission. If position limits change between submission and trigger, the triggered order proceeds regardless."

---

**[T2-22] Market data HA fencing token mechanism has no rule ID or specification in Feature 013**
- Reviewers: market-data (Condition 7)
- Root cause: The fencing token protocol for preventing split-brain publishing is mentioned only in the edge-case table of Feature 013 but has no rule governing token issuance, inclusion in FIX sends, stale-token detection, or stop-sending action.
- Recommended action: Add Rule MDA-17 (or promote the AC-MDA-17 edge case to a rule) specifying the fencing token protocol: token issuance, encoding, detection of stale token by the old primary, and the stop-publishing action.

---

**[T2-23] Relay startup race: pre-ready MarketDataRequest queue unbounded**
- Reviewers: market-data (Condition 6)
- Root cause: AC-MD-19 states that `MarketDataRequest` messages arriving before the relay is ready are queued and served after the DepthCache is populated, but no bound is placed on this queue or its overflow.
- Recommended action: Add a bounded queue size configuration key for pre-ready subscription requests and specify the overflow behaviour (reject with `MarketDataRequestReject` or drop with log WARN).

---

**[T2-24] `done-away-notification=false` default operational risk not surfaced at startup**
- Reviewers: rfq (Condition 6)
- Root cause: The default diverges from industry convention (Bloomberg TSOX, Tradeweb default to done-away notifications enabled) but no log WARN is emitted at startup. Operators may not notice they are running a non-standard configuration.
- Recommended action: Add a startup WARN in `MarketConfigValidator` when `done-away-notification=false` and the instrument is configured for multi-dealer RFQs.

---

**[T2-25] `QUANTITY_MATCHING=DEALER_QUANTITY` + `AUTO_BEST` startup warning missing**
- Reviewers: rfq (Risk 3)
- Root cause: Rule TE-4 documents that auto-execution occurs at the quoted quantity even if less than the requested quantity. For large institutional orders this produces unexpected partial fills without requester confirmation.
- Recommended action: Add a startup WARN in `MarketConfigValidator` for the combination `execution-mode=AUTO_BEST` + `quantity-matching=DEALER_QUANTITY`.

---

## Tier 3 — Documentation Gaps

| # | Area | Reviewer(s) | Gap | Recommended Fix |
|---|------|-------------|-----|-----------------|
| T3-01 | FIX api-contracts §4 error codes | fix | `OrdRejReason=5` context note could be confused with NOS usage; note says "cancel/replace only" but placement is ambiguous | Add explicit statement in §4 that code 5 applies only to OrderCancelRequest/OrderCancelReplaceRequest |
| T3-02 | FIX connectivity guide | fix | OrdStatus=5 (Replaced) absence and PendingReplace (ExecType=E) absence are architectural deviations; not listed in a dedicated "FIX deviations" section | Add a "FIX 4.4 Deviations" section to the connectivity guide listing both deviations with rationale |
| T3-03 | FIX connectivity guide | fix | IOC/FOK REJECT_IF_EMPTY skips ExecType=New — non-standard sequencing not in connectivity guide | Add to connectivity guide: "For IOC/FOK market orders with empty book and REJECT_IF_EMPTY config, ExecType=Rejected is emitted without a preceding ExecType=New" |
| T3-04 | FIX api-contracts §MDEntryType | fix | Note says MDEntryType=B is non-standard but does not clarify whether the value itself is non-standard in FIX 4.4 or only its use within MarketDataSnapshotFullRefresh | Clarify: MDEntryType=B is defined in FIX 4.4 but its use within 35=W snapshot context is non-standard; note the certification disclosure |
| T3-05 | FIX session §S-03 | fix | Heartbeat disconnect threshold described as "2 × HeartBtInt" is an approximation of QuickFIX/J's actual behaviour | Add "subject to QuickFIX/J defaults; see QFJ documentation for precise timing" |
| T3-06 | FIX session §B2 gap-fill cycle | fix | Operator procedure for breaking a persistent irresolvable gap (wiped FileStore) not documented | Document manual sequence reset procedure via ResetSeqNumFlag=Y Logon in operator runbook |
| T3-07 | FIX session §B3 OrderContextStore cleanup | fix | Terminal OrderContext entries from old sessions not explicitly described as ageing out | Add: "Terminal OrderContext entries from expired sessions age out within `clordid-dedup-window-hours` (default 24h)" |
| T3-08 | FIX session §B7 BusinessMessageReject boundary | fix | No general rule for when 35=j is used vs. ExecType=Rejected | Add a decision rule: "35=j for port-mismatched or session-layer-rejected messages; ExecType=8/Rejected for application-level order rejections" |
| T3-09 | Architecture §3.14 shutdown | architecture | RFQ timer thread appears only in prose notes of the shutdown sequence; not as a numbered step | Add RFQ timer thread as step 2a (concurrent with GTD monitor stop) in the shutdown sequence diagram |
| T3-10 | Architecture §5.7 config schema | architecture | HIGH_PERF transport sub-keys (Aeron endpoint, stream IDs) absent from config schema | Add HIGH_PERF sub-keys to §5.7 with placeholder values |
| T3-11 | Architecture §5.9 config schema | architecture | `market.persistence.event-log-relay.*` keys absent from §5.9 config table despite being referenced in §3.12 and Feature 009 P-18 | Add relay keys to §5.9 |
| T3-12 | Architecture §5.9 formatting | architecture | `audit-log-retention-days` row has merged Type/Default cells, breaking machine parseability | Fix table cell formatting: separate Type column ("positive integer") and Default column ("7") |
| T3-13 | Architecture §5.9 config schema | architecture | `market.market-data.sink.*` keys absent from §5.9 | Add sink enabled/type keys to §5.9 |
| T3-14 | Architecture NFR N-10 | architecture | Kill switch signal path and ≤1 s latency bound not documented | Add a flow note: signal source (admin API → AdminCommandHandler), action (halt + CancelAll), and the ≤1 s bound |
| T3-15 | Architecture HA section | architecture | Sequencer rolling-update sequence has no §3.x diagram analogous to matching layer §3.9 | Add §3.x covering sequencer planned handoff and unplanned failover |
| T3-16 | Architecture §4.1 queue overflow table | architecture | BookChanged buffer pool exhaustion consequence (stale DepthCache) documented only via cross-reference | Add explicit entry to §4.1 queue overflow table for BookChanged pool exhaustion |
| T3-17 | Matching Feature 001 Rule R3 | matching | Held-market-order fill price exception documented only in edge cases, not in Rule R3 text | Add carve-out to Rule R3 directly (see T2-4) |
| T3-18 | Persistence Feature 009 §P-20 | persistence | GTD recovery expiry idempotency not explicitly stated | Add: "GTD recovery expiry is idempotent: cancelling an already-cancelled order is a no-op in OrderManager; no spurious ExecType=Expired events are produced" |
| T3-19 | Persistence architecture §3.7 | persistence | RECOVERY_FENCE step absent from crash recovery sequence diagram | Add note to §3.7 referencing RECOVERY_FENCE check before command log replay begins |
| T3-20 | Persistence Feature 009 | persistence | No documented behavior for manual recovery when automatic recovery fails (corrupt snapshots + trimmed log segments) | Add operator runbook entry: identify oldest valid snapshot, verify log integrity, document manual SequenceNumberStore + WatermarkStore reset procedure |
| T3-21 | Persistence command log | persistence | Command log retention floor hard-coded in prose; no `market.persistence.command-log-min-retention-days` config key | Add config key (default 2, minimum 2) with startup validation analogous to `audit-log-retention-days` |
| T3-22 | Persistence architecture §3.11 | persistence | Architecture note suggests `chronicle.queue.fsync=true` contradicting Feature 009's documented "None (OS page-cache)" policy | Clarify architecture note: this describes a general Chronicle Queue capability; the system's configured policy is OS page-cache only |
| T3-23 | Latency Feature 006 depth param | latency | Depth > 5 latency impact not documented as operator guidance | Add operator note: "depth > 5 is not recommended on the critical path without profiling" |
| T3-24 | Latency Feature 007 stop cascade | latency | `fan-out-limit × cascade-depth-limit` worst-case burst (default 400 synthetic submissions) not documented | Add table to Feature 007 config section: "worst-case matching-thread burst = fan-out-limit × cascade-depth-limit" |
| T3-25 | Latency framework-patterns.md §3 | latency | MpscArrayQueue size 4096 example does not reference `market.transport.inbound-queue-capacity` config key | Add comment to example noting it is illustrative; actual size governed by config key |
| T3-26 | Latency java-conventions Appendix | latency | SortedLongKeyMap iteration allocation contract not explicitly stated | Add note confirming SortedLongKeyMap uses cursor/index-based iteration with no Iterator object allocation |
| T3-27 | Latency java-conventions Appendix | latency | StopList entry pool sourcing not confirmed as from OrderState pool | Confirm and document that StopList entries are sourced from the pre-allocated pool |
| T3-28 | Latency LastTradePriceCache ownership | latency | Whether LastTradePriceCache and BestPriceCache are per-session or shared is not documented | Add to java-conventions §2: ownership model and synchronisation mechanism if shared |
| T3-29 | Latency market-data design §6 | latency | BookChanged buffer pool-size vs. queue-capacity relationship not documented | Add note: "pool-size is the effective backpressure limit; events are dropped at pool exhaustion, not at queue-capacity" |
| T3-30 | Latency Feature 006 §Publish Path | latency | Depth traversal section still references TreeMap API | Update to describe SortedLongKeyMap sequential array iteration |
| T3-31 | Pre-trade Rule CR-1 | pre-trade | P-1 re-validation on stop price during cancel/replace not explicitly stated | Add: "P-1 re-runs for stop price if stop price changes; both re-run independently" |
| T3-32 | Pre-trade Rule N-2/N-2F | pre-trade | No AC for cancel/replace decreasing qty (delta negative, trivially passes) | Add AC: "Cancel/replace decreasing qty: N-2 delta is negative; check trivially passes; running exposure decreases" |
| T3-33 | Pre-trade Rule N-3 | pre-trade | N-3 full re-evaluation vs. N-2 delta-only asymmetry on cancel/replace not documented in CR-1 | Add asymmetry note to CR-1 |
| T3-34 | Pre-trade WT-1 | pre-trade | WT-1 enabled + `self-match-prevention=NONE` is WARN not ERROR; in-flight wash trades possible | Consider elevating to startup-blocking ERROR for this misconfiguration |
| T3-35 | Pre-trade RF-D-2 | pre-trade | RF-D-2 (concurrent RFQ limit) ownership not clarified — pre-trade rule or RFQ engine rule | Clarify ownership; if pre-trade, add to RF validation sequence in Feature 004 |
| T3-36 | Pre-trade `Side=6` | pre-trade | No decision on whether SellShortExempt (Side=6) requires a market-maker flag | Document decision: unrestricted or limited to participants with a configured flag |
| T3-37 | RFQ Condition 2 | rfq | COVER during NEGOTIATING: per-dealer state for the ACTIVE_TRADEABLE quote that received a blocked COVER notification is not shown | Add note: COVER applies only to non-countered dealers from QUOTES_PRESENTED state |
| T3-38 | RFQ Condition 5 | rfq | QP-1 language implies indicative-only quotes could be presented without tradeable quotes | Add to QP-1: "If zero ACTIVE_TRADEABLE quotes exist at window close, the RFQ expires before QP-1 is applied" |
| T3-39 | RFQ Condition 7 | rfq | W-4 + PASS: both Eager EXPIRED rule and W-4 window-close fire simultaneously; which fires first is not stated | Add explicit note: W-4 + PASS is processed as a single transition via the Eager EXPIRED rule; no duplicate EXPIRED event |
| T3-40 | RFQ Gap 3 | rfq | FIXTranslator handler for inbound QuoteResponse does not explicitly state it checks QuoteRespType=5 before forwarding | Add explicit note to FIXTranslator spec for QuoteResponse |
| T3-41 | RFQ Gap 4 | rfq | Single-dealer RFQ with done-away-notification=true: no explicit statement that there are no non-winners to notify | Add: "For single-dealer RFQs, done-away-notification has no effect" |
| T3-42 | RFQ Gap 6 | rfq | COVER does not reset the selection timer; not explicitly stated | Add: "COVER does not reset or pause the selection timer" |
| T3-43 | RFQ Risk 1 | rfq | Selection-timeout < negotiation-timeout WARN does not describe the specific race scenario | Enrich the WARN description with the specific scenario (negotiation starts, selection timer expires, dealer left in COUNTERED state with no cleanup) |
| T3-44 | RFQ QuoteType override | rfq | Explicit dealer QuoteType tag overriding configured default not explicitly stated in QT-1 | Add to QT-1: "If the dealer includes QuoteType (tag 537) explicitly, that value takes precedence over the configured default" |
| T3-45 | Market data Gap 4 relay routing | market-data | Relay subscriber routing mechanism (DNS, load balancer, static config) not specified | Add configuration section to relay design specifying routing mechanism and relay capacity limit key |
| T3-46 | Market data Gap 5 relay depth | market-data | Maximum relay tree depth not documented; multi-hop relay ambiguous | Add statement to D-09: relay depth is limited to one hop (primary → relay → subscribers) or specify multi-hop requirements |
| T3-47 | Market data Gap 6 halt notification | market-data | TRADING_STATUS absent from field groups leaves subscribers unable to detect halts | Add explicit statement on whether a market-wide halt produces any market data message when TRADING_STATUS is disabled |
| T3-48 | Market data component overview | market-data | Buffer size formula for ORDER_COUNT variant in components/market-data/overview.md uses wrong variable (`max_orders_per_level`) | Correct to `8 + depth × 40` bytes to match api-contracts.md |
| T3-49 | Market data Gap 3 idle heartbeat | market-data | No-heartbeat for idle instruments documented only in design; not in subscriber integration guide | Add to subscriber integration guide: use FIX session heartbeats (not snapshot cadence) as the liveness signal |
| T3-50 | Consistency broken links | consistency | Two occurrences in build-and-test.md reference `../../design/system/decisions/010-sequencer.md`; path does not exist | Correct to `../../system-design/system/decisions/010-sequencer.md` |
| T3-51 | Consistency broken links | consistency | java-conventions.md header references `../../design/system/domain-model.md`; path does not exist | Correct to `../../system-design/system/domain-model.md` |
| T3-52 | Consistency features/_index.md status | consistency | All 22 designed features marked "Not Started" in status column | Update status column to "Designed" for features with both requirements.md and design.md |
| T3-53 | Consistency AC counts | consistency, completeness | AC counts in _index files stale for features 001, 006, 007, 008, 009, 011, 013, 014, 015, 021 | Update all _index files to match actual requirements.md row counts |
| T3-54 | Consistency rfq component inventory | consistency | rfq/overview.md missing PerQuoteExpiryMonitor; java-conventions.md missing QuoteTypeEnforcer | Add PerQuoteExpiryMonitor to rfq/overview.md; add QuoteTypeEnforcer to java-conventions.md market-rfq table |
| T3-55 | Completeness Feature 021 design.md | completeness | design.md states "AC-AD-01 through AC-AD-28" but requirements.md goes to AC-AD-30 | Update design.md reference to "AC-AD-01 through AC-AD-30" |
| T3-56 | Completeness MatchingCommand layout | completeness | MatchingCommand combined layout (Feature 023 + 024) not produced (cross-reference to T1-9) | See T1-9 — produce canonical 64-byte SBE schema |
| T3-57 | Persistence `market.rfq.recovery-timeout-seconds` | persistence | Config key referenced in Feature 009 but never defined in any config table | Add to Feature 011 or Feature 009 config table |
| T3-58 | Architecture config schema | architecture | `market.session.quiescence.min-quiet-seconds` documented as required with no default; no explicit MarketConfigValidator rejection for Topology B/C when absent | Add to Feature 014: MarketConfigValidator must reject startup if this key is absent in Topology B/C |

---

## Cross-Cutting Compound Risks

**[CR-1] Subscriber gap detection impossible AND pool exhaustion silent during high-load event**
- Contributing issues: T1-2 (no BookChanged sequence number), T3-29 (pool-size/queue-capacity relationship undocumented)
- Combined risk: During a market-stress event, buffer pool exhaustion silently drops BookChanged events (T1-2). The DepthCache becomes stale. A subscriber re-subscribing during or after the exhaustion window receives a stale snapshot with no RptSeq discontinuity to signal the gap (T1-2 / T3-49). The subscriber cannot distinguish "no book change occurred" from "pool was exhausted for 200 ms." If the subscriber is a risk management system consuming depth snapshots for margin calculations, it will compute margin against a stale book without any alert. Pool sizing guidance (T3-29) being absent means operators cannot correctly size pools to reduce exhaustion probability.
- Assessment: HIGH — materialises precisely when liquidity is needed most (high-activity events trigger pool exhaustion). The subscriber-facing impact is invisible at the FIX protocol level.

---

**[CR-2] Pre-trade AC contradiction (T1-4) + matching-layer collar rejection produces duplicate-layer failure for same order**
- Contributing issues: T1-4 (AC-PT-106 rejects at pre-trade when Rule N-1 says skip), matching Rule R9 (matching layer rejects with ExecType=Rejected when no reference price)
- Combined risk: If an implementor codes the pre-trade layer per AC-PT-106, market orders with no reference price are rejected with `OrdRejReason=3` at pre-trade and never reach the matching layer. The matching layer's collar handling for this case (Rule R9 REJECT path) becomes dead code. When the reference price becomes available later, the pre-trade check passes and orders flow through — but any test that was verifying collar behaviour via AC-PT-106 was testing the wrong layer. The inconsistency will cause the two layers to diverge in their no-reference-price behaviour during integration testing, producing confusing dual-reject events.
- Assessment: HIGH — two implementations following the same spec will produce different behaviour and will fail integration tests in non-obvious ways.

---

**[CR-3] CancelAll coalescing contradiction (T1-1) + allocation-free hot path (NFR N-03)**
- Contributing issues: T1-1 (CancelAll produces N vs. 1 BookChanged events — contradictory), matching Condition 3 / T2-3 (FOK scratch structure undefined for allocation-free compliance)
- Combined risk: If the implementor follows the trigger conditions table (N events per CancelAll), the buffer pool during a session disconnect serving a large resting book (e.g. 500 resting orders) will be exhausted N-times faster than designed. Combined with the FOK scratch array not being specified (T2-3), a CancelAll of a session that had large FOK scratch state leaves the scratch array in an undefined state for the next FOK operation. The two gaps interact because both affect the buffer pool and scratch pool sizing assumptions that operators configure before deployment.
- Assessment: MEDIUM — the coalescing contradiction alone is T1 blocking; the combined effect on pool sizing and scratch state makes it compound.

---

**[CR-4] Negotiation-timer state ambiguity (T1-8) + selection-timeout-under-negotiation-timeout risk (T3-43) compound to produce unrecoverable COUNTERED dealer state**
- Contributing issues: T1-8 (negotiation timer → EXPIRED even when tradeable quotes remain), T3-43 (selection-timeout < negotiation-timeout WARN does not describe the race scenario)
- Combined risk: When `selection-timeout-seconds < negotiation-timeout-seconds`, a requester can initiate a counter near the end of the selection window. The selection timer fires and the RFQ transitions to EXPIRED before the negotiation timer fires. The targeted dealer's quote is in COUNTERED state with no cleanup triggered (the RFQ is EXPIRED, so no state machine transition handles the revert). If T1-8 is not fixed (i.e. NEGOTIATING → EXPIRED fires unconditionally), the dealer receives no notification that the counter was not executed, and the quote remains in COUNTERED state internally with no session-level cleanup. The dealer's risk system never receives a `QuoteStatusReport (QuoteStatus=7 Expired)` for the COUNTERED quote, producing a dealer-side open position against a trade that never executed.
- Assessment: HIGH — produces an invisible dealer-side reconciliation failure. The combination of the timer race (T3-43) and the state machine gap (T1-8) is necessary to produce the outcome; neither alone guarantees the failure.

---

## Coverage Blind Spots

**1. Sequencer component (market-sequencer module) — no dedicated reviewer**
No reviewer's checklist was scoped to the sequencer in isolation. The architecture reviewer covered it at the HA level and the persistence reviewer covered write-ahead guarantees and fencing, but the sequencer's internal design (Chronicle Queue appender lifecycle, sequence number assignment algorithm, command validation before append, replay speed on standby) received no systematic review. An existing reviewer (persistence or architecture) could be extended with a sequencer-specific checklist, or a dedicated `sequencer-validator` reviewer warranted.

**2. Operator Admin API (Feature 021) and Kill Switch (Feature 020) interaction path**
The completeness reviewer assessed both features as HIGH quality individually. No reviewer examined the interaction between them: specifically, whether a kill-switch halt-instrument command correctly blocks the admin API's planned-handoff initiation gate, and whether the lag-threshold check (Features 012/013) integrates correctly with the admin API's handoff trigger (completeness Gap 8 / no AC for this in Feature 021). This is a cross-feature interaction gap that no existing reviewer covers.

**3. Rate Limiting (Feature 027) under CancelAll and Kill Switch conditions**
The completeness reviewer confirms Feature 027 is HIGH quality. No reviewer checked whether the rate limiter correctly handles the burst of synthetic cancel commands produced during a CancelAll or Kill Switch cancel-all operation. Synthetic commands bypass pre-trade validation (they originate in the matching layer), so the WeightedTokenBucket may not be invoked — but the FirmTokenBucket refund logic on firm rejection is designed for session-submitted orders. The interaction between synthetic cancels and token bucket state is unreviewed.

**4. MatchingCommand SBE schema consolidation across Features 023 and 024**
No reviewer was specifically scoped to the SBE wire format (api-contracts.md) for consistency across all features that extend MatchingCommand. The consistency checker verified naming and module names but not the SBE field layout. A wire-format review pass of api-contracts.md covering MatchingCommand (base + Feature 023 + Feature 024 contributions), MatchingEvent, and BookChanged would close this blind spot.

**5. Feature 016 (Market Phases/Auctions) interaction with Feature 007 (Stop Orders) during auction uncrossing**
The completeness reviewer rates Feature 016 as HIGH quality. No reviewer examined whether stop orders that trigger during auction uncrossing (where the fill produces a `lastTradePx`) are correctly handled: Feature 007 checks `lastTradePx` after each sweep; uncrossing may produce a different fill-price distribution than continuous matching. This interaction is noted in the dependency map but no reviewer checklist covered it.

---

## Individual Review Summary

| Reviewer | Status | Blocking | Conditions | Notes |
|----------|--------|----------|------------|-------|
| matching | APPROVED WITH CONDITIONS | 0 | 7 | All conditions are documentation gaps or missing ACs; no behavioural contradictions in core engine |
| fix | APPROVED WITH CONDITIONS | 0 | 7 | Condition 5 (tag-300/tag-658 confusion) is the most impactful; no wire-level errors found |
| rfq | APPROVED WITH CONDITIONS | 0 | 7 | Condition 1 (negotiation timer state machine) is the highest-priority; state machine is otherwise well-specified |
| pretrade | APPROVED WITH CONDITIONS | 0 | 6 | Condition 3 (AC-PT-106 contradiction) is blocking-if-unresolved; RF-5 rule ID inversion is an implementor trap |
| latency | APPROVED WITH CONDITIONS | 0 | 6 | All conditions are documentation gaps; allocation-free hot path is well-designed |
| consistency | APPROVED WITH CONDITIONS | 0 | 17 | All 17 conditions are stale index counts, broken links, or component table mismatches; no logical inconsistencies in design |
| architecture | APPROVED WITH CONDITIONS | 0 | 5 | Layer isolation and threading model pass cleanly; conditions are documentation gaps in config schema and HA narrative |
| persistence | APPROVED WITH CONDITIONS | 0 | 6 | Recovery design is thorough; conditions are missing config keys and undocumented edge case handling |
| marketdata | APPROVED WITH CONDITIONS | 0 | 7 | Condition 1 (no BookChanged sequence number) is the highest-priority; Condition 3 and 4 are direct contradictions requiring resolution |
| completeness | APPROVED WITH CONDITIONS | 0 | 8 | 7 stub features block tech-design for those features; 21 features are ready for tech-design |