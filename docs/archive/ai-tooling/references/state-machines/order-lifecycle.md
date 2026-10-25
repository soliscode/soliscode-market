# FIX Protocol — Complete Order Lifecycle State Machine

Covers every OrdStatus value defined in FIX 4.4, FIX 5.0, and FIXT 1.1. Version notes indicate where a state or transition was introduced.

---

## Order States (OrdStatus — tag 39)

| OrdStatus | Value | Terminal? | Description |
|-----------|-------|-----------|-------------|
| PendingNew | A | No | Order received by sell-side; not yet accepted or rejected |
| New | 0 | No | Order accepted into the system; no fills |
| PartiallyFilled | 1 | No | At least one fill; remaining quantity is open |
| Filled | 2 | **Yes** | All quantity filled |
| DoneForDay | 3 | Conditional | Order will not receive more fills today but may resume next session |
| Cancelled | 4 | **Yes** | Order cancelled; all remaining quantity released |
| Replaced | 5 | Conditional | Previous order superseded by a replacement order |
| PendingCancel | 6 | No | Cancel request received; being processed |
| Stopped | 7 | No | Venue guarantees fill at or better than stop price |
| Rejected | 8 | **Yes** | Order rejected at entry; not in the book |
| Suspended | 9 | No | Order saved but inactive (not in the book) |
| AcceptedForBidding | D | No | Order entered in a bidding/auction process (FIX 4.3+) |
| PendingReplace | E | No | Replace request received; being processed |
| Expired | C | **Yes** | Order expired per TimeInForce rules |
| Calculated | B | No | Fill at a calculated (non-market) price; used in derivatives |

---

## ExecType Values and Their OrdStatus Correlation

Each ExecutionReport carries both ExecType (what happened) and OrdStatus (current order state after this report). Valid combinations:

| ExecType | Value | Typical OrdStatus | Description |
|----------|-------|------------------|-------------|
| New | 0 | New | Order accepted |
| PendingNew | A | PendingNew | Acknowledgement before order is processed |
| PartialFill | 1 | PartiallyFilled | Partial execution |
| Fill | 2 | Filled | Complete execution |
| DoneForDay | 3 | DoneForDay | No more fills today |
| Cancelled | 4 | Cancelled | Cancel completed |
| PendingCancel | 6 | PendingCancel | Cancel request acknowledged |
| Replaced | 5 | New (or PartiallyFilled) | Replace completed; new order is active |
| PendingReplace | E | PendingReplace | Replace request acknowledged |
| Stopped | 7 | Stopped | Order has been stopped |
| Rejected | 8 | Rejected | Order rejected at entry |
| Suspended | 9 | Suspended | Order suspended |
| Restated | D | (unchanged) | Order details restated without state change |
| Expired | C | Expired | Order expired |
| Calculated | B | Calculated or PartiallyFilled/Filled | Calculated price fill |
| Trade | F | — | Used in TradeCaptureReport, not standard ExecutionReport |
| TradeCorrect | G | — | Correction to a prior trade (TradeCaptureReport) |
| TradeCancel | H | — | Cancel of a prior trade (TradeCaptureReport) |
| OrderStatus | I | (unchanged) | Status-only report; no state change |
| Triggered | W | New | FIX 5.0+: Stop order triggered; becomes market or limit |

---

## State Transition Diagram

```mermaid
stateDiagram-v2
    [*] --> PendingNew
    PendingNew --> Rejected : Reject
    PendingNew --> New : Accept (ExecType=New)
    New --> PartiallyFilled : Fill
    New --> Filled : Fill (all)
    New --> TriggeredNew : Stop triggered (FIX 5.0)
    New --> PendingCancel : Cancel Req
    New --> PendingReplace : Replace Req
    New --> Expired : Expire
    New --> Suspended : Suspend
    New --> DoneForDay : DoneForDay
    New --> Stopped : Stop (guarantee)
    PartiallyFilled --> Filled : Fill (all)
    PartiallyFilled --> PendingReplace : Replace Req
    PendingCancel --> Cancelled : Cancel Ack
    PendingReplace --> New : Replace Accepted
    Suspended --> New : Reinstate
    DoneForDay --> New : (next session)
    Stopped --> Filled : Fill
    Stopped --> PartiallyFilled : Fill (partial)
    Rejected --> [*]
    Filled --> [*]
    Cancelled --> [*]
    Expired --> [*]
```

Terminal states are marked ●.

---

## State Transitions in Detail

### NewOrderSingle (35=D) → ExecutionReport (35=8)

**Path 1: Direct Accept**
- Trigger: NOS received
- Response: ExecType=`0` (New), OrdStatus=`0` (New), LeavesQty=OrderQty, CumQty=0

