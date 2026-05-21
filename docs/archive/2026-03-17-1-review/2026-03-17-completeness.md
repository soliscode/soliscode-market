# Design Review: Feature Completeness — 2026-03-17

> Reviewer: agents/system-review/feature-completeness-reviewer.md

## Review Status: APPROVED WITH CONDITIONS

The codebase has a solid, internally consistent architecture across 29 features. The core features (001–016) are design-complete and tech-design-ready. A cluster of later features (017–027) are requirements- and design-complete. The remaining features (018, 022, 025, 026, 028, 029) are stubs with no requirements or design documents; these are known-incomplete and are not blocking for the core features.

---

## Maturity Summary Table

| # | Feature | Req | Design | ACs | Status | Maturity |
|---|---------|-----|--------|-----|--------|----------|
| 001 | CLOB Matching Engine | Complete | Complete | 27 | Not Started | Ready |
| 002 | Order Lifecycle | Complete | Complete | 19 | Not Started | Ready |
| 003 | IOC/FOK Orders | Complete | Complete | 25 | Not Started | Ready |
| 004 | Pre-Trade Checks | Complete (large) | Complete | 139 | Not Started | Ready |
| 005 | FIX Session | Complete | Complete | 20 | Not Started | Ready |
| 006 | Market Data | Complete | Complete | 53 | Not Started | Ready |
| 007 | Stop Order Trigger | Complete | Complete | 20 | Not Started | Ready |
| 008 | Cancel on Disconnect | Complete | Complete | 10 | Not Started | Ready |
| 009 | Persistence | Complete | Complete | 35 | Not Started | Ready |
| 010 | Observability | Complete | Complete | 9 | Not Started | Ready |
| 011 | RFQ Engine | Complete | Complete | 86 | Not Started | Ready |
| 012 | Matching HA | Complete | Complete | 15 | Not Started | Ready |
| 013 | Market Data HA | Complete | Complete | 17 | Not Started | Ready |
| 014 | Session HA | Complete | Complete | 16 | Not Started | Ready |
| 015 | Audit HA | Complete | Complete | 10 | Not Started | Ready |
| 016 | Market Phases/Auctions | Complete | Complete | 42 | Not Started | Ready |
| 017 | Drop Copy | Complete | Complete | 16 | Not Started | Ready |
| 018 | Pre-Trade Risk Limits | None | None | 0 | Not Designed | Not Ready |
| 019 | Fat-Finger Protection | Subsumed | Subsumed | — | Subsumed | N/A |
| 020 | Kill Switch | Complete | Complete | 26 | Not Started | Ready |
| 021 | Operator Admin API | Complete | Complete | 28 | Not Started | Ready |
| 022 | Trade Bust/Correction | None | None | 0 | Not Designed | Not Ready |
| 023 | Iceberg Orders | Complete | Complete | 27 | Not Started | Needs Work |
| 024 | Minimum Quantity Orders | Complete | Complete | 24 | Not Started | Needs Work |
| 025 | Peg Orders | Partial (pre-trade rules only in F004) | None | 0 | Not Designed | Not Ready |
| 026 | Incremental Market Data | None | None | 0 | Not Designed | Not Ready |
| 027 | Rate Limiting | Complete | Complete | 30 | Not Started | Ready |
| 028 | Order Audit Trail | None | None | 0 | Not Designed | Not Ready |
| 029 | End-of-Day Processing | Partial (README only) | None | 0 | Not Designed | Not Ready |

---

## Requirements Quality Findings

### RQ-01 — Feature 023: MatchingCommand size conflict
`Feature 023 design.md` states `MatchingCommand` grows to 56 bytes (adding `displayQty`, 8 bytes). `Feature 011 RFQ design.md` and `api-contracts.md` record the original command at 72 bytes (not 48). The 023 requirements say the command grows "from 48 bytes to 56 bytes." This appears to be stale: `api-contracts.md` defines the `MatchingCommand` as 72 bytes (8 header + 64 payload). Both 023 and 024 treat the base as smaller. The two features' size arithmetic is mutually inconsistent.

**Severity:** Medium. Both features add fields to `MatchingCommand`; the actual wire format must reconcile all additions simultaneously. Without a single authoritative table covering all additions (displayQty from 023, minQty from 024, plus any future fields), implementation will produce conflicting field offsets.

**Recommendation:** Add a canonical `MatchingCommand` wire format table to `api-contracts.md` that lists every field including additions from 023 and 024. Remove per-feature size arithmetic and reference the canonical table.

