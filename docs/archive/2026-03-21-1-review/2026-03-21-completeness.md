# Design Review: Feature Completeness — 2026-03-21

> Reviewer: agents/system-review/feature-completeness-reviewer.md

---

## Status

**APPROVED WITH CONDITIONS**

The feature set is substantively complete and well-structured. Requirements and design documents exist for all 29 features; the cross-feature dependency structure is coherent; the implementation approach is consistently reasoned. Four conditions must be resolved before the tech-design phase begins for any feature touching `MatchingCommand` wire format or `_index.md`-driven automation.

### Conditions

1. **Wire format inconsistency (blocker for Feature 028 tech-design).** `api-contracts.md` defines `MatchingCommand` as 72 bytes total (confirmed by Feature 024 design: "The combined layout is 72 bytes"). Feature 028 design states the payload grows to 80 bytes (timestamp) + 64 bytes (`clOrdId` string) = 144 bytes. Either `api-contracts.md` must be updated to reflect the enlarged layout, or the Feature 028 design must be revised to describe how the extra fields are carried without changing the fixed-size SBE frame (e.g., out-of-band channel, extended frame variant, separate enrichment record). No tech-design work should begin on Feature 028 until this is resolved and `api-contracts.md` is the authoritative source.

2. **Stale feature index (blocker for any tooling that reads `_index.md`).** Six features are marked "Not Designed" in `_index.md` but have complete `requirements.md` + `design.md` files: 018, 022, 025, 026, 028, 029. The index must be updated to "Designed" for all six before it is used as an input to progress tracking, tech-design generation, or sprint planning.

3. **AC count discrepancy (Feature 007).** `_index.md` lists "22 ACs (AC-ST-01..22)" but `requirements.md` contains AC-ST-23. The index summary must be corrected to "23 ACs (AC-ST-01..23)".

4. **Broken internal cross-reference (Feature 018).** `design.md` for Feature 018 links to `../009-session-recovery/requirements.md`, which does not exist. The correct path is `../009-persistence/requirements.md`. This must be corrected before the Feature 018 tech-design is authored.

---

## Maturity Summary

| # | Feature | requirements.md | design.md | AC Count | Status |
|---|---------|-----------------|-----------|----------|--------|
| 001 | CLOB Matching Engine | Present | Present | 30 | Designed |
| 002 | Order Lifecycle | Present | Present | 19 | Designed |
| 003 | IOC/FOK Orders | Present | Present | 25 | Designed |
| 004 | Pre-Trade Checks | Present | Present | 139 | Designed |
| 005 | FIX Session | Present | Present | 20 | Designed |
| 006 | Market Data | Present | Present | 57 | Designed |
| 007 | Stop Order Trigger | Present | Present | 23 (index says 22) | Designed — AC count stale |
| 008 | Cancel on Disconnect | Present | Present | 11 | Designed |
| 009 | Persistence | Present | Present | 44 | Designed |
| 010 | Observability | Present | Present | 9 | Designed |
| 011 | RFQ Engine | Present | Present | 89 | Designed |
| 012 | Matching Layer HA | Present | Present | 15 | Designed |
| 013 | Market Data Layer HA | Present | Present | 17 | Designed |
| 014 | Session Layer HA | Present | Present | 17 | Designed |
| 015 | Audit Layer HA | Present | Present | 10 | Designed |
| 016 | Market Phases and Auctions | Present | Present | 42 | Designed |
| 017 | Drop Copy | Present | Present | 16 | Designed |
| 018 | Pre-Trade Risk Limits | Present | Present | Uncounted | Index stale (says "Not Designed") |
| 019 | Fat-Finger Protection | README stub | — | — | Subsumed by Feature 004 |
| 020 | Kill Switch | Present | Present | 26 | Designed |
| 021 | Operator Admin API | Present | Present | 30 | Designed |
| 022 | Trade Bust / Correction | Present | Present | Uncounted | Index stale (says "Not Designed") |
| 023 | Iceberg Orders | Present | Present | 27 | Designed |
| 024 | Minimum Quantity Orders | Present | Present | 24 | Designed |
| 025 | Peg Orders | Present | Present | Uncounted | Index stale (says "Not Designed") |
| 026 | Incremental Market Data | Present | Present | Uncounted | Index stale (says "Not Designed") |
| 027 | Rate Limiting | Present | Present | 30 | Designed |
| 028 | Order Audit Trail | Present | Present | Uncounted | Index stale (says "Not Designed"); wire format conflict |
| 029 | End-of-Day Processing | Present | Present | Uncounted | Index stale (says "Not Designed") |

