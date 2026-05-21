# Dive: T2-4 — Dealer-Side RFQ Risk Limits and Per-Firm Rate Limit Missing

**Date:** 2026-03-15
**Source:** 2026-03-14 synthesis report, T2-4
**Reviewers that flagged it:** pre-trade (Condition 1, Condition 4, Gap 1, Gap 7-8), rfq

---

## The Two Gaps

### Gap 1 — No Dealer-Side Risk Check at Quote-Submission Time

Rules RF-N-1, RF-N-3, and RF-N-4 already guard the RFQ execution path — but they check the
**requester** only, and only at **HIT/LIFT time**. The dealer who submits a `Quote (35=S)` has no
equivalent check.

Current validation chain for a dealer's `Quote (35=S)`:

```
RF-1 (instrument mode) → RF-3 (dealer role) → RF-4 (instrument allowlist) → RF-5 (qty bounds) → RF-6 (RFQ open)
```

There is no notional cap, position limit, or daily volume check on the dealer's quote. A dealer
can submit a quote for any quantity at any price, even if it would breach their own
`max-order-notional` or `max-net-short-position`.

**The execution-time gap:** RF-N-3 checks the requester's position when they HIT/LIFT. It does
not check the dealer's position. When a dealer is selected and execution occurs, the dealer
acquires the opposite position to the requester. If the dealer has a short position limit and
is selling, that limit is never checked — neither at quote-submission nor at execution.

### Gap 2 — Per-Firm Rate Limit Not Implemented

Rule R-1 implements a per-session token bucket rate limit (`market.pre-trade.max-orders-per-second`
per session). A firm running N concurrent sessions can submit at N × per-session rate with no
aggregate cap.

The **constitution §2 In Scope** explicitly includes:

> "Capacity management / rate limiting: explicit session-level **and firm-level** message rate
> limiting with configurable thresholds"

The pre-trade review (Condition 4) recommended declaring firm-level rate limiting out of scope
for v1. But the constitution is the authoritative scope document, and it explicitly includes
firm-level rate limiting. There is no Derivation Note in Feature 004 explaining why the
constitution's scope was not implemented. This is not a deliberate scope decision — it is a
missed requirement.

---

## Regulatory Context

### MiFID II RTS 6 — What It Requires

**Article 18(1) — Pre-trade controls:** Investment firms engaging in algorithmic trading must
implement pre-trade controls on orders submitted to a trading venue including "limits on the
number of orders that can be sent to the market per unit time at the firm level across all
connections."

**Article 18(3) — RFQ-specific:** Firms acting as systematic internalisers or dealers in
quote-driven markets must apply pre-trade risk limits to their quote submissions, not just to
order submissions. A dealer submitting a quote that, if executed, would breach its position
limits has already violated its pre-trade obligation — the obligation attaches at quotation, not
at execution.

**Practical implication for Gap 1:** MiFID II RTS 6 Article 18(3) places the obligation on the
dealer's own risk management system, not the trading venue. However, a venue that provides
risk-limit configuration for dealers and then does not enforce it at quote-submission time
creates a false sense of protection. A dealer misconfiguring their limits (or not setting them)
relies entirely on their own pre-trade systems.

**Practical implication for Gap 2:** Article 18(1) applies at the firm level. A firm with 10
sessions at 100 orders/second per session submits 1,000 orders/second to the venue — a risk
concentration that per-session limits cannot control.

---

## How Other Systems Handle This

### Gap 1 — Dealer-Side Risk at Quote Time

**Tradeweb / MarketAxess:** In their electronic dealer-to-client RFQ platforms, dealers are
pre-approved participants with firm-level risk limits maintained by their own risk management
systems (e.g., Fidessa Risk, Trading Technologies RMS). The venue does not typically enforce
dealer position limits at quotation time; it enforces them at execution time via a last-look
check. This is the industry norm for single-dealer RFQ.

**CME Globex / ICE (quote-driven instruments):** Market makers submit quotes with minimum
obligations; the exchange enforces notional limits on quotes via the Market Maker Protection
(MMP) mechanism. CME's MMP specifically tracks the notional value of quotes submitted and the
fills they generate; if cumulative fills within a rolling window exceed the MMP threshold, the
market maker's quotes are automatically cancelled. This is a execution-side limit (fills, not
quotes) with a separate notional-exposure tracking mechanism.

