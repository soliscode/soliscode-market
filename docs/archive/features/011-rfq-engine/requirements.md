# Feature 011 — RFQ Engine: Requirements

> See [design.md](design.md) for summary, scope, and derivation notes.
> See [../../system/constitution.md](../../system/constitution.md) §6 for related system-level success criteria.

---

## FIX Protocol Version

The RFQ workflow uses **FIX 4.4** on a dedicated port, separate from the order entry port. Both ports run FIX 4.4; they are kept separate to maintain distinct acceptor configurations (separate session identifiers, CompID pairs, independent sequence number spaces) and to enable per-port access control for different client populations.

The session layer runs two FIX 4.4 acceptors: one on the order entry port and one on the RFQ port. Both share the same `ParticipantRegistry` and `InstrumentStateStore`. QuickFIX/J supports multiple acceptors in the same JVM.

| Port | FIX version | Messages |
|------|------------|---------|
| Order entry | FIX 4.4 | NewOrderSingle, OrderCancelRequest, OrderCancelReplaceRequest, ExecutionReport, ... |
| RFQ | FIX 4.4 | QuoteRequest (35=R), Quote (35=S), QuoteStatusReport (35=AI), QuoteCancel (35=Z), QuoteRequestReject (35=AG), QuoteResponse (35=AJ), ExecutionReport (35=8) |

---

## RFQ Workflow Models

Two workflow models are supported. The model used for a given `QuoteRequest` is determined by whether the requester specifies a target dealer list.

| Model | Trigger | Dealers | Typical use |
|-------|---------|---------|-------------|
| **Multi-dealer** | `QuoteRequest` with no dealer list, or list with >1 entry | All eligible dealers, or the specified list | Competitive quote collection |
| **Single-dealer** | `QuoteRequest` with exactly one dealer specified | That dealer only | Bilateral negotiation |

---

## Instrument Trading Mode

Each instrument declares a `tradingMode` in config:

| Mode | NewOrderSingle | QuoteRequest |
|------|---------------|--------------|
| `ORDER` | Accepted | Rejected (RF-1) |
| `RFQ` | Rejected | Accepted |
| `BOTH` | Accepted | Accepted |

Order book and RFQ sessions for the same instrument are **fully isolated**: resting orders do not interact with quote responses; RFQ fills do not consume order book liquidity; RFQ trade prices do not trigger CLOB stop orders (see MD-3 — `LastTradePriceCache` is segmented by venue type).

---

## Participant Roles

Each `SenderCompID` is assigned a role in `ParticipantRegistry`:

| Role | Can send QuoteRequest | Can send Quote | Notes |
|------|-----------------------|----------------|-------|
| `REQUESTER` | Yes | No | Buy-side clients |
| `DEALER` | No | Yes | Market-makers, sell-side |
| `BOTH` | Yes | Yes | Participants that can do either |

Per-instrument dealer lists restrict which `DEALER` participants may respond to RFQs for that instrument. If no per-instrument list is configured, all `DEALER` participants are eligible.

---

## RFQ Lifecycle

### RFQ Session States

| State | Meaning |
|-------|---------|
| `OPEN` | `QuoteRequest` accepted; dealers invited; window is accepting quotes |
| `QUOTES_PRESENTED` | Window closed; surviving tradeable quotes forwarded to requester |
| `NEGOTIATING` | Requester sent a `COUNTER` `QuoteResponse`; awaiting dealer's updated quote |
| `EXECUTED` | Requester accepted a quote; trade completed |
| `EXPIRED` | Window closed with zero tradeable active quotes; or all quotes withdrawn, passed, or expired |
| `CANCELLED` | Requester sent `QuoteCancel` (35=Z) or `QuoteResponse` with `QuoteRespType=PASS` |

```mermaid
stateDiagram-v2
    [*] --> OPEN : QuoteRequest received
    OPEN --> QUOTES_PRESENTED : "≥1 tradeable quote at close"
    OPEN --> EXPIRED : "0 tradeable quotes at close"
    OPEN --> CANCELLED : QuoteCancel

    QUOTES_PRESENTED --> EXECUTED : HIT_LIFT
    QUOTES_PRESENTED --> NEGOTIATING : COUNTER
    QUOTES_PRESENTED --> CANCELLED : "PASS or QuoteCancel"

    NEGOTIATING --> QUOTES_PRESENTED : dealer updates quote
    NEGOTIATING --> EXECUTED : "HIT_LIFT (other dealer)"
    NEGOTIATING --> CANCELLED : "QuoteCancel or PASS"
    NEGOTIATING --> EXPIRED : timer expiry

    EXECUTED --> [*]
    EXPIRED --> [*]
    CANCELLED --> [*]

    OPEN : OPEN (window: W-1..W-4)
```

A requester may send `QuoteCancel` (35=Z) at any time while `OPEN`, `QUOTES_PRESENTED`, or `NEGOTIATING`, moving the RFQ immediately to `CANCELLED`. From `NEGOTIATING`, the requester may also send `QuoteRespType=Pass` to cancel, or `HIT_LIFT` against any other dealer's `ACTIVE_TRADEABLE` quote to execute immediately without waiting for the counter-response.

### Quote States (per-dealer, within an OPEN or NEGOTIATING RFQ)

Each dealer's participation state is tracked independently:

| State | Meaning |
|-------|---------|
| `ACTIVE_INDICATIVE` | Submitted with `QuoteType=0 (Indicative)`; visible to requester but not executable |
| `ACTIVE_TRADEABLE` | Submitted with `QuoteType=1` or `2 (Tradeable/Restricted Tradeable)`; eligible for execution |
| `PASSED` | Dealer explicitly passed; excluded from this RFQ; cannot resubmit |
| `WITHDRAWN` | Dealer sent `QuoteCancel` (35=Z) for this quote |
| `QUOTE_EXPIRED` | Quote's `ValidUntilTime` passed before the window closed |

---

## Quote Window Rules

### W-1 — Timer-Based Window