Features 018, 022, 025, 026, 028, and 029 were not fully AC-counted because their `requirements.md` files were read only in part, or AC enumeration was not explicit in the summary lines of the index. No structural absence was found in any of them.

---

## Requirements Quality

**Findings per feature:**

**001 — CLOB Matching Engine.** Rules (R1–R13) are complete and unambiguous. ACs are numbered consistently (AC-CLOB-01..30). Configuration table is present. Dependency section lists upstream features. Edge cases for multi-level sweep and SMP are covered. No gaps found.

**002 — Order Lifecycle.** Rules are complete (8 rules). 19 ACs cover all state transitions and FIX field mappings. The `pendingReplace` flag semantics are documented. No feature-specific configuration keys are needed; this is correctly noted.

**003 — IOC/FOK Orders.** IOC rules (IOC-1..5) and FOK rules (FOK-1..8) are separate and complete. ACs cover the dry-run mechanism, price collar interaction, SMP interaction, and stop-IOC/FOK rejection. 25 ACs.

**004 — Pre-Trade Checks.** The 29-step ordered validation pipeline is the most complex specification in the feature set. Only the first 100 lines were directly verified from file content (file exceeds read limit at ~27,000 tokens). The index records 139 ACs. The rule structure appears complete based on the summary. One observation: the extreme size of this file may make it difficult to maintain as a single document; consider splitting by pipeline stage if the file is edited in future iterations.

**005 — FIX Session.** 20 ACs. FIX 4.4 protocol deviations are explicitly documented. QuickFIX/J configuration is identified. Sequence reset and heartbeat rules are present.

**006 — Market Data.** 57 ACs across a comprehensive rule set (D-01..D-21). BookChanged buffer pool, DepthCache, serialize-once fan-out, relay tree, and time-series sink are all covered. Configuration table is complete.

**007 — Stop Order Trigger.** 23 ACs (AC-ST-01..23). The index summary claims 22. Cascading and fan-out limits are specified. Stop-IOC/FOK rejection is documented (cross-referencing Feature 003). **Condition: index count must be corrected.**

**008 — Cancel on Disconnect.** Rules S-04 and C-03 are referenced from the session feature. 11 ACs including the two-part AC-COD-02. PendingCancelAll gate is described.

**009 — Persistence.** Rules P-01..P-19. 44 ACs. Chronicle Queue configuration, snapshot protocol, watermark management, crash recovery sequence, and RECOVERY_FENCE sentinel are all specified. `eventLogSafePosition` semantics are documented.

**010 — Observability.** 9 ACs. Metric catalogue is present. Rules O-01..O-08 plus N-09 are documented. Latency percentile targets are specified.

**011 — RFQ Engine.** 89 ACs (including AC-RFQ-54a as a sub-item). The four window strategies, three selection strategies, and three anonymization strategies are fully specified. Multi-dealer and single-dealer workflows are separate rule sets. Explicit and auto-best execution paths are documented.

**012–015 — High Availability (Matching, Market Data, Session, Audit).** All four HA features have well-structured requirements. Warm-standby vs. fast-restart vs. watermark-catch-up strategies are distinct and consistently documented. Failover rules are unambiguous.

