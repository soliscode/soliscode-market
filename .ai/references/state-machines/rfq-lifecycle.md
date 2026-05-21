# FIX Protocol — Complete RFQ and Quote Lifecycle State Machine

Covers the complete FIX 4.4+ RFQ/quote protocol including QuoteRequest, Quote, QuoteResponse, QuoteStatusReport, QuoteCancel, and MassQuote. Also covers the FIX 5.0 RFQRequest message. States cover the full FIX specification, not only the states used in the current system design.

---

## Overview: Two Distinct Quote Workflows

FIX defines two related but distinct quote workflows:

| Workflow | Initiator | Description |
|----------|-----------|-------------|
| **Request-For-Quote (RFQ)** | Buy-side / initiator | Initiator asks one or more dealers to provide a price; dealers respond with Quote messages |
| **Unsolicited Quote** | Dealer / market maker | Dealer proactively publishes Quote or MassQuote without a QuoteRequest |

Both workflows share the same Quote (35=S) and QuoteStatusReport (35=AI) messages. Note: `35=b` is `MassQuoteAcknowledgement`, used only for `MassQuote (35=i)` responses — individual quote acknowledgement uses `QuoteStatusReport (35=AI)`.

---

## Part 1: RFQ Workflow — Session-Level State Machine

The RFQ session tracks the state of the overall negotiation initiated by a single QuoteRequest.

### RFQ Session States

| State | Description |
|-------|-------------|
| **OPEN** | QuoteRequest has been sent; awaiting dealer responses |
| **QUOTED** | At least one dealer has responded with a Quote; session is live |
| **NEGOTIATING** | Initiator has sent a QuoteResponse with type Counter; negotiation in progress |
| **EXECUTED** | Initiator sent QuoteResponse HitLift; trade executed |
| **EXPIRED** | QuoteRequest window expired before execution; all quotes lapsed |
| **CANCELLED** | Initiator sent QuoteCancel for the entire request |
| **REJECTED** | Venue rejected the QuoteRequest; sent QuoteRequestReject |
| **COVER** | Initiator dealt with another dealer (Cover); session closed |
| **DONE_AWAY** | Initiator dealt away from all responding dealers |

### RFQ Session Transitions

```mermaid
stateDiagram-v2
    [*] --> OPEN
    OPEN --> REJECTED : QuoteRequestReject (35=AG)
    OPEN --> QUOTED : Quote (35=S) received from any dealer
    OPEN --> CANCELLED : QuoteCancel (35=Z, type=CancelAll)
    QUOTED --> QUOTED : More Quote responses
    QUOTED --> EXECUTED : QuoteResponse (35=AJ, RespType=1 HitLift)
    QUOTED --> NEGOTIATING : QuoteResponse (35=AJ, RespType=2 Counter)
    QUOTED --> COVER : QuoteResponse (35=AJ, RespType=4 Cover)
    QUOTED --> DONE_AWAY : QuoteResponse (35=AJ, RespType=5 DoneAway)
    QUOTED --> CANCELLED : QuoteResponse (35=AJ, RespType=7 End)
    QUOTED --> CANCELLED : QuoteCancel (35=Z)
    QUOTED --> EXPIRED : Window expires
    NEGOTIATING --> QUOTED : Dealer sends updated Quote
    NEGOTIATING --> EXECUTED : QuoteResponse (35=AJ, RespType=1 HitLift)
    NEGOTIATING --> CANCELLED : QuoteResponse (35=AJ, RespType=7 End)
    NEGOTIATING --> EXPIRED : Window expires
    REJECTED --> [*]
    CANCELLED --> [*]
    EXECUTED --> [*]
    COVER --> [*]
    DONE_AWAY --> [*]
    EXPIRED --> [*]
```

Terminal states are marked ●.

---

## Part 2: Per-Dealer Quote State Machine

For each dealer included in a QuoteRequest, the venue tracks that dealer's quote status independently.

### Per-Dealer Quote States

| State | QuoteStatus Value | Description |
|-------|-------------------|-------------|
| **INVITED** | — | Dealer has been sent the QuoteRequest; no response yet |
| **ACTIVE_INDICATIVE** | 0 (Accepted) | Dealer's indicative Quote accepted |
| **ACTIVE_TRADEABLE** | 0 (Accepted) | Dealer's tradeable Quote accepted |
| **ACTIVE_RESTRICTED** | 0 (Accepted) | Dealer's restricted-tradeable Quote accepted |
| **PENDING** | 10 (Pending) | Quote received; under evaluation |
| **PASS** | 11 (Pass) | Dealer passed — will not provide a price |
| **EXPIRED** | 7 (Expired) | Dealer's quote expired (ValidUntilTime reached) |
| **REMOVED** | 6 (RemovedFromMarket) | Quote removed by venue |
| **REJECTED** | 5 (Rejected) | Quote rejected by venue |
| **CANCELLED** | 4 (CancelledAll) or 17 (Canceled) | Quote cancelled by dealer |
| **SELECTED** | — | Dealer's quote was selected by initiator (HitLift) |
| **COUNTERED** | — | Initiator sent a counter-offer to this dealer |
| **DONE_AWAY** | — | Trade done with another dealer; this dealer's quote superseded |

