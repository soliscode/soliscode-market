# T1-10 Dive: RFQ FIX Message Type Contradictions

**Review date:** 2026-03-24
**Tag:** T1-10
**Reviewers:** FIX (conditions 1, 2), RFQ (conditions 7, 8)
**CR risk:** CR-5 (HIGH)

## Issue Summary

Four interlocking contradictions exist across `requirements.md`, `design.md`, `api-contracts.md`, and acceptance criteria for the RFQ feature. The contradictions cluster around three protocol-level decisions: (1) the FIX message type and `QuoteStatus` value used for done-away notifications, (2) the FIX message type and `QuoteStatus` value used to relay a requester's counter-offer to the targeted dealer, and (3) the `BusinessRejectReason` code used for invalid state transitions.

---

## Contradiction 1: Done-Away Notification — Message Type and QuoteStatus Value

### What Each Document Says

| Document | Location | What it says |
|----------|----------|--------------|
| `requirements.md` | Rule TE-5 | `QuoteStatusReport` (35=AI) with `QuoteStatus=7 (Expired)`, `Text="Done Away"` (when `done-away-notification=true`). Explicitly notes: "`QuoteResponse` (35=AJ) is a client-to-server message in FIX 4.4 and must not be sent by the server." |
| `design.md` | EV7 in Data Flow diagram | `NON_WINNER_NOTIFY -> QuoteResponse DONE_AWAY or QuoteStatusReport` |
| `api-contracts.md` | Outbound FIX Messages table | `QuoteStatusReport` (35=AI) with `QuoteStatus=7, Text="Done Away"` |
| `AC-RFQ-36` | Acceptance criteria | "non-selected dealers receive `QuoteResponse DONE_AWAY`" |

### The Contradictions

**Contradiction A: Message type.** `design.md` EV7 and `AC-RFQ-36` say `QuoteResponse (35=AJ)`. `requirements.md` Rule TE-5 explicitly prohibits this: `35=AJ` is client-to-server in FIX 4.4 and the server must not send it to dealers. `api-contracts.md` correctly aligns with TE-5 (`35=AI`). Design.md and AC-RFQ-36 are wrong.

**Contradiction B: QuoteStatus value.** Both `requirements.md` and `api-contracts.md` agree on `QuoteStatus=7` for done-away, but `QuoteStatus=7` means **Expired** per the FIX 4.4 enumeration — not done-away. FIX 4.4 defines:
- `QuoteStatus=7` → `Expired` (quote lifetime has elapsed)
- `QuoteStatus=17` → `Canceled` (the appropriate semantic for "you were not selected because the requester traded elsewhere")

Using `QuoteStatus=7` for done-away conflates two operationally distinct events. A non-selected dealer's quote did not *expire* — it was valid at the time of execution. The requester simply chose a different dealer.

### How Similar Systems Handle It

**Bloomberg TSOX** sends a proprietary done-away notification (not pure FIX) but maps it to `QuoteStatus=17 (Canceled)` with a done-away reason code in the corresponding `QuoteStatusReport` when mapping to FIX 4.4 for non-native clients.

**Tradeweb** uses `QuoteStatus=17 (Canceled)` with `Text="Done Away"` on non-winner notifications in their FIX 4.4 API. Dealer middleware explicitly parses tag 297 value 17 to distinguish done-away from plain expiry (value 7). Their FIX connectivity guide specifies this distinction.

**MarketAxess** uses `QuoteResponse (35=AJ, QuoteRespType=5 DoneAway)` from the engine to dealers — but this is their proprietary extension and not FIX-compliant since `35=AJ` is a client-to-server message. Many of their dealers use custom adapters. Their FIX certification notes this as a deviation.

The industry-standard approach for standard FIX 4.4 compliance: `QuoteStatusReport (35=AI, QuoteStatus=17 Canceled, Text="Done Away")`. This is unambiguous to dealer OMS systems because:
1. `QuoteStatus=17` has a distinct tag-297 value from `QuoteStatus=7` — no Text parsing required to distinguish from expiry
2. `Canceled` semantically means "your quote was active but is now terminated without execution" — exactly the done-away condition
3. `QuoteStatus=7 (Expired)` should be reserved exclusively for timer-based quote expiry (`ValidUntilTime` elapsed)

### Recommendation

1. Change `QuoteStatus=7` to `QuoteStatus=17 (Canceled)` in **both** `requirements.md` Rule TE-5 and `api-contracts.md` for done-away notifications. The existing `Text="Done Away"` provides additional context but `QuoteStatus=17` carries the primary machine-readable signal.
2. Update `design.md` EV7 label from `QuoteResponse DONE_AWAY or QuoteStatusReport` to `QuoteStatusReport (35=AI, QuoteStatus=17 Canceled, Text="Done Away")`.
3. Update `AC-RFQ-36` from "`non-selected dealers receive QuoteResponse DONE_AWAY`" to "`non-selected dealers receive QuoteStatusReport (35=AI) with QuoteStatus=17 (Canceled), Text='Done Away'`".
4. Keep `QuoteStatus=7 (Expired)` reserved exclusively for timer-fired quote expiry (`QUOTE_EXPIRED_EARLY`, window close with no selection, `RFQ_EXPIRED` to active-quote dealers). Update `AC-RFQ-37` accordingly to preserve the correct expiry usage.