The window closes after `timerSeconds` seconds from when the `QuoteRequest` is received. If the requester includes `ExpireTime` (tag 126) in the request, that value overrides the global timer, capped at `market.rfq.quote-window.max-timer-seconds`. Quotes arriving after the window closes are rejected with `QuoteRequestReject` (35=AG).

### W-2 — Minimum-Dealer Threshold

The window closes immediately once `minDealerCount` dealers have submitted an `ACTIVE_TRADEABLE` quote. Indicative-only quotes (`ACTIVE_INDICATIVE`) are not counted toward the threshold; only firm, executable quotes trigger early closure. A timer acts as the outer bound; the window closes no later than the timer, even with fewer than `minDealerCount` tradeable responses.

### W-3 — Requester-Controlled Close

The window remains open until the requester sends `QuoteResponse` (35=AJ) with `QuoteRespType` other than `4 (Cover)`, or `QuoteCancel` (35=Z). A `QuoteResponse` with `QuoteRespType=4 (Cover)` is informational only (see TE-7) and does not close the window. A maximum timer still applies as a safety bound.

### W-4 — First-Response (Single-Dealer Only)

Applicable only when the `QuoteRequest` targets exactly one dealer. The window closes immediately upon receipt of the dealer's `Quote` (35=S) or `PASS` signal.

---

## Quote Submission Rules

### Q-S-1 — Quote Within Window

A dealer may only submit a `Quote` (35=S) while the RFQ is `OPEN` or `NEGOTIATING`. Submission after the window closes is rejected with `QuoteRequestReject` (35=AG), `QuoteReqRejReason=3 (Too late to enter)`.

### Q-S-2 — Single Active Quote Per Dealer Per RFQ

A dealer may have only one active quote per RFQ at a time. A second `Quote` from the same dealer replaces the first if `market.rfq.allow-dealer-quote-update=true`; otherwise rejected with `QuoteStatusReport` (35=AI, `QuoteStatus=5 Rejected`). A dealer who has `PASSED` cannot resubmit a quote for the same RFQ.

### Q-S-3 — Quote Withdrawal

A dealer withdraws a quote by sending `QuoteCancel` (35=Z). The quote moves to `WITHDRAWN`; the dealer receives `QuoteStatusReport` (35=AI) confirming the withdrawal. If no `ACTIVE_TRADEABLE` quotes remain, the RFQ moves to `EXPIRED`.

### Q-S-4 — Dealer Pass

A dealer explicitly declines to quote by sending a `Quote` (35=S) with `QuoteStatus=11 (Pass)`. The dealer's state for this RFQ moves to `PASSED`. The dealer:
- Receives `QuoteStatusReport` (35=AI, `QuoteStatus=11 Pass`) confirming the pass
- Cannot resubmit a quote for this RFQ
- Is excluded from quote presentation and post-execution notifications

### Q-S-5 — Two-Sided Quotes

Dealers may provide a two-sided quote (bid and ask) or a one-sided quote matching the side of the original request. A one-sided quote on the opposite side to the request is rejected.

### Q-S-6 — Per-Quote ValidUntilTime

A dealer may include `ValidUntilTime` (tag 62) to specify when their individual quote expires. The constraint is:

```
dealerValidUntilTime ≤ windowCloseTime
```

If `dealerValidUntilTime > windowCloseTime`, the `Quote` is rejected with `QuoteStatusReport` (35=AI, `QuoteStatus=5 Rejected`) indicating the validity period exceeds the window.

If `dealerValidUntilTime ≤ windowCloseTime`, the engine tracks expiry: when the time passes, the quote moves to `QUOTE_EXPIRED` and the dealer receives `QuoteStatusReport` (35=AI) with `QuoteStatus=7 (Expired)`. If no `ValidUntilTime` is present, the quote remains active until the window closes, is withdrawn, or the dealer passes.

---

## Quote Type Rules

The `QuoteType` (tag 537) field on a dealer's `Quote` (35=S) determines whether the quote is firm and executable.

| QuoteType value | Meaning | Eligible for execution? |
|----------------|---------|------------------------|
| `0` — Indicative | Price discovery only; non-binding | No |
| `1` — Tradeable | Firm price; can be executed against | Yes |
| `2` — Restricted Tradeable | Firm but subject to conditions | Yes (treated as Tradeable) |

### QT-1 — QuoteType Specification Policy

`market.rfq.quote-type.require-dealer-specification` (boolean, default `false`) controls whether dealers must include `QuoteType` (tag 537):

- `true`: A `Quote` omitting `QuoteType` is rejected with `QuoteStatusReport` (35=AI, `QuoteStatus=5 Rejected`); `Text="QuoteType required"`
- `false`: An absent `QuoteType` is assigned the configured default value from `market.rfq.quote-type.default` (one of `INDICATIVE` or `TRADEABLE`; default: `TRADEABLE`)

### QT-2 — Only Tradeable Quotes Are Executable

`ACTIVE_INDICATIVE` quotes are forwarded to the requester for informational purposes only. If the requester attempts to `HIT_LIFT` an indicative quote, the `QuoteResponse` is rejected with `QuoteStatusReport` (35=AI); `Text="Quote is indicative only"`.

When the window closes:
- **≥1 `ACTIVE_TRADEABLE` quote**: RFQ moves to `QUOTES_PRESENTED`; all active quotes (both types) are delivered with `QuoteType` visible
- **0 `ACTIVE_TRADEABLE` quotes**: RFQ moves to `EXPIRED`; requester receives `QuoteStatusReport`; `Text="No tradeable quotes received"`

---

## Quote Selection and Presentation

### QP-1 — Quote Ranking

When the window closes, `ACTIVE_TRADEABLE` quotes are ranked by the configured `quoteSelectionStrategy`:

| Strategy | Ranking |
|----------|---------|
| `BEST_PRICE` | Best price for the requested side; ties broken by quote submission time |
| `BEST_PRICE_AND_SIZE` | Best price first; among equal prices, largest quantity wins |
| `WEIGHTED` | Configurable weighted score of price and size |