**Path 2: Pending New then Accept**
- Trigger: NOS received (sell-side needs time to process)
- Step 1: ExecType=`A` (PendingNew), OrdStatus=`A`
- Step 2: ExecType=`0` (New), OrdStatus=`0`

**Path 3: Reject at Entry**
- Trigger: NOS validation fails
- Response: ExecType=`8` (Rejected), OrdStatus=`8`, OrdRejReason (tag 103)

**Path 4: Immediate Fill (IOC/FOK/Market)**
- Trigger: NOS with TimeInForce=3 (IOC) or 4 (FOK)
- If fully filled: ExecType=`2` (Fill), OrdStatus=`2`, LeavesQty=0
- If partially filled (IOC): ExecType=`1` (PartialFill) then ExecType=`4` (Cancelled), OrdStatus=`4`
- If no fill (FOK): ExecType=`8` (Rejected) with reason, or ExecType=`4` (Cancelled)

---

### OrderCancelRequest (35=F) → ExecutionReport (35=8) or OrderCancelReject (35=9)

**Path 1: Successful Cancel**
- Trigger: OCR on an open order
- Step 1 (optional): ExecType=`6` (PendingCancel), OrdStatus=`6`
- Step 2: ExecType=`4` (Cancelled), OrdStatus=`4`, CumQty=filled so far, LeavesQty=0

**Path 2: Cancel Rejected**
- Trigger: OCR on a terminal order, unknown order, or race with fill
- Response: OrderCancelReject (35=9) with CxlRejReason (tag 102)
  - `0`=TooLateToCancel (racing fill)
  - `1`=UnknownOrder
  - `3`=OrderAlreadyInPendingStatus

**Path 3: Cancel During Pending State**
- If CancelRequest arrives while OrdStatus=PendingNew or PendingReplace:
  - Response: OrderCancelReject with CxlRejReason=`3` (OrderAlreadyInPendingStatus)

---

### OrderCancelReplaceRequest (35=G) → ExecutionReport (35=8) or OrderCancelReject (35=9)

**Path 1: Successful Replace**
- Trigger: OCRR on an open order
- Step 1 (optional): ExecType=`E` (PendingReplace), OrdStatus=`E`
  - This report uses the **original** ClOrdID; new ClOrdID is in tag 11, original in tag 41
- Step 2: ExecType=`5` (Replaced), OrdStatus=`0` (New) or `1` (PartiallyFilled)
  - New ClOrdID is now the active identifier; original order's ExecType=`4` (Cancelled) implied
- Fill accumulation: CumQty and AvgPx carry over from original order

**Path 2: Replace Rejected**
- Response: OrderCancelReject (35=9) with CxlRejReason
  - If attempting to change a field that cannot be changed: CxlRejReason=`0` or `99`

**Path 3: Upward Quantity Adjustment**
- If new OrderQty > original OrderQty, order retains its time priority for the original quantity; additional quantity goes to back of queue at the current time.

---

### Fill Events

**Partial Fill:**
- ExecType=`1` (PartialFill), OrdStatus=`1` (PartiallyFilled)
- LeavesQty = OrderQty − CumQty
- LastPx (tag 31), LastQty (tag 32) carry fill details
- ExecID (tag 17) is unique per execution report

**Complete Fill:**
- ExecType=`2` (Fill), OrdStatus=`2` (Filled)
- LeavesQty=0, CumQty=OrderQty

**Multiple fills for a single order:**
- Each fill generates a separate ExecutionReport
- CumQty increases with each report; AvgPx is updated accordingly

---

### Stop Order Trigger (FIX 5.0+)

When a stop order's StopPx is triggered:
- FIX 4.4: Venue sends ExecType=`0` (New) with OrdType changed to Market/Limit; the stop is re-entered as a new order type. The specification does not define a distinct trigger ExecType.
- FIX 5.0+: ExecType=`W` (Triggered), OrdStatus=`0` (New). The order becomes a market or limit order.

---

### GTD / Day Order Expiry

**Day Order at End of Session:**
- ExecType=`3` (DoneForDay), OrdStatus=`3` — order inactive for the day
- If the venue carries orders to the next session: ExecType=`0` (New), OrdStatus=`0` at session open

**GTD Order Expiry:**
- When ExpireTime (tag 126) or ExpireDate (tag 432) is reached:
- ExecType=`C` (Expired), OrdStatus=`C` (Expired), LeavesQty=0

---

### Suspended Orders

**Suspend:**
- ExecType=`9` (Suspended), OrdStatus=`9` (Suspended)
- Order is saved but removed from the active book