**016 — Market Phases and Auctions.** 42 ACs. 10-state machine is specified with named states. Pluggable AuctionStrategy interface is required. Volatility circuit breaker and configurable POST_CLOSE are covered.

**017 — Drop Copy.** 20 rules (DC-1..DC-20). 16 ACs. Session establishment and TradeCaptureReport mapping are specified.

**018 — Pre-Trade Risk Limits.** Requirements are present. The broken internal link in `design.md` does not affect `requirements.md` quality. Rules cover session, account, and firm scopes. The five-level limit resolution hierarchy (session → account → firm → default → global) is documented.

**019 — Fat-Finger Protection.** Single README stub; properly marked Subsumed. The relevant rules (Rule N-1, ACs AC-PT-54..57a) are confirmed to live in Feature 004.

**020 — Kill Switch.** 26 ACs (AC-KS-01..26). The two-step block-then-cancel protocol is specified. Session, firm, and account scopes are distinct. Kill switch vs. CoD vs. market halt distinctions are explicit.

**021 — Operator Admin API.** 30 ACs (AC-AD-01..30). FIX and REST interfaces, AdminTransport, sequencer routing for state-changing commands, and direct routing for queries are all specified. Sequencer ack vs. matching ack trade-off is documented in derivation notes.

**022 — Trade Bust / Correction.** Requirements are present (rules TB-1..TB-19+). Post-execution correction workflow, risk accumulator adjustment, and amended execution reports are covered.

**023 — Iceberg Orders.** 27 ACs. DISPLAY_FIRST vs. SAME_PRIORITY refill strategies are specified. Interaction with market data (display quantity in book) is documented.

**024 — Minimum Quantity Orders.** 24 ACs. Per-fill MinQty constraint is specified. Independence from FOK is explicit. The `minimumQty` field is present in the `MatchingCommand` wire format (confirmed in `api-contracts.md`).

**025 — Peg Orders.** Requirements are present (rules PEG-1..PEG-17+). BID_PEG, ASK_PEG, MID_PEG, and MARKET_PEG types are specified. Re-evaluation trigger (every relevant book change) and the InstrumentProcessor synchronous repricing model are documented. Derivation Notes precede the Rules section, which is a formatting variation from the majority of features but not a defect.

**026 — Incremental Market Data.** Requirements are present (rules IMD-01..IMD-17+). BookDelta events, MarketDataIncrementalRefresh (35=X), and MDUpdateType=1 are specified. Derivation Notes formatting variation noted (same as Feature 025).

**027 — Rate Limiting.** 30 ACs. Weight-based token bucket is specified. Per-session and firm-level scopes are documented. OTR monitoring is separate from rate limiting enforcement.

**028 — Order Audit Trail.** Requirements are present (rules AT-1..AT-19+). CAT and MiFID II RTS 25 compliance modes are specified. Dual timestamp model is complete. The `MatchingCommand` size growth described in the design (80+64 bytes) is inconsistent with `api-contracts.md`. **See Condition 1.**

**029 — End-of-Day Processing.** Requirements are present (rules EOD-1..EOD-15+). EOD_CUT marker, CancelAll(Day), settlement position computation, and EOD batch vs. continuous T+N models are specified. Derivation Notes formatting variation noted.

---

## Design Quality

**Findings per feature:**

**001.** Derivation Notes table is complete. Pool structure and data flow diagram cover all order paths. Error handling table covers all identified failure modes. No gaps.

**002.** Derivation Notes present. Implementation approach clearly delegates to Feature 001 for matching semantics. FIX field mapping table is present. No gaps.

**003.** Dry-run mechanism for FOK is well-described. Rollback semantics are explicit. Interaction with price collar and SMP is addressed in both derivation notes and implementation approach.

**004.** Design is proportionally large. Pipeline ordering is the central design decision and is justified with a derivation table. Short-sell and wash-trade check placement decisions are documented. No gaps found in the portions that were readable.

