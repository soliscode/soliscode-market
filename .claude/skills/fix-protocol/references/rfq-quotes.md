# FIX Protocol — RFQ and Quote Messages

RFQ/quote messages were expanded significantly in FIX 4.4. The core workflow (QuoteRequest → Quote → QuoteResponse → QuoteStatusReport) exists in FIX 4.3+; the full lifecycle including QuoteStatusReport and QuoteRequestReject requires FIX 4.4.

---

## QuoteRequest (35=R)

Sent by a requester to solicit quotes from one or more dealers.

| Tag | Field | Type | Req | 4.4 | 5.0 | Notes |
|-----|-------|------|-----|-----|-----|-------|
| 131 | QuoteReqID | String | Y | ✓ | ✓ | Unique RFQ session identifier |
| 303 | QuoteRequestType | Int | N | ✓ | ✓ | `1`=Manual, `2`=Automatic; default=Manual |
| 54 | Side | Char | N | ✓ | ✓ | Omit for two-sided (both bid and ask) |
| 126 | ExpireTime | UTCTimestamp | N | ✓ | ✓ | Requester-specified window close time |
| 301 | QuoteResponseLevel | Int | N | ✓ | ✓ | `0`=NoAck, `1`=AckOnly, `2`=AckNegOnly |
| 146 | NoRelatedSym | NumInGroup | Y | ✓ | ✓ | Number of instruments (usually 1) |
| 55 | Symbol | String | C | ✓ | ✓ | Within NoRelatedSym group |
| 48 | SecurityID | String | N | ✓ | ✓ | Within NoRelatedSym group |
| 22 | SecurityIDSource | String | N | ✓ | ✓ | |
| 38 | OrderQty | Qty | N | ✓ | ✓ | Notional size of the RFQ |
| 63 | SettlType | Char | N | ✓ | ✓ | |
| 64 | SettlDate | LocalMktDate | N | ✓ | ✓ | |
| 15 | Currency | Currency | N | ✓ | ✓ | |
| 58 | Text | String | N | ✓ | ✓ | |

---

## QuoteRequestReject (35=AG) — FIX 4.4+

Sent by the engine to reject a `QuoteRequest` that fails pre-trade validation or business rules.

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 131 | QuoteReqID | String | Y | Echo back from the rejected QuoteRequest |
| 658 | QuoteRequestRejectReason | Int | Y | See enumeration below |
| 146 | NoRelatedSym | NumInGroup | N | Instruments from the request |
| 55 | Symbol | String | N | Within NoRelatedSym group |
| 58 | Text | String | N | Human-readable rejection reason |

### QuoteRequestRejectReason (tag 658) Values

| Value | Name |
|-------|------|
| 1 | UnknownSymbol |
| 2 | Exchange |
| 3 | QuoteRequestExceedsLimit |
| 4 | TooLateToEnter |
| 5 | InvalidPrice |
| 6 | NotAuthorizedToRequestQuote |
| 7 | NoMatchForInquiry |
| 8 | NoMarketForInstrument |
| 9 | NoInventory |
| 10 | Pass |
| 11 | InsufficientCredit |
| 99 | Other |

---

## Quote (35=S)

Sent by a dealer in response to a `QuoteRequest`, or unsolicited. Also used for dealer PASS (`QuoteStatus=11`).

| Tag | Field | Type | Req | 4.4 | 5.0 | Notes |
|-----|-------|------|-----|-----|-----|-------|
| 117 | QuoteID | String | Y | ✓ | ✓ | Dealer-assigned unique quote identifier |
| 131 | QuoteReqID | String | C | ✓ | ✓ | Required when responding to a QuoteRequest |
| 537 | QuoteType | Int | N | ✓ | ✓ | `0`=Indicative, `1`=Tradeable, `2`=RestrictedTradeable, `3`=Counter; absent = Indicative |
| 297 | QuoteStatus | Int | N | ✓ | ✓ | When present and `11`=Pass, indicates dealer PASS |
| 62 | ValidUntilTime | UTCTimestamp | N | ✓ | ✓ | Dealer-specified quote expiry; must not exceed window close |
| 132 | BidPx | Price | C | ✓ | ✓ | Bid price; required for two-sided or buy RFQ |
| 133 | OfferPx | Price | C | ✓ | ✓ | Offer/ask price; required for two-sided or sell RFQ |
| 134 | BidSize | Qty | N | ✓ | ✓ | Quantity available at bid |
| 135 | OfferSize | Qty | N | ✓ | ✓ | Quantity available at offer |
| 55 | Symbol | String | C | ✓ | ✓ | |
| 48 | SecurityID | String | N | ✓ | ✓ | |
| 15 | Currency | Currency | N | ✓ | ✓ | |
| 64 | SettlDate | LocalMktDate | N | ✓ | ✓ | |
| 63 | SettlType | Char | N | ✓ | ✓ | |
| 58 | Text | String | N | ✓ | ✓ | |

