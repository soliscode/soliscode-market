# Design Review: Synthesis — 2026-03-21

> Synthesised from: 2026-03-21-matching.md, 2026-03-21-fix.md, 2026-03-21-rfq.md, 2026-03-21-consistency.md, 2026-03-21-pretrade.md, 2026-03-21-latency.md, 2026-03-21-architecture.md, 2026-03-21-persistence.md, 2026-03-21-marketdata.md, 2026-03-21-completeness.md

## Synthesis Report — 2026-03-21

Reviews synthesised: 2026-03-21-matching.md, 2026-03-21-fix.md, 2026-03-21-rfq.md, 2026-03-21-consistency.md, 2026-03-21-pretrade.md, 2026-03-21-latency.md, 2026-03-21-architecture.md, 2026-03-21-persistence.md, 2026-03-21-marketdata.md, 2026-03-21-completeness.md
Reviewers: 10 | Blocking issues: 2 | Conditions: 48 | Clusters identified: 9 | Compound risks: 4

---

## Overall Review Status: BLOCKED

Two blocking issues prevent tech-design authoring from beginning on all features that touch the `MatchingCommand`/`MatchingEvent` wire format (Feature 028 and any feature that extends those SBE frames). No other area is globally blocked, but two compound risks elevate individual conditions to blocking-equivalent severity in their respective subsystems.

---

## Tier 1 — Act Before Implementation

**[T1-1] MatchingCommand / MatchingEvent wire format is unresolved across three documents**
- Reviewers: completeness (Condition 1, Coverage Gap 2), matching (Contradiction 1, indirect), architecture (Condition 4, indirect — AdminCommand template IDs), market-data (CI-02)
- Root cause: `api-contracts.md` is the declared single source of truth for SBE wire formats, but at least three other documents contain field tables or size claims that contradict it, and no change-control process forces them to stay in sync.
- Symptoms:
  - Feature 028 design states `MatchingCommand` grows to 144 bytes (80-byte timestamp + 64-byte `clOrdId`); `api-contracts.md` states 72 bytes (completeness Condition 1).
  - Feature 028 design describes `receiptTimestampNs`, `executionTimestampNs`, and `clOrdId` fields in `MatchingEvent`; `api-contracts.md` defines `MatchingEvent` as 52 bytes with no such fields (completeness Coverage Gap 2).
  - `market-data` design.md buffer size formula uses an 8-byte header; `api-contracts.md` specifies a 16-byte header, meaning every implementer reading design.md alone allocates under-sized buffers (market-data CI-02).
  - `api-contracts.md` lacks `AdminCommand` and `AdminResponse` field tables despite SBE template IDs 7 and 8 being assigned (architecture Condition 4).
  - `java-conventions.md` SBE field values for `MatchingEvent.execType` use FIX 4.2-style values (1=PartialFill, 2=Fill); Feature 002 describes FIX 4.4-style `ExecType=F` without an explicit two-column translation table (matching Contradiction 1).
- Recommended action: Designate `api-contracts.md` as the one file that may define SBE frame sizes and field layouts. Before any tech-design work begins: (a) resolve whether Feature 028 extends the fixed-size frame, introduces a variable-length frame variant, or carries audit fields out-of-band; (b) update `api-contracts.md` to include the resolved `MatchingCommand` and `MatchingEvent` layouts; (c) correct the `market-data` buffer formula in design.md to use the 16-byte header; (d) add `AdminCommand`/`AdminResponse` field tables; (e) add an explicit `MatchingEvent.execType (SBE)` → `ExecType (FIX 4.4 wire)` translation table.

---

**[T1-2] QuoteResponse (35=AJ) used as a server-to-dealer outbound message — FIX direction violation**
- Reviewers: fix (Conditions 3 and 4), rfq (implicit in workflow correctness — counter relay and done-away notification paths)
- Root cause: Two RFQ rules (TE-5 done-away notification; NEG step 3 counter relay) specify outbound FIX messages using `QuoteResponse` (35=AJ), which FIX 4.4 defines as a client-to-server message. Counterparty FIX engines that enforce message direction will reject these messages at the session layer, causing sequence number divergence and ResendRequest loops.
- Symptoms:
  - Rule TE-5: done-away notification to non-selected dealers uses 35=AJ (FIX reviewer Condition 3).
  - Rule NEG step 3: counter-quote relay to the targeted dealer uses 35=AJ (FIX reviewer Condition 4).
  - FIX session reviewer explicitly classifies this as a concrete session breakage risk (not theoretical): sequence will diverge under strict FIX engines, creating unrecoverable ResendRequest loops.
- Recommended action: Replace both outbound uses of 35=AJ with `QuoteStatusReport` (35=AI) carrying appropriate `QuoteStatus` and `Text` fields. If a deliberate non-standard extension is chosen instead, add a FIX certification disclosure note and document the exact counterparty engine behaviour that will be triggered. No tech-design for Feature 011 should begin until the message type decision is recorded in `api-contracts.md`.

---

