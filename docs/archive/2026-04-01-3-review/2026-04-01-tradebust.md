# Design Review: Trade Bust/Correction — 2026-04-01

> Reviewer: agents/system-review/trade-correction-validator.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **`docs/system-design/system/api-contracts.md`, BustCorrectionEvent section and ExecType H/G section — `ExecRefID` is mis-tagged as "tag 41" in three locations**
   `ExecRefID` is FIX tag 19. FIX tag 41 is `OrigClOrdID`. The requirements document (Rule TB-8) correctly says tag 19; the `api-contracts.md` wire-format table says "tag 41" in all three references to `ExecRefID` in the bust/correction section. Any code generator, SBE schema author, or session-layer developer reading `api-contracts.md` as the normative wire reference will encode the wrong tag number. Fix all three occurrences in `api-contracts.md` to read `ExecRefID (FIX tag 19)`.

2. **`docs/system-design/features/022-trade-bust-correction/requirements.md`, Rule TB-12 / design.md Session Layer step 7 — `OpenOrderTracker` decrement/increment accounting on re-entry is ambiguous**
   Rule TB-12 specifies incrementing `OpenOrderTracker.restingNotional` when a bust causes an order to re-enter the book. The text does not state whether `restingCount` is also incremented. `restingCount` must be incremented by 1 for the re-entering order. Add to Rule TB-12: "If the bust causes an order to return to working state and that order is re-entered into the book, `OpenOrderTracker.restingCount` is incremented by 1 and `restingNotional` is incremented by `price × restoredLeavesQty`." (This is already correct in design.md step 7 but absent from the requirements rule.)

3. **`docs/system-design/features/022-trade-bust-correction/requirements.md`, Edge Cases — bust of an IOC/FOK order not addressed**
   A fully-filled IOC or FOK order busted back to New cannot legally rest in the book. The design does not specify re-entry behaviour for these TIF types. Recommended resolution: add an edge-case entry: "Bust of the only fill on a FOK or fully-filled IOC order: the order returns to OrdStatus=New but is immediately cancelled (ExecType=Cancelled) since FOK/IOC orders cannot rest in the book. The final OrdStatus is Cancelled. No re-entry occurs."

4. **`docs/system-design/features/022-trade-bust-correction/requirements.md`, Configuration — no guard against busting a post-settlement fill**
   The design intentionally omits a configurable bust time window. The consequences (no system-level guard against busting fills after settlement) are not documented. Recommended resolution: add a statement to the Configuration section clarifying that operators are responsible for downstream settlement implications of busting a fill after settlement date, and that no system-level guard prevents this in v1.

5. **`docs/system-design/features/022-trade-bust-correction/requirements.md`, Rule TB-12 — price-only correction, `OpenOrderTracker` treatment not stated**
   Rule TB-12 gates the re-entry increment on a quantity change but does not explicitly confirm that a price-only correction (quantity unchanged) produces no `OpenOrderTracker` or `FirmOpenOrderTracker` change. Recommended resolution: add one sentence: "A price-only correction (quantity unchanged) produces no change to `OpenOrderTracker` or `FirmOpenOrderTracker`."

---

## Well-Specified Areas

**Bust eligibility and authorization (Rules TB-1, TB-3, TB-13, TB-18).** Operator-only initiation is unambiguous. Eligibility rules are exhaustive: fill existence, not-already-busted, correction qty > 0, tick conformance, and no-outstanding-chain checks are all in the admin-layer validation table. The no-double-bust invariant is correct and is also enforced in the matching layer as a second guard for concurrent submissions. Unilateral bust is clearly stated. Bilateral consent workflows are explicitly out of scope for v1.

**FIX ExecType values (Rules TB-2, TB-7, TB-8, TB-9).** The design correctly uses FIX 4.4 `ExecType=H (TradeCancel)` and `ExecType=G (TradeCorrect)` rather than the deprecated FIX 4.2 `ExecTransType (tag 20)`. `ExecRefID` (tag 19) is consistently used in the requirements document as the linkage to the original fill's ExecID. The `ExecRefID` source rule (TB-8) clearly specifies that corrections always reference the original fill's ExecID — correction chains are correctly anchored.

**Order state after bust (Rule TB-4).** All four scenarios are covered: (1) fully-filled single-fill order returns to New, (2) partially-filled order adjusts cumQty/leavesQty, (3) cancelled order stays Cancelled without re-entry, (4) self-match is excluded as impossible. The re-entry time-priority rule (tail of queue) is specified. GTD expiry re-evaluation, HALTED instrument hold, pending-replace interaction, and ExecType=Cancelled for an expired GTD order are all addressed.

