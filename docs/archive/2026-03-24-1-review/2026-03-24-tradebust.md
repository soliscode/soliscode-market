# Design Review: Trade Correction Validator — 2026-03-24

> Reviewer: agents/system-review/trade-correction-validator.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **`design.md` "Time priority reset" on order re-entry is undocumented in `requirements.md`** — `design.md` §Matching Layer step 5 states "Time priority is reset to the current time" when a busted order is re-entered into the book. `requirements.md` Rule TB-4 item 1 says the order is "re-entered at its original price and time priority." These two statements directly contradict each other. A re-entered order cannot simultaneously retain its original time priority (Rule TB-4) and receive a new time priority (design.md step 5). The requirements document must be definitive; recommend adding an explicit statement in Rule TB-4 item 1 clarifying that time priority is reset to the time of re-entry (since the order was absent from the book during the fill period, no resting priority can be preserved), and correcting the phrase "original… time priority" to "a new time priority equal to the re-entry timestamp."

2. **`OpenOrderTracker` rollback on bust is unspecified** — Rule TB-12 specifies adjustments to `PositionStore` and `DailyVolumeStore` on bust and correction. Feature 018 Rule OE-1 defines a third accumulator: `OpenOrderTracker`, which tracks resting notional and count per session. When a bust returns an order to a working state (Rule TB-4 items 1 and 2), that order re-enters the book with a non-zero `leavesQty`. `OpenOrderTracker.restingNotional` and `restingCount` must be incremented accordingly. Neither Rule TB-12, the design.md session-layer step list, nor Feature 018 mention this adjustment for the re-entry case. Recommend adding an explicit clause to Rule TB-12: "If the bust causes an order to return to working state and that order is re-entered into the book, `OpenOrderTracker.restingCount` is incremented by 1 and `restingNotional` is incremented by `price × restoredLeavesQty` for the owning session."

3. **FIX version conflict on `ExecTransType` (tag 20)** — The reference document (`agents/references/fix/order-management.md`) and `agents/references/state-machines/order-lifecycle.md` make clear that `ExecTransType` (tag 20) with values `1=Cancel` and `2=Correct` is a **FIX 4.2/4.3 field that was removed in FIX 4.4**. In FIX 4.4 the correct mechanism is `ExecType=H (TradeCancel)` and `ExecType=G (TradeCorrect)`, which is exactly what Rule TB-2 specifies. However, Rule TB-7 checklist item from the review prompt refers to `ExecTransType=2 (Bust)` as if it were relevant. The design itself is correct — it uses FIX 4.4 ExecType `H`/`G`. For clarity, recommend adding an explicit note in Rule TB-2 or in `api-contracts.md` stating: "This system uses FIX 4.4; `ExecTransType` (tag 20) is not present. Busts use `ExecType=H` and corrections use `ExecType=G` per the FIX 4.4 standard."

4. **Auction-fill bust atomicity is unspecified** — The Edge Cases section and Rule TB-3 do not address the case where a bust targets a fill produced by an auction uncrossing (Feature 016). In an auction uncross, multiple fills may be generated at the same uncrossing price in a single atomic matching sweep, potentially involving many orders. If a bust targets one fill from an uncrossing, only that fill is busted (consistent with Rule TB-3 which treats each fill independently). However, the requirements do not state whether busting one fill from an uncrossing can produce a book state inconsistency (e.g., the uncrossing was price-deterministic given all participating orders; partially reversing it may violate auction integrity guarantees). Recommend adding an Edge Case: "Bust of an auction-uncrossing fill: the bust targets only the individual fill. The remaining uncrossing fills are unaffected. No auction is re-run. The operator is responsible for the business consequences of partially reversing an uncrossing."

5. **No configurable bust time window** — The Configuration section contains only a single parameter (`market.admin.bust-correction.enabled`). Rule TB-3 states "there is no per-instrument trading-hours restriction on bust or correction; operators may act at any time," which effectively sets an unbounded bust window. Many real-world exchange rules require busts to occur within a defined window (e.g., same trading day, within N minutes of execution). The design deliberately makes no time constraint. If this is an intentional policy choice, it should be documented explicitly as such in the Configuration or Scope section rather than left as an implicit consequence of Rule TB-3. Recommend adding a note: "No configurable bust time window is provided. Operators are responsible for enforcing any applicable regulatory bust deadline through operational procedure."