`ACTIVE_INDICATIVE` quotes are appended after all tradeable quotes in the ranked list.

### QP-2 — Quote Presentation to Requester

All active quotes are forwarded as `QuoteStatusReport` (35=AI) messages, one per quote, in ranked order. Dealer identities are filtered through the configured `AnonymizationStrategy`:

| Strategy | Dealer identity in QuoteStatusReport |
|----------|--------------------------------------|
| `FULL_DISCLOSURE` | Dealer `SenderCompID` visible |
| `ANONYMOUS` | Replaced with opaque `QuoteID`; never revealed |
| `POST_TRADE` | Hidden during selection; revealed in `ExecutionReport` after trade |

### QP-3 — Requester Selects Any Tradeable Quote

The requester may accept any `ACTIVE_TRADEABLE` quote by its `QuoteID`, not just the best-ranked one.

---

## Trade Execution Rules

### TE-1 — Explicit Acceptance (EXPLICIT mode)

If `market.rfq.execution-mode=EXPLICIT` (default), the requester sends `QuoteResponse` (35=AJ) with `QuoteRespType=1 (HIT_LIFT)` referencing a `QuoteID`. The engine:

1. Verifies the quote is `ACTIVE_TRADEABLE` and `ValidUntilTime` has not passed
2. Determines the execution quantity per the `quantity-matching` policy (TE-4)
3. Executes the trade at the quoted price and the determined execution quantity
4. Sends `ExecutionReport` (35=8, `ExecType=Trade`) to both requester and winning dealer
4. Notifies non-selected dealers per TE-5

### TE-2 — Auto-Best Execution (AUTO_BEST mode)

If `market.rfq.execution-mode=AUTO_BEST`, when the window closes the system automatically executes against the top-ranked `ACTIVE_TRADEABLE` quote. The requester and winning dealer each receive an `ExecutionReport`. Non-selected dealers are notified per TE-5.

### TE-3 — Quote No Longer Valid at Acceptance

If `HIT_LIFT` references a `QuoteID` in state `WITHDRAWN`, `PASSED`, or `QUOTE_EXPIRED`, the response is rejected with `QuoteStatusReport` (35=AI); `Text="Quote no longer active"`. The requester must select another quote or initiate a new RFQ.

### TE-4 — Quantity Matching Policy

`market.rfq.quantity-matching` (enum, default `EXACT`) controls how quoted quantity is validated against requested quantity at both quote submission and execution time.

| Policy | Quote submission | Execution quantity | Use case |
|--------|-----------------|-------------------|----------|
| `EXACT` | Quoted quantity must equal requested quantity; quotes with a different quantity are rejected with `QuoteStatusReport` (35=AI, `QuoteStatus=5`), `Text="Quoted quantity must match requested quantity"` | Executes at the requested quantity (which equals quoted quantity) | Standardized lot sizes; dealers compete on price only |
| `DEALER_QUANTITY` | Quoted quantity may differ from requested quantity (dealer offers partial coverage or over-quotes) | Executes at the quoted quantity. The requester sees each dealer's quantity alongside their price and chooses which to accept. The requester may need to source the remainder elsewhere | Bond/credit markets with fragmented liquidity |
| `MINIMUM` | Quoted quantity may differ from requested quantity | Executes at `min(quotedQty, requestedQty)`. Over-quotes are capped at the requested quantity; under-quotes execute at the quoted quantity | FX-style venues; prevents over-execution while allowing partial coverage |

**Quote ranking interaction:** When `quantity-matching` is `DEALER_QUANTITY` or `MINIMUM` and `quoteSelectionStrategy=BEST_PRICE_AND_SIZE`, size ranking uses the effective execution quantity (i.e., the capped quantity for `MINIMUM` mode).

**AUTO_BEST interaction:** In `AUTO_BEST` mode with `DEALER_QUANTITY` or `MINIMUM`, the auto-selected best quote executes at its effective execution quantity. If the requester needs full coverage, `EXACT` mode should be used with `AUTO_BEST`.

### TE-5 — Post-Execution Dealer Notification

Non-selected dealers (those with `ACTIVE_TRADEABLE` or `ACTIVE_INDICATIVE` state at execution) are notified based on config:

| Config | Message sent to non-selected dealers |
|--------|--------------------------------------|
| `market.rfq.done-away-notification=true` | `QuoteResponse` (35=AJ) with `QuoteRespType=5 (Done Away)` |
| `market.rfq.done-away-notification=false` (default) | `QuoteStatusReport` (35=AI) with `QuoteStatus=7 (Expired)` |

Dealers in `PASSED`, `WITHDRAWN`, or `QUOTE_EXPIRED` state receive no post-execution notification.

### TE-6 — Requester Pass

If the requester sends `QuoteResponse` (35=AJ) with `QuoteRespType=6 (Pass)`, the RFQ moves to `CANCELLED`. All dealers with active quotes receive `QuoteStatusReport` (35=AI) with `QuoteStatus=7 (Expired)`. No trade occurs.

### TE-7 — Cover

If the requester sends `QuoteResponse` (35=AJ) with `QuoteRespType=4 (Cover)` referencing a `QuoteID`, the engine sends `QuoteStatusReport` (35=AI) to that dealer with `Text="Cover"`. This is informational only — no trade occurs and the RFQ remains in `QUOTES_PRESENTED`. The requester must subsequently send `HIT_LIFT` against another quote or cancel the RFQ.

### TE-9 — Unsupported QuoteRespType Values

The following `QuoteRespType` (tag 694) values are not supported and are rejected by the session layer before reaching the RFQ engine:

| QuoteRespType | Name | Handling |
|---------------|------|----------|
| 3 | Expired | Rejected with `BusinessMessageReject` (35=j), `BusinessRejectReason=5 (ConditionallyRequiredFieldMissing)`, `Text="QuoteRespType=3 (Expired) not supported; use QuoteCancel (35=Z) to withdraw quotes"`. Quote expiry is managed server-side by the venue's window and per-quote `ValidUntilTime` timers. Dealers who wish to withdraw a quote before expiry should use `QuoteCancel` (35=Z). |
| 7 | End | Rejected with `BusinessMessageReject` (35=j), `BusinessRejectReason=5 (ConditionallyRequiredFieldMissing)`, `Text="QuoteRespType=7 (End) not supported"`. The RFQ lifecycle is governed by the venue's state machine; clients cannot unilaterally end the quoting process. |

