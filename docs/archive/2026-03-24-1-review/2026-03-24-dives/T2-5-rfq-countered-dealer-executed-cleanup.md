# T2-5 Dive: RFQ COUNTERED Dealer Cleanup on EXECUTED Path

**Review date:** 2026-03-24
**Tag:** T2-5
**Reviewers:** RFQ (condition 4, gap 3)
**Tier:** 2 — Resolve Before Feature Complete

## Issue Summary

When an RFQ executes via `HIT_LIFT` against a non-countered dealer while another dealer is in `COUNTERED` state (`NEGOTIATING → EXECUTED`), the COUNTERED dealer is left in an unspecified state. Rule TC — the uniform terminal-cleanup backstop — covers only `EXPIRED` and `CANCELLED` transitions. The vague phrase in NEG step 7 ("receives a `QuoteStatusReport` indicating the RFQ is done") names no `QuoteStatus` value, specifies no terminal per-dealer state, and does not mention negotiation timer cancellation. Rule TE-5 (done-away notification) explicitly scopes itself to dealers in `ACTIVE_TRADEABLE` or `ACTIVE_INDICATIVE` state, excluding the `COUNTERED` dealer by its own parenthetical definition.

---

## Detailed Explanation

### The three rules that almost cover this case — and why none does

**Rule TC — Terminal Quote Cleanup** is designed as the uniform backstop. Its preamble reads:

> "On any EXPIRED or CANCELLED transition — regardless of the path that triggered it — the RFQ engine performs cleanup of all outstanding per-dealer quote states…"

It names the `COUNTERED` state as case 1, specifies the per-dealer terminal state (`QUOTE_EXPIRED` on EXPIRED; `WITHDRAWN` on CANCELLED), and the `QuoteStatus` value (`7 (Expired)` in both cases). Rule TC also cancels the negotiation timer handle before committing an EXPIRED state (item 4).

None of this applies on the EXECUTED path. The preamble says EXPIRED or CANCELLED. The EXECUTED transition is not listed.

**NEG step 7** names the scenario directly:

> "The trade executes immediately; the RFQ moves to EXECUTED. The targeted dealer (awaiting the counter-response) receives a `QuoteStatusReport` indicating the RFQ is done."

This is the only rule that addresses the COUNTERED dealer on the EXECUTED path. It says nothing about:
- Which `QuoteStatus` value the `QuoteStatusReport` carries
- What per-dealer state the COUNTERED dealer's quote transitions to (`QUOTE_EXPIRED`? `WITHDRAWN`? Left as `COUNTERED`?)
- Whether the negotiation timer handle is cancelled before committing `EXECUTED`

**Rule TE-5 — Post-Execution Dealer Notification** governs done-away notifications:

> "Non-selected dealers (those with `ACTIVE_TRADEABLE` or `ACTIVE_INDICATIVE` state at execution) are notified based on config…"

The parenthetical explicitly limits TE-5 to dealers in those two states. A `COUNTERED` dealer is in a different per-dealer state. TE-5 does not claim to cover it.

### The compound gap

The NEGOTIATING → EXECUTED path via `HIT_LIFT` creates three simultaneous gaps:

1. **No `QuoteStatus` value specified** for the COUNTERED dealer's terminal `QuoteStatusReport`. Implementors must guess. If they guess `QuoteStatus=7 (Expired)` they may be semantically wrong when `done-away-notification=true`. If they guess `QuoteStatus=17 (Canceled)` they diverge from the Rule TC EXPIRED behavior (which uses `7` for COUNTERED cleanup).

2. **No terminal per-dealer state specified** for the COUNTERED dealer's quote. The quote could plausibly be left in `COUNTERED` state (incorrect — no further state transitions are possible once EXECUTED), transition to `QUOTE_EXPIRED` (as in the EXPIRED path), or transition to `WITHDRAWN` (as in the CANCELLED path or as a done-away cleanup). An unspecified state means the `QuoteCollector` entry may never be released back to the pool.

3. **No negotiation timer cancellation** specified for the EXECUTED path. Rule TC item 4 cancels the negotiation timer before committing EXPIRED, but this item is in the EXPIRED/CANCELLED section only. If the EXECUTED path does not cancel the negotiation timer, a stale timer fire could attempt a `COUNTERED → ACTIVE_TRADEABLE` reversion on an already-terminal (EXECUTED) RFQ.