### RQ-02 — Feature 019: Subsumed status references outdated AC codes
The `019-fat-finger-protection/README.md` cites `AC-PT-54 through AC-PT-57a` in Feature 004. The Feature 004 requirements use a different numbering convention (AC-PT-NNN). These codes should be verified against the actual Feature 004 requirements.md during implementation. No action needed in design phase, but note for tech-design.

### RQ-03 — Feature 025: Peg Orders pre-trade rules exist but there is no requirements.md
Rules P-PEG-1..P-PEG-4 are defined in Feature 004, and the `025-peg-orders/README.md` acknowledges this. However, the FIX encoding of peg type and peg offset fields is explicitly deferred to a requirements.md that does not yet exist. Any feature depending on peg orders (none in v1 explicitly) will be blocked until Feature 025 is designed. This is not a v1 blocker but must be noted.

### RQ-04 — Feature 013: Possible incorrect FIX message reference
In the feature 013 `design.md`, the subscriber reconnect flow mentions "MarketDataIncrementalRefresh (35=X)." The base market data feature (006) uses only `MarketDataSnapshotFullRefresh (35=W)`. Incremental refresh (35=X) belongs to Feature 026 which is not yet designed. This reference may be an error in the HA reconnect sequence.

**Recommendation:** Verify the feature 013 design subscriber-reconnect step 4 and replace "MarketDataIncrementalRefresh" with "MarketDataSnapshotFullRefresh" or clarify the intent.

### RQ-05 — Feature 020: design.md AC reference discrepancy
`Feature 020 design.md` states "All acceptance criteria are defined in requirements.md (AC-KS-01 through AC-KS-24)" but the requirements.md defines AC-KS-01 through AC-KS-26 (26 criteria, not 24). The design.md count is stale.

### RQ-06 — Feature 029: README references trigger and settlement modes but contains no rules or ACs
The README is more substantive than other stubs (018, 022, 025, 026, 028) but still lacks rules, ACs, and design. Given that Feature 016 (POST_CLOSE → CLOSED transition) is the scheduled trigger, Feature 029 has an ordering dependency. The current README is adequate as a stub.

### RQ-07 — Feature 011: requirements.md exceeds 60KB — split risk
The requirements file is the largest in the codebase. It is readable and internally consistent, but its size makes it fragile during editing. No structural problem.

---

## Design Quality Findings

### DQ-01 — Feature 023: DISPLAY_FIRST deferred-refill algorithm is underspecified
The design describes a "two-pass sweep" concept but then pivots to a "pending refill" approach where clips are consumed, marked `FIRED_PENDING`, and refilled after all other displayed orders at the level are exhausted. The algorithm does not specify how "pending refill" interacts with iceberg orders that span multiple price levels (aggressive order sweeps level A into display_first pending, then moves to level B — do pending level-A refills fire when the aggressor moves on?). This edge case is not covered.

**Severity:** Medium. The base case is clear; the multi-level case needs one additional sentence.

### DQ-02 — Feature 024: `minQty` impact on `MatchingCommand` not sized relative to current api-contracts.md layout
Same issue as RQ-01 from the design angle. Feature 024 design.md appends `minQty` "after existing fields" without anchoring to a specific byte offset. This is correct as a narrative but will require reconciliation against the canonical wire format.

### DQ-03 — Feature 016: No mention of CoD/CancelAll interaction during OPENING_AUCTION and CLOSING_AUCTION freeze
The design states "if CoD fires during an auction uncrossing (book frozen), the CancelAll is queued and processed after the uncross completes." The requirements (Rule PH-3/7) state the book is frozen — "no new orders, cancels, or cancel/replace requests are accepted. All are rejected." These two statements appear contradictory. If cancels are rejected during uncrossing (Rule PH-7 + the compatibility table, Row CLOSING_AUCTION shows Cancel=Rejected), then CancelAll must also be rejected or deferred. The design resolves this by queuing — but the requirements reject outright. This inconsistency must be resolved.

**Severity:** Medium. Both behaviors have operational merit but the requirements and design must agree.

### DQ-04 — Feature 011: RFQ sequencer and matching sequencer schema separation not stated
The design says the RFQ sequencer is "schema-agnostic" and treats payloads as opaque blobs. This is consistent with ADR 010. No action required, but note for tech-design: the same SBE `MatchingCommand` template cannot be reused for RFQ payloads without a distinguishing prefix.

### DQ-05 — Feature 020: `KillSwitchRegistry` boxing overhead
The check runs at step 0 of every pre-trade validation on the session thread. Three concurrent set lookups per message using `ConcurrentHashMap.newKeySet()` introduce boxing overhead (Integer autoboxing). This is explicitly in the session layer (not the hot path), so it is acceptable, but should be noted for the tech-design agent.