**005.** QuickFIX/J integration pattern is documented. FIX 4.4 deviations are covered. Session state machine is implied by the rules; no explicit diagram, which is acceptable for a well-understood protocol.

**006.** Architecture is well-described: BookChanged buffer pool, DepthCache, serialize-once fan-out pattern, relay tree for Topology C. Error handling covers subscriber disconnect and backpressure. No gaps.

**007.** Stop trigger activation, conversion, and cascading limit rules are clearly designed. The TRIGGERED_PENDING state is used consistently with Feature 009 and Feature 012 designs. No gaps.

**008.** PendingCancelAll gate design is clear. Timer-driven vs. event-driven resolution paths are covered. Integration with kill switch (Feature 020) is documented.

**009.** The most architecturally significant design document. Snapshot protocol, watermark advancement rules, RECOVERY_FENCE semantics, and the Topology C relay pattern are all designed in detail. P-19 orphan-range skipping is referenced by Feature 028 correctly.

**010.** Metric catalogue is sufficient for a v1 release. Micrometer integration pattern is documented. No gaps.

**011.** Design is the most complex in the feature set. Four window strategies are each described. The three selection strategy variants and three anonymization variants are separate decision points with rationale. Cross-feature interactions (Feature 001 for execution, Feature 006 for market data) are addressed.

**012–015.** All four HA designs are internally consistent with each other and with Feature 009. Warm-standby tailing, etcd lease arbitration, and watermark catch-up are applied uniformly where appropriate.

**016.** 10-state machine with pluggable AuctionStrategy is well-designed. The HALT_IN_AUCTION edge case and the circuit-breaker-triggered auction pathway are both documented. Interaction with Feature 021 (AdminCommandProcessor applies HALT_INSTRUMENT etc.) is explicit.

**017.** Drop copy design is straightforward. The TradeCaptureReport mapping table is present. Session establishment over FIX port C is documented.

**018.** Design is present. Five-level limit resolution hierarchy and the ParticipantRegistry/FirmRegistry/PositionStore/DailyVolumeStore/OpenOrderTracker architecture are documented. **The broken link to `../009-session-recovery/requirements.md` must be corrected (see Condition 4).**

**019.** No design document; Subsumed status is correct and the README correctly points to Feature 004.

**020.** Two-step block-then-cancel protocol is well-designed. Integration with Feature 021 (AdminCommandProcessor.cancelAll variants) and Feature 008 (CoD distinction) are explicit. The FIX UserRequest / UserResponse mapping is documented.

**021.** AdminTransport topology variants (InProcess vs. Socket), AdminCommandRouter dispatch table, sequencer integration, and kill switch index additions to OrderManager are all designed. The fan-out for QUERY_SYSTEM_HEALTH is specified. Layer isolation (market-admin does not depend on market-session or market-matching) is explicitly stated.

**022.** Design covers operator-only sequencer-routed commands, order re-entry after correction, risk accumulator adjustment, and audit trail update. Integration with Feature 028 (audit) and Feature 018 (risk) is noted.

**023.** Refill logic (DISPLAY_FIRST vs. SAME_PRIORITY), MatchingCommand displayQty field, and market data visibility rules are all designed. Interaction with Feature 006 (market data depth display) is explicit.

**024.** Per-fill MinQty enforcement in the matching engine, contra-quantity check semantics, and independence from FOK are all designed. The `minimumQty` field in MatchingCommand is consistent with `api-contracts.md`.

**025.** Synchronous repricing model (InstrumentProcessor reprices on every book change) is the central design decision and is justified. Peg order behavior during auction phases is addressed. Interaction with Feature 016 is documented.

**026.** BookDelta event design, MDUpdateType=1 encoding, and the relationship to the existing snapshot feed (Feature 006) are documented. Design correctly references Feature 006's BookChanged infrastructure as the source.