**Supported inbound `QuoteRespType` values:** 1 (Hit/Lift), 2 (Counter), 4 (Cover), 6 (Pass). Value 5 (Done Away) is outbound-only (server to non-selected dealers per TE-5) and is rejected if received inbound.

> **Future consideration:** `QuoteRespType=3` (Expired) could be made configurable in a future version (e.g. `market.rfq.allow-dealer-initiated-expiry=true`) to support venues where dealers are permitted to declare their own quotes expired rather than using `QuoteCancel`. This is deferred — v1 manages all quote expiry server-side.

### TE-8 — Selection Timeout

When `market.rfq.selection-timeout-seconds` is set to a positive value, the engine starts a per-RFQ selection timer the moment the RFQ enters `QUOTES_PRESENTED`. If the timer fires before the requester sends `HIT_LIFT`, `PASS`, or `QuoteCancel`:

1. The RFQ moves to `EXPIRED`
2. The requester receives `QuoteStatusReport` (35=AI) with `Text="Selection timeout expired"`
3. All dealers with `ACTIVE_TRADEABLE` or `ACTIVE_INDICATIVE` quotes receive `QuoteStatusReport` (35=AI) with `QuoteStatus=7 (Expired)`

When `market.rfq.selection-timeout-seconds=0` (default), no selection timer is armed and the requester may hold the session in `QUOTES_PRESENTED` until individual quote `ValidUntilTime` values expire or the session disconnects.

---

## Negotiation (Optional)

If `market.rfq.allow-negotiation=true`:

1. The requester may send `QuoteResponse` (35=AJ) with `QuoteRespType=2 (Counter)` referencing a `QuoteID`, including a counter-price; the RFQ moves to `NEGOTIATING`
2. **Only one counter may be outstanding at a time.** The `NEGOTIATING` state is singular — the requester cannot send concurrent counters to multiple dealers. While the RFQ is in `NEGOTIATING`, any additional `COUNTER` is rejected with `BusinessMessageReject` (35=j), `Text="Counter already outstanding"`. The requester must wait for the targeted dealer to respond (or the negotiation timer to fire) before sending another counter
3. The targeted dealer receives the counter as `QuoteResponse` (35=AJ) with `QuoteRespType=2 (Counter)`, with the counter price in `BidPx` (tag 132) or `OfferPx` (tag 133) depending on the side of the original request
4. The dealer responds with an updated `Quote` (35=S); the RFQ moves back to `QUOTES_PRESENTED` with the updated quote
5. Only one counter round per dealer is supported; a second `COUNTER` targeting the same dealer (after returning to `QUOTES_PRESENTED`) is rejected
6. **Negotiation timer:** A configurable `market.rfq.negotiation-timeout-seconds` (default: `0` = disabled) governs how long the engine waits in `NEGOTIATING`. If set to a positive value, a per-counter timer fires after that many seconds; the RFQ moves to `EXPIRED` and both the requester and targeted dealer are notified. The original window timer is always the absolute backstop — if it elapses while `NEGOTIATING` (regardless of whether the negotiation timer is configured), the RFQ moves to `EXPIRED`
7. **NEGOTIATING → EXECUTED:** While `NEGOTIATING`, the requester may send `HIT_LIFT` against any **other** dealer's `ACTIVE_TRADEABLE` quote (i.e. a quote not targeted by the counter). The trade executes immediately; the RFQ moves to `EXECUTED`. The targeted dealer (awaiting the counter-response) receives a `QuoteStatusReport` indicating the RFQ is done
8. **NEGOTIATING → CANCELLED:** While `NEGOTIATING`, the requester may cancel the RFQ at any time by sending `QuoteCancel` (35=Z) or `QuoteResponse` with `QuoteRespType=6 (Pass)`. The RFQ moves to `CANCELLED`. All dealers with active quotes (including the counter-targeted dealer) receive `QuoteStatusReport` (35=AI) with `QuoteStatus=7 (Expired)`

---

## Disconnect Handling

### DC-1 — Requester Disconnect

If the requester's FIX session disconnects while an RFQ is in any non-terminal state (`OPEN`, `QUOTES_PRESENTED`, `NEGOTIATING`), the RFQ moves immediately to `CANCELLED`. All dealers with active quotes receive `QuoteStatusReport` (35=AI) with `QuoteStatus=7 (Expired)`.

### DC-2 — Dealer Disconnect (Configurable)

Each dealer FIX session has a per-session `rfq-cancel-on-disconnect` configuration (boolean, default `true`) that controls whether active quotes are automatically withdrawn on disconnect. This mirrors the order-entry `cancel-on-disconnect` configuration from [Feature 008](../008-cancel-on-disconnect/requirements.md).

**`rfq-cancel-on-disconnect=true` (default):**

On `onLogout()` for a dealer session, the session layer sends a `WithdrawAllQuotes(dealerSessionId)` `RfqCommand` to the RFQ engine via the RFQ transport. The RFQ engine processes the command as follows:

1. All quotes from this dealer in state `ACTIVE_TRADEABLE` or `ACTIVE_INDICATIVE` are moved to `WITHDRAWN`.
2. For each affected RFQ, the dealer receives `QuoteStatusReport` (35=AI) confirming the withdrawal (stored in QFJ `MessageStore` for gap-fill on reconnect).
3. If an RFQ now has zero `ACTIVE_TRADEABLE` quotes remaining:
   - From `OPEN`: the window continues; other dealers may still submit quotes. If the window closes with zero tradeable quotes, the RFQ moves to `EXPIRED`.
   - From `QUOTES_PRESENTED`: the RFQ moves to `EXPIRED` if no other tradeable quotes remain; otherwise the requester may still select from remaining quotes.
