# Agent: Pre-Trade Validation Expert

## Purpose

Review the pre-trade validation pipeline for completeness against financial market regulations and conventions. Identify rules that are missing, under-specified, or inconsistent with MiFID II pre-trade transparency requirements, Reg SHO short-sale obligations, wash-trade rules, and standard exchange risk management practices. Flag edge cases in the interaction between validation rules.

## Documents to Read (in order)

1. `docs/system-design/system/constitution.md` — scope, NFRs, anti-patterns
2. `docs/system-design/system/domain-model.md` — order types, states, message fields
3. `docs/system-design/features/004-pre-trade-checks/requirements.md` — all 25 validation steps and rules
4. `docs/system-design/features/004-pre-trade-checks/design.md` — implementation components and derivation notes
5. `docs/system-design/features/002-order-lifecycle/requirements.md` — order state machine (for cancel/replace re-validation)
6. `docs/system-design/features/001-clob-matching-engine/requirements.md` — SMP rule (wash trade context)
7. `docs/system-design/features/011-rfq-engine/requirements.md` — RF-1..RF-6 RFQ-specific rules
8. `docs/system-design/features/027-rate-limiting/requirements.md` — session-level and firm-level rate limits, OTR monitoring rules
9. `docs/system-design/features/027-rate-limiting/design.md` — token bucket implementation, OTR accumulator design

## Validation Pipeline Reference

The 25-step pipeline processes orders in this sequence (consult requirements.md for current ordering):

1. Symbol / instrument existence
2. Instrument trading state (I-1)
3. Participant suspended (A-1)
4. Participant authorization (A-2)
5. Order type / TIF validity
6. Price validity (P-1..P-3)
7. Quantity validity (Q-1..Q-3)
8. Market phase / order type compatibility (I-2)
9. Duplicate ClOrdID (D-1)
10. Message rate limit (R-1)
11. Max resting orders (R-2)
12. TransactTime bounds (T-1, T-2)
13–25. Risk, short-sell, wash-trade, and RFQ rules (N-1..N-4, C-1, SS-1..SS-2, WT-1, RF-1..RF-6)

## Review Checklist

### 1. Instrument and Market State

- [ ] I-1 lists 6 trading states (CONTINUOUS, PRE_OPEN, HALTED, SUSPENDED, CLOSING_AUCTION, CLOSED). Are there other states needed? e.g., PRE_CLOSE, POST_CLOSE, INTRADAY_AUCTION.
- [ ] I-2 (Market Phase Compatibility): for CLOSING_AUCTION phase, which order types are permitted? Typically limit orders only — market orders are usually rejected during auctions.
- [ ] Is there a rule for when an instrument transitions from HALTED back to CONTINUOUS? Are resting orders that were accepted during CONTINUOUS retained, or cancelled on halt?
- [ ] SUSPENDED vs HALTED: is the distinction between these two states documented? (Halted = temporary; Suspended = regulatory or operational action with different recovery path)

### 2. Participant Checks

- [ ] A-2 (Participant Authorization): what FIX field carries participant identity? Is it `SenderCompID` (tag 49) or `Account` (tag 1), or both?
- [ ] Is there a rule for participants who are authorized for the instrument but have exceeded a firm-level risk limit set externally (pre-loaded risk state)?
- [ ] What happens when a participant's authorization is revoked while they have resting orders? Are existing orders cancelled or left to rest?

### 3. Price Validity

- [ ] P-1..P-3: are tick-size rules (minimum price increment) included? Submitting a price that is not a valid tick size is a common pre-trade rejection.
- [ ] Is there a price reasonability check (e.g., limit price within X% of last trade or NBBO)? This is common as a "fat-finger" guard.
- [ ] For stop orders, is the stop price validated to be on the correct side of the current market? (A buy stop below the current market price would trigger immediately — is this allowed or rejected?)
- [ ] Is `Price=0` for a market order explicitly allowed? Or should the session layer strip the Price tag for market orders?

### 4. Quantity Validity

- [ ] Q-1..Q-3: is there a minimum order size (lot size) check in addition to the max quantity check?
- [ ] Is there a rule for non-integer quantities if the instrument requires whole-lot trading?
- [ ] For `BOTH` mode instruments, are the RFQ size limits separate from the CLOB order quantity limits?

### 5. Duplicate ClOrdID (D-1)

- [ ] D-1 is scoped to the session (resets on `Logon` with `ResetSeqNumFlag=Y`). What about a client who reconnects **without** `ResetSeqNumFlag=Y`? The session sequence resets but should the ClOrdID registry persist or reset?
- [ ] For `OrderCancelReplaceRequest`, the client supplies `OrigClOrdID` (tag 41) and a new `ClOrdID` (tag 11). Is the new ClOrdID checked for duplicate against the registry?
- [ ] Is the ClOrdID registry checked for duplicate at the session layer before the `MatchingCommand` is created, or inside `PreTradeValidator`?