**Reinstate:**
- ExecType=`0` (New) or `E` (PendingReplace), OrdStatus=`0` (New)
- Order re-enters the book; time priority is venue-dependent (typically current time)

---

### AcceptedForBidding (FIX 4.3+)

Used in auction/bidding processes (e.g., call auctions, IPO bookbuilding):
- ExecType=`D` (AcceptedForBidding), OrdStatus=`D` (AcceptedForBidding)
- Order held in the auction; no fills until auction concludes
- At auction close: fills generated with ExecType=`1`/`2`, or order cancelled

---

### OrderMassActionRequest / OrderMassCancelRequest (FIX 4.4+)

A single request may cancel many orders. Each cancelled order receives an individual ExecutionReport:
- ExecType=`4` (Cancelled), OrdStatus=`4`
- OrderMassActionReport (35=CB, FIX 5.0+) provides a summary acknowledgement

---

### Order Status Request (35=H)

Response is an ExecutionReport with:
- ExecType=`I` (OrderStatus) — no state change
- OrdStatus reflects current state
- All quantity fields (CumQty, LeavesQty, AvgPx) reflect cumulative fills

---

## Rules and Invariants

### ClOrdID Uniqueness
- ClOrdID (tag 11) must be unique per client session for the lifetime of the order.
- After a replace, the **new** ClOrdID is active; the original ClOrdID is retired.
- Cancel and status requests must reference the **current** active ClOrdID.
- OrigClOrdID (tag 41) references the ClOrdID being replaced or cancelled.

### Mandatory Fields in ExecutionReport
Every ExecutionReport must include:
- OrderID (37), ExecID (17), ExecType (150), OrdStatus (39)
- Symbol (55) or SecurityID (48)
- Side (54), CumQty (14), AvgPx (6), LeavesQty (151)

### PendingNew / PendingCancel / PendingReplace Rules
- Orders in a Pending state cannot be cancelled or replaced until the pending action completes.
- If a cancel or replace is received for an order in PendingNew: OrderCancelReject with CxlRejReason=`3`.
- If a replace is received for an order in PendingCancel: OrderCancelReject with CxlRejReason=`3`.

### Fill Priority During Cancel Race
If a fill and a cancel arrive simultaneously:
- If the fill is fully processed first: OrderCancelReject with CxlRejReason=`0` (TooLateToCancel)
- If the cancel is fully processed first: cancel succeeds; fill event is suppressed by venue

### ExecTransType (tag 20) — FIX 4.2 / 4.3 Only
- `0`=New, `1`=Cancel, `2`=Correct, `3`=Status
- **Removed in FIX 4.4.** In FIX 4.4+, use ExecType values `G`=TradeCorrect and `H`=TradeCancel instead.

---

## Order State Summary by TimeInForce

| TimeInForce | Expected Lifecycle |
|-------------|-------------------|
| Day (0) | New → fills → DoneForDay or Filled or Cancelled |
| GTC (1) | New → fills over multiple sessions → Filled or Cancelled |
| AtOpening (2) | New → Filled or Cancelled at opening |
| IOC (3) | New → immediate partial fill + Cancelled, or immediate fill, or immediate Cancelled |
| FOK (4) | New → immediate Filled or immediate Cancelled/Rejected |
| GoodTillDate (6) | New → fills → Filled or Expired at ExpireTime |
| AtClose (7) | New → Filled or Cancelled at close |
| GoodForTime (A) | FIX 5.0 SP2: active for a specified duration |

---

## NewOrderList / List Order Lifecycle

**Relevant messages:** NewOrderList (35=E), ListCancelRequest (35=K), ListStatus (35=N), ExecutionReport (35=8)

Each order within a list has its own ExecutionReport lifecycle. The list as a whole has:
- ListStatusType (tag 429): `1`=Ack, `2`=Response, `3`=Timed, `4`=ExecStarted, `5`=AllDone
- ListOrderStatus (tag 431): `0`=InBiddingProcess, `1`=ReceivedForExecution, `2`=PartiallyExecuted, `3`=Executed, `4`=Cancelled, `5`=Alert, `6`=AllDone, `7`=Reject`

---

## Multileg Order Lifecycle (FIX 4.4+)

**Relevant messages:** NewOrderMultileg (35=AB), MultilegOrderCancelReplace (35=AC)

Each leg generates ExecutionReports with:
- MultiLegReportingType (tag 442):
  - `1`=SingleSecurity — single leg reported alone
  - `2`=IndividualLegOfAMultilegSecurity — leg of a multi-leg order
  - `3`=MultiLegSecurity — aggregate multi-leg report

The overall multi-leg order state follows the same OrdStatus values as single-leg orders.