4. If the dealer was the counter-target during `NEGOTIATING`: the counter is treated as expired, the RFQ moves back to `QUOTES_PRESENTED` (if other tradeable quotes remain) or `EXPIRED` (if none remain). The requester receives `QuoteStatusReport` indicating the counter-target dealer has withdrawn.

**`rfq-cancel-on-disconnect=false`:**

Quotes survive the dealer disconnect. The dealer's `ACTIVE_TRADEABLE` and `ACTIVE_INDICATIVE` quotes remain eligible for selection and execution. Backstops:

- **Per-quote `ValidUntilTime`** provides natural expiry for individual quotes.
- **Window timer** provides the outer bound for quotes without `ValidUntilTime`.
- **Negotiation timer** provides the backstop if the dealer is the counter-target — the timer fires and the RFQ moves to `EXPIRED` without the dealer needing to respond.

If the requester sends `HIT_LIFT` against a disconnected dealer's quote, the trade executes normally. Both `ExecutionReport` messages (requester and dealer) are generated. The dealer's report is stored in the QFJ `MessageStore` and delivered via standard FIX `ResendRequest` gap-fill when the dealer reconnects.

### DC-3 — Logon Gating for RFQ Sessions

When `rfq-cancel-on-disconnect=true`, the session layer registers a `PendingWithdrawAll` entry on disconnect, analogous to the order-entry `PendingCancelAll` registry. A reconnecting dealer's Logon is rejected until all `WithdrawAllQuotes` events have been processed, preventing the new session from submitting quotes for RFQs that are still resolving withdrawals from the previous session.

When `rfq-cancel-on-disconnect=false`, no Logon gating is applied. The dealer reconnects immediately and may submit new quotes. Existing quotes from the previous session remain active under their original `QuoteID`s.

---

## Market Data Publication

### MD-1 — Trade Print on Execution

When an RFQ executes, the RFQ engine emits an `RfqTradeEvent` that the market data layer publishes alongside order-book fills.

### MD-2 — Quote Privacy

Quote prices and dealer identities are never published to the market data feed.

### MD-3 — Last Trade Price Update

The executed RFQ price updates the **RFQ venue slot** in `LastTradePriceCache` for the instrument. `LastTradePriceCache` is segmented by venue type: CLOB fills update the CLOB slot; RFQ fills update the RFQ slot. The CLOB stop-order trigger mechanism (`checkTriggers`) reads only the CLOB slot, so RFQ executions never trigger CLOB stop orders. Pre-trade price band checks and market-data last-trade publications use whichever slot was most recently updated (the cache tracks a single `lastUpdateSource` per instrument).

---

## Edge Cases

