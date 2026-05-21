# T2-4 Dive: RFQ Zero-Dealer and W-3 Premature HIT_LIFT Edge Cases

**Review date:** 2026-03-24
**Tag:** T2-4
**Reviewers:** RFQ (conditions 1, 2, gaps 1, 2)
**Tier:** 2 — Resolve Before Feature Complete

## Issue Summary

Two independent but related gaps exist in the RFQ engine's input validation rules, both involving the `OPEN` state. First, a `QuoteRequest` that resolves to zero eligible dealers is accepted and enters `OPEN` with no mechanism to exit until the window timer expires naturally — burning an `RfqProcessor` slot and creating a misleading open window. Second, Rule TE-10 explicitly carves W-3 (requester-controlled close) out of premature-HIT_LIFT rejection, but does not define what happens when the requester sends `HIT_LIFT` or `COUNTER` in W-3 mode before any dealer has submitted a quote. Neither edge case is handled or documented.

---

## Issue 1: Zero-Dealer RFQ

### Detailed Explanation

When `DealerRouter` resolves the set of eligible dealers for a `QuoteRequest`, it intersects the per-instrument dealer allowlist (or the global `DEALER` participant set if no allowlist is configured) with the set of currently connected sessions.

If this intersection is empty — because:
- The per-instrument `dealers` allowlist is configured but none of the listed dealers are connected, or
- No `DEALER`-role participants are connected to the RFQ port, or
- All eligible dealers are already at their per-session concurrent-RFQ limit

…the `DealerRouter` invites zero dealers. The RFQ transitions to `OPEN` with an empty invited set.

The **Eager EXPIRED** rule (Rule RF-LC) states: *"if all invited dealers reach a terminal per-dealer state (`PASSED`, `WITHDRAWN`, or `QUOTE_EXPIRED`) before the window timer fires, and no `ACTIVE_INDICATIVE` or `ACTIVE_TRADEABLE` quotes remain, the RFQ moves immediately to `EXPIRED`."*

With zero invited dealers, the condition "all invited dealers are terminal" is vacuously true from `t=0`. However, the design does not confirm the engine evaluates this at `OPEN` entry. If it does not, the RFQ sits in `OPEN` for the full window duration (potentially 30–120 seconds per config) with:
- No dealer to respond
- No quotes that could ever arrive (uninvited dealers cannot submit quotes for this RFQ)
- The requester waiting indefinitely until the timer fires
- An `RfqProcessor` slot consumed for the full window duration

This also creates a confusing client experience: the requester receives `QuoteStatus=16 (Active)` confirming the RFQ is live, then waits in silence until it expires with `Text="All dealers have passed or withdrawn"` — semantically misleading since no dealers were ever involved.

### How Similar Systems Handle It

**Bloomberg TSOX**: Rejects a `QuoteRequest` with `QuoteReqRejReason=7 (NoMatchForInquiry)` if the router resolves zero dealers at request time. The Bloomberg FIX API documentation explicitly states this as the response to an RFQ that cannot be routed.

**Tradeweb**: Returns a session-level reject equivalent to "no eligible dealers" before opening a quote window. The requester knows immediately that the request cannot be executed.

**MarketAxess**: Similarly rejects with a `QuoteRequestReject` before entering an open quote collection phase.

**FIX 4.4 spec**: `QuoteReqRejReason=7 (NoMatchForInquiry)` is defined precisely for this scenario: the venue's routing logic cannot identify any counterparties that match the inquiry criteria.

The universal convention is **fail-fast at request time**: if no dealers can be invited, reject immediately.

### Recommendation

Add a new validation step to `QuoteRequest` processing, executed after `DealerRouter` resolves the eligible dealer set but before the `RfqProcessor` is acquired from the pool and `DEALER_INVITED` events are emitted:

**Add Rule RF-7 — Zero Eligible Dealers Rejection:**

> If `DealerRouter` resolves zero eligible dealers for the `QuoteRequest` (after applying the per-instrument allowlist filter and the connected-session filter), the `QuoteRequest` is rejected with `QuoteRequestReject` (35=AG), `QuoteReqRejReason=7 (NoMatchForInquiry)`, `Text="No eligible dealers are available for this instrument"`. No `RfqProcessor` is acquired from the pool; no `DEALER_INVITED` events are emitted; no window timer is armed.

This check must occur before pool acquisition to avoid consuming an `RfqProcessor` slot for a request that cannot proceed.