6. **Bilateral consent workflow is absent but undocumented as out-of-scope** — Rule TB-1 specifies operator-only unilateral bust initiation. Many exchange busts require notification to, or acknowledgement from, the affected participant(s) before the bust is finalized. The design sends notification only after the bust is applied (execution reports), not before. If this is intentional (exchange is the authority; participant consent is not required), this should be stated explicitly in Rule TB-1 or the Scope section to prevent misinterpretation.

---

## Well-Specified Areas

**FIX 4.4 ExecType selection.** Rule TB-2 correctly identifies `ExecType=H` (TradeCancel) and `ExecType=G` (TradeCorrect) as the FIX 4.4 mechanism for bust and correction, consistent with the `order-management.md` reference which confirms `ExecTransType` was removed in FIX 4.4 and replaced by these ExecType values.

**ExecRefID (tag 19) linkage.** Rule TB-8 mandates `ExecRefID` on every bust and correction execution report, referencing the original fill's `ExecID`. The design specifies that the fill record store retains the original `ExecID` for exactly this purpose. This is the correct FIX 4.4 linkage mechanism.

**Both-sides notification.** Rule TB-7 and Rule TB-11 in `requirements.md`, and the session-layer step list in `design.md`, consistently produce exactly one `ExecutionReport` per affected order (two reports per bust event — one to the buy side, one to the sell side). This is correct.

**CumQty/LeavesQty/AvgPx adjustment.** Rules TB-4, TB-5, and TB-7 fully specify how `cumQty`, `leavesQty`, `OrdStatus`, and `avgPx` are adjusted. Rule TB-5 item 6 correctly specifies `avgPx` recomputed from `cumNotional/cumQty`, consistent with Feature 002 Rule 5.

**OrdStatus after bust is fully defined.** All three post-bust order state scenarios are specified in Rule TB-4: order returns to working (New), order remains partially filled, order remains cancelled. The FIX `OrdStatus` values are correct in each case.

**Drop copy propagation.** Rule TB-10 specifies `TradeCaptureReport` with `TradeReportTransType=1` (Cancel) for busts and `TradeReportTransType=2` (Replace) for corrections, delivered to all drop copy sessions for the affected firms. `OrigTradeReportID` linkage is required. This satisfies the drop-copy completeness requirement.

**Audit trail specification.** Rule TB-11 is comprehensive: original fill details, operator identity, nanosecond timestamp, operation type, corrected values, and `AdminCommand` correlation. The original fill record is not overwritten — the bust/correction is a new entry referencing the original fill by its identifier. This is correct for an append-only audit model.

**Double-bust prevention.** Rule TB-18 and TB-3 item 2 prevent double-bust at the admin layer. The design also handles the race condition where two concurrent busts are both sequenced: the second is detected by the matching layer via the already-busted flag, and a failure `BustCorrectionEvent` is returned. AC-TB-07 and AC-TB-23 cover unit-test verification.

**Sequencer ordering guarantee.** Rule TB-16 routes bust commands through the sequencer, guaranteeing that a bust cannot race with an in-flight fill of the same order. This is the correct architecture for deterministic ordering, and AC-TB-24 verifies this.

**Recovery and standby consistency.** Rule TB-16 and AC-TB-25 confirm that bust/correction commands are applied at the same sequence position on both primary and standby. Because commands are sourced from the immutable sequencer log, recovery replay of a bust produces the same result as the original application. No separate bust-replay handling is needed.

**GTD expiry re-evaluation.** Rule TB-4 item 1 and the corresponding Edge Case specify that a busted GTD order whose expiry has already passed is immediately cancelled rather than re-entered. `design.md` specifies the mechanism: session layer checks `ExpiryDate/ExpiryTime` from `OrderContext` and emits `ExecType=Cancelled` followed by forwarding a cancel command to the matching layer. AC-TB-21 tests this.

**HALTED instrument handling.** Rule TB-4 and the Edge Cases specify that a busted order on a halted instrument is held pending instrument resume. `design.md` describes the `HELD_PENDING_RESUME` flag and the re-submission mechanism. This is consistent with the state machine in Feature 016.