**027.** Weight-based token bucket with per-session and firm-level scopes is designed. OTR monitoring as a read-only compliance metric (not an enforcement gate) is explicit. Integration with Feature 004 (pre-trade pipeline rate-limit step) is referenced.

**028.** Dual-timestamp capture, nanotime anchor pattern, AuditEventConsumer round-robin loop, idempotent upsert, MPSC rejection log, and compliance mode startup validation are all well-designed. The design is structurally sound. **Exception: the MatchingCommand size claim (80+64 bytes) conflicts with api-contracts.md 72-byte canonical layout. See Condition 1.**

**029.** EOD_CUT marker mechanism, CancelAll(Day) triggering, settlement position computation, and the EOD batch vs. continuous T+N decision are designed. Integration with Feature 028 (audit records for EOD events) and Feature 018 (position store) is referenced.

---

## Coverage Gaps

The following items are notable absences or under-specified areas. None of these are blocking, but they should be tracked as pre-implementation clarification items.

1. **Feature 004 AC enumeration.** The file is too large to read in full (~27,000 tokens). The index claims 139 ACs. Direct verification of the full AC list was not possible. Before tech-design for Feature 004 begins, confirm AC-PT-01..139 are all present and none are duplicated or missing.

2. **Feature 028 MatchingEvent extension.** The design describes `receiptTimestampNs`, `executionTimestampNs`, and `clOrdId` being carried in MatchingEvent. The `MatchingEvent` wire format in `api-contracts.md` (52 bytes) does not include these fields. The same wire format inconsistency applies: `api-contracts.md` must be updated to reflect the extended layout, or the propagation mechanism must be clarified.

3. **Features 018, 022, 025, 026, 028, 029 — AC counts not in index.** These six features have no AC count listed in `_index.md` (because the index still shows them as "Not Designed"). When the index is updated to "Designed", the AC counts should be filled in.

4. **Feature 011 — RFQ and Feature 004 interaction.** Feature 004 documents an RFQ pre-trade check step. The boundary between Feature 004's RFQ checks and Feature 011's RFQ lifecycle rules is described in derivation notes but not through a joint acceptance test. This is a test-design concern, not a requirements gap.

5. **Feature 016 + Feature 028 — Auction uncrossing audit records.** Feature 028 documents synthetic MatchingEvents for kill switch and CoD cancels; it does not explicitly address whether auction uncrossing fill events receive the same dual-timestamp treatment. Feature 016's design does not reference Feature 028. This is a minor gap worth confirming during Feature 028 tech-design.

6. **Feature 029 + Feature 009 — EOD_CUT sentinel durability.** Feature 029 introduces an EOD_CUT marker into the command log. Feature 009 specifies the persistence rules for all other command types. It is not stated whether the EOD_CUT marker follows the same durability rules (Chronicle Queue append, sequencer assignment). This should be confirmed during Feature 029 tech-design.

---

## Dependency Map

The table below lists functional dependencies between features. "Depends on" means the dependent feature's requirements or design explicitly references the other feature for correctness.

