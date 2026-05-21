# Design Review: Consistency — 2026-05-04

> Reviewer: .ai/agents/system-review/consistency-checker.md
> Scope: F-035 cross-document consistency

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **[design.md Error Handling table vs. requirements.md WIRE-2, OT-1/OT-2 — OrdRejReason mismatch]** `requirements.md` Rule WIRE-2 specifies `OrdRejReason=8` uniformly for all coherence violations. The system-design `design.md` Error Handling table uses `OrdRejReason=11` for OrdType+TIF incoherence and `OrdRejReason=2` for LOO/LOC/MOO/MOC price-presence checks. The tech-design propagates the discrepancy. Test design largely matches requirements. Authoritative source: `requirements.md` Rule WIRE-2. Resolve by updating design.md, tech-design, and test-design error-handling tables to `OrdRejReason=8` throughout, or update requirements.md to authorize 11 for OrdType/TIF pairing violations — pick one.

2. **[requirements.md Rule QUE-2 drain trigger vs. design.md / tech-design handleStateTransition — transition mismatch]** Rule QUE-2 says the drain happens "at the entry to a COLLECTING sub-phase" but names the concrete transition `CLOSED → PRE_OPEN`. Per F-016 Rule PH-1, `CLOSED → PRE_OPEN` is the first daily transition; the COLLECTING sub-phase exists only in OPENING_AUCTION. Recommended fix: tighten Rule QUE-2's first sentence to name the concrete transition rather than the sub-phase label.

3. **[F-034 requirements.md FIX wire values for MOO and CLO — inconsistency]** F-034 §2.1 lists `MOO` as FIX `OrdType` value `5` and §2.2 shows `CLO` as `TimeInForce` value `7`. F-035 tech-design D6 assigns `CLO=5` (matching FIX 4.4). F-034 must be updated to align with F-035's authoritative values: `CLO=5`; `MOO` notation reflecting modern encoding (`OrdType=1` + `TIF=OPG`).

4. **[AuctionPendingQueue partitioning — implementation vs. requirements and ADR mismatch]** `requirements.md` Rule QUE-1 says the queue is "partitioned internally" with separate opening-bound and closing-bound partitions that "can be drained independently". ADR 018 says the queue is one structure whose per-entry `TimeInForce` discriminates. Tech-design TD-3 shows a single `Long2ObjectHashMap`. Test design assumes an `add`-with-partition API. Resolve by either updating tech-design TD-4 to add `addOpening`/`addClosing`/`drainOpening`/`drainClosing` with two maps, or updating test-design to reflect the single-map implementation.

5. **[BOARD.md T-0025 acceptance-criteria checkboxes — feature number reference is stale]** The T-0025 task block in `BOARD.md` says `feature: F-035 (auction-tifs-and-order-types — to be created)`. The feature has been created. Update to `feature: F-035` with no parenthetical.

---

## Counts Verified

- **AC count:** 49 (AC-001..AC-049). Consistent across requirements.md, tech-design AC mapping, and test-design AC coverage.
- **Derivation notes:** 10 (D1–D10) in design.md.
- **Component count:** 7 components in design.md; 5 modules in tech-design affected-modules table; consistent.
- **Rule IDs in design.md** (POL/QUE/FRZ/GTC/CAT/TIF/OT/WIRE) all present in requirements.md.
- **AC IDs** in tech-design mapping all exist in requirements.md.
- **F-016 cross-references** (PH-3, AU-5, PH-2, PH-4, matchingEnabled gate) all present and correctly named in F-016.
- **F-029 cross-reference:** GTC-3 / AC-043 — see Inconsistency 1 below.
- **Module names** spelled consistently across CLAUDE.md, tech-design, design.
- **Config key prefix** `market.matching.auction.*` consistent across all docs.

## Inconsistencies Found

### 1. GTC preservation — F-035 Rule GTC-3 vs. F-029 Rule EOD-3

**F-035 GTC-3:** "The end-of-day `CANCEL_ALL_DAY` operation cancels orders filtered by `TimeInForce=DAY` only. GTC orders are not in scope." — stated as unconditional.

**F-029 EOD-3:** Distinguishes by `market.sessions.gtc-carry-over`:
- `false` (default): `CancelAll(Day)` cancels GTC.
- `true`: GTC excluded.

Under F-029 default, AC-043 ("GTC orders remain on the book") would fail. **Recommended resolution:** Update F-035 Rule GTC-3 / AC-043 to say "GTC orders are preserved when `market.sessions.gtc-carry-over=true`. When `false` (default), GTC is treated equivalently to DAY." `GtcPersistenceSystemTest` must run with `gtc-carry-over: true`. F-029 is the authoritative owner.

### 2. OrdRejReason values (Condition 1)

| File | Violation type | Stated code |
|------|---------------|-------------|
| requirements.md WIRE-2 | All coherence violations | `OrdRejReason=8` |
| requirements.md OT-1/OT-2 | Price-presence errors | `OrdRejReason=8` |
| design.md Error Handling | OrdType/TIF incoherence | `OrdRejReason=11` |
| design.md Error Handling | Price-presence errors | `OrdRejReason=2` |
| tech-design Error Handling | OrdType/TIF incoherence | `OrdRejReason=11` |
| tech-design PreTradeValidator | TIF+wrong-OrdType | `OrdRejReason=8`; incoherence | `OrdRejReason=11` |
| test-design PreTradeValidatorAuctionTifTest | Coherence checks | `OrdRejReason=8` (correct) |
| test-design FIXTranslatorNewOrderTest | OrdType=M without TIF | `OrdRejReason=8` (correct) |

Tests largely match requirements; design.md and tech-design error tables must be corrected.

### 3. AuctionPendingQueue API — single-map tech-design vs. partition-aware test-design (Condition 4).

### 4. F-034 FIX wire values for CLO (TIF=7 vs. TIF=5) (Condition 3).

### 5. PRE_OPEN state: `matchingEnabled` gate in F-016 vs. F-035 description.
F-035 says "drain BEFORE `matchingEngine.setMatchingEnabled(false)`" implying it was on during the transition. F-016 PH-2 shows PRE_OPEN has no matching. Internally consistent within F-035 but should be cross-checked during implementation.

## Broken References

1. **ADR 018 references `docs/system-design/features/035-auction-tifs-and-order-types/_index.md`** — file does not exist. Recommended: create the `_index.md` or update the ADR references.
2. **tech-design references `docs/tech-design/features/016-market-phases-auctions-tests.md` and `029-end-of-day-processing-tests.md`.** If these files do not exist, broken header references.
3. **tech-design references `docs/tech-design/reference/test-topology-matrix.md`** — referenced but not part of review scope.
4. **F-016 Phase 6.1 deferral note:** F-035's test design (`AuctionTifsSystemTest`) requires the F-016 Phase 6.1 gap to be resolved. Should be acknowledged in F-035 test-design.

## Stale Index Files

1. **`docs/system-design/features/035-auction-tifs-and-order-types/_index.md` does not exist.** ADR 018 cross-references it twice. Source of broken references above.