**Correction quantity constraints.** Rule TB-6 specifies that corrected price must be positive and tick-conformant, corrected quantity must be positive and must not exceed `min(buy order original qty, sell order original qty)`. These constraints are validated in the admin layer before sequencer forwarding. AC-TB-14 and AC-TB-15 test the rejection cases.

**Session disconnection handling.** Rule TB-17 specifies that execution reports for disconnected sessions are retained in the QFJ FileStore and delivered via `ResendRequest` gap-fill on reconnect. `OrderContextStore` is updated regardless of connectivity. AC-TB-20 covers this.

**Market data feed isolation.** Rule TB-19 correctly specifies that no "negative trade" or "corrected trade" is published to market data subscribers. Only the book-state change caused by order re-entry (following the normal `BookChanged` path) affects market data. Last-trade price is not updated by a bust.

**Risk limit restoration semantics.** Rule TB-12 specifies forward-only restoration of headroom: no retroactive acceptance of previously rejected orders. Future orders benefit from restored headroom. This is the correct and safe behavior. AC-TB-28 verifies this.

**EOD integration.** Feature 029 Rules EOD-4, EOD-9, and the Derivation Notes specify that bust/correction events are consumed by the EOD processor from the event log and correctly fold into settlement position computation. A bust arriving before the settlement file is written is included in the running computation; a post-write bust produces a separate correction record. This integration is complete and correctly specified.

**Persistence of bust commands.** Bust and correction commands pass through the sequencer log (Rule TB-16, Rule TB-14). The sequencer log is durable (Feature 009 Rule P-01). On crash recovery, bust commands are replayed in their original sequence position, producing identical order-state changes. This is correct.

---

## Gaps / Ambiguities

**Gap 1 — Time priority contradiction (blocking in implementation terms, not design completeness).**
- Location: `requirements.md` Rule TB-4 item 1 ("re-entered into the order book at its original price and time priority") vs. `design.md` §Matching Layer step 5 ("Time priority is reset to the current time").
- Scenario: A buy limit order was filled and then busted. The order is re-entered. What queue position does it occupy? Behind all orders that arrived while it was filled (new time priority) or ahead of orders that arrived after its original submission (preserved priority)?
- Recommendation: Clarify as "new time priority equal to re-entry timestamp." This is the only operationally safe answer — the order was absent from the book during its fill period; any orders that arrived in that interval had a legitimate expectation of priority ahead of a re-entering order.

**Gap 2 — OpenOrderTracker not adjusted for re-entry.**
- Location: `requirements.md` Rule TB-12; `design.md` session-layer step list (steps 1–10).
- Scenario: A bust returns an order to `OrdStatus=New` with `leavesQty=100`. The order is re-entered into the book. `OpenOrderTracker.restingCount` and `restingNotional` for the owning session are not mentioned anywhere in the bust processing steps. Feature 018 Rule OE-1 mandates that `restingNotional` reflects all currently resting orders. A re-entered order without a corresponding `OpenOrderTracker` increment would cause the open-exposure pre-trade check (Feature 004 Rule N-2) to undercount the participant's resting exposure for all subsequent orders.
- Recommendation: Add to Rule TB-12: "Re-entry of an order into the book following a bust also increments `OpenOrderTracker.restingCount` by 1 and adds `price × restoredLeavesQty` to `restingNotional` for the owning session."

**Gap 3 — FirmPositionStore and FirmDailyVolumeStore adjustment unspecified.**
- Location: `requirements.md` Rule TB-12; Feature 018 Rules PS-1, DV-1.
- Scenario: Feature 018 maintains both per-participant and per-firm accumulator stores (`FirmPositionStore`, `FirmDailyVolumeStore`). Rule TB-12 refers only to `PositionStore` and `DailyVolumeStore` (participant-level). When a bust occurs for a participant belonging to a firm, the firm-level stores also need adjustment.
- Recommendation: Extend Rule TB-12 to read: "For participants with a non-zero `firmId`, `FirmPositionStore` and `FirmDailyVolumeStore` are adjusted by the same deltas as the participant-level stores."