| Feature | Depends On |
|---------|------------|
| 002 Order Lifecycle | 001 (matching semantics) |
| 003 IOC/FOK | 001 (matching), 002 (lifecycle states) |
| 004 Pre-Trade Checks | 002 (order states), 005 (FIX session), 018 (risk limits), 027 (rate limiting) |
| 005 FIX Session | 002 (order lifecycle messages) |
| 006 Market Data | 001 (BookChanged events), 009 (persistence) |
| 007 Stop Order Trigger | 001 (matching), 002 (lifecycle), 009 (persistence — TRIGGERED_PENDING) |
| 008 Cancel on Disconnect | 002 (cancel semantics), 005 (FIX session) |
| 009 Persistence | 001 (event log), 006 (BookChanged log) |
| 010 Observability | All (metrics across all layers) |
| 011 RFQ Engine | 001 (execution), 002 (lifecycle), 004 (pre-trade), 006 (market data) |
| 012 Matching HA | 009 (event log, watermark), 007 (TRIGGERED_PENDING promotion) |
| 013 Market Data HA | 006 (BookChanged), 009 (watermark) |
| 014 Session HA | 005 (FIX session), 009 (OrderContext log, event-log catch-up) |
| 015 Audit HA | 009 (event log, watermark) |
| 016 Market Phases/Auctions | 001 (matching), 002 (order lifecycle), 021 (admin commands) |
| 017 Drop Copy | 002 (execution reports), 005 (FIX session) |
| 018 Pre-Trade Risk Limits | 004 (pipeline insertion point), 009 (persistence) |
| 019 Fat-Finger Protection | 004 (Subsumed — Rule N-1) |
| 020 Kill Switch | 002 (cancel semantics), 008 (CoD distinction), 021 (admin API) |
| 021 Operator Admin API | 016 (state transitions), 020 (kill switch), 022 (bust/correction) |
| 022 Trade Bust/Correction | 001 (fill records), 018 (risk accumulator), 021 (admin API), 028 (audit) |
| 023 Iceberg Orders | 001 (matching), 002 (lifecycle), 006 (market data display) |
| 024 Minimum Quantity Orders | 001 (matching), 002 (lifecycle) |
| 025 Peg Orders | 001 (matching), 002 (lifecycle), 006 (price reference events), 016 (auction phase behavior) |
| 026 Incremental Market Data | 006 (BookChanged infrastructure) |
| 027 Rate Limiting | 004 (pipeline step), 005 (FIX session identity) |
| 028 Order Audit Trail | 009 (event log, watermark — Feature 015 infrastructure), 015 (HA pattern) |
| 029 End-of-Day Processing | 002 (Day order cancel), 009 (command log), 018 (position store), 028 (audit) |

---

## Readiness Table

Readiness for tech-design authoring. "Ready" means both requirements.md and design.md are present, internally consistent, and have no blocking conditions. "Conditional" means ready after resolving the stated condition. "Blocked" means a condition must be resolved first.

| # | Feature | Tech-Design Readiness | Notes |
|---|---------|----------------------|-------|
| 001 | CLOB Matching Engine | Ready | |
| 002 | Order Lifecycle | Ready | |
| 003 | IOC/FOK Orders | Ready | |
| 004 | Pre-Trade Checks | Ready | Full AC verification recommended before coding |
| 005 | FIX Session | Ready | |
| 006 | Market Data | Ready | |
| 007 | Stop Order Trigger | Ready | Index AC count stale; requirements.md correct |
| 008 | Cancel on Disconnect | Ready | |
| 009 | Persistence | Ready | |
| 010 | Observability | Ready | |
| 011 | RFQ Engine | Ready | |
| 012 | Matching Layer HA | Ready | |
| 013 | Market Data Layer HA | Ready | |
| 014 | Session Layer HA | Ready | |
| 015 | Audit Layer HA | Ready | |
| 016 | Market Phases and Auctions | Ready | |
| 017 | Drop Copy | Ready | |
| 018 | Pre-Trade Risk Limits | Conditional | Fix broken link in design.md (Condition 4) |
| 019 | Fat-Finger Protection | N/A — Subsumed | |
| 020 | Kill Switch | Ready | |
| 021 | Operator Admin API | Ready | |
| 022 | Trade Bust / Correction | Conditional | Update index status (Condition 2) |
| 023 | Iceberg Orders | Ready | |
| 024 | Minimum Quantity Orders | Ready | |
| 025 | Peg Orders | Conditional | Update index status (Condition 2) |
| 026 | Incremental Market Data | Conditional | Update index status (Condition 2) |
| 027 | Rate Limiting | Ready | |
| 028 | Order Audit Trail | Blocked | Resolve MatchingCommand/MatchingEvent wire format inconsistency (Condition 1) before tech-design |
| 029 | End-of-Day Processing | Conditional | Update index status (Condition 2); clarify EOD_CUT durability |