### Per-Dealer Transitions

```mermaid
stateDiagram-v2
    [*] --> INVITED
    INVITED --> ACTIVE_INDICATIVE : Quote (35=S, QuoteType=0 Indicative)
    INVITED --> ACTIVE_TRADEABLE : Quote (35=S, QuoteType=1 Tradeable)
    INVITED --> ACTIVE_RESTRICTED : Quote (35=S, QuoteType=2 Restricted)
    INVITED --> ACTIVE_TRADEABLE : Quote (35=S, QuoteType=3 Counter)
    INVITED --> PASS : QuoteStatusReport (35=AI, QuoteStatus=11 Pass)
    INVITED --> EXPIRED : Window expires without response
    ACTIVE_INDICATIVE --> ACTIVE_INDICATIVE : Updated Quote from dealer
    ACTIVE_INDICATIVE --> ACTIVE_TRADEABLE : Quote updated to Tradeable
    ACTIVE_INDICATIVE --> CANCELLED : QuoteCancel from dealer
    ACTIVE_INDICATIVE --> EXPIRED : ValidUntilTime (tag 1171) reached
    ACTIVE_INDICATIVE --> REMOVED : Venue removes quote
    ACTIVE_TRADEABLE --> ACTIVE_TRADEABLE : Updated Quote from dealer
    ACTIVE_TRADEABLE --> SELECTED : QuoteResponse (35=AJ, RespType=1 HitLift)
    ACTIVE_TRADEABLE --> COUNTERED : QuoteResponse (35=AJ, RespType=2 Counter)
    ACTIVE_TRADEABLE --> DONE_AWAY : QuoteResponse (35=AJ, RespType=4 Cover)
    ACTIVE_TRADEABLE --> DONE_AWAY : QuoteResponse (35=AJ, RespType=5 DoneAway)
    ACTIVE_TRADEABLE --> CANCELLED : QuoteCancel from dealer
    ACTIVE_TRADEABLE --> EXPIRED : ValidUntilTime reached
    ACTIVE_TRADEABLE --> REMOVED : Venue removes quote
    COUNTERED --> ACTIVE_TRADEABLE : Dealer replies with updated Quote
    COUNTERED --> DONE_AWAY : QuoteResponse from initiator (End/DoneAway)
    COUNTERED --> CANCELLED : QuoteResponse from initiator (End/DoneAway)
    PASS --> [*]
    EXPIRED --> [*]
    CANCELLED --> [*]
    REMOVED --> [*]
    SELECTED --> [*]
    DONE_AWAY --> [*]
```

---

## Part 3: FIX Message Flows

### Flow 1: Standard Single-Dealer RFQ → Execution

```mermaid
sequenceDiagram
    participant Initiator
    participant Venue as Venue/Exchange
    participant Dealer
    Initiator->>Venue: QuoteRequest (35=R)<br/>QuoteReqID=REQ001, Side=Buy, Qty=1000
    Venue->>Dealer: QuoteRequest (forwarded)
    Dealer->>Venue: Quote (35=S)<br/>QuoteID=Q001, QuoteType=Tradeable, BidPx=100.50
    Venue->>Initiator: Quote (35=S)<br/>QuoteReqID=REQ001, QuoteID=Q001, BidPx=100.50, BidSize=1000
    Initiator->>Venue: QuoteResponse (35=AJ)<br/>QuoteRespID=R001, QuoteID=Q001, QuoteRespType=1 (HitLift), Side=Buy, OrderQty=1000
    Venue->>Dealer: QuoteResponse (forwarded)
    Dealer->>Venue: ExecutionReport (35=8)
    Venue->>Initiator: ExecutionReport (35=8)<br/>ExecType=F (Trade), OrdStatus=Filled
```

---

### Flow 2: Multi-Dealer RFQ → Best Quote Selection