**Order state after correction (Rule TB-5).** CumQty, leavesQty, OrdStatus, and avgPx recomputation rules are all specified. The re-entry rule for corrections that restore leavesQty > 0 delegates to Rule TB-4, which is correct.

**ExecutionReport field completeness (Rule TB-7).** All mandatory FIX 4.4 ExecutionReport fields are present: ExecType, OrdStatus, OrderID, ClOrdID, ExecID (new unique), ExecRefID (original fill's ExecID), LastPx, LastQty, LeavesQty, CumQty, AvgPx, Symbol, Side, TransactTime.

**Drop copy (Rule TB-10).** `TradeCaptureReport` with `TradeReportTransType=1 (Cancel)` or `2 (Replace)` is specified for drop copy sessions. `OrigTradeReportID` (tag 572) is required. Delivery is off-critical-path, consistent with Feature 017.

**Risk accumulator rollback (Rule TB-12).** Five accumulator types are addressed: `PositionStore`, `DailyVolumeStore`, `FirmPositionStore`, `FirmDailyVolumeStore`, and `OpenOrderTracker`. Both sides of the trade are adjusted. The clamping-at-zero safeguard for pre-history fills is specified with a WARN. The "no retroactive reacceptance of previously rejected orders" policy is clearly stated.

**Persistence and audit (Rules TB-11, TB-16, TB-20).** Bust commands are sequenced through the sequencer log, ensuring deterministic ordering and full replay-ability on crash recovery. The audit trail creates a new entry referencing the original fill rather than overwriting it.

**Disconnected session delivery (Rule TB-17).** Gap-fill via QFJ FileStore is specified. OrderContextStore is updated regardless of connectivity.

**Auction-fill bust atomicity (Edge Cases).** The design explicitly states that busts are per-fill, not per-auction-batch, and that partial reversal of an auction batch is intentional. This is a clear policy decision with appropriate documentation.

**Market data interaction (Rule TB-19).** No "negative trade" is published. Book-changed events from order re-entry flow through the normal path, consistent with how major venues handle busted trades in market data feeds.

---

## Gaps / Ambiguities

**Gap 1 — `api-contracts.md`: ExecRefID tagged as "tag 41" instead of "tag 19" (three locations)**
- Location: `docs/system-design/system/api-contracts.md`, BustCorrectionEvent section and ExecType H/G FIX mapping table
- Scenario: A developer building the session layer's FIX message writer from `api-contracts.md` will encode tag 41 (`OrigClOrdID`) in bust reports instead of tag 19 (`ExecRefID`). FIX counterparties will not recognise the bust linkage.
- Recommended wording: Replace all three occurrences of "FIX tag 41" with "FIX tag 19" in the bust/correction sections of `api-contracts.md`.

**Gap 2 — Rule TB-12: `restingCount` not mentioned alongside `restingNotional` on re-entry**
- Location: `docs/system-design/features/022-trade-bust-correction/requirements.md`, Rule TB-12
- Scenario: On bust-caused re-entry, only `restingNotional` is mentioned in the requirements rule. `restingCount` must also be incremented.
- Recommended wording: "If the bust causes an order to return to working state and that order is re-entered into the book, `OpenOrderTracker.restingCount` is incremented by 1 and `restingNotional` is incremented by `price × restoredLeavesQty`."

**Gap 3 — Edge Cases: FOK/IOC fully-filled bust not addressed**
- Location: `docs/system-design/features/022-trade-bust-correction/requirements.md`, Edge Cases
- Scenario: A fully-filled FOK or IOC order busted back to New cannot legally rest in the book. The design does not specify this path.
- Recommended wording: "Bust of the only fill on a FOK or fully-filled IOC order: the order returns to OrdStatus=New but is immediately cancelled (ExecType=Cancelled) since FOK/IOC orders cannot rest in the book. The final OrdStatus is Cancelled. No re-entry occurs. AvgPx is reset to zero."

**Gap 4 — Configuration: no guard against post-settlement bust**
- Location: `docs/system-design/features/022-trade-bust-correction/requirements.md`, Configuration section
- Scenario: No system-level guard prevents busting a fill after its settlement date. Cross-settlement busts can produce DailyVolumeStore adjustments against a closed cycle.
- Recommended wording: Add a note stating that operators are responsible for the downstream settlement implications of busting a fill after settlement date; no system-level guard prevents this in v1.

**Gap 5 — Rule TB-12: price-only correction, `OpenOrderTracker` treatment not stated**
- Location: `docs/system-design/features/022-trade-bust-correction/requirements.md`, Rule TB-12
- Scenario: A price-only correction (quantity unchanged) should produce no `OpenOrderTracker` change, but this is not stated explicitly.
- Recommended wording: "A price-only correction (quantity unchanged) produces no change to `OpenOrderTracker` or `FirmOpenOrderTracker`."

**Gap 6 — Edge Cases: bust-crossing-midnight, prior-day `DailyVolumeStore` topology distinction**
- Location: `docs/system-design/features/022-trade-bust-correction/requirements.md`, Edge Cases ("Bust crossing midnight")
- Scenario: The edge case specifies decrementing the prior day's `DailyVolumeStore`, but Topology A has no JDBC and retains no prior-day in-memory store. The fallback "apply to current day with WARN" may corrupt current-day volume tracking.
- Recommended wording: Distinguish Topology A (apply to current day's store with WARN; prior-day data unavailable) from Topology B/C (apply delta to the JDBC `market_daily_volume` row for the fill's `trading_date` directly; fall back to current-day adjustment with WARN only if the prior-day JDBC row has been deleted per retention policy).

---

## FIX Compliance Analysis

**FIX version alignment.** The design correctly targets FIX 4.4, using `ExecType=H (TradeCancel)` and `ExecType=G (TradeCorrect)`. The decision not to populate `ExecTransType (tag 20)` is correct — this field was removed in FIX 4.4.

**ExecRefID tag number error.** `requirements.md` Rule TB-8 correctly identifies `ExecRefID` as tag 19. However, `api-contracts.md` labels `ExecRefID` as "tag 41" in three locations. Tag 41 is `OrigClOrdID`. This must be corrected before session-layer implementation begins.

**ExecRefID sourcing.** The design correctly derives `ExecRefID` from the `ExecID` of the original fill's ExecutionReport. The `BustCorrectionEvent` carries `originalExecId` so the session layer needs no secondary lookup.

**New ExecID per report.** Rule TB-9 correctly requires a new unique ExecID for each bust/correction ExecutionReport, mandatory per FIX 4.4.

**Sequence numbering.** Bust/correction reports are sent in normal FIX session sequence order. Gap-fill is only for re-delivery to reconnecting sessions.

**Both sides notification.** One ExecutionReport per affected order session (two total per trade), consistent with FIX 4.4 practice.

**Drop copy via TradeCaptureReport.** `TradeReportTransType=1 (Cancel)` for bust and `2 (Replace)` for correction, with `OrigTradeReportID (tag 572)` required — correctly specified per FIX 4.3+.

**OrdStatus after bust.** The OrdStatus values specified are correct: `0 (New)`, `1 (Partially Filled)`, `4 (Cancelled)` are all valid `ExecType=H` combinations per FIX 4.4.

---

## Accumulator Rollback Analysis

**Atomicity.** The matching layer applies all order-state mutations atomically on the single-threaded `InstrumentProcessor`. The `BustCorrectionEvent` is emitted only after all mutations complete. The session layer processes one `BustCorrectionEvent` at a time; five accumulator stores are adjusted sequentially. No partial rollback is observable between layers within a single event.

**Completeness.** All five accumulator types are addressed: `PositionStore`, `DailyVolumeStore`, `FirmPositionStore`, `FirmDailyVolumeStore`, `OpenOrderTracker`. Both sides of the trade are adjusted. `FirmOpenOrderTracker` is incremented on re-entry for participants with a non-zero firmId.

**Correction delta calculation.** For corrections, the original contribution is reversed and the corrected contribution is applied: net delta = `(correctedPrice × correctedQty) − (originalPrice × originalQty)`. avgPx is recomputed from `cumNotional / cumQty` after the delta, consistent with Feature 002 Rule 5.

**Clamping safeguard.** Underflow clamping-at-zero with WARN logging is consistently specified for historical fills that predate the accumulator's in-memory history.

**Risk limit reversal.** Restored headroom applies only to future orders. No retroactive re-evaluation of previously rejected orders. Correct and safe.

**Cross-accumulator atomicity caveat.** The five accumulator stores are updated sequentially in the session layer, not within a single atomic transaction. A crash between store updates could produce transient inconsistency until replay on restart. This is an accepted pre-existing limitation of the Feature 018 accumulator architecture and applies equally to bust/correction events. No additional condition is raised.