---

## Contradiction 2: Counter Relay — QuoteStatus=15 vs QuoteResponse (35=AJ)

### What Each Document Says

| Document | Location | What it says |
|----------|----------|--------------|
| `requirements.md` | Rule NEG-3, step 3 | `QuoteStatusReport` (35=AI) with `QuoteStatus=15 (Active)`, `Text="Counter"`, counter price in `BidPx`/`OfferPx` |
| `design.md` | EV11 in Data Flow diagram | `COUNTER_RECEIVED -> QuoteResponse (35=AJ, RespType=2) to targeted dealer` |
| `api-contracts.md` | Outbound FIX Messages table | `QuoteStatusReport (35=AI, QuoteStatus=15, Text="Counter")` |
| `rfq.md` reviewer | Condition 2 | Flags that EV11 (design.md) correctly uses `QuoteResponse (35=AJ, RespType=2)` and that api-contracts.md contradicts it |

### The Contradictions

**Contradiction A: Message type.** `design.md` EV11 uses `QuoteResponse (35=AJ, QuoteRespType=2 Counter)` to relay the counter to the targeted dealer. `requirements.md` NEG-3 and `api-contracts.md` use `QuoteStatusReport (35=AI)`. These are irreconcilable — the session layer will implement exactly one of these.

**Contradiction B: QuoteStatus value.** `requirements.md` NEG-3 writes `QuoteStatus=15 (Active)` but `QuoteStatus=15` is **`CanceledDueToCrossMarket`** per FIX 4.4, not Active. `QuoteStatus=16` is `Active`. This is a factual error in the label — the parenthetical is wrong. This error is also present in `api-contracts.md`. (Rule TE-7 for COVER notification correctly uses `QuoteStatus=16 (Active)`, demonstrating the inconsistency within the same document.)

### How Similar Systems Handle It

The FIX 4.4 protocol specification defines `QuoteResponse (35=AJ)` as a **client-to-server** message for the requester's response. It does not define a server-to-dealer counter-relay message. This is a genuine FIX 4.4 gap — the protocol was designed for single-dealer RFQ, not multi-dealer negotiation with requester counter-offers relayed to dealers.

**Tradeweb**: uses a server-sent `QuoteResponse (35=AJ, QuoteRespType=2 Counter)` with `Price (tag 44)` as a proprietary extension. This violates the FIX 4.4 client-to-server directionality but is accepted by dealer adapters trained on the Tradeweb spec.

**Bloomberg TSOX**: uses a custom Counter message (non-FIX) in their native protocol, mapped to a proprietary tag on `QuoteStatusReport` for FIX clients.

**Pragmatic FIX 4.4 options**:
- **Option A (FIX-compliant):** `QuoteStatusReport (35=AI, QuoteStatus=16 Active, Text="Counter")` with `BidPx`/`OfferPx` carrying the counter price. Non-standard use of price fields but valid message direction; no protocol deviation required.
- **Option B (Tradeweb convention):** Server sends `QuoteResponse (35=AJ, QuoteRespType=2 Counter)` as a proprietary extension, acknowledging the client-to-server violation but matching dealer middleware expectations. Requires FIX certification deviation note.

`design.md` EV11 chose Option B; `requirements.md` NEG-3 and `api-contracts.md` chose Option A but with the wrong `QuoteStatus` value (15 instead of 16).

### Recommendation

The system must pick one approach and apply it consistently. The recommended resolution adopts the FIX-compliant path to avoid a certification deviation:

**Adopt `QuoteStatusReport (35=AI, QuoteStatus=16 Active, Text="Counter")` with `BidPx`/`OfferPx` for the counter relay:**

1. Fix `QuoteStatus=15` to `QuoteStatus=16` in `requirements.md` Rule NEG-3 and `api-contracts.md`. (The parenthetical intent `(Active)` is correct; only the numeric value 15→16 needs to change.)
2. Update `design.md` EV11 from `QuoteResponse (35=AJ, RespType=2)` to `QuoteStatusReport (35=AI, QuoteStatus=16, Text="Counter")` to match.
3. Add a note to `api-contracts.md` acknowledging that using `BidPx`/`OfferPx` to carry a counter price in a `QuoteStatusReport` is non-standard but is the only valid FIX 4.4 server-to-dealer mechanism available.

*Alternative:* If the team prefers the Tradeweb convention (server-sent `QuoteResponse (35=AJ)`) for better dealer OMS compatibility, document the protocol direction deviation in the FIX certification notes and update `requirements.md` NEG-3 and `api-contracts.md` to match `design.md` EV11. Remove the `QuoteStatus=15` reference entirely regardless of which path is chosen.