### Why the COUNTERED state requires separate treatment from ACTIVE_TRADEABLE

TE-5 handles `ACTIVE_TRADEABLE` dealers on EXECUTED correctly. The COUNTERED dealer is different in two ways:

1. **State machine position:** The COUNTERED dealer is in a negotiation initiated by the requester. The requester exploited the option to bail out of the counter and trade elsewhere. This is a mid-negotiation done-away — operationally distinct from an RFQ that closed normally in `QUOTES_PRESENTED`.

2. **Semantics at the dealer OMS:** The COUNTERED dealer has posted a counter-price, is awaiting a response, and has likely reserved capacity against that quote. From their perspective, they were in active negotiation when the position closed unexpectedly. Receiving `QuoteStatus=7 (Expired)` — which their OMS maps to "window timed out" — misclassifies the event. Receiving `QuoteStatus=17 (Canceled)` — "your quote was active but the trade went elsewhere" — is accurate.

---

## How Similar Systems Handle It

**Bloomberg TSOX:** When a counter is in progress and the requester executes with a different dealer, the counter-targeted dealer receives an explicit "RFQ traded away" notification, not a timer-expiry notification. The vendor documentation distinguishes "traded elsewhere during counter" from "counter timeout" and assigns different status codes to each. This mirrors the done-away-notification=true behavior.

**Tradeweb:** The dealer in a counter-pending state receives a push notification that the RFQ has been executed with another dealer. The notification uses the same "done away" semantics (equivalent to `QuoteStatus=17`) regardless of whether the dealer was in QUOTES_PRESENTED or in mid-negotiation. Tradeweb does not treat mid-counter termination as an expiry event.

**MarketAxess:** When the opposite-side leg of a counter is closed by a trade, the counter-pending dealer receives a "trade away" notification at the negotiation level, not a "counter expired" notification. The distinction is meaningful for their dealer OMS reconciliation.

**Standard FIX 4.4 pattern:** There is no standard message for "your counter was abandoned because the requester traded elsewhere," but the FIX standard's `QuoteStatusReport` with `QuoteStatus=17 (Canceled)` and `Text="Done Away"` is the closest correct encoding. `QuoteStatus=7 (Expired)` carries the semantic meaning of timer expiry, which is factually incorrect in this case.

**Industry consensus:** All major multi-dealer RFQ venues treat a COUNTERED-dealer-on-EXECUTED as a variant of done-away, not a variant of expiry. The done-away-notification configuration should determine whether they receive the full done-away `QuoteStatus=17` or the quiet `QuoteStatus=7` — but in both cases the terminal state is `WITHDRAWN`, not `QUOTE_EXPIRED`.

---

## Recommendation

### Root cause: Rule TC's scope must expand to EXECUTED

Rule TC's preamble claims to be the "uniform backstop." Making it actually uniform requires adding an EXECUTED case. This is the single most important change.

### What the COUNTERED dealer should receive on EXECUTED

The mid-counter done-away is semantically identical to a regular done-away from the dealer's perspective. The `done-away-notification` config should govern the `QuoteStatus`:

| `done-away-notification` | Terminal per-dealer state | `QuoteStatus` | `Text` |
|--------------------------|--------------------------|---------------|--------|
| `true` | `WITHDRAWN` | `17 (Canceled)` | `"Done Away"` |
| `false` (default) | `WITHDRAWN` | `7 (Expired)` | *(empty)* |

The per-dealer state is `WITHDRAWN` in both cases (not `QUOTE_EXPIRED`): the dealer's quote was active and valid; it was not expired by a timer. The RFQ ended because the requester chose a different counterparty.

### Negotiation timer cancellation on EXECUTED

Before committing the `EXECUTED` state transition when the RFQ is in `NEGOTIATING`, the negotiation timer handle must be cancelled. This mirrors Rule TC item 4 for the EXPIRED path. Without this, a stale timer fire will attempt a `COUNTERED → ACTIVE_TRADEABLE` reversion on an already-terminal RFQ, producing a spurious per-dealer state update.