**Add AC-RFQ-90:**
> `QuoteRequest` when zero dealers are eligible (allowlist configured but none connected): `QuoteRequestReject` (35=AG, `QuoteReqRejReason=7`); no `RfqProcessor` acquired; no timer armed.

---

## Issue 2: W-3 HIT_LIFT / COUNTER Before Any Quotes Exist

### Detailed Explanation

Rule TE-10 governs premature `HIT_LIFT` or `COUNTER` while the RFQ is in `OPEN`. It rejects such messages for W-1, W-2, and W-4 strategies. It then carves out W-3:

> "Exception: in strategy W-3 (requester-controlled close), the requester's `QuoteResponse` is the mechanism by which the window closes; therefore W-3 handles `QuoteResponse` directly in `OPEN` as a state-transition trigger, not as a premature rejection."

The W-3 carve-out is correct for the normal case: when dealers have submitted quotes, a `HIT_LIFT` in W-3+OPEN closes the window and executes the trade in a single step.

However, the carve-out creates an unguarded path: a requester receives `QuoteStatus=16 (Active)` and immediately sends `QuoteRespType=1 (HIT_LIFT)` referencing any `QuoteID` before any dealer has submitted a quote. At this point:

- `QuoteCollector` has zero active quotes
- The referenced `QuoteID` does not exist in the engine's state
- Rule TE-10 does not apply (W-3 is carved out)
- The engine reaches the HIT_LIFT handler with a non-existent `QuoteID`

The Error Handling table covers *"HIT_LIFT on withdrawn/passed/expired quote"* with a `QuoteStatusReport` rejection. This covers quotes that existed and went terminal. It does not cover a `QuoteID` that was never registered. Whether `QuoteCollector` handles an unknown `QuoteID` as a miss or produces undefined behavior is unspecified.

The `COUNTER` variant in W-3+OPEN with `allow-negotiation=true` hits the same gap: NEG-3 would attempt to look up a non-existent `QuoteID`.

### How Similar Systems Handle It

**Bloomberg TSOX** and **Tradeweb** both reject any requester action (accept/counter) in a "no quotes yet" state with a dedicated "no quotes available" error. Neither leaves this path undefined.

**Standard FIX 4.4 RFQ flow**: The protocol assumes a requester does not send `QuoteResponse` (35=AJ) until they have received at least one `Quote` (35=S). There is no standard behavior for `QuoteResponse` referencing a `QuoteID` that has never existed. The correct server response is a `BusinessMessageReject`.

### Recommendation

Extend Rule TE-10 with a sub-rule covering the W-3 zero-quote gap:

**Add Rule TE-10a — W-3 HIT_LIFT / COUNTER Before Any Active Quotes:**

> In strategy W-3 (requester-controlled close), a `QuoteResponse` (35=AJ) with `QuoteRespType=1 (HIT_LIFT)` or `QuoteRespType=2 (COUNTER)` received while the RFQ is in the `OPEN` state **and `QuoteCollector` has zero active quotes** (no `ACTIVE_TRADEABLE` or `ACTIVE_INDICATIVE` quotes exist) is rejected with `BusinessMessageReject` (35=j), `BusinessRejectReason=0 (Other)`, `Text="No quotes available"`. The RFQ remains in `OPEN`; the window continues.

This sub-rule applies only to the zero-active-quotes case. The normal W-3 path — where at least one active quote exists — is unchanged.

**Add AC-RFQ-91:**
> W-3 mode: requester sends `HIT_LIFT` while OPEN with zero active dealer quotes → `BusinessMessageReject` (35=j, `BusinessRejectReason=0`), `Text="No quotes available"`; RFQ remains OPEN.

---

## Interaction Between the Two Issues

These gaps can combine: a W-3 RFQ with zero eligible dealers would open a window with no dealers, and a requester who immediately sends `HIT_LIFT` would hit both gaps simultaneously. Adding RF-7 eliminates this compound case by rejecting before any window opens.

---

## Summary of Recommended Changes

| Document | Location | Change |
|----------|----------|--------|
| `requirements.md` | After Rule RF-D-2 | Add Rule RF-7: zero eligible dealers → `QuoteRequestReject (35=AG, QuoteReqRejReason=7)` before pool acquisition |
| `requirements.md` | After Rule TE-10 | Add Rule TE-10a: W-3 + OPEN + zero active quotes + HIT_LIFT/COUNTER → `BusinessMessageReject` |
| `requirements.md` | Acceptance Criteria | Add AC-RFQ-90 (zero-dealer rejection) and AC-RFQ-91 (W-3 premature HIT_LIFT) |