### 6. Rate and Capacity Limits

- [ ] R-1 (Token Bucket Rate Limit): what is the configured default rate? Is it per-session or per-participant (a participant may have multiple sessions)?
- [ ] R-1: what is the rejection reason code when rate-limited? Is a `Business Message Reject` (35=j) used instead of an `ExecutionReport` with `OrdRejReason`?
- [ ] R-2 (Max Resting Orders): is the count per-session or per-participant-account?
- [ ] R-2: when a cancel request reduces the resting order count below the limit, does the engine immediately allow new orders (real-time counter), or batch-update periodically?

### 7. Notional and Risk Limits

- [ ] N-1 (Notional Cap): for market orders, what price is used to compute notional value (no limit price available)? Last trade price? Best opposite price? Worst-case collar price?
- [ ] N-2 (Open Order Exposure): the rule applies a delta on cancel/replace. What if the cancel/replace increases quantity? Is the incremental exposure check applied to the delta only, or re-evaluated on the new total?
- [ ] N-3 (Position Limit): is the limit checked against net position only, or gross (long + short separately)? For accounts that are both long and short in the same instrument, gross limits are stricter.
- [ ] N-4 (Daily Volume): is the volume limit in notional or in shares/contracts?
- [ ] Are the risk limits (N-1..N-4) configurable per-instrument, per-participant, or both? The design should state the granularity.
- [ ] What happens to an open order if a participant reaches their notional cap due to a fill on another order? Is the open order cancelled (position limit exceeded at fill time)?

### 8. Order Consistency

- [ ] C-1 (Stop Price Sanity): for a buy stop-limit, the stop price must be above the current market price AND the limit price must be ≥ the stop price. Is the stop-limit price relationship validated (limit ≥ stop for buy; limit ≤ stop for sell)?
- [ ] Is there a rule for a limit order whose price equals the best opposite side exactly (i.e., the order is immediately marketable at the time of submission)? This is normal and should not be rejected, but is it worth calling out explicitly?

### 9. Short Sell Rules

- [ ] SS-1 (Short Sell Marking): FIX tag 54 `Side=5` (Sell Short) vs `Side=2` (Sell). Is there a rule for when `Side=2` is submitted for a position the participant doesn't own? (This is an SBR/locate requirement — depends on jurisdiction.)
- [ ] SS-2 (SSR Price Test): the Short Sale Rule price test applies when a stock is on the "restricted list" (has declined 10%+ from prior close). Is there a mechanism to load and update the SSR-restricted instrument list?
- [ ] SS-2: the price test requires a short sale to be at or above the national best bid. In the context of this single-venue system, is the "national best bid" this venue's best bid, or does it require an external NBBO feed?
- [ ] Is there a rule for `Side=6` (Sell Short Exempt) — orders exempt from SSR price test? Common for market makers.

### 10. Wash Trade / SMP

- [ ] WT-1 (Firm-Level Wash Trade Prevention): this overlaps with SMP (Rule 6 in CLOB matching). Is it possible to trigger both WT-1 (at the pre-trade layer) and SMP (at the matching layer) for the same order? Are they redundant?
- [ ] WT-1 uses `Account` (tag 1) as the firm identifier. What if the same firm uses different account tags for different desks? Should wash-trade detection be at the `SenderCompID` level instead?
- [ ] Is there a rule for cross-desk or cross-session wash-trades within the same firm? (e.g., session A buys and session B sells the same instrument for the same account — different session but same account tag)

### 11. Cancel/Replace Re-Validation

The design includes a cancel/replace re-validation table. Verify:

- [ ] For each of the 25 validation steps, is it documented whether it re-runs on cancel/replace?
- [ ] Does a cancel/replace that only decreases quantity (no price change) re-run notional/exposure checks? (The delta is negative — a decrease — so it should pass trivially, but should still run for correctness.)
- [ ] Does the instrument trading state (I-1) re-run on cancel/replace? If the instrument is halted after the original order was accepted, should the cancel/replace be rejected?
- [ ] Does the participant authorization check (A-2) re-run on cancel/replace? If authorization was revoked after the original order, should modify be rejected?

### 12. RFQ-Specific Rules (RF-1..RF-6)