### Changes required

**1. Extend Rule TC to cover EXECUTED:**

Add a new case to Rule TC:

> **6. EXECUTED transition from NEGOTIATING state:** If the RFQ transitions to `EXECUTED` while in `NEGOTIATING` state (i.e., the requester sends `HIT_LIFT` against a different dealer's `ACTIVE_TRADEABLE` quote while one dealer is in `COUNTERED` state):
>
> a. The negotiation timer handle (if armed) is cancelled before the EXECUTED state is committed.
>
> b. The COUNTERED dealer's quote transitions to `WITHDRAWN`. The dealer receives a terminal `QuoteStatusReport` (35=AI): if `done-away-notification=true`, `QuoteStatus=17 (Canceled)`, `Text="Done Away"`; if `done-away-notification=false`, `QuoteStatus=7 (Expired)`.
>
> c. The COUNTERED dealer's terminal notification is enqueued after the winning dealer's `ExecutionReport` and before the `RfqEvent (RFQ_EXECUTED)` is emitted.
>
> d. Any counter response received from the COUNTERED dealer after the EXECUTED state has been committed is discarded — the RFQ engine rejects it with `BusinessMessageReject` (35=j), `Text="RFQ is no longer active"`.

**2. Update NEG step 7 to reference Rule TC:**

Replace the vague phrase in NEG step 7:

> ~~"The targeted dealer (awaiting the counter-response) receives a `QuoteStatusReport` indicating the RFQ is done"~~

With:

> "The targeted dealer (in `COUNTERED` state) receives a terminal `QuoteStatusReport` per Rule TC item 6: if `done-away-notification=true`, `QuoteStatus=17 (Canceled)`, `Text="Done Away"`; if `done-away-notification=false`, `QuoteStatus=7 (Expired)`. The negotiation timer handle is cancelled before the EXECUTED state is committed."

**3. Update Rule TC's preamble:**

Change:

> "On any EXPIRED or CANCELLED transition…"

To:

> "On any EXECUTED (from NEGOTIATING), EXPIRED, or CANCELLED transition…"

**4. Add AC-RFQ-92 (zero-based on available AC slots):**

> **AC-RFQ-92:** `done-away-notification=true`: requester sends HIT_LIFT against non-countered dealer while NEGOTIATING → EXECUTED; COUNTERED dealer receives `QuoteStatusReport` (35=AI, `QuoteStatus=17 (Canceled)`, `Text="Done Away"`); COUNTERED dealer's quote transitions to `WITHDRAWN`; negotiation timer cancelled before EXECUTED committed. Integration test.

> **AC-RFQ-93:** `done-away-notification=false`: same scenario → COUNTERED dealer receives `QuoteStatusReport` (35=AI, `QuoteStatus=7 (Expired)`); COUNTERED dealer's quote transitions to `WITHDRAWN`. Integration test.

---

## Interaction with Existing Rules

- **Rule TE-5** remains unchanged. It covers ACTIVE_TRADEABLE and ACTIVE_INDICATIVE dealers. The COUNTERED dealer on EXECUTED is handled by the new Rule TC item 6, not by TE-5. There is no overlap.
- **Rule TC item 4** (negotiation timer cancellation on EXPIRED) is unchanged. The new item 6 adds the corresponding cancellation on EXECUTED.
- **AC-RFQ-55a and AC-RFQ-55b** (existing) test the EXPIRED path for COUNTERED cleanup. AC-RFQ-92 and AC-RFQ-93 add the EXECUTED path tests.

---

## Summary of Recommended Changes

| Document | Location | Change |
|----------|----------|--------|
| `requirements.md` | Rule TC preamble | Add "EXECUTED (from NEGOTIATING)" to scope |
| `requirements.md` | Rule TC | Add item 6: EXECUTED from NEGOTIATING — cancel negotiation timer, COUNTERED → WITHDRAWN, QuoteStatus per done-away-notification config |
| `requirements.md` | Rule NEG step 7 | Replace vague phrase with explicit reference to Rule TC item 6 and QuoteStatus values |
| `requirements.md` | Acceptance Criteria | Add AC-RFQ-92 (done-away-notification=true) and AC-RFQ-93 (done-away-notification=false) |