**[T1-3] Feature index staleness blocks tooling and sprint planning**
- Reviewers: completeness (Conditions 2 and 3), consistency (Conditions 1–4)
- Root cause: `_index.md` files at the feature and parent level were not updated when `requirements.md` and `design.md` files were added or modified, leaving AC counts, design status flags, and feature descriptions out of sync with their authoritative documents.
- Symptoms:
  - Six features (018, 022, 025, 026, 028, 029) show "Not Designed" in `_index.md` but have complete `requirements.md` + `design.md` (completeness Condition 2).
  - AC count errors in four features: 007 (22 vs. actual 23), 011 (89 vs. actual 91), 004 (139 vs. actual 140), 009 (`_index.md` says 45, parent says 44, actual is 44) — completeness Condition 3, consistency Conditions 1–4.
  - Architecture `_index.md` describes "eight data-flow diagrams"; the file now contains 23 (consistency Condition 7).
  - `components/_index.md` sequencer row uses a bare directory link rather than an explicit `_index.md` link, inconsistent with all other rows (consistency Condition 8).
- Recommended action: Update all index files to match their authoritative documents before any tooling that reads `_index.md` is run. Specifically: correct the six "Not Designed" statuses; correct the four AC count errors; remove the stale "eight data-flow diagrams" count; fix the sequencer link. Make index-update a mandatory step in the feature-design workflow.

---

**[T1-4] RFQ allocation-free contract not enforced on the N-10 critical path**
- Reviewers: latency (Conditions 3 and 4), architecture (Condition NFR N-10 coverage, indirectly)
- Root cause: The N-10 NFR (allocation-free RFQ consumer thread in Topology B/C) is claimed to be met, but two data structures on the RFQ consumer thread have unspecified or incorrect implementations that would silently violate the contract if implemented naively.
- Symptoms:
  - `AnonymizationFilter` `quoteId → dealerSessionId` map type is unspecified; if implemented as `HashMap<Long, Integer>`, every `put()`/`get()` boxes both key and value on the RFQ consumer thread (latency Condition 3, Allocation Risk A-6).
  - `QuoteSelectionStrategy.rank()` returns `List<Quote>` with no allocation contract; a new strategy implementation can silently allocate a fresh `ArrayList<>` per call (latency Condition 4, Allocation Risk A-7).
- Recommended action: Before tech-design for Feature 011 begins, (a) name the concrete map type for `AnonymizationFilter` (e.g. Agrona `Long2IntHashMap`) in `design.md`; (b) add the same pre-allocated-reusable-list allocation contract to `QuoteSelectionStrategy.rank()` that `MatchingEngine.submit()` already carries. Both are design-document changes with no implementation cost, but if left unspecified they will silently produce GC under load in Topology B/C.

---