```mermaid
sequenceDiagram
    participant Initiator
    participant Venue
    participant DealerA as Dealer A
    participant DealerB as Dealer B
    participant DealerC as Dealer C
    Initiator->>Venue: QuoteReq (R)
    Venue->>DealerA: QuoteReq
    Venue->>DealerB: QuoteReq
    Venue->>DealerC: QuoteReq
    DealerA->>Venue: Quote (S) Q=QA001
    Venue->>Initiator: Quote (S)
    DealerB->>Venue: Quote (S) Q=QB001
    Venue->>Initiator: Quote (S)
    DealerC->>Venue: QuoteStatusReport (AI) Pass
    Venue->>Initiator: QuoteStatusReport (Pass)
    Initiator->>Venue: QuoteResponse (AJ) HitLift on QB001
    Venue->>DealerB: QuoteResponse
    Venue->>DealerA: QuoteCancel
    Venue->>DealerC: QuoteCancel
    Venue->>Initiator: ExecutionReport
```

---

### Flow 3: Counter-Offer Negotiation

```mermaid
sequenceDiagram
    participant Initiator
    participant Venue
    participant Dealer
    Initiator->>Venue: QuoteRequest (35=R)
    Venue->>Dealer: QuoteRequest
    Dealer->>Venue: Quote (Q001) BidPx=99.00
    Venue->>Initiator: Quote (Tradeable) BidPx=99.00
    Initiator->>Venue: QuoteResponse (Counter)<br/>QuoteRespType=2, CounterBidPx=99.50
    Venue->>Dealer: QuoteResponse (Counter) CounterBidPx=99.50
    Dealer->>Venue: Quote (QuoteType=Counter) BidPx=99.25
    Venue->>Initiator: Quote (Counter, Q002) BidPx=99.25
    Initiator->>Venue: QuoteResponse (HitLift)
    Venue->>Dealer: QuoteResponse (HitLift)
    Dealer->>Venue: ExecutionReport
    Venue->>Initiator: ExecutionReport
```

---

### Flow 4: QuoteRequest Rejection

```mermaid
sequenceDiagram
    participant Initiator
    participant Venue
    Initiator->>Venue: QuoteRequest (35=R)
    Note over Venue: validation fails
    Venue->>Initiator: QuoteRequestReject (35=AG)<br/>QuoteRequestRejectReason=1 (UnknownSymbol)
```

---

### Flow 5: Dealer-Initiated Cancel

```mermaid
sequenceDiagram
    participant Dealer
    participant Venue
    participant Initiator
    Dealer->>Venue: QuoteCancel (35=Z)<br/>QuoteCancelType=1, QuoteID=Q001
    Venue->>Initiator: QuoteStatusReport QuoteStatus=17 (Canceled)
    Venue->>Dealer: QuoteStatusReport QuoteStatus=17 (Canceled)
```

---

### Flow 6: Window Expiry

```mermaid
sequenceDiagram
    participant Initiator
    participant Venue as Venue/Timer
    participant Dealer
    Initiator->>Venue: QuoteRequest (ValidUntilTime=T+30s)
    Venue->>Dealer: QuoteRequest
    Dealer->>Venue: Quote
    Venue->>Initiator: Quote (Q001)
    Note over Venue: T+30s elapses
    Venue->>Initiator: QuoteStatusReport QuoteStatus=7 (Expired)
    Venue->>Dealer: QuoteStatusReport QuoteStatus=7
```

---

## Part 4: Unsolicited Quote Workflow

Market makers may send Quotes without a preceding QuoteRequest.

### MassQuote (35=i) — FIX 4.4+

Used by market makers to publish prices for multiple instruments simultaneously.

```mermaid
sequenceDiagram
    participant MarketMaker as Market Maker
    participant Venue
    MarketMaker->>Venue: MassQuote (35=i)<br/>QuoteID=MQ001, NoQuoteSets=2<br/>[SetID=S1, Symbol=AAPL, BidPx=150.00/BidSz=1000, AskPx=150.02/AskSz=1000]<br/>[SetID=S2, Symbol=MSFT, BidPx=290.00/BidSz=500, AskPx=290.05/AskSz=500]
    Venue->>MarketMaker: MassQuoteAcknowledgement (35=b)<br/>QuoteID=MQ001, QuoteStatus=0 (Accepted)
```

### Single Unsolicited Quote

```mermaid
sequenceDiagram
    participant MarketMaker as Market Maker
    participant Venue
    participant Initiator
    MarketMaker->>Venue: Quote (35=S)<br/>QuoteType=1 (Tradeable), UnsolicitedIndicator=Y, BidPx=100.50
    Venue->>Initiator: Quote (distributed to subscribers)
    Venue->>MarketMaker: QuoteStatusReport (35=AI) QuoteStatus=0 (Accepted)
```

---

## Part 5: QuoteStatus Values in Context