| Case | Resolution |
|------|------------|
| QuoteRequest for ORDER-mode instrument | Rejected (RF-1) before reaching the RFQ engine |
| No dealers respond before timer expiry | RFQ moves to `EXPIRED`; requester receives `QuoteStatusReport` |
| All dealers pass or withdraw before window closes | RFQ moves to `EXPIRED` |
| All submitted quotes are INDICATIVE at window close | RFQ moves to `EXPIRED`; `Text="No tradeable quotes received"` |
| All TRADEABLE quotes expire (ValidUntilTime) before window closes | RFQ moves to `EXPIRED`; `Text="All tradeable quotes expired"` |
| Dealer submits quote for an RFQ they were not invited to | Rejected with `QuoteRequestReject`; `QuoteReqRejReason=5 (Not authorized)` |
| Window closes simultaneously with an arriving quote | Quote rejected; window-close event takes precedence |
| Auto-best: tie at identical price and size | Resolved by quote submission time (earlier wins) |
| Requester disconnects before accepting | RFQ moves to `CANCELLED`; dealers with active quotes notified (DC-1) |
| Dealer disconnects while OPEN, CoD=true | Quote withdrawn; if sole TRADEABLE dealer, window continues but closes with 0 tradeable quotes → EXPIRED (DC-2) |
| Dealer disconnects while OPEN, CoD=false | Quote survives; dealer receives withdrawal/fill reports on reconnect via gap-fill |
| Dealer disconnects while QUOTES_PRESENTED, CoD=true | Quote withdrawn; if no TRADEABLE quotes remain, RFQ moves to EXPIRED; otherwise requester selects from remaining (DC-2) |
| Dealer disconnects while QUOTES_PRESENTED, CoD=false | Quote remains ACTIVE_TRADEABLE; requester may HIT_LIFT; ExecutionReport delivered to dealer on reconnect |
| Counter-target dealer disconnects while NEGOTIATING, CoD=true | Counter treated as expired; RFQ moves to QUOTES_PRESENTED (or EXPIRED if no other tradeable quotes) (DC-2) |
| Counter-target dealer disconnects while NEGOTIATING, CoD=false | Negotiation timer provides backstop; timer fires → RFQ EXPIRED |
| Dealer reconnects after CoD=true withdrawal | Logon gated by PendingWithdrawAll until all withdrawals processed; dealer receives QuoteStatusReport withdrawals via gap-fill (DC-3) |
| Dealer reconnects after CoD=false disconnect; quote was executed while disconnected | Dealer receives ExecutionReport via FIX ResendRequest gap-fill |
| Two dealers disconnect simultaneously, CoD=true, both had TRADEABLE quotes | Both quotes withdrawn; if no TRADEABLE quotes remain across any dealer, RFQ moves to EXPIRED |
| Single-dealer W-4: dealer passes | RFQ moves to `EXPIRED` immediately |
| Dealer attempts to resubmit after PASS | Rejected; `QuoteStatusReport` (35=AI) with `Text="Already passed on this RFQ"` |
| Dealer ValidUntilTime equals window close time | Accepted; quote is active until the window closes (inclusive) |
| Dealer ValidUntilTime > window close time | Quote rejected with `QuoteStatusReport` (35=AI, `QuoteStatus=5`) indicating validity exceeds window |
| QuoteType absent; `require-dealer-specification=true` | Quote rejected; `QuoteStatusReport` (35=AI, `QuoteStatus=5`) with `Text="QuoteType required"` |
| QuoteType absent; `require-dealer-specification=false` | `market.rfq.quote-type.default` applied |
| Requester sends HIT_LIFT against an INDICATIVE quote | Rejected; `QuoteStatusReport` with `Text="Quote is indicative only"` |
| PASS sent by dealer who previously had an ACTIVE quote | Both the active quote and the dealer's participation are removed in one atomic step |
| Requester sends COVER then HIT_LIFT for another quote | COVER is informational only; HIT_LIFT proceeds normally against any ACTIVE_TRADEABLE quote |
| `done-away-notification=true`: winning dealer receives DONE_AWAY by mistake | Winning dealer only receives `ExecutionReport`; TE-5 excludes the winner from DONE_AWAY |
| RFQ trade on BOTH-mode instrument | Executes independently; order book unaffected |
| Negotiation timer (`negotiation-timeout-seconds`) elapses while NEGOTIATING | RFQ moves to `EXPIRED`; both requester and targeted dealer notified |
| Window timer elapses while NEGOTIATING (negotiation timer disabled or still running) | Window timer is absolute backstop; RFQ moves to `EXPIRED` regardless |
| While NEGOTIATING, requester sends HIT_LIFT against non-countered dealer's quote | Trade executes immediately; RFQ moves to `EXECUTED`; targeted dealer receives `QuoteStatusReport` |
| While NEGOTIATING, requester sends QuoteCancel (35=Z) | RFQ moves to `CANCELLED`; targeted dealer and all dealers with active quotes notified |
| While NEGOTIATING, requester sends QuoteRespType=Pass | RFQ moves to `CANCELLED`; same notifications as QuoteCancel |
| While NEGOTIATING, requester sends a second COUNTER to a different dealer | Rejected with `BusinessMessageReject`; only one counter outstanding at a time |
| Inbound QuoteResponse with QuoteRespType=3 (Expired) | Rejected with `BusinessMessageReject`; quote expiry is server-managed (TE-9) |
| Inbound QuoteResponse with QuoteRespType=7 (End) | Rejected with `BusinessMessageReject` (TE-9) |
| Inbound QuoteResponse with QuoteRespType=5 (Done Away) | Rejected with `BusinessMessageReject`; value 5 is outbound-only (TE-9) |
| `EXACT` mode: dealer quotes quantity different from requested | Quote rejected with `QuoteStatusReport` (TE-4) |
| `DEALER_QUANTITY` mode: dealer quotes less than requested, requester accepts | Executes at quoted quantity; requester sources remainder elsewhere |
| `DEALER_QUANTITY` mode: dealer quotes more than requested, requester accepts | Executes at quoted quantity (full dealer amount) |
| `MINIMUM` mode: dealer quotes more than requested, requester accepts | Executes at requested quantity (capped) |
| `MINIMUM` mode: dealer quotes less than requested, requester accepts | Executes at quoted quantity |
| Dealer responds to counter after negotiation timer fires (but before window timer) | Counter response arrives after `EXPIRED` state; rejected with `QuoteRequestReject` |
| Selection timer (`selection-timeout-seconds`) elapses while QUOTES_PRESENTED | RFQ moves to `EXPIRED`; requester notified with `Text="Selection timeout expired"`; all active-quote dealers notified |
| Selection timeout and all quotes individually expired before it fires | The last `QUOTE_EXPIRED` event already moved RFQ to `EXPIRED`; selection timer is cancelled |

---

## Topology B/C Requirements (RFQ high availability)

| ID | Requirement |
|----|-------------|
| RH-01 | A dedicated RFQ sequencer instance (separate from the matching-layer sequencer) sits between the session layer and the RFQ engine; it assigns monotonic sequence numbers to `RfqCommand`s and owns the durable RFQ command log |
| RH-02 | In Topology B/C, both primary and standby `RfqEngine` processes tail the same RFQ sequencer log via `SequencerLogTransport`; the standby maintains a complete, up-to-date `RfqRegistry` but routes all produced events to a null sink until it acquires the RFQ-layer lease |
| RH-03 | In the primary role, when a timer fires (quote window close, per-quote `ValidUntilTime` expiry) the primary submits a synthetic `RfqCommand` to the RFQ sequencer and advances the RFQ or quote state on receipt of that command from the log |
| RH-04 | In the standby role, when a timer fires the standby marks the timer as `FIRED_PENDING` and does not submit a synthetic command; it waits for the primary's synthetic command to arrive in the log before advancing state |
| RH-05 | On lease acquisition (standby promoted to primary), any timers in `FIRED_PENDING` state have their synthetic commands submitted to the RFQ sequencer immediately before processing further log entries; duplicates are idempotent via the `RfqProcessor` state machine |
| RH-06 | Every timer deadline (window close time, per-quote `ValidUntilTime`) is recorded in the RFQ sequencer log as an absolute epoch timestamp at the time the timer is set; the standby re-arms its timers from these timestamps, eliminating any wall-clock dependency on standby start time |
| RH-07 | The standby RFQ engine pre-establishes outbound `Transport<RfqEvent>` connections to all session layer endpoints at standby startup; on lease acquisition event routing begins immediately with no connection setup delay |
| RH-08 | The RFQ-layer lease key is namespaced separately from the matching-layer lease (e.g. `market/rfq/lease/shard-0`); the same `LeaseManager` interface and `EtcdLeaseManager` implementation are used |

### RFQ Rolling Update Protocol

| ID | Requirement |
|----|-------------|
| RH-09 | Before a planned RFQ handoff can be initiated, a warm RFQ standby must be running and confirmed to be within the configured lag bound; all in-flight `RfqRegistry` sessions on the standby must be consistent with the primary's state |
| RH-10 | On planned RFQ handoff, the primary submits synthetic commands for any `FIRED_PENDING` timers before releasing the lease, ensuring no timer event is lost at the handoff boundary |
| RH-11 | FIX 4.4 client connections (dealers and requesters) remain intact throughout a planned RFQ engine update; no FIX Logout is sent and no session state is disrupted |
| RH-12 | On unplanned failover (primary crash), FIX 4.4 clients experience a TCP disconnect bounded by the etcd lease TTL; reconnection follows standard FIX sequence number resynchronisation; all in-flight RFQ sessions that had been replicated to the standby are preserved |