**[T1-5] `EventLogRelayServer` undocumented — Topology C session-layer recovery has a hidden dependency**
- Reviewers: architecture (high-priority recommendation, non-blocking flag), persistence (Condition 3 — relay backoff max unspecified, Condition 2 configuration gap)
- Root cause: Topology C session-layer recovery (Feature 009 Rule P-18, architecture §3.12) depends on an `EventLogRelayServer` hosted by the matching layer process, but this component has no ADR, no component overview, and no documented HA posture, failure detection protocol, or reconnect backoff maximum.
- Symptoms:
  - Architecture §3.12 references the relay but no design document covers it (architecture reviewer's highest-priority gap).
  - `market.persistence.event-log-relay.backoff-max-ms` is unspecified; an unbounded backoff could delay session-layer recovery beyond `market.session.recovery-timeout-seconds` (persistence configuration gap 2).
  - Relay's own failure modes (transient network partition between running relay and primary) are undocumented — market-data reviewer flagged the analogous relay gap for the market-data relay (market-data G-06), indicating this pattern recurs across subsystems.
- Recommended action: Author an ADR or component overview for `EventLogRelayServer` covering: protocol, failure detection, HA posture, reconnect backoff with explicit maximum, and behaviour on partition. Define `market.persistence.event-log-relay.backoff-max-ms` in the Feature 009 configuration table.

---

**[T1-6] Incremental market data declared in-scope but design describes full-snapshot only**
- Reviewers: architecture (Condition 5), completeness (Feature 026 index stale)
- Root cause: `constitution.md` §2 lists "incremental market data feed" as an in-scope v1 feature. ADR 007 and architecture §3.6 describe only a full-snapshot delivery model. ADR 007 notes the delta feed as "future work."
- Symptoms:
  - Architecture Condition 5: constitution and architecture are irreconcilable on this scope point.
  - Completeness reviewer confirms Feature 026 (`requirements.md` + `design.md` both present) is fully designed — but the index shows "Not Designed" and no architecture data flow covers the delta path.
- Recommended action: Make an explicit scope decision before tech-design begins: either (a) add an architecture §3.6a sequence diagram for `MarketDataIncrementalRefresh` (35=X) sourced from Feature 026's `BookDelta` design, or (b) update `constitution.md` to read "incremental market data feed — architectural groundwork in v1 (Feature 026 designed); wire delivery deferred to v2." Both paths are valid; the ambiguity is not.

---

## Tier 2 — Resolve Before Feature Complete

### RFQ Engine (Feature 011)

**[T2-1] COUNTERED quote cleanup on window-timer-fires-while-NEGOTIATING**
- Reviewers: rfq (Condition 1, Gap 1, Risk 1, Risk 3), persistence (Condition 2 — recovery path interacts)
- Root cause: The EXPIRED transition specification only handles cleanup for the negotiation-timer path (Rule NEG-6). The absolute window-timer path unconditionally moves the RFQ to EXPIRED without naming COUNTERED as a state requiring cleanup and dealer notification.
- Symptoms:
  - A targeted dealer in COUNTERED state receives no QuoteStatusReport on window-timer EXPIRED (rfq Gap 1).
  - The `selection-timeout-seconds < negotiation-timeout-seconds` race (rfq Risk 1) leaves a COUNTERED dealer with an open position and no notification.
  - `PerQuoteExpiryMonitor` does not monitor COUNTERED state (rfq Gap 1).
  - Recovery path for TRIGGERED_PENDING cascades (persistence Condition 2) and COUNTERED cleanup both involve "what terminal cleanup is done when the state machine reaches EXPIRED without a normal path" — the missing explicit specification creates an implementation ambiguity in both cases.
- Recommended action: Add an explicit rule to RF-LC (or as a sub-bullet of the EXPIRED/CANCELLED transitions): "On any EXPIRED or CANCELLED transition, all per-dealer quotes in COUNTERED, ACTIVE_TRADEABLE, or ACTIVE_INDICATIVE states receive terminal notification before the RFQ session object is recycled." Specify the per-dealer terminal state (QUOTE_EXPIRED for EXPIRED; WITHDRAWN for CANCELLED) and the FIX message (QuoteStatusReport with QuoteStatus=7 or QuoteStatus=17). Also explicitly state that the negotiation timer handle is cancelled before processing EXPIRED transitions (rfq Condition 2).

**[T2-2] W-3 window-close + PASS precedence rule missing**
- Reviewers: rfq (Gap 3)
- Root cause: Rule W-3 triggers window-close on any QuoteResponse except Cover; QuoteRespType=6 (PASS) satisfies this condition but is semantically a terminal cancellation event. No precedence rule resolves whether W-3 or TE-6 applies first.
- Recommended action: Add to W-3 or TE-6: "In W-3 mode, a QuoteResponse with QuoteRespType=6 (PASS) received while OPEN moves the RFQ directly to CANCELLED. The W-3 window-close logic does not apply when the triggering QuoteResponse is a PASS."

**[T2-3] `PerQuoteExpiryMonitor` events during NEGOTIATING state unspecified**
- Reviewers: rfq (Gap 2)
- Root cause: No rule confirms that QUOTE_EXPIRED_EARLY events are processed in NEGOTIATING state, nor what happens if the expiring quote is the last ACTIVE_TRADEABLE when the targeted dealer is in COUNTERED state.
- Recommended action: Add to Q-S-6: "PerQuoteExpiryMonitor events are processed in all RFQ session states (OPEN, QUOTES_PRESENTED, NEGOTIATING). In NEGOTIATING state, if the expiring quote is the last ACTIVE_TRADEABLE and the countered dealer's quote is in COUNTERED state, the RFQ transitions to EXPIRED per the COUNTERED cleanup rule [T2-1 above]."

**[T2-4] QuoteStatusRequest (35=a) has no handler**
- Reviewers: rfq (Gap 4), fix (implied by session gap review)
- Root cause: FIX 4.4 defines QuoteStatusRequest as a standard dealer/requester query message. The QuickFIX/J framework will receive 35=a without a registered handler.
- Recommended action: Add to RF-FIX: "QuoteStatusRequest (35=a) is rejected with BusinessMessageReject (35=j), BusinessRejectReason=3."

**[T2-5] QuoteRejectReason tag 300 value 9 used in Rule Q-S-1**
- Reviewers: fix (Condition 2), rfq (real-world convention correctly identified the distinction)
- Root cause: Rule Q-S-1 uses tag 300 value 9 (NotAuthorizedToQuoteSecurity), which belongs to tag 658. `api-contracts.md` correctly prohibits it in QuoteStatusReport but the requirements table contradicts that guidance.
- Recommended action: Update Rule Q-S-1 to use QuoteRejectReason=0 (Other) in QuoteStatusReport for authorization failures, consistent with `api-contracts.md`.

### Pre-Trade Validation (Feature 004)

**[T2-6] SellShortExempt (Side=6) eligibility unrestricted — silent regulatory exposure**
- Reviewers: pretrade (Condition 1, Gap 1)
- Root cause: Reg SHO Rule 201(b)(1)(iii) restricts the price-test exemption to designated participants. The design accepts Side=6 from any participant when `short-sell-enforcement=true` with no operator warning.
- Recommended action: Emit a WARN at startup when `short-sell-enforcement=true` and no market-maker eligibility check is configured. Add a `market.pre-trade.sell-short-exempt-requires-market-maker` flag (default false for backward compatibility).

**[T2-7] RFQ daily volume check (RF-N-4) covers requester only — asymmetric with position limit rule**
- Reviewers: pretrade (Condition 3, Gap 3)
- Root cause: RF-N-3 checks both requester and winning dealer for position limits; RF-N-4 checks the requester's daily cumulative notional but not the dealer's.
- Recommended action: Explicitly document whether dealer-side daily volume is intentionally excluded from RF-N-4. If excluded by design, add a comment in the requirements. If not intentional, add a parallel dealer check mirroring the RF-N-3 bilateral pattern.

**[T2-8] C-1 stop price equal-to-reference rejection text misleading for stop-sell orders**
- Reviewers: pretrade (Condition 5)
- Root cause: The rejection text "Stop price would trigger immediately" is correct for buy stops (`lastTradePx >= stopPx` triggers immediately at the reference price) but incorrect for sell stops (`lastTradePx <= stopPx` — equal price does not trigger immediately).
- Recommended action: Differentiate the rejection message by side, or explicitly document that the equal-price rejection is symmetric and intentional for sell stops with rationale.

**[T2-9] SUSPENDED instrument + in-progress RFQ sessions not specified**
- Reviewers: pretrade (Condition 4, Gap 4)
- Root cause: Rule I-1 specifies HALTED behaviour for in-progress RFQs (run to completion) but says nothing about SUSPENDED. HALTED and SUSPENDED have distinct operational semantics.
- Recommended action: Add an explicit rule: "When an instrument transitions to SUSPENDED, all active RFQ sessions are immediately cancelled via RfqEvent(RFQ_CANCELLED)."

**[T2-10] P-AGG-1 aggressiveness check against stale BestPriceCache during auction phases**
- Reviewers: pretrade (Gap 5)
- Root cause: During auction phases, `BestPriceCache` reflects the last CONTINUOUS-phase top-of-book, not the indicative auction price, causing P-AGG-1 to make incorrect accept/reject decisions.
- Recommended action: Add `market.pre-trade.aggressiveness.skip-during-auctions` (default true) — P-AGG-1 is skipped during non-CONTINUOUS auction states.

### Persistence and Recovery (Feature 009)

**[T2-11] Standby WatermarkStore fsync missing at promotion — orphan event exposure**
- Reviewers: persistence (Condition 1, Gap 1)
- Root cause: The standby's in-memory watermark is correct at promotion, but `WatermarkStore` on disk may lag by one command cycle. A crash of the newly promoted primary before processing its first new command produces a stale watermark, and the next recovery sees orphan event log entries without a valid RECOVERY_FENCE guard.
- Recommended action: Add an explicit step to the standby promotion sequence: "fsync `WatermarkStore` with the final applied position before the transport endpoint opens."

**[T2-12] Session event watermark fsync batch size unspecified**
- Reviewers: persistence (Gap 3)
- Root cause: At 10,000 events/second, overly coarse batching causes the session layer to re-process a full batch on crash, generating duplicate ExecutionReport delivery to FIX clients on ResendRequest.
- Recommended action: Specify maximum batch size and maximum wall-clock interval between watermark fsyncs. Add a `session.event.watermark.lag.events` metric.

**[T2-13] Matching-recovery-timeout + session-recovery-timeout=0 deadlock**
- Reviewers: persistence (Gap 5)
- Root cause: If `matching-recovery-timeout-seconds` fires and kills the matching process, the session layer — blocked waiting for RECOVERED — hangs indefinitely when `session.recovery-timeout-seconds=0` (unlimited).
- Recommended action: `MarketConfigValidator` should emit a WARN when `matching-recovery-timeout-seconds > 0` and `session.recovery-timeout-seconds = 0`, with guidance: `session.recovery-timeout-seconds >= matching-recovery-timeout-seconds + 60`.

**[T2-14] `market.rfq.recovery-timeout-seconds` referenced but undefined in Feature 009 config table**
- Reviewers: persistence (Cross-Feature Inconsistency 5, Configuration Gap 5)
- Root cause: The key is referenced in persistence config notes but does not appear in the Feature 009 configuration table.
- Recommended action: Add the key with its specification to the Feature 009 configuration table, or add an explicit cross-reference to the feature where it is defined.

### Market Data (Feature 006 / Feature 013)

**[T2-15] `BookChanged` domain model missing field-by-field breakdown**
- Reviewers: market-data (Condition 1)
- Root cause: `domain-model.md` describes `BookChanged` only as "carries up to `depth` price levels per side"; the full field layout exists only in `api-contracts.md`. Implementors reading the domain model in isolation will miss the `ORDER_COUNT` field-group extension.
- Recommended action: Add a `BookChanged` field table to `domain-model.md` or add an explicit cross-reference to `api-contracts.md`.

**[T2-16] Feature 013 Rule 4 body text references wrong AC ID (MDA-17 vs. MDA-18)**
- Reviewers: market-data (Condition 2, CI-03)
- Root cause: The `isHeld()` pre-publish fencing check is AC-MDA-18 in the table but the Rule 4 body text cites MDA-17.
- Recommended action: Correct the inline reference in Feature 013 Rule 4 body text to MDA-18.

**[T2-17] Relay depth-one limit absent from requirements.md; relay network partition behaviour unspecified**
- Reviewers: market-data (Condition 4, G-06)
- Root cause: The one-hop relay depth limit and startup validation exist only in `design.md`. `requirements.md` Rule D-09 does not state this constraint. Additionally, transient network partitions between a running relay and the primary produce undefined behaviour (stale snapshots vs. subscriber disconnection).
- Recommended action: Add Rule D-09a stating the one-hop depth constraint. Add a sub-rule specifying relay behaviour on upstream connection loss (recommended: relay closes subscriber connections after a configurable maximum stale interval).

**[T2-18] SnapshotIoThread Phase 2 failure during graceful shutdown not specified**
- Reviewers: persistence (Gap 4), market-data (G-01 — analogous encoding failure gap)
- Root cause: Phase 2 disk failure during the terminal shutdown snapshot is not specified. Normal error handling says "WARN + release buffer" but does not confirm whether the log-trimmer is notified or a retry occurs. If the log-trimmer is notified after a failed write, segments may be trimmed based on a snapshot that was never successfully written.
- Recommended action: Explicitly state: "Phase 2 failure during graceful shutdown logs WARN, does not notify the log-trimmer, and exits without retry."

### FIX and Session Layer (Feature 005)

**[T2-19] Feature 002 Rule 4 states orderId is never exposed — contradicts correct wire behaviour**
- Reviewers: fix (Condition 1)
- Root cause: Feature 002 Rule 4 identity rule #4 states "The `orderId` is never exposed to the client in FIX messages." `api-contracts.md` correctly states the binary orderId is transmitted as its decimal string representation in tag 37 (`OrderID`).
- Recommended action: Correct Feature 002 Rule 4 to: "The raw binary `orderId` integer is never transmitted as binary; it is exposed to the client only as its decimal string representation in tag 37 (`OrderID`)."

**[T2-20] MarketDataRequestReject (35=Y) MDReqID echo not explicitly stated**
- Reviewers: fix (Condition 5)
- Root cause: FIX 4.4 requires tag 262 to be echoed in `MarketDataRequestReject`. The design does not explicitly confirm this.
- Recommended action: Add an explicit statement in `api-contracts.md` that tag 262 (`MDReqID`) is echoed from the original request in all `MarketDataRequestReject` messages.

**[T2-21] Stop trigger + CoD report sequence race undocumented**
- Reviewers: fix (Session Gaps item 3)
- Root cause: If a stop order triggers while a CancelAll command is simultaneously queued (session disconnects during a stop trigger event), clients reconnecting via ResendRequest may encounter unexpected `ExecType=New` → `ExecType=Cancelled` for a stop that never matched. The FIFO behaviour is correct but undocumented.
- Recommended action: Document as a known race in the edge cases section of Feature 008 or Feature 007.

### Matching Engine (Feature 001 / Feature 007 / Feature 003)

**[T2-22] Cascading stop re-entry report ordering not specified recursively**
- Reviewers: matching (Condition 4, Gap 1)
- Root cause: Feature 007 Additional Context §4 guarantees that stop A's re-entry `ExecType=New` is enqueued before stop A's `submit()` call. For depth-N+1 cascades, the relative ordering of re-entry New reports vs. fill reports is not stated.
- Recommended action: Add to Feature 007 Additional Context §4: "This guarantee applies recursively. For each triggered stop at any cascade depth, the re-entry `ExecType=New` report is enqueued before that stop's `submit()` call, so a client always receives the re-entry acknowledgement before any fill reports from that triggered order."

**[T2-23] Cancel/replace of plain stop order with spurious LimitPx field unspecified**
- Reviewers: matching (Condition 1, Gap 2)
- Root cause: No AC or rule addresses what happens when a cancel/replace against a plain `OrdType=Stop` order includes a `Price` (LimitPx) field.
- Recommended action: Add to Feature 002 Rule 7 validation: "A cancel/replace requesting an `OrdType` change (e.g., Stop to StopLimit) is rejected with `OrderCancelReject`; `OrdType` cannot be modified via cancel/replace."

**[T2-24] Stop cascade worst-case wall-clock unbounded in operator documentation**
- Reviewers: latency (Condition 2, U-1, R-1), matching (Condition 4 references cascade depth)
- Root cause: The 400-burst bound (50 fan-out × 8 depth) is documented but no wall-clock estimate exists to help operators tune `fan-out-limit` against a latency SLA.
- Recommended action: Add to the operator configuration guide a worked example: "At 1 µs per `submit()` p99, a 400-burst ≈ 400 µs additional matching-thread latency." Specify a `getDeferredStopCount` gauge alert threshold.

**[T2-25] HOLD mode + COLLAR: arriving limit order collar evaluation not addressed**
- Reviewers: matching (Condition 5, Gap 3)
- Root cause: Rule R8 documents that held market orders are not subject to collar, but does not state whether an arriving limit order's own collar check is evaluated when crossing a held market order.
- Recommended action: Add one sentence to Rule R8: "When collar mode is active and an arriving limit order crosses a held market order, no collar evaluation occurs — the collar applies only to incoming market orders."

### Configuration Schema

**[T2-26] Multiple config keys referenced but absent from schema documentation**
- Reviewers: architecture (Conditions 3, 6; Configuration Schema Gaps 1–5), persistence (Configuration Gaps 1–5), market-data (Configuration Gaps — relay and sink keys), consistency (Condition 6 — key name/unit mismatch)
- Root cause: Config keys are scattered across feature documents and build notes without a single canonical schema table; several keys are referenced in one document but missing from the authoritative tables.
- Symptoms (combined list):
  - `market.sessions.tcp-keepalive-idle-seconds` — in success criterion #7, absent from schema (architecture Condition 3).
  - `market.sequencer.lease-check-on-write` — in ADR 010, absent from framework-patterns.md §8 (architecture gap).
  - `market.sequencer.drain-timeout-ms` — in architecture §3.14, absent from schema (architecture gap).
  - `market.persistence.audit-offline-max-hours` — in Feature 009 Rule P-07a, absent from schema (architecture gap).
  - `market.matching.market-order-collar.width-bps` — in framework-patterns.md §9, absent from §8 table (architecture gap).
  - `market.metrics.reporting-interval-ms` vs `market.metrics.reporting-interval-seconds` — architecture §5.9 uses the former with default 1000; framework-patterns.md uses the latter with default 10 (consistency Condition 6).
  - `market.persistence.event-log-relay.backoff-max-ms` — unspecified (persistence gap).
  - `market.rfq.recovery-timeout-seconds` — referenced but undefined (persistence gap).
  - Relay and sink keys for market-data (relay.upstream-host, relay.upstream-port, etc.) — in design.md, absent from requirements.md config table (market-data G-03).
- Recommended action: Designate `framework-patterns.md` §8 as the canonical config schema table. Conduct a single pass to add all missing keys. For the `reporting-interval` conflict, correct `architecture.md` §5.9 to use `market.metrics.reporting-interval-seconds` (default 10) as specified in the Java binding.

---

## Tier 3 — Documentation Gaps

| # | Area | Reviewer(s) | Gap | Recommended Fix |
|---|------|-------------|-----|-----------------|
| T3-1 | constitution.md NFR table | architecture | No RTO/RPO target for sequencer failover; N-10 citation in architecture §3.5a is wrong NFR | Add explicit sequencer failover NFR (or state it is subsumed); remove "(NFR N-10)" from §3.5a title (consistency Condition 5) |
| T3-2 | constitution.md §2 | architecture | Nanosecond timestamps committed for CAT/MiFID II RTS 25 but no feature documents clock source, capture stages, or SBE propagation | Specify which lifecycle stages are timestamped, using which clock source, and how timestamps propagate through SBE encoding |
| T3-3 | architecture.md | architecture | Admin command data-flow diagram missing; no sequence diagram for operator → AdminTransport → matching thread path | Add §3.5b sequence diagram for the admin command path |
| T3-4 | architecture.md | architecture, market-data | RFQ lifecycle has no sequence diagram in architecture.md; `PriceReference` event path not shown in any data-flow diagram | Add a §3.16 RFQ lifecycle sequence diagram; annotate the PriceReference edge in §3.2 |
| T3-5 | architecture.md | architecture | Drop-copy data flow not independently diagrammed | Add a §3.17 TradeCaptureReport / DropCopy data-flow diagram |
| T3-6 | api-contracts.md | fix | ExecID (tag 17) not listed in domain-model.md ExecutionReport entity field table (only in api-contracts.md) | Add ExecID to the domain-model ExecutionReport field table |
| T3-7 | api-contracts.md | fix | ExecType=Replace (OrdStatus carries fill state, not OrdStatus=5) deviation note not cross-referenced from ExecType mapping table | Add parenthetical in ExecType=Replace row pointing to OrdStatus deviation note |
| T3-8 | Feature 007 / ADR 003 | matching | ADR 003 still references `TreeMap`; Feature 001 design states `SortedLongKeyMap` replaces it | Update ADR 003 to reference `SortedLongKeyMap` |
| T3-9 | Feature 001 / java-conventions.md | matching | `StopEntry` pool sharing with `OrderStatePool` is ambiguous — same instance with cast, or separate pool? | Clarify in java-conventions.md whether `StopEntryPool` is the same object as `OrderStatePool` or a separate fixed-size pool |
| T3-10 | Feature 009 | persistence | "Recovery fence" terminology used for two distinct mechanisms: P-02 idempotency skip position and P-19 `RECOVERY_FENCE` sentinel | Rename the P-02 concept to "idempotency skip position" or "replay start position" in architecture.md |
| T3-11 | Feature 009 | persistence | AC-P-21 wording says "standby's watermark position after promotion matches primary's last written `lastAppliedCommandSeqNo`" — implies a communication protocol that does not exist | Reword to "the standby's last applied seqNo equals the primary's last log entry seqNo at handoff point N" |
| T3-12 | Feature 009 | persistence | P-08 duplicates session layer persistence summary from Feature 014 SL-01..SL-05; divergence risk over time | Add note to P-08 directing readers to Feature 014 SL-01..SL-05 as authoritative |
| T3-13 | Feature 009 | persistence | Rule P-20 (GTD recovery expiry) not cross-referenced from Feature 002 edge cases | Add cross-reference in Feature 002 edge cases to Feature 009 Rule P-20 |
| T3-14 | Feature 009 / Feature 007 | persistence | Cascading stop recovery path: synthetic commands limited to TRIGGERED_PENDING; cascade effects from those commands handled by normal stop trigger path — not explicitly stated | Add explicit statement to Rule P-14 |
| T3-15 | market-data overview.md | market-data | ORDER_COUNT-enabled per-level breakdown in overview.md is misleading (interleaved format described vs. non-interleaved actual layout in api-contracts.md) | Correct overview.md to reference the non-interleaved layout |
| T3-16 | market-data design.md | market-data | Error handling table missing: DepthCache-not-updated consequence of pool exhaustion; serialization failure path | Add both entries to design.md error handling table |
| T3-17 | market-data requirements.md | market-data | `market.data.book_changed.dropped` counter name not canonically listed | Add to requirements.md metrics table |
| T3-18 | market-data requirements.md | market-data | SUSPENDED state not explicitly covered in AC-MD-52 (only HALTED mentioned) | Expand AC-MD-52 to explicitly cover SUSPENDED |
| T3-19 | Feature 006 requirements.md | market-data | FOK zero-fill BookChanged suppression not explicitly stated in any rule | Add note to Rule D-02 or Rule D-08 |
| T3-20 | pre-trade Feature 004 | pretrade | `components/_index.md` sequencer link uses bare directory reference | Update to `[sequencer/](sequencer/_index.md)` (consistency Condition 8) |
| T3-21 | pre-trade Feature 004 | pretrade | RF-5 explicitly exempts quote prices from P-1 tick-size; for MiFID II RTS 1 venues this creates compliance reporting mismatches | Add per-instrument `rfq.tick-size-enforcement` flag |
| T3-22 | pre-trade Feature 004 | pretrade | N-3 position limit keyed on `(participantId, instrumentId)`; multi-session firms can exceed firm-level regulatory caps | Add `market.pre-trade.position-limit-scope` option (SESSION / FIRM) |
| T3-23 | Feature 011 | rfq | `done-away-notification=false` startup WARN understates MiFID II RTS 24/27 regulatory impact | Strengthen WARN text to note that for MiFID II-regulated multi-dealer instruments this should be treated as mandatory |
| T3-24 | Feature 011 | rfq | AUTO_BEST + DEALER_QUANTITY startup WARN references `FULL_OR_NOTHING` and `REQUESTER_QUANTITY` — undefined enum values | Correct WARN to reference valid enum values (EXACT is the appropriate alternative) |
| T3-25 | Feature 011 | rfq | Rule TE-4 note references NEGOTIATING where it means QUOTES_PRESENTED | Correct state name in note |
| T3-26 | Feature 011 | rfq | TE-9 note says QuoteRespType=5 (Expired) — value 5 is DoneAway; value 3 is Expired | Correct to "QuoteRespType=5 (DoneAway)" |
| T3-27 | Feature 011 | rfq | W-4 narrative paragraph describes intermediate QUOTES_PRESENTED state inconsistent with the note's "single EXPIRED transition" formulation | Align narrative paragraph with the note's formulation |
| T3-28 | Feature 011 | rfq | done-away-notification=false + FULL_DISCLOSURE anonymization creates dealer/requester identity asymmetry | Extend MarketConfigValidator WARN to note the asymmetry |
| T3-29 | Feature 018 design.md | completeness | Broken link to `../009-session-recovery/requirements.md`; correct path is `../009-persistence/requirements.md` | Correct the link before Feature 018 tech-design begins |
| T3-30 | java-conventions.md | latency | `clOrdId → orderId` secondary index uses `HashMap<String, Long>` — `Long` boxing on each put (session thread, not hot path) | Track as v2 item; use `Object2LongHashMap<String>` (Agrona) |
| T3-31 | java-conventions.md | latency | Topology A expected GC behaviour not documented | Add a brief note on expected GC frequency at representative order rates |
| T3-32 | Feature 010 / Feature 001 | latency | `System.nanoTime()` sampling cost not listed in Allocation Contract appendix | Add "2 × ~30 ns = ~60 ns at sample rate N" to the appendix |
| T3-33 | Feature 004 | pretrade | Audit log entries should include the specific rule ID that fired (IR-3) to prevent P-3 being cited in place of P-AGG-1 | Add rule-ID field to audit log entry schema |
| T3-34 | Feature 027 / Feature 004 | pretrade | OTR monitoring scope not explicitly stated as deferred to Feature 027 in Feature 004 | Add a scope note to Feature 004 pre-trade pipeline: "OTR enforcement is handled by Feature 027" |
| T3-35 | Feature 020 / Feature 004 | pretrade | Kill switch account-scope interaction with pre-trade A-1 check not specified | Clarify whether account-scoped kill switch enforcement requires a corresponding pre-trade check in v1 |

---

## Cross-Cutting Compound Risks

**[CR-1] Unbounded stop cascade latency + Log4j2 BLOCK strategy compounds to unbounded matching-thread stall**
- Contributing issues: T2-24 (stop cascade wall-clock unbounded), latency Condition 5 (Log4j2 BLOCK on session thread)
- Combined risk: The latency reviewer flags that a saturated Log4j2 ring buffer can park a session thread for multiple milliseconds, increasing MPSC queue depth. If the matching thread is simultaneously processing a worst-case 400-stop cascade (T2-24, up to ~400 µs at 1 µs per submit), any orders queued during that period experience both the cascade delay and the elevated queue depth from the blocked session thread. The combination produces a latency spike that may appear as a single anomaly in p99 measurement but is structurally predictable under concurrent burst conditions on a thin-book instrument.
- Assessment: HIGH — both contributors are independently conditions; together they produce an operator-observable p99 outlier that cannot be attributed to a single cause without documentation.
- Mitigation: Resolve T2-24 (document the cascade wall-clock bound), and separately switch the session-thread Log4j2 appender to `asyncQueueFullPolicy=Discard` (as already used on the matching thread) with a metric for discarded session-thread log lines.

**[CR-2] COUNTERED quote cleanup gap + timer race creates unnotified open dealer positions under normal configuration**
- Contributing issues: T2-1 (COUNTERED cleanup on EXPIRED), rfq Risk 1 (selection-timeout-seconds < negotiation-timeout-seconds)
- Combined risk: Risk 1 is documented as a WARN (not startup-fatal). Under the default configuration — `allow-negotiation=true`, `selection-timeout-seconds` and `negotiation-timeout-seconds` both set — the race occurs in normal operations near the end of the selection window. The COUNTERED cleanup gap (T2-1) means the targeted dealer holds an open position with no notification. This is not a theoretical edge case; it is the standard late-negotiation scenario at a production venue.
- Assessment: BLOCKING for Feature 011 implementation — the WARN alone is insufficient; the cleanup gap must be specified before implementation (T2-1) and the validator should enforce `selection-timeout-seconds > negotiation-timeout-seconds + configurable-buffer` as a FATAL in regulated deployment modes.

**[CR-3] WatermarkStore fsync gap at promotion + session watermark batch ambiguity produces duplicate audit records under cascade failure**
- Contributing issues: T2-11 (WatermarkStore fsync at promotion), T2-12 (session event watermark fsync batch)
- Combined risk: A newly promoted primary crashes before its first command and before fsyncing its WatermarkStore (T2-11). Orphan event log entries have no RECOVERY_FENCE guard. Simultaneously, the session layer's coarse watermark batch means several ExecutionReports were delivered but not fsynced. On recovery, these events are re-processed and the session layer re-delivers duplicate fill reports to clients, who can reconstruct them as real fills via ResendRequest. The combination creates a scenario where trade records appear in the audit log, are delivered to clients, but are then duplicated — potentially triggering duplicate settlement instructions.
- Assessment: HIGH — each contributor is a condition independently; together they create a narrow but well-defined window for duplicate regulatory trade records.

**[CR-4] MatchingCommand wire format conflict + Feature 028 audit trail dependency chain blocks multiple downstream features**
- Contributing issues: T1-1 (wire format conflict), completeness Conditions 1 and 2
- Combined risk: Feature 028 (Order Audit Trail) depends on an extended `MatchingCommand` and `MatchingEvent` that conflict with `api-contracts.md`. Features 022 (Trade Bust), 029 (EOD Processing), and 015 (Audit HA) all depend on Feature 028's infrastructure. If tech-design for any of these begins before T1-1 is resolved, the SBE schema will be designed against an inconsistent specification, requiring redesign of every component that processes `MatchingCommand` or `MatchingEvent` once the conflict is resolved. The dependency graph (features 022, 029, 015 → 028 → 009 → api-contracts.md) means a single unresolved wire format decision cascades to five feature tech-designs.
- Assessment: BLOCKING — T1-1 is already classified as a blocker; this compound risk clarifies the blast radius.

---

## Coverage Blind Spots

The following subsystems received no dedicated review checklist attention and are not covered by any of the ten review files. Issues in these areas may exist but were not surfaced.

| Area | Notes |
|------|-------|
| Feature 016 — Market Phases and Auctions (correctness detail) | The completeness reviewer confirmed the design is present and well-structured but performed no rule-by-rule validation. No dedicated auction matching or uncrossing algorithm reviewer was included. |
| Feature 017 — Drop Copy | TradeCaptureReport mapping was noted as present by the completeness reviewer but no FIX or protocol validator checked the drop-copy specific FIX message field requirements. |
| Feature 022 — Trade Bust / Correction | Completeness confirmed the design is present. No reviewer validated the correction workflow rules (TB-1..TB-19+), the risk accumulator adjustment path, or the amended ExecutionReport FIX encoding. |
| Feature 027 — Rate Limiting and OTR | The completeness reviewer confirmed 30 ACs; no dedicated rate-limiting or OTR compliance reviewer was included. The pre-trade reviewer raised OTR scope questions but did not validate Feature 027 rules. |
| Feature 023 — Iceberg Orders | Completeness confirmed design is present. No reviewer validated the DISPLAY_FIRST vs. SAME_PRIORITY priority semantics against the matching engine rules, nor the market data display interaction. |
| Feature 025 — Peg Orders | Completeness confirmed design is present. No reviewer validated synchronous repricing correctness, peg order behaviour during auction phase transitions, or interaction with SMP. |
| Feature 029 — End-of-Day Processing | Completeness confirmed design is present. No reviewer validated EOD_CUT marker durability, CancelAll(Day) sequencing, or settlement position computation. |
| Security / Authentication | No reviewer examined participant authentication beyond FIX `SenderCompID` identity. TLS configuration, certificate validation, and session-key rotation are unreviewed. |
| Operational Runbook | No reviewer assessed whether the documented configuration parameters and failure scenarios are sufficient to write an operator runbook. Gaps in config documentation (T2-26) indicate this would surface additional issues. |

---

## Individual Review Summary

| Reviewer | Status | Blocking | Conditions | Notes |
|----------|--------|----------|------------|-------|
| matching-algorithm-validator | APPROVED WITH CONDITIONS | 0 | 5 | Strong coverage of SMP matrix, FOK dry-run, stop cascades; 3 internal contradictions flagged |
| fix-standard-validator | APPROVED WITH CONDITIONS | 0 | 6 | 35=AJ direction violation is the primary risk; all FIX version attributions correct |
| rfq-workflow-validator | APPROVED WITH CONDITIONS | 0 | 6 | COUNTERED cleanup gap and W-3/PASS precedence are the key correctness issues; 7 config risks documented |
| consistency-checker | APPROVED WITH CONDITIONS | 0 | 8 | All gaps are documentation-only; no broken cross-references; config key naming conflict found |
| pretrade-validation-expert | APPROVED WITH CONDITIONS | 0 | 5 | 6 gaps found including MiFID II and Reg SHO regulatory compliance concerns; 6 interaction risks documented |
| low-latency-reviewer | APPROVED WITH CONDITIONS | 0 | 5 | Hot path is well-specified; 2 allocation risks on RFQ consumer thread (N-10 path); cascade wall-clock unbound |
| architecture-reviewer | APPROVED WITH CONDITIONS | 0 | 6 | EventLogRelayServer is highest-priority gap; incremental market data scope conflict; admin path undiagrammed |
| persistence-recovery-validator | APPROVED WITH CONDITIONS | 0 | 4 | WatermarkStore fsync at promotion is the key correctness gap; session watermark batch size unspecified |
| market-data-validator | APPROVED WITH CONDITIONS | 0 | 5 | Buffer size formula off by 8 bytes is the implementer-trap bug; MDA-17/18 numbering collision |
| feature-completeness-reviewer | APPROVED WITH CONDITIONS | 1 | 3 | Feature 028 wire format conflict is the blocking condition; 6 stale "Not Designed" statuses; 1 broken link |