### QuoteType (tag 537) Values

| Value | Name | Meaning |
|-------|------|---------|
| 0 | Indicative | Non-executable; for information only |
| 1 | Tradeable | Firm and executable; can be accepted directly |
| 2 | RestrictedTradeable | Executable subject to conditions (e.g., credit approval) |
| 3 | Counter | Counter-quote in response to a counter from the requester |

### QuoteStatus (tag 297) Values (on inbound Quote from dealer)

| Value | Name | When used on Quote (35=S) |
|-------|------|--------------------------|
| 11 | Pass | Dealer explicitly declines to quote |

---

## Quote Acknowledgement via QuoteStatusReport (35=AI)

There is no standard FIX 4.4 message called "QuoteAck". `35=b` is `MassQuoteAcknowledgement`, used only to acknowledge `MassQuote (35=i)` messages. For individual quote acknowledgement in the RFQ flow, this system uses `QuoteStatusReport (35=AI)` with the appropriate `QuoteStatus` value (e.g., `0=Accepted`, `5=Rejected`). See the QuoteStatusReport section below for field details.

---

## QuoteCancel (35=Z) — FIX 4.3+

Sent by a dealer to withdraw a previously submitted quote, or by the requester to cancel an RFQ (cancel the entire request).

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 131 | QuoteReqID | String | C | Required when cancelling in response to a specific RFQ |
| 117 | QuoteID | String | C | Required when cancelling a specific quote |
| 298 | QuoteCancelType | Int | Y | `1`=CancelForSymbol, `2`=CancelForSecurityType, `3`=CancelForUnderlying, `4`=CancelAll, `5`=CancelSpecifiedQuote |
| 55 | Symbol | String | C | |
| 58 | Text | String | N | |

---

## QuoteStatusReport (35=AI) — FIX 4.4+

Sent by the engine to notify dealers and the requester of state changes in the RFQ lifecycle (dealer invited, quote expired, RFQ expired, done-away, etc.).

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 649 | QuoteStatusReqID | String | N | Echoed when answering a QuoteStatusRequest |
| 131 | QuoteReqID | String | N | The RFQ this relates to |
| 117 | QuoteID | String | **Y** | Required in FIX 4.3, 4.4 and 5.0; optional only from FIX 5.0 SP1. A report about a whole request still needs a value: this venue puts the RFQ's id (`R<n>`) there, `R0` when none |
| 297 | QuoteStatus | Int | N | See QuoteStatus enumeration below |
| 55 | Symbol | String | **Y** | The Instrument component is required, and Symbol is required within it |
| 537 | QuoteType | Int | N | |
| 58 | Text | String | N | The reason for a rejection: FIX 4.4's QuoteStatusReport has no QuoteRejectReason (300) |

Checked against QuickFIX/J's standard `FIX44.xml` (T-0351; a copy is at
`market-test-support/src/main/resources/fix/standard/FIX44.xml`).

### QuoteStatus (tag 297) Values — Full Enumeration

| Value | Name | Direction | Meaning |
|-------|------|-----------|---------|
| 0 | Accepted | Engine → Dealer | Quote accepted and live |
| 1 | CancelForSymbol | Engine → Dealer | Quote cancelled for this symbol |
| 2 | CancelledForSecurityType | Engine → Dealer | |
| 3 | CancelledForUnderlying | Engine → Dealer | |
| 4 | CancelledAll | Engine → Dealer | All quotes cancelled |
| 5 | Rejected | Engine → Dealer | Quote rejected |
| 6 | RemovedFromMarket | Engine → Dealer | Quote removed from market |
| 7 | Expired | Engine → Dealer/Requester | Quote or RFQ window expired |
| 8 | Query | System → Dealer | Status query response |
| 9 | QuoteNotFound | Engine → Dealer | Quote not found |
| 10 | Pending | Engine → Dealer | Quote received, pending validation |
| 11 | Pass | Dealer → Engine | Dealer declines to quote (on Quote 35=S) |
| 12 | LockedMarketWarning | Engine → Dealer | |
| 13 | CrossMarketWarning | Engine → Dealer | |
| 14 | CanceledDueToLockMarket | Engine → Dealer | |
| 15 | CanceledDueToCrossMarket | Engine → Dealer | |
| 16 | Active | Engine → Dealer | Quote confirmed active (QuoteStatusReport acknowledgement) |
| 17 | Canceled | Engine → Dealer/Requester | Quote explicitly cancelled |
| 18 | UnsolicitedQuoteCancellation | Engine → Dealer | Venue cancelled the quote |
| 19 | PendingEndTrade | Engine → Dealer | |
| 20 | TooLateToEnd | Engine → Dealer | |