### DQ-06 — Feature 017: Aggressive-before-passive fill event ordering assumption
The design states that in the event stream, the aggressive-side fill always precedes the passive-side fill. This is consistent with Feature 001 Rule 7. However, if the aggressive order fills multiple resting orders in one sweep, the events are aggressive-1, passive-1, aggressive-2, passive-2 — the `TradeCaptureReportBuilder` must handle this ordering correctly.

---

## Coverage Gaps

### CG-01 — Feature 016: Cancels rejected during auctions but CancelAll deferred — no reconciling rule
The compatibility table (Rule PH-11) shows Cancel=Rejected during OPENING_AUCTION and CLOSING_AUCTION. The design defers CancelAll to after uncrossing. This is a gap between the per-order cancel rule and CancelAll (systemic) behavior. Needs a rule or exception note.

### CG-02 — Feature 024: No AC covering MinQty × DISPLAY_FIRST iceberg combination
Both features 023 and 024 note they are independent modifiers. Feature 024 design covers the iceberg×MinQty interaction for `leavesQty` calculation but there is no AC testing that combination in the AC tables. The combination is low-risk (orthogonal fields) but a cross-feature AC would add confidence.

### CG-03 — Feature 027: No AC for "rate limit check runs after kill switch check"
The ordering of kill switch (step 0) before rate limiting (step 11) is stated in requirements for both features 020 and 027 and cross-referenced in their dependency tables. Feature 020 AC-KS-24 states "Kill switch blocking checked before all other pre-trade checks" which partially covers this.

### CG-04 — Feature 009: No AC for planned handoff watermark continuity
Rules P-11 and P-08 are covered, but the AC set does not include an AC for "planned handoff: standby watermark position matches primary's last written watermark."

### CG-05 — Feature 011: No AC for `AUTO_BEST + REQUESTER_CLOSE` startup rejection
The design specifies that `MarketConfigValidator` rejects startup with `AUTO_BEST` + `REQUESTER_CLOSE` config. No AC in the AC table (AC-RFQ-01..86) tests this startup validation. This is a correctness guard; absence of an AC means it could be left unimplemented.

---

## Inter-Feature Dependency Map

```
001 (CLOB)
  ← 002 (Order Lifecycle)
  ← 003 (IOC/FOK)
  ← 007 (Stop Order)
  ← 016 (Market Phases) [uses 001 matching in CONTINUOUS]
  ← 023 (Iceberg) [modifies 001 sweep]
  ← 024 (MinQty) [modifies 001 sweep]

002 (Order Lifecycle)
  ← 005 (FIX Session) [ExecType/OrdStatus translation]
  ← 017 (Drop Copy) [fill event → TradeCaptureReport]

004 (Pre-Trade Checks)
  ← All order entry features (pre-trade pipeline)
  ← 027 (Rate Limiting) [supersedes R-1 at step 11]
  ← 020 (Kill Switch) [adds step 0]
  ← 016 (Market Phases) [extends I-2 phase enforcement table]
  ← 023 (Iceberg) [adds min-display-qty validation]
  ← 024 (MinQty) [adds MQ-7 validation after Q-3]

005 (FIX Session)
  ← 008 (CoD) [adds CancelAll on disconnect]
  ← 009 (Persistence) [QFJ FileStore for gap-fill]
  ← 017 (Drop Copy) [session-type config extension]

006 (Market Data)
  ← 013 (Market Data HA) [warm-standby DepthCache]
  ← 016 (Market Phases) [auction price publication]
  ← 023 (Iceberg) [displayed-qty aggregation — no code change needed]

009 (Persistence)
  ← 012 (Matching HA) [uses sequencer log + event log for standby]
  ← 014 (Session HA) [uses OrderContext log + event log]
  ← 015 (Audit HA) [uses event log + watermark]

011 (RFQ Engine)
  ← 020 (Kill Switch) [RFQ cancellation on kill switch]
  ← 004 (Pre-Trade) [RF-1..RF-6 validation]

016 (Market Phases)
  ← 021 (Operator Admin API) [halt/resume/suspend/trigger-auction commands]
  ← 007 (Stop Orders) [stop triggers on auction price]
  ← 008 (CoD) [CoD during auction phases]

020 (Kill Switch) ← 021 (Admin API)
021 (Admin API) ← 016, 020, 027

024 (MinQty)
  ← 016 (Market Phases) [MinQty bypassed in auction uncrossing]
  ← 023 (Iceberg) [independent modifier; leavesQty covers both]

027 (Rate Limiting) ← 021 (Admin API) [future dynamic reconfiguration]
```