---

## Contradiction 3: BusinessRejectReason=4 for Invalid State Transition

### What Each Document Says

Both `requirements.md` (Rule TE-10 and Rule NEG-disable) and `design.md` (Error Handling table) specify:

> `BusinessMessageReject` (35=j), `BusinessRejectReason=4 (ApplicationNotAvailable)`, `Text="Quotes have not been presented — HIT_LIFT/COUNTER not permitted while OPEN"`

This is used for rejecting HIT_LIFT or COUNTER received while the RFQ is in `OPEN` state (before quotes are presented).

### The Problem

`BusinessRejectReason=4` in FIX 4.4 means **`ApplicationNotAvailable`** — the server is down, unavailable, or cannot process any messages. It is used for system-level unavailability, not for logical state violations.

FIX 4.4 `BusinessRejectReason` values:
- `0` = Other
- `1` = UnknownID
- `2` = UnknownSecurity
- `3` = UnsupportedMessageType
- `4` = **ApplicationNotAvailable** — system down / unreachable
- `5` = ConditionallyRequiredFieldMissing
- `6` = NotAuthorized
- `7` = DeliverToFirmNotAvailable
- `18` = InvalidPriceIncrement

There is no `BusinessRejectReason` value for "invalid state transition." The correct choice is `0 (Other)` with a descriptive `Text` field. Using `4 (ApplicationNotAvailable)` tells the requester that the server is unavailable, which may trigger client-side reconnect logic or circuit-breaker behavior — exactly the wrong response to a state machine rejection.

### How Similar Systems Handle It

All major FIX 4.4 venues (Bloomberg, Tradeweb, ICE) use `BusinessRejectReason=0 (Other)` with a descriptive `Text` field for state machine rejections that do not map to a specific standard reason code. `BusinessRejectReason=4` is reserved for genuine system unavailability.

### Recommendation

Change `BusinessRejectReason=4` to `BusinessRejectReason=0 (Other)` in both `requirements.md` and `design.md` for:
- HIT_LIFT/COUNTER-while-OPEN rejections (Rule TE-10)
- Negotiation-disabled rejections (when `allow-negotiation=false`)

The existing `Text` field already provides the human-readable reason. Apply consistently to all state-transition rejections using `BusinessMessageReject`.

---

## Combined Risk Assessment (CR-5)

These three contradictions combine into CR-5 (HIGH risk) from the synthesis review:

- A dealer receiving `QuoteStatus=7` for done-away will increment their quote-expiry counter, not their done-away counter. For a dealer running a multi-venue risk system, this means they cannot accurately track execution rates vs. expiry rates, degrading their quote-improvement feedback loop.
- A dealer receiving `QuoteStatus=15 (CanceledDueToCrossMarket)` as a counter-price notification will interpret the RFQ as cross-market-canceled and not respond. The RFQ stalls in NEGOTIATING until the negotiation timer fires, adding unnecessary latency to every negotiated trade.
- Together, the RFQ negotiation workflow is functionally broken for any dealer that processes `QuoteStatus` tag 297 values semantically without also inspecting the `Text` field.

---

## Documents to Update

| Document | Section | Change |
|----------|---------|--------|
| `requirements.md` | Rule TE-5 | `QuoteStatus=7` → `QuoteStatus=17 (Canceled)` for done-away |
| `requirements.md` | Rule NEG-3, step 3 | `QuoteStatus=15 (Active)` → `QuoteStatus=16 (Active)` |
| `requirements.md` | Rule TE-10, Rule NEG-disable | `BusinessRejectReason=4` → `BusinessRejectReason=0` |
| `design.md` | EV7 Data Flow label | `QuoteResponse DONE_AWAY or QuoteStatusReport` → `QuoteStatusReport (35=AI, QuoteStatus=17 Canceled, Text="Done Away")` |
| `design.md` | EV11 Data Flow label | `QuoteResponse (35=AJ, RespType=2)` → `QuoteStatusReport (35=AI, QuoteStatus=16, Text="Counter")` (if FIX-compliant path chosen) |
| `design.md` | Error Handling table | `BusinessRejectReason=4` → `BusinessRejectReason=0` |
| `api-contracts.md` | Outbound FIX Messages table, QuoteStatusReport row | Separate done-away (`QuoteStatus=17 Canceled`) from expiry (`QuoteStatus=7 Expired`); fix counter relay `QuoteStatus=15` → `QuoteStatus=16`; update done-away variant description |
| `api-contracts.md` | Key FIX Fields, tag 297 note | Add `QuoteStatus=16 (Active)` and `QuoteStatus=17 (Canceled)` to the documented value set |
| `AC-RFQ-36` | Acceptance criteria | `QuoteResponse DONE_AWAY` → `QuoteStatusReport (35=AI, QuoteStatus=17 Canceled, Text="Done Away")` |