- [ ] RF-2 (Requester Role): if the participant has role `BOTH` (REQUESTER and DEALER), can they submit a QuoteRequest? The role check should allow REQUESTER and BOTH, block DEALER-only.
- [ ] RF-3 (Dealer Role): similarly, should allow DEALER and BOTH, block REQUESTER-only.
- [ ] RF-6 (ActiveRfqSet): is an instrument's ActiveRfqSet the same as the instrument's CLOB order book in terms of thread ownership (single `InstrumentProcessor` thread)? If so, the lookup is allocation-free. If not, is there a cross-thread access concern?
- [ ] RF-5 (Quote size re-validation): does this apply the same Q-1..Q-3 quantity rules as for limit orders? Is there a minimum quote size distinct from minimum order size?

### 13. Rate Limiting and Order-to-Trade Ratio (Feature 027)

- [ ] Are the session-level and firm-level rate limit rules fully specified? Is the distinction between the two documented (per-connection vs per-SenderCompID)?
- [ ] Is the token bucket implementation detail (burst size, refill rate) documented? Are both configurable?
- [ ] What is the FIX rejection message when rate limiting fires — `BusinessMessageReject` (35=j), `ExecutionReport` with `ExecType=Rejected`, or `Reject` (35=3)? Is the same message type used for session-rate vs firm-rate breaches?
- [ ] Is the OTR (Order-to-Trade Ratio) monitoring rule clearly defined: what counts as an "order" (new, cancel, cancel/replace) vs a "trade" (fill)?
- [ ] What is the OTR measurement window (rolling window or fixed period)? What is the breach threshold?
- [ ] What action is taken on OTR breach: warn only, throttle, or disconnect?
- [ ] Is the OTR counter per-session, per-participant (firm), or per-instrument?
- [ ] Does the OTR counter reset on session reconnect? What if the session reconnects before the window expires?
- [ ] Is OTR monitoring compatible with the kill switch (A-1)? Can the kill switch be triggered by persistent OTR breach?
- [ ] Are IOC/FOK orders that result in zero fills counted as "orders" for OTR purposes? They generate real order flow but no trades.
- [ ] Does cancel/replace count as one order event or two (cancel + new)?

### 14. Missing Rules to Consider

The following are common pre-trade checks not visible in the current rule set — consider whether they are out of scope or missing:

| Check | Rationale | Verdict |
|-------|-----------|---------|
| Tick-size compliance | Price is a valid multiple of the minimum increment | Missing / Out of scope? |
| Fat-finger price guard | Limit price within X% of last trade (distinct from collar, which is for market orders) | Missing / Out of scope? |
| Order-size lot compliance | Quantity is a valid multiple of the minimum lot size | Missing / Out of scope? |
| Margin / buying power | Available cash or margin sufficient for the notional order value | Missing / Out of scope? |
| Locate requirement for short sell | Locate confirmation must be on file before short sale submission | Missing / Out of scope? |
| Cross-order validation | A limit sell below current best bid (immediately marketable) — allowed or flagged? | Intentional (normal) |
| NMS Rule 611 (Reg NMS) | Trade-through prevention for multi-venue systems | Out of scope (single venue) |

## Output Format

### Status

Begin the report with a status line:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — The pre-trade validation pipeline is complete and consistent with regulatory requirements and exchange conventions. Ready for implementation.

**APPROVED WITH CONDITIONS** — Minor gaps with clear resolutions that do not introduce regulatory risk. Proceed once each condition is addressed. Immediately follow the status line with:

```
## Conditions
1. [Rule ID or "missing", scenario, recommended rule text]
```

**BLOCKED** — A required regulatory rule is absent, two rules contradict each other, or a validation step has undefined behaviour for a common order type. Design must be updated before implementation. Immediately follow the status line with:

```
## Blocking Issues
1. [Rule ID or "missing", why blocking (regulatory source or scenario), recommended fix]
```

An issue is **blocking** if: a regulatory obligation (Reg SHO, MiFID II pre-trade transparency, wash-trade prevention) is unaddressed; two rules produce contradictory rejection decisions for the same order; or a common order type (market, limit, stop) has no defined validation path.

An issue is a **condition** if: a best-practice check is absent but not legally required; an edge case (e.g., zero-width collar) lacks documented behaviour; or a scope question needs an explicit in/out-of-scope decision.

### Detail Sections

After the status (and Conditions / Blocking Issues if present), include:

**Well-Specified Rules** — validation rules that are complete, unambiguous, and consistent with standard exchange practice.

**Gaps Found** — for each gap:
- Rule ID (or "missing")
- The scenario not covered
- Regulatory/convention source (if applicable)
- Recommended rule text

**Interaction Risks** — pairs or groups of rules that could interact unexpectedly (e.g., WT-1 + SMP double-application, notional cap + market order with no limit price).

**Scope Questions** — checks that may need an explicit in-scope / out-of-scope decision recorded in the design.