Cross-cutting dependencies on api-contracts.md (MatchingCommand wire format):
- Features 023 and 024 both add fields to `MatchingCommand`. These additions must be reconciled in `api-contracts.md` before any of the following can be tech-designed: 001, 007, 012, 009.

---

## Readiness Table

| # | Feature | Readiness | Blocking Gaps |
|---|---------|-----------|---------------|
| 001 | CLOB Matching Engine | Ready | — |
| 002 | Order Lifecycle | Ready | — |
| 003 | IOC/FOK Orders | Ready | — |
| 004 | Pre-Trade Checks | Ready | — |
| 005 | FIX Session | Ready | — |
| 006 | Market Data | Ready | — |
| 007 | Stop Order Trigger | Ready | — |
| 008 | Cancel on Disconnect | Ready | — |
| 009 | Persistence | Ready | — |
| 010 | Observability | Ready | — |
| 011 | RFQ Engine | Ready | CG-05 (startup validation AC missing — non-blocking) |
| 012 | Matching HA | Ready | — |
| 013 | Market Data HA | Needs Work | RQ-04 (MarketDataIncrementalRefresh reference in design) |
| 014 | Session HA | Ready | — |
| 015 | Audit HA | Ready | — |
| 016 | Market Phases/Auctions | Needs Work | DQ-03 (cancel during uncrossing — freeze rule vs. CoD deferred behavior contradiction) |
| 017 | Drop Copy | Ready | — |
| 018 | Pre-Trade Risk Limits | Not Ready | No requirements or design |
| 019 | Fat-Finger Protection | N/A | Subsumed by 004 Rule N-1 |
| 020 | Kill Switch | Ready | RQ-05 (minor: design AC count stale) |
| 021 | Operator Admin API | Ready | — |
| 022 | Trade Bust/Correction | Not Ready | No requirements or design |
| 023 | Iceberg Orders | Needs Work | RQ-01 (MatchingCommand size conflict) + DQ-01 (DISPLAY_FIRST multi-level underspecified) |
| 024 | Minimum Quantity Orders | Needs Work | RQ-01/DQ-02 (MatchingCommand size conflict with api-contracts.md) |
| 025 | Peg Orders | Not Ready | No requirements.md or design.md |
| 026 | Incremental Market Data | Not Ready | No requirements or design |
| 027 | Rate Limiting | Ready | — |
| 028 | Order Audit Trail | Not Ready | No requirements or design |
| 029 | End-of-Day Processing | Not Ready | No requirements or design |

---

## Actions Required Before Tech-Design

### Blocking (must fix before tech-designing the affected features)

1. **api-contracts.md — MatchingCommand canonical wire format** (affects 001, 023, 024): Add a definitive field table that incorporates the `displayQty` (Feature 023) and `minQty` (Feature 024) additions alongside the existing 72-byte layout. Remove per-feature size arithmetic and reference the canonical table.

2. **Feature 016 / Feature 008 — CancelAll during auction freeze contradiction** (DQ-03): Decide whether `OrderCancelRequest` and `CancelAll` are accepted, deferred, or rejected during OPENING_AUCTION and CLOSING_AUCTION. Update either the compatibility table (Rule PH-11) or the design section to be internally consistent.

3. **Feature 013 — MarketDataIncrementalRefresh reference** (RQ-04): Confirm and correct the subscriber reconnect step that references `35=X`; should be `35=W` unless there is an intentional dependency on Feature 026.

### Non-Blocking (should fix before tech-design for quality)

4. **Feature 020 design.md AC count** (RQ-05): Update the referenced count from 24 to 26.
5. **Feature 023 DISPLAY_FIRST multi-level sweep** (DQ-01): Add a sentence covering the behavior when an aggressive order moves to a second price level while the first level has pending refills.
6. **Feature 011 — CG-05**: Add an AC for the startup validation rejection when `AUTO_BEST` + `REQUESTER_CLOSE` are both configured.
7. **Feature 009 — CG-04**: Add an AC covering the planned handoff watermark continuity.

---

## Documentation Hygiene Observations

- Five `_index.md` files (005, 006, 008, 009, 010) falsely claim `design.md` is "not yet written." The master `_index.md` in `docs/system-design/features/` lists these features as "Not Started" which is correct (implementation), but the design column in per-feature `_index.md` files is misleading.
- Features 018, 022, 025, 026, 028 are stubs by design; their README.md files are clear about scope and status. No action required in design phase.
- Feature 029's README is the most informative stub — it specifies trigger modes and settlement modes without formal rules or ACs. This is a reasonable starting point for a future design sprint.