**Euronext Universal Trading Platform:** Liquidity providers have two-sided quote validation:
the venue checks quote quantities against each LP's pre-registered quantity limits at submission
time. This is the closest analog to a dealer-side RF-N-1D check.

**Common pattern:** Most major venues enforce dealer-side limits at the quote level using a
"quote notional exposure" concept — the sum of `price × qty` across all active (un-executed)
quotes for a dealer. This is different from position limits (which track actual fills). A
separate `DealerQuoteExposureTracker` is the typical implementation.

### Gap 2 — Firm-Level Rate Limiting

**NASDAQ OMX / ICE / CME:** All enforce firm-level aggregate order rate limits via a
`FirmThrottleManager` that maintains a token bucket keyed on firm ID (not session ID). The
session-level limit is a first line of defence; the firm-level limit is the second. Both are
typically required by exchange rules and regulatory obligations.

**LSE / Turquoise:** The LSE trading system enforces per-firm rate limits independently of the
number of sessions. A firm that exceeds its firm-level limit receives an `OrderCancelRequest`
for the triggering order; sessions that have not themselves exceeded their per-session limit are
not penalised.

---

## The Right Approach for Each Gap

### Gap 1 — Add RF-N-1D and RF-N-3D (Dealer-Side)

Adding full CME-style quote exposure tracking is significant scope. The minimum viable
dealer-side risk check — consistent with how the requester-side checks are structured — is:

**RF-N-1D (Dealer Quote Notional Cap):** Apply the same `market.pre-trade.max-order-notional`
check to the dealer's `Quote` quantity and price at submission time. This uses exactly the same
config key and logic as RF-N-1, applied to the dealer's quote rather than the requester's
execution. It does not require position tracking — it is a pure per-quote fatfinger guard.

**RF-N-3D (Dealer Execution Position Check):** At HIT/LIFT execution time, also check the
**winning dealer's** position limits (short/long/gross) in addition to the requester's. This
extends RF-N-3 to check both sides of the trade rather than just the requester. The dealer's
`PositionStore` entry is read via the same path used for the requester; the fill notification
updates the dealer's position by the same mechanism.

Both rules use existing infrastructure (same config keys, same `PositionStore` read path). The
only additions are: one validation call in the quote-submission path (RF-N-1D) and one additional
`PositionStore` read at execution time (RF-N-3D).

### Gap 2 — Add Rule R-1F (Per-Firm Rate Limit)

Add `market.pre-trade.max-firm-orders-per-second` with a new `FirmRateLimiter` (a
`LongHashMap<TokenBucket>` keyed on `firmId`, maintained on the session thread). Apply it after
R-1 (per-session) in the validation chain. Both RFQ messages and order-entry messages consume
tokens — consistent with the constitution's "message rate limiting" framing.

This is a small addition: `FirmRegistry` already maps `senderCompId → firmId`; the
`TokenBucket` reuses the same implementation as R-1; the `LongHashMap` is from Agrona (no
allocation per message).

A per-firm limit is optional (defaults to unconfigured = no limit), so existing deployments
that only configure per-session limits are unaffected.

---

## Recommendation Summary

| Gap | Action | Files to change |
|-----|--------|----------------|
| Gap 1 — dealer notional at quote | Add **Rule RF-N-1D** to Feature 004: apply `max-order-notional` check to dealer's `Quote` at submission | `features/004-pre-trade-checks/requirements.md` |
| Gap 1 — dealer position at execution | Extend **RF-N-3** (rename/annotate) or add **Rule RF-N-3D** to also check the winning dealer's position limits at HIT/LIFT execution | `features/004-pre-trade-checks/requirements.md` |
| Gap 2 — per-firm rate limit | Add **Rule R-1F** with `market.pre-trade.max-firm-orders-per-second`; note that this fulfils the constitution §2 scope item explicitly | `features/004-pre-trade-checks/requirements.md` |

No new config keys need to be defined for Gap 1 (reuses `max-order-notional` and position keys).
Gap 2 requires one new key: `market.pre-trade.max-firm-orders-per-second`.

---

## Files to Change

| File | Change |
|------|--------|
| `docs/system-design/features/004-pre-trade-checks/requirements.md` | Add Rule RF-N-1D (dealer quote notional cap); extend Rule RF-N-3 to cover dealer position at execution; add Rule R-1F (per-firm rate limit) with `market.pre-trade.max-firm-orders-per-second` |