**Gap 4 — BustCorrectionEvent wire format not defined.**
- Location: `design.md` throughout; `api-contracts.md`.
- Scenario: `design.md` refers extensively to `BustCorrectionEvent` as the message from the matching layer to the session layer, but this event type is not present in the `MatchingEvent` SBE layout defined in `api-contracts.md`. The existing `MatchingEvent` has `executionType` values 0–6 (New, PartialFill, Fill, Cancelled, Rejected, Replace, Expired). `BustCorrectionEvent` appears to be a new event type that carries both-order state simultaneously, plus `fillId`, `execType` (H or G), `cumNotional`, and a `HELD_PENDING_RESUME` flag. This type must be added to `api-contracts.md` before implementation.
- Recommendation: Add `BustCorrectionEvent` to the `api-contracts.md` §MatchingEvent section, specifying: event type discriminator, order identities for both sides, adjusted `cumQty`/`leavesQty`/`cumNotional`/`OrdStatus` for each side, `fillId`, operation type (BUST or CORRECTION), `originalExecId`, new fill identity (for corrections), and `heldPendingResume` flag.

**Gap 5 — Correction of a correction (chain): `ExecRefID` source is ambiguous.**
- Location: `requirements.md` Rule TB-8; `design.md` §ExecRefID Source.
- Scenario: A fill is corrected (producing correction fill CF1). CF1 is subsequently corrected (producing CF2). The `ExecRefID` in the CF2 correction report must reference the `ExecID` of the CF1 execution report. Rule TB-8 states `ExecRefID` must reference "an `ExecID` that was actually sent to the participant." The fill record store for CF1 must include its `execId`. Rule TB-3 and Rule TB-18 permit correction chains. `design.md` §Fill Record Store states the fill record includes `execId` and "a reference to any replacement fill identity." The design correctly handles this case via the fill record chain, but the requirements document does not state this explicitly.
- Recommendation: Add a sentence to Rule TB-8: "For a correction of a prior correction, `ExecRefID` references the `ExecID` of the most recent preceding correction's execution report (not the original fill's `ExecID`)."

**Gap 6 — Bust crossing midnight: DailyVolumeStore day-boundary behavior.**
- Location: `requirements.md` Edge Cases; Feature 018 Rule DV-2.
- Scenario: A fill executes on trading day D. The `DailyVolumeStore` resets at market open of day D+1. A bust is applied on day D+1 after the reset. The bust attempts to decrement `dailyCumQty` and `dailyCumNotional` on the now-reset (zero) store. Rule TB-12 specifies clamping at zero with a WARN. Feature 029 EOD handling addresses this for settlement (Rule EOD-9). The runtime risk store behavior is only partially covered by the Edge Case: "Bust or correction targeting a fill from the current trading day when `DailyVolumeStore` has already been reset." However, this edge case applies equally to fills from a prior trading day where no reset has occurred (e.g., GTC orders in a market with cumulative `DailyVolumeStore` periods). The clamping behavior is correct, but the scenario description should note that the position accumulator rollback is best-effort and cannot be retroactively accurate across day boundaries.
- Recommendation: Expand the existing Edge Case to state explicitly: "Busts applied on a day after the fill's execution date may have no effect on the current `DailyVolumeStore` if the store has already been reset. The position/daily-volume rollback is best-effort; for settlement-accurate position tracking, operators should use the EOD event log as the authoritative source (Feature 029 Rule EOD-4)."

---

## FIX Compliance Analysis

**FIX version alignment.** The system is FIX 4.4 (`api-contracts.md` §1). This is correct and consistent throughout. The choice of `ExecType=H` (TradeCancel) and `ExecType=G` (TradeCorrect) is the FIX 4.4 standard mechanism for bust and correction on the `ExecutionReport` message. The `ExecTransType` (tag 20) approach from FIX 4.2 is not used, which is correct.

**ExecRefID (tag 19).** Required by Rule TB-8, present in the `ExecutionReport` field table in `api-contracts.md` and in the `order-management.md` reference. The reference document confirms tag 19 (`ExecRefID`) is the correct linkage field in FIX 4.4 for referencing the original fill's `ExecID` in a bust or correction report.

**ExecID uniqueness.** Rule TB-7 and AC-TB-19 specify that each bust/correction execution report carries a newly assigned unique `ExecID`, not the original fill's `ExecID`. This is correct; each `ExecutionReport` must have a unique `ExecID` per FIX rules.