**Used in this system:**
- `0` Accepted — QuoteStatusReport to dealer on successful quote submission
- `7` Expired — notify dealer/requester when quote or window expires
- `10` Pending — not currently used
- `11` Pass — dealer sends this on Quote (35=S) to explicitly decline
- `16` Active — engine sends on QuoteStatusReport confirming quote is live

---

## QuoteResponse (35=AJ) — FIX 4.4+

Sent by the requester to accept, counter or pass, and by a venue to a dealer about its quote (done away, cover, expired, pass, counter).

**No QuoteReqID (131).** No FIX version up to 5.0 SP2 has 131 on QuoteResponse. The message answers a quote, and the QuoteID names it (and so the request). A dictionary that adds 131 here is an extension; a client with the standard dictionary cannot send it and rejects it on receipt.

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 693 | QuoteRespID | String | Y | Assigned by the sender of the response |
| 117 | QuoteID | String | C | The quote being responded to; the only id naming the request |
| 694 | QuoteRespType | Int | Y | See QuoteRespType enumeration |
| 44 | Price | Price | C | Required for Counter (QuoteRespType=2) — the counter price |
| 132 | BidPx | Price | N | Counter bid (for two-sided counter) |
| 133 | OfferPx | Price | N | Counter offer (for two-sided counter) |
| 38 | OrderQty | Qty | N | |
| 55 | Symbol | String | **Y** | The Instrument component is required |
| 54 | Side | Char | N | |
| 58 | Text | String | N | |

### QuoteRespType (tag 694) Values

| Value | Name | Meaning |
|-------|------|---------|
| 1 | Hit/Lift | Accept the quote; execute the trade |
| 2 | Counter | Submit a counter-quote price |
| 3 | Expired | Requester notifies that they consider the quote expired |
| 4 | Cover | Designate as backup quote (informational; no trade) |
| 5 | DoneAway | Executed elsewhere; informing dealers |
| 6 | Pass | Requester declines all quotes; ending RFQ without trade |
| 7 | End | End the quote request |

---

## QuoteStatusRequest (35=a) — FIX 4.3+

Requests the current status of a quote or all quotes.

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 131 | QuoteReqID | String | N | |
| 117 | QuoteID | String | N | |
| 55 | Symbol | String | N | |

**Response:** `QuoteStatusReport (35=AI)`

---

## MassQuote (35=i) — FIX 4.2+

Allows a market maker to submit multiple quotes in a single message (used for streaming quotes / ESP).

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 117 | QuoteID | String | Y | |
| 297 | QuoteStatus | Int | N | |
| 537 | QuoteType | Int | N | |
| 301 | QuoteResponseLevel | Int | N | |
| 246 | NoQuoteSets | NumInGroup | Y | Number of quote sets |
| 302 | QuoteSetID | String | Y | Per set |
| 311 | UnderlyingSymbol | String | N | Per set |
| 304 | TotNoQuoteEntries | Int | Y | Per set |
| 295 | NoQuoteEntries | NumInGroup | Y | Per set |
| 299 | QuoteEntryID | String | Y | Per entry |
| 55 | Symbol | String | C | Per entry |
| 132 | BidPx | Price | N | Per entry |
| 133 | OfferPx | Price | N | Per entry |
| 134 | BidSize | Qty | N | Per entry |
| 135 | OfferSize | Qty | N | Per entry |
| 62 | ValidUntilTime | UTCTimestamp | N | Per entry |

**Response:** `MassQuoteAcknowledgement (35=b)` — used exclusively for MassQuote responses; distinguished by presence of `NoQuoteSets` group.
