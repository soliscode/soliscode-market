# Agent: Trade Correction Validator

## Purpose

Review the trade bust/correction design for completeness and correctness. Validate that the bust/correction rules are unambiguous, that the amended `ExecutionReport` sequence is FIX-compliant, that risk accumulator rollback is correctly specified, and that all regulatory and operational obligations for trade corrections are addressed. Flag any scenario where a bust could leave the system in an inconsistent state.

## Documents to Read (in order)

### Reference Documents (read first)

1. `.ai/skills/fix-protocol/references/order-management.md` — ExecutionReport fields, ExecType values, ExecTransType=2 (Bust) in FIX 4.2
2. `.ai/skills/fix-protocol/references/trade-reporting.md` — TradeCaptureReport for correction notifications
3. `.ai/references/state-machines/order-lifecycle.md` — valid order states after a bust

### Design Documents

4. `docs/system-design/system/constitution.md` — scope, NFRs, anti-patterns
5. `docs/system-design/system/domain-model.md` — order types, fill states, ExecutionReport fields
6. `docs/system-design/system/api-contracts.md` — FIX message tables, wire format
7. `docs/system-design/features/022-trade-bust-correction/requirements.md` — full bust/correction rules and acceptance criteria
8. `docs/system-design/features/022-trade-bust-correction/design.md` — correction workflow, risk accumulator rollback, amended report generation
9. `docs/system-design/features/002-order-lifecycle/requirements.md` — order state transitions post-bust
10. `docs/system-design/features/018-pre-trade-risk-limits/requirements.md` — risk accumulators (notional, open exposure, position limit, daily volume)
11. `docs/system-design/features/009-persistence/requirements.md` — persistence of trade records and bust events

## Review Checklist

### 1. Bust Eligibility and Authorization

- [ ] Is there a documented time window within which a trade can be busted (e.g., same trading day, within N minutes)?
- [ ] Who is authorized to initiate a bust? Admin user only, or can a participant request a bust?
- [ ] Is there a bilateral bust workflow (both sides must agree), or is the exchange unilateral?
- [ ] Can a partial fill be busted independently, or only the entire order's fill history?
- [ ] Is a bust permitted after settlement? What is the cutoff point?

### 2. FIX Message Correctness

- [ ] In FIX 4.2, a bust uses `ExecTransType=2` (tag 20) with `ExecType=2` (Fill) pointing back to the original `ExecID` via `RefAllocID` or `ExecRefID` (tag 19). Is this sequence correctly specified?
- [ ] Is `ExecRefID` (tag 19) present in the bust report to identify the fill being busted?
- [ ] After a bust: what is the corrected `OrdStatus`? If a filled order is busted back to `PartialFill` or `New`, which `OrdStatus` value is used?
- [ ] For a correction (price amendment rather than full bust): is a corrected `ExecutionReport` sent with `ExecTransType=3` (Correct) or a `TradeCaptureReport` (35=AE)?
- [ ] Are both sides of the trade (buyer and seller) notified with a bust/correction report?
- [ ] Is the Drop Copy session (Feature 017) also notified of bust/correction reports?

### 3. Risk Accumulator Rollback

- [ ] On a bust, are the following accumulators decremented: notional exposure (N-1), open order exposure (N-2), position (N-3), daily volume (N-4)?
- [ ] Is the rollback atomic — i.e., either all accumulators roll back or none (no partial rollback state)?
- [ ] If a bust is initiated after the position-limit check (N-3) has already gated a subsequent order (the subsequent order would have been rejected without the busted fill inflating the position), is the gated order automatically re-evaluated? Or does the participant need to resubmit?
- [ ] For a correction (price change), does the notional exposure change by the delta (new price − old price) × quantity, or is it fully re-computed?
- [ ] Is the risk rollback applied synchronously (on the matching thread) or asynchronously? If async, what is the window of inconsistency?

### 4. Order State After Bust

- [ ] If a fully-filled order (`OrdStatus=2`) is busted, what state does it return to? `New` (if entirely unfilled) or `PartialFill` (if only part is busted)?
- [ ] Can a busted order accept new fills? Or is it locked in a `BUSTED` terminal state and must be re-submitted?
- [ ] If the busted fill was the result of an IOC/FOK sweep (where the order has already been cancelled/expired), can the order be re-opened post-bust?
- [ ] Does a bust decrement `CumQty` (tag 14) and increment `LeavesQty` (tag 151) on the corrected `ExecutionReport`?

### 5. Persistence and Audit

- [ ] Is the bust event persisted to the durable log with: original `ExecID`, bust timestamp, initiating user, reason code, and new accumulator values?
- [ ] Is there a separate audit trail for bust/correction events, or is it embedded in the main execution log?
- [ ] Can a bust be reversed (bust-of-a-bust)? Is this in scope?
- [ ] Is the bust event included in the time-series market data sink? (Busted trades should be marked as such in OHLCV data.)

### 6. Interaction with Other Features

- [ ] Feature 009 (Persistence / Recovery): on replay after a crash, is a bust replayed before or after the fills that follow it? Is replay order-dependent?
- [ ] Feature 006 (Market Data): does a busted trade reverse the last-trade price in the market data feed? Does it send a corrected `MarketDataIncrementalRefresh`?
- [ ] Feature 029 (EOD Processing): if a bust crosses midnight into a new trading day, how is the EOD position impacted?
- [ ] Feature 016 (Auction): can a trade from an uncrossing be busted? Is the uncrossing bust applied to all resulting trades atomically?

### 7. Configuration and Observability

- [ ] Is there a configurable bust window (max time after trade)?
- [ ] Are bust events surfaced as metrics (counter for busts per day, per instrument)?
- [ ] Is there an alert threshold for unusual bust volume?

## Output Format

### Status

Begin the report with a status line:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — The trade bust/correction workflow is complete, FIX-compliant, and handles all accumulator rollback and order-state transitions correctly. Ready for implementation.

**APPROVED WITH CONDITIONS** — Minor gaps with clear resolutions. Proceed once each condition is addressed. Immediately follow the status line with:

```
## Conditions
1. [File, rule/AC, scenario, recommended resolution]
```

**BLOCKED** — A bust can leave the system in an inconsistent accumulator state, the FIX message sequence is non-compliant, or an order's post-bust state is undefined. Design must be updated before implementation. Immediately follow the status line with:

```
## Blocking Issues
1. [File, rule/AC, why blocking, recommended fix]
```

An issue is **blocking** if: the FIX bust message sequence is missing required fields; risk accumulator rollback is partial or non-atomic; the order's OrdStatus after a bust is undefined; or a bust is not propagated to the Drop Copy or audit log.

An issue is a **condition** if: an edge case (bust of IOC, bust crossing day boundary) is undocumented; a configuration parameter lacks a default; or an optional notification path is absent.

### Detail Sections

After the status (and Conditions / Blocking Issues if present), include:

**Well-Specified Areas** — bust/correction rules that are complete and correctly specified.

**Gaps / Ambiguities** — for each issue:
- Location (file and rule/AC number)
- Specific scenario unspecified or ambiguous
- Recommended clarification wording

**FIX Compliance Analysis** — assessment of the bust/correction FIX message sequence against FIX 4.2 standard.

**Accumulator Rollback Analysis** — assessment of whether risk accumulator rollback is atomic and complete.