**Mandatory fields.** Rule TB-7 specifies all required FIX fields on bust/correction execution reports: `ExecType`, `OrdStatus`, `OrderID` (tag 37), `ClOrdID` (tag 11), `ExecID` (tag 17), `ExecRefID` (tag 19), `LastPx` (tag 31), `LastQty` (tag 32), `LeavesQty` (tag 151), `CumQty` (tag 14), `AvgPx` (tag 6), `Symbol` (tag 55), `Side` (tag 54), `TransactTime` (tag 60). This matches the mandatory field list in `order-management.md` plus fill-specific fields. All mandatory fields are present.

**OrdStatus values.** The table in Rule TB-7 maps correctly: bust returning order to working uses `OrdStatus=0 (New)`, bust leaving order partially filled uses `OrdStatus=1 (Partially Filled)`, bust of cancelled order uses `OrdStatus=4 (Cancelled)`, correction remaining filled uses `OrdStatus=2 (Filled)`. These are all valid FIX 4.4 `OrdStatus` values.

**TradeCaptureReport for drop copy.** Rule TB-10 specifies `TradeReportTransType=1 (Cancel)` for bust and `TradeReportTransType=2 (Replace)` for correction, with `OrigTradeReportID` (tag 572). Tag 572 (`OrigTradeReportID`) is correctly specified as carrying the original fill's `TradeReportID`.

**Sequence numbers.** Rule TB-9 confirms bust/correction reports carry the next available outbound sequence number, are not back-dated, and do not use gap-fill. This is correct FIX behavior — every unsolicited execution report is a normal session-layer message.

**No `ExecTransType` usage.** Confirmed: the design does not use the deprecated FIX 4.2 `ExecTransType` (tag 20). The system is FIX 4.4 compliant on this point.

**Minor point — `ExecType=H` in `api-contracts.md` SBE mapping.** The `api-contracts.md` SBE-to-FIX mapping table covers internal values 0–6 but does not include `ExecType=H` or `ExecType=G`. This is noted in the requirements (Rule TB-2 states "these ExecType values are extensions to the mapping table in `api-contracts.md`"). The implementation will need to add these two mappings to the SBE codec's translation table before implementing bust/correction reports.

---

## Accumulator Rollback Analysis

**Atomicity.** The design specifies that accumulator rollback (`PositionStore`, `DailyVolumeStore`) occurs in the session layer after the matching layer emits a `BustCorrectionEvent`. Both stores are adjusted in the same session-layer handler (design.md step 7). For a correction, the reversal of the original fill and the addition of the corrected fill are applied as a delta pair in one step. Per-record locking (Feature 018 Rule PS-3) ensures no concurrent reader sees a partially-applied correction. The rollback is effectively atomic within each `(accountId, instrumentId)` record.

**Completeness.** `PositionStore` (buy `longQty`, sell `shortQty`) and `DailyVolumeStore` (`dailyCumQty`, `dailyCumNotional`) are both adjusted for both sides on both bust and correction, consistent with Feature 018 Rules PS-1 and DV-1. Clamping at zero with a WARN handles the edge case where fills predate accumulator state.

**Gap: `OpenOrderTracker` not adjusted (Condition 2 above).** This is the only missing accumulator. The `FirmPositionStore` and `FirmDailyVolumeStore` omission (Gap 3) is a completeness gap. Neither gap is a hard atomicity failure — the stores are still consistent within themselves — but the `OpenOrderTracker` gap means open-exposure checks will be incorrect for participants who have orders re-entered after a bust.

**Async nature.** Accumulator rollback is applied synchronously on the session thread upon receipt of `BustCorrectionEvent` (consistent with Feature 018 design intent). This is not async. The window of inconsistency between matching-layer state change and session-layer accumulator update is bounded by the transport latency of the `BustCorrectionEvent` — the same window that exists for all fill events. This is acceptable.

**Post-bust limit restoration.** Rule TB-12 specifies that if a bust drops the participant below a previously-breached limit, the limit is no longer breached going forward. This is automatic: the next order submission reads the accumulator, sees the reduced value, and the check passes. No special "un-breach" logic is needed. The design correctly delegates this to the normal pre-trade check path.

**Cross-day accuracy.** As noted in Gap 6, `DailyVolumeStore` adjustments for busts applied after the store has reset to zero are clamped and effectively lost. This is a declared limitation (Rule TB-12 and the Edge Cases). Settlement accuracy is preserved because the EOD processor reads from the event log, not from the session-layer accumulators.