---

## Acceptance Criteria

| ID | Test Description | Type |
|----|-----------------|------|
| AC-RFQ-01 | QuoteRequest on ORDER-mode instrument → `QuoteRequestReject` (35=AG) | Unit |
| AC-RFQ-02 | QuoteRequest on RFQ-mode instrument from REQUESTER → RFQ enters OPEN | Unit |
| AC-RFQ-03 | QuoteRequest from DEALER-only participant → `QuoteRequestReject` | Unit |
| AC-RFQ-04 | Quote submission from REQUESTER-only participant → `QuoteRequestReject` | Unit |
| AC-RFQ-05 | Quote from dealer not in per-instrument allowlist → `QuoteRequestReject` | Unit |
| AC-RFQ-06 | Quote submitted within open window → `QuoteStatusReport` (35=AI, `QuoteStatus=0 Accepted`) sent to dealer | Unit |
| AC-RFQ-07 | Quote submitted after window closes → `QuoteRequestReject` (35=AG) | Unit |
| AC-RFQ-08 | RFQ messages accepted on FIX 4.4 RFQ port; order entry messages accepted on FIX 4.4 order entry port | Integration |
| AC-RFQ-09 | Timer-based window (W-1): closes after configured seconds; quotes presented | Integration |
| AC-RFQ-10 | W-1: requester's ExpireTime overrides default timer (within max-timer-seconds cap) | Unit |
| AC-RFQ-11 | W-1: requester's ExpireTime exceeds max-timer-seconds → capped at maximum | Unit |
| AC-RFQ-12 | Min-dealer window (W-2): closes when N dealers have submitted ACTIVE_TRADEABLE quotes; INDICATIVE-only quotes do not count; timer acts as outer bound | Integration |
| AC-RFQ-13 | Requester-controlled window (W-3): stays open until QuoteResponse or QuoteCancel | Integration |
| AC-RFQ-14 | First-response window (W-4): closes immediately on dealer's Quote or Pass | Integration |
| AC-RFQ-15 | Dealer submits second quote (update allowed): second replaces first | Unit |
| AC-RFQ-16 | Dealer submits second quote (update not allowed): rejected with QuoteStatusReport | Unit |
| AC-RFQ-17 | Dealer sends QuoteCancel (35=Z): quote moves to WITHDRAWN; QuoteStatusReport sent | Unit |
| AC-RFQ-18 | Dealer sends Quote with QuoteStatus=11 (Pass): state moves to PASSED; QuoteStatusReport sent | Unit |
| AC-RFQ-19 | Passed dealer attempts to resubmit: rejected with QuoteStatusReport | Unit |
| AC-RFQ-20 | Window closes; 0 ACTIVE_TRADEABLE quotes: RFQ moves to EXPIRED | Integration |
| AC-RFQ-21 | `require-dealer-specification=true`: Quote without QuoteType → QuoteStatusReport rejection | Unit |
| AC-RFQ-22 | `require-dealer-specification=false`, `default=TRADEABLE`: absent QuoteType → TRADEABLE | Unit |
| AC-RFQ-23 | `require-dealer-specification=false`, `default=INDICATIVE`: absent QuoteType → INDICATIVE | Unit |
| AC-RFQ-24 | Requester attempts HIT_LIFT on INDICATIVE quote → QuoteStatusReport rejection | Unit |
| AC-RFQ-25 | Window closes with ≥1 TRADEABLE and ≥1 INDICATIVE quote: TRADEABLE ranked first | Unit |
| AC-RFQ-26 | Dealer includes ValidUntilTime ≤ window close → quote accepted | Unit |
| AC-RFQ-27 | Dealer includes ValidUntilTime > window close → QuoteStatusReport rejection | Unit |
| AC-RFQ-28 | Quote expires before window close (ValidUntilTime): QuoteStatusReport Expired to dealer | Integration |
| AC-RFQ-29 | All TRADEABLE quotes expire before window close → RFQ moves to EXPIRED | Integration |
| AC-RFQ-30 | BEST_PRICE strategy: buy RFQ; dealer B ask=10.03 ranked above dealer A ask=10.05 | Unit |
| AC-RFQ-31 | ANONYMOUS strategy: QuoteStatusReport has masked dealer identity | Unit |
| AC-RFQ-32 | POST_TRADE strategy: identity hidden in QuoteStatusReport; revealed in ExecutionReport | Unit |
| AC-RFQ-33 | EXPLICIT mode: HIT_LIFT on TRADEABLE quote → ExecutionReport to both parties | Integration |
| AC-RFQ-34 | EXPLICIT mode: HIT_LIFT on withdrawn QuoteID → QuoteStatusReport rejection | Unit |
| AC-RFQ-35 | AUTO_BEST mode: top-ranked TRADEABLE quote auto-executed at window close | Integration |
| AC-RFQ-36 | `done-away-notification=true`: non-selected dealers receive QuoteResponse DONE_AWAY | Integration |
| AC-RFQ-37 | `done-away-notification=false`: non-selected dealers receive QuoteStatusReport Expired | Integration |
| AC-RFQ-38 | Winning dealer receives only ExecutionReport; not a DONE_AWAY notification | Integration |
| AC-RFQ-39 | Requester sends QuoteResponse PASS → RFQ CANCELLED; active-quote dealers notified | Integration |
| AC-RFQ-40 | Requester sends QuoteCancel while OPEN → RFQ CANCELLED immediately | Integration |
| AC-RFQ-41 | Requester sends QuoteCancel while QUOTES_PRESENTED → RFQ CANCELLED | Integration |
| AC-RFQ-42 | Requester sends COVER → targeted dealer receives informational QuoteStatusReport; RFQ stays QUOTES_PRESENTED | Unit |
| AC-RFQ-43 | Negotiation enabled: COUNTER → dealer updates quote → requester HIT_LIFT → trade | Integration |
| AC-RFQ-44 | Negotiation: second COUNTER targeting same dealer → rejected | Unit |
| AC-RFQ-45 | Negotiation timer elapses while NEGOTIATING → RFQ EXPIRED; both parties notified | Integration |
| AC-RFQ-46 | RFQ trade print published to market data feed; quote prices not published | Integration |
| AC-RFQ-47 | RFQ executed price updates RFQ venue slot in LastTradePriceCache; CLOB slot unchanged | Unit |
| AC-RFQ-48 | RFQ trade on BOTH-mode instrument does not affect resting order book and does not trigger CLOB stop orders | Integration |
| AC-RFQ-49 | Multi-dealer RFQ: requester selects non-best tradeable quote → trade at that price | Integration |
| AC-RFQ-50 | Single-dealer W-4: dealer passes → RFQ immediately EXPIRED | Integration |
| AC-RFQ-51 | While NEGOTIATING, requester sends HIT_LIFT against a non-countered dealer's ACTIVE_TRADEABLE quote → trade executes; RFQ EXECUTED; targeted dealer receives QuoteStatusReport | Integration |
| AC-RFQ-52 | While NEGOTIATING, requester sends QuoteCancel → RFQ CANCELLED; targeted dealer and all active-quote dealers notified | Integration |
| AC-RFQ-53 | While NEGOTIATING, requester sends QuoteRespType=Pass → RFQ CANCELLED; same notifications as QuoteCancel | Unit |
| AC-RFQ-73 | While NEGOTIATING, requester sends COUNTER to a different dealer → BusinessMessageReject; RFQ remains NEGOTIATING | Unit |
| AC-RFQ-74 | `quantity-matching=EXACT`: dealer quotes different quantity → QuoteStatusReport rejected | Unit |
| AC-RFQ-75 | `quantity-matching=EXACT`: dealer quotes matching quantity → quote accepted | Unit |
| AC-RFQ-76 | `quantity-matching=DEALER_QUANTITY`: dealer quotes less than requested → accepted; execution at quoted quantity | Unit |
| AC-RFQ-77 | `quantity-matching=DEALER_QUANTITY`: dealer quotes more than requested → accepted; execution at quoted quantity | Unit |
| AC-RFQ-78 | `quantity-matching=MINIMUM`: dealer quotes more than requested → accepted; execution capped at requested quantity | Unit |
| AC-RFQ-79 | `quantity-matching=MINIMUM`: dealer quotes less than requested → accepted; execution at quoted quantity | Unit |
| AC-RFQ-80 | `quantity-matching=MINIMUM` + `AUTO_BEST`: auto-selected quote executes at `min(quotedQty, requestedQty)` | Integration |
| AC-RFQ-54 | `negotiation-timeout-seconds` set and fires before dealer responds → RFQ EXPIRED; both requester and targeted dealer notified | Integration |
| AC-RFQ-55 | Window timer fires while NEGOTIATING (negotiation timer disabled) → RFQ EXPIRED | Integration |
| AC-RFQ-56 | Dealer responds to counter after negotiation timer has fired → rejected with QuoteRequestReject | Unit |
| AC-RFQ-57 | `selection-timeout-seconds` set and fires while QUOTES_PRESENTED → RFQ EXPIRED; requester receives QuoteStatusReport with Text="Selection timeout expired"; active-quote dealers notified | Integration |
| AC-RFQ-58 | `selection-timeout-seconds=0` (default): requester may hold QUOTES_PRESENTED indefinitely without a timeout firing | Unit |
| AC-RFQ-59 | Requester disconnects while OPEN → RFQ CANCELLED; all dealers with active quotes notified (DC-1) | Integration |
| AC-RFQ-60 | Dealer disconnects while OPEN, `rfq-cancel-on-disconnect=true` → quote withdrawn; QuoteStatusReport stored for gap-fill (DC-2) | Integration |
| AC-RFQ-61 | Dealer disconnects while QUOTES_PRESENTED, CoD=true, sole TRADEABLE dealer → quote withdrawn; RFQ EXPIRED | Integration |
| AC-RFQ-62 | Dealer disconnects while QUOTES_PRESENTED, CoD=true, other TRADEABLE dealers remain → quote withdrawn; requester may still select remaining quotes | Integration |
| AC-RFQ-63 | Dealer disconnects while QUOTES_PRESENTED, CoD=false → quote survives; requester HIT_LIFT → trade executes; dealer receives ExecutionReport on reconnect via gap-fill | Integration |
| AC-RFQ-64 | Counter-target dealer disconnects while NEGOTIATING, CoD=true → counter expired; RFQ returns to QUOTES_PRESENTED (or EXPIRED if no other tradeable quotes) | Integration |
| AC-RFQ-65 | Counter-target dealer disconnects while NEGOTIATING, CoD=false → negotiation timer fires → RFQ EXPIRED | Integration |
| AC-RFQ-66 | Dealer reconnect after CoD=true: Logon gated by PendingWithdrawAll until all withdrawals processed (DC-3) | Integration |
| AC-RFQ-67 | Dealer reconnect after CoD=true: QuoteStatusReport withdrawal confirmations delivered via FIX ResendRequest | Integration |
| AC-RFQ-68 | Dealer reconnect after CoD=false: Logon not gated; dealer may immediately submit new quotes | Unit |
| AC-RFQ-69 | WithdrawAllQuotes and window-close for the same RFQ processed sequentially; no duplicate state transitions | Unit |
| AC-RFQ-70 | Inbound QuoteResponse with QuoteRespType=3 (Expired) → BusinessMessageReject; RFQ state unchanged | Unit |
| AC-RFQ-71 | Inbound QuoteResponse with QuoteRespType=7 (End) → BusinessMessageReject; RFQ state unchanged | Unit |
| AC-RFQ-72 | Inbound QuoteResponse with QuoteRespType=5 (Done Away) → BusinessMessageReject; value is outbound-only | Unit |