| QuoteStatus | From | To | Trigger |
|-------------|------|----|---------|
| 0 Accepted | Venue | Dealer | Quote accepted |
| 4 CancelledAll | Venue | Dealer | All dealer quotes cancelled |
| 5 Rejected | Venue | Dealer | Quote rejected (format, credit, instrument) |
| 6 RemovedFromMarket | Venue | Dealer | Venue removed the quote |
| 7 Expired | Venue | Dealer/Initiator | ValidUntilTime reached |
| 8 Query | Either | Either | Status inquiry; no state change |
| 10 Pending | Venue | Dealer | Quote received, not yet evaluated |
| 11 Pass | Dealer | Venue | Dealer passes; will not quote |
| 12 LockedMarketWarning | Venue | Dealer | Bid = Ask |
| 13 CrossMarketWarning | Venue | Dealer | Bid > Ask |
| 16 Active | Venue | Dealer | Quote is active (status confirmation) |
| 17 Canceled | Venue | Dealer | Quote cancelled (individual) |
| 18 UnsolicitedQuoteCancellation | Venue | Dealer | Venue cancelled without dealer request |

---

## Part 6: RFQRequest (35=AH) — FIX 4.4+

`RFQRequest` is a **venue-to-dealer** message. The venue uses it to invite dealers to submit quotes for a given instrument. It is distinct from `QuoteRequest` (35=R), which is a buy-side to venue or buy-side to dealer message.

```mermaid
sequenceDiagram
    participant Venue
    participant Dealer
    Venue->>Dealer: RFQRequest (35=AH)<br/>RFQReqID=RFQ001, Symbol=AAPL, Side=Buy, OrderQty=10000
    Dealer->>Venue: Quote (35=S)<br/>RFQReqID=RFQ001, QuoteType=Tradeable
```

---

## Part 7: QuoteStatusRequest (35=a) — FIX 4.4+

Requests the current status of outstanding quotes.

```mermaid
sequenceDiagram
    participant Initiator
    participant Venue
    Initiator->>Venue: QuoteStatusRequest (35=a)<br/>QuoteID=Q001 (optional)
    Venue->>Initiator: QuoteStatusReport (35=AI)<br/>QuoteStatus=16 (Active)
```

---

## Part 8: QuoteCancel (35=Z) — FIX 4.4+

A dealer may cancel all or specific quotes.

### QuoteCancelType Values

| Value | Name | Effect |
|-------|------|--------|
| 1 | CancelForOneOrMoreSecurities | Cancel quotes for specific instruments listed in the message |
| 2 | CancelForSecurityType | Cancel all quotes of a given SecurityType |
| 3 | CancelAllQuotes | Cancel all dealer's outstanding quotes |
| 4 | CancelByQuoteSet | Cancel a specific set from a MassQuote |
| 5 | CancelForUnderlying | Cancel all quotes referencing an underlying |

---

## Part 9: Quote Lifecycle Invariants

### QuoteID Uniqueness
- Each Quote has a venue-assigned QuoteID (tag 117).
- When a dealer updates a quote, a new QuoteID is assigned by the venue.
- The initiator uses the most recent QuoteID in QuoteResponse.

### QuoteReqID / RFQReqID Link
- QuoteRequest sets QuoteReqID (tag 131).
- All Quote responses must echo the QuoteReqID to link back to the request.
- QuoteResponse must echo both QuoteReqID and QuoteID.

### QuoteType Hierarchy
- Indicative < RestrictedTradeable < Tradeable in terms of commitment level.
- A HitLift (QuoteRespType=1) is only valid against a Tradeable (QuoteType=1) or RestrictedTradeable (QuoteType=2) quote.
- Counter (QuoteRespType=2) is valid against any live quote.

### ValidUntilTime (tag 1171)
- If the dealer sets ValidUntilTime, the quote expires at that time regardless of the RFQ window.
- If the RFQ window expires before ValidUntilTime, the quote is also expired.
- The shorter of the two timers governs expiry.

### Cover vs DoneAway
- **Cover (QuoteRespType=4)**: Initiator dealt with one of the invited dealers; notifies all dealers.
- **DoneAway (QuoteRespType=5)**: Initiator dealt with a party not in the quote list (outside the RFQ).
- Both are terminal for the individual dealer's quote and for the overall RFQ session.

### Pass (QuoteStatus=11)
- A dealer that passes is not expected to submit a Quote.
- The RFQ session remains OPEN for other dealers.
- A passing dealer cannot submit a Quote after passing.

---

## Part 10: Execution After RFQ

After a HitLift QuoteResponse, the trade is executed. The execution confirmation is sent via:

1. **ExecutionReport (35=8)** with ExecType=`F` (Trade) — if the venue routes through the standard order flow.
2. **TradeCaptureReport (35=AE)** — if the trade is reported post-execution without flowing through the order book.

In the order-routing case, a NewOrderSingle may be implicitly generated by the venue from the QuoteResponse, and the full order lifecycle applies.

In the OTC/direct negotiation case, the trade is typically reported using TradeCaptureReport with TradeReportTransType=`0` (New) and ExecType=`F`.
