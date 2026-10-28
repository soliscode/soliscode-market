# System Test Scenario Catalog

Generated: 2026-03-21

---

## Header Statistics

| Category | Count |
|----------|-------|
| Total ACs surveyed (features 001–029) | 601 |
| WIRE_OBSERVABLE (fully verifiable on FIX wire or filesystem) | 145 |
| PARTIAL (wire-observable with caveats) | 23 |
| INTERNAL_STATE (requires Chronicle Queue, DB rows, SBE internals) | 433 |
| Scenarios generated (WIRE_OBSERVABLE + PARTIAL) | 168 |

---

## Coverage Summary

| Feature | Total ACs | Wire Observable | Partial | Internal State | Scenarios |
|---------|-----------|----------------|---------|----------------|-----------|
| 001 — CLOB Matching Engine | 30 | 9 | 0 | 21 | 9 |
| 002 — Order Lifecycle | 19 | 11 | 2 | 6 | 13 |
| 003 — IOC/FOK Orders | 25 | 14 | 2 | 9 | 16 |
| 004 — Pre-Trade Checks | 134 | 12 | 4 | 118 | 16 |
| 005 — FIX Session | 20 | 13 | 2 | 5 | 15 |
| 006 — Market Data | 57 | 11 | 3 | 43 | 14 |
| 007 — Stop Order Trigger | 23 | 2 | 1 | 20 | 3 |
| 008 — Cancel-on-Disconnect | 10 | 3 | 0 | 7 | 3 |
| 009 — Persistence | 21 | 0 | 0 | 21 | 0 |
| 010 — Observability | 9 | 0 | 0 | 9 | 0 |
| 011 — RFQ Engine | 69 | 0 | 0 | 69 | 0 |
| 012 — Matching HA | 8 | 0 | 0 | 8 | 0 |
| 013 — Market Data HA | 6 | 0 | 0 | 6 | 0 |
| 014 — Session HA | 6 | 0 | 0 | 6 | 0 |
| 015 — Audit HA | 4 | 0 | 0 | 4 | 0 |
| 016 — Market Phases / Auctions | 42 | 7 | 2 | 33 | 9 |
| 017 — Drop Copy | 16 | 6 | 1 | 9 | 7 |
| 018 — Pre-Trade Risk Limits | 35 | 2 | 1 | 32 | 3 |
| 020 — Kill Switch | 26 | 0 | 2 | 24 | 2 |
| 021 — Operator Admin API | 15 | 0 | 0 | 15 | 0 |
| 022 — Trade Bust/Correction | 28 | 0 | 2 | 26 | 2 |
| 023 — Iceberg Orders | 27 | 9 | 1 | 17 | 10 |
| 024 — Minimum Quantity Orders | 24 | 8 | 0 | 16 | 8 |
| 025 — Peg Orders | 52 | 15 | 1 | 36 | 16 |
| 026 — Incremental Market Data | 34 | 9 | 1 | 24 | 10 |
| 027 — Rate Limiting | 30 | 5 | 1 | 24 | 6 |
| 028 — Order Audit Trail | 35 | 0 | 0 | 35 | 0 |
| 029 — End-of-Day Processing | 25 | 5 | 3 | 17 | 7 |

---

## Scenario Catalog

Scenarios are grouped by test class. Each test class extends either `TopologyASystemTest` or `TopologyBSystemTest`.

---

### `NewOrderSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-001 — New limit order produces ExecType=New acknowledgement

**ACs:** AC-OL-01
**Topology:** A
**Test method:** `newLimitOrderAcknowledged()`

**Setup:** Single session `CLIENT1`, instrument `AAPL`, empty book.

**Steps:**
- Send: `NewOrderSingle` — ClOrdID=ORD1, Symbol=AAPL, Side=Buy, OrdType=Limit, Price=100.00, OrderQty=100, TimeInForce=Day
- Assert: `ExecutionReport` received with ExecType=0 (New), OrdStatus=0 (New), LeavesQty=100, CumQty=0, OrderQty=100, ClOrdID=ORD1
- Assert: `OrderID` field (tag 37) is populated with a non-empty server-assigned ID

**Teardown:** None.

**Notes:** Verifies order lifecycle entry point. OrderID must be non-null per API contracts §OrderID generation rules.

---

#### ST-002 — New market order against empty book is rejected when REJECT_IF_EMPTY configured

**ACs:** AC-OL-15
**Topology:** A
**Test method:** `marketOrderRejectedWhenBookEmpty()`

**Setup:** Single session `CLIENT1`, instrument `AAPL`, empty book. Market config: `market.matching.market-order-no-liquidity=REJECT_IF_EMPTY`.

**Steps:**
- Send: `NewOrderSingle` — ClOrdID=ORD1, Symbol=AAPL, Side=Buy, OrdType=Market, OrderQty=100
- Assert: `ExecutionReport` received with ExecType=8 (Rejected), OrdStatus=8 (Rejected), OrdRejReason=2, ClOrdID=ORD1

**Teardown:** None.

**Notes:** AC-OL-15 specifies rejected orders carry ExecType=8 with an applicable OrdRejReason.

---

#### ST-003 — Rejected order fields: ExecType=Rejected, OrdStatus=Rejected, OrdRejReason populated

**ACs:** AC-OL-15
**Topology:** A
**Test method:** `rejectedOrderHasCorrectFields()`

**Setup:** Single session `CLIENT1`, instrument `AAPL`, market configured with `tick: "0.01"`.

**Steps:**
- Send: `NewOrderSingle` — ClOrdID=ORD1, Symbol=AAPL, Side=Buy, OrdType=Limit, Price=100.005 (not a multiple of tick), OrderQty=100
- Assert: `ExecutionReport` ExecType=8, OrdStatus=8, OrdRejReason=0, Text contains "tick"

**Teardown:** None.

**Notes:** Verifies rejected ER fields. This scenario uses the tick as the rejection trigger since it is always available in Topology A without additional state.

---

### `OrderCancelSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-004 — Cancel of resting order produces ExecType=Cancelled

**ACs:** AC-OL-04
**Topology:** A
**Test method:** `cancelRestingOrderAcknowledged()`

**Setup:** Single session `CLIENT1`, instrument `AAPL`, empty book.

**Steps:**
- Send: `NewOrderSingle` — ClOrdID=ORD1, Symbol=AAPL, Side=Buy, OrdType=Limit, Price=99.00, OrderQty=100
- Assert: `ExecutionReport` ExecType=New on ORD1; capture `OrderID` as `OID1`
- Send: `OrderCancelRequest` — ClOrdID=CXL1, OrigClOrdID=ORD1, OrderID=OID1, Symbol=AAPL, Side=Buy
- Assert: `ExecutionReport` ExecType=4 (Cancelled), OrdStatus=4 (Cancelled), LeavesQty=0, CumQty=0, ClOrdID=CXL1, OrigClOrdID=ORD1

**Teardown:** None.

---

#### ST-005 — Cancel of partially filled order produces ExecType=Cancelled with correct CumQty

**ACs:** AC-OL-05
**Topology:** A
**Test method:** `cancelPartiallyFilledOrder()`

**Setup:** Two sessions `CLIENT1` and `CLIENT2`, instrument `AAPL`, empty book.

**Steps:**
- Send (CLIENT1): `NewOrderSingle` — ClOrdID=ORD1, Side=Buy, Price=100.00, OrderQty=200 (resting)
- Assert (CLIENT1): ExecType=New, LeavesQty=200
- Send (CLIENT2): `NewOrderSingle` — ClOrdID=ORD2, Side=Sell, Price=100.00, OrderQty=100 (aggressor)
- Assert (CLIENT1): `ExecutionReport` ExecType=F (Fill/Trade), OrdStatus=1 (Partially Filled), LeavesQty=100, CumQty=100
- Assert (CLIENT2): `ExecutionReport` ExecType=F, OrdStatus=2 (Filled), LeavesQty=0, CumQty=100
- Send (CLIENT1): `OrderCancelRequest` for ORD1
- Assert (CLIENT1): `ExecutionReport` ExecType=4 (Cancelled), OrdStatus=4 (Cancelled), LeavesQty=0, CumQty=100

**Teardown:** None.

**Notes:** CumQty persists through cancel. OrdStatus=4 (Cancelled) not 2 (Filled) per AC-OL-05.

---

#### ST-006 — Cancel of fully filled order produces OrderCancelReject

**ACs:** AC-OL-06
**Topology:** A
**Test method:** `cancelFullyFilledOrderRejected()`

**Setup:** Two sessions `CLIENT1` (buyer) and `CLIENT2` (seller), empty book.

**Steps:**
- Send (CLIENT1): buy limit 100 @ 100.00
- Send (CLIENT2): sell limit 100 @ 100.00
- Assert (CLIENT1): ExecType=F, OrdStatus=2 (Filled); capture `OrderID` as `OID1`
- Send (CLIENT1): `OrderCancelRequest` for ORD1
- Assert (CLIENT1): `OrderCancelReject` (35=9) received with CxlRejReason=0 (TooLateToCancel), OrigClOrdID=ORD1

**Teardown:** None.

---

#### ST-007 — Cancel of unknown order produces OrderCancelReject

**ACs:** AC-OL-07
**Topology:** A
**Test method:** `cancelUnknownOrderProducesReject()`

**Setup:** Single session `CLIENT1`.

**Steps:**
- Send: `OrderCancelRequest` — ClOrdID=CXL1, OrigClOrdID=NOSUCHORDER, Symbol=AAPL, Side=Buy
- Assert: `OrderCancelReject` (35=9) received with CxlRejReason=1 (UnknownOrder), OrigClOrdID=NOSUCHORDER

**Teardown:** None.

---

### `OrderCancelReplaceSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-008 — Cancel/replace of resting order produces ExecType=Replace acknowledgement

**ACs:** AC-OL-08
**Topology:** A
**Test method:** `cancelReplaceRestingOrder()`

**Setup:** Single session `CLIENT1`, instrument `AAPL`, empty book.

**Steps:**
- Send: `NewOrderSingle` — ClOrdID=ORD1, Side=Buy, OrdType=Limit, Price=99.00, OrderQty=100
- Assert: ExecType=New; capture `OrderID` as `OID1`
- Send: `OrderCancelReplaceRequest` — ClOrdID=ORD2, OrigClOrdID=ORD1, OrderID=OID1, Price=98.00, OrderQty=100
- Assert: `ExecutionReport` ExecType=5 (Replace), OrdStatus=0 (New), ClOrdID=ORD2, OrigClOrdID=ORD1, Price=98.00, OrderQty=100, LeavesQty=100

**Teardown:** None.

**Notes:** FIX OrdStatus=5 (Replaced) is NOT used per api-contracts. Replace confirms carry ExecType=5 with current OrdStatus (OrdStatus=0 since order is resting again).

---

### `FullMatchSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-009 — Fully matched limit order: both sides receive ExecType=Fill with correct fields

**ACs:** AC-OL-03
**Topology:** A
**Test method:** `fullMatchBothSidesFilled()`

**Setup:** Two sessions `CLIENT1` and `CLIENT2`, instrument `AAPL`.

**Steps:**
- Send (CLIENT1): buy limit 100 @ 100.00 (resting)
- Assert (CLIENT1): ExecType=New
- Send (CLIENT2): sell limit 100 @ 100.00 (aggressor)
- Assert (CLIENT1): `ExecutionReport` ExecType=F, OrdStatus=2 (Filled), LeavesQty=0, CumQty=100, LastPx=100.00, LastQty=100, AvgPx=100.00
- Assert (CLIENT2): `ExecutionReport` ExecType=F, OrdStatus=2 (Filled), LeavesQty=0, CumQty=100, LastPx=100.00, LastQty=100, AvgPx=100.00

**Teardown:** None.

**Notes:** Fill price = resting order's price per CLOB rule. AC-OL-03 mandates OrdStatus=Filled (2), LeavesQty=0, CumQty=orderQty, LastPx, LastQty, AvgPx.

---

### `PartialMatchSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-010 — Partial fill: resting order shows OrdStatus=PartiallyFilled and correct LeavesQty

**ACs:** AC-OL-02
**Topology:** A
**Test method:** `partialFillRestingOrderFields()`

**Setup:** Two sessions `CLIENT1` (resting) and `CLIENT2` (aggressor), instrument `AAPL`.

**Steps:**
- Send (CLIENT1): buy limit 200 @ 100.00 (resting)
- Assert (CLIENT1): ExecType=New
- Send (CLIENT2): sell limit 50 @ 100.00 (aggressor)
- Assert (CLIENT1): ExecType=F (Trade on FIX wire), OrdStatus=1 (Partially Filled), LeavesQty=150, CumQty=50, LastPx=100.00, LastQty=50
- Assert (CLIENT2): ExecType=F, OrdStatus=2 (Filled), LeavesQty=0, CumQty=50

**Teardown:** None.

**Notes:** AC-OL-02 — partial fill sets OrdStatus=1 (PartiallyFilled), LeavesQty = OrderQty - CumQty, ExecType=F on FIX 4.4 wire for both partial and full fills.

---

#### ST-011 — Multi-level sweep: aggressor fills across multiple price levels

**ACs:** AC-OL-02, AC-OL-03
**Topology:** A
**Test method:** `multiLevelSweepFillsAcrossLevels()`

**Setup:** Three sessions. Two resting sellers at different prices, one buyer.

**Steps:**
- Send (CLIENT1): sell limit 100 @ 100.00 (resting at level 1)
- Send (CLIENT2): sell limit 100 @ 100.05 (resting at level 2)
- Send (CLIENT3): buy limit 200 @ 100.05 (aggressor)
- Assert (CLIENT1): ExecType=F, OrdStatus=2 (Filled), LastPx=100.00
- Assert (CLIENT2): ExecType=F, OrdStatus=2 (Filled), LastPx=100.05
- Assert (CLIENT3): Two `ExecutionReport` messages received via `awaitReports(ORD3, 2)`, total CumQty=200, OrdStatus=2 (Filled) on final

**Teardown:** None.

---

### `PriceTimePrioritySystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-012 — Price-time priority: earlier order at same price filled before later order

**ACs:** AC-OL-01 (implicit, verifies book ordering via fills)
**Topology:** A
**Test method:** `priceTimePriorityFillsEarlierOrderFirst()`

**Setup:** Three sessions: CLIENT1 and CLIENT2 (resting sellers at same price), CLIENT3 (aggressor buyer). Book has two sell orders at 100.00.

**Steps:**
- Send (CLIENT1): sell limit 100 @ 100.00 (t=1)
- Send (CLIENT2): sell limit 100 @ 100.00 (t=2)
- Send (CLIENT3): buy limit 100 @ 100.00 (aggressor for exactly 100 qty)
- Assert (CLIENT1): ExecType=F, OrdStatus=2 (Filled) — first order takes priority
- Assert (CLIENT2): No execution report (still resting)

**Teardown:** None.

---

### `MarketDataDepthSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-013 — Initial snapshot returned on MarketDataRequest

**ACs:** AC-MD-01
**Topology:** A
**Test method:** `initialSnapshotReturnedOnSubscribe()`

**Setup:** `MarketDataTestClient` connected to market data port. Instrument `AAPL`, empty book.

**Steps:**
- Send: `MarketDataRequest` — MDReqID=REQ1, SubscriptionRequestType=1, Symbol=AAPL, MarketDepth=5, MDEntryTypes=[Bid, Offer]
- Assert: `MarketDataSnapshotFullRefresh` (35=W) received with MDReqID=REQ1, Symbol=AAPL, NoMDEntries may be 0 (empty book) or contain current bid/offer levels

**Teardown:** `MarketDataRequest` with SubscriptionRequestType=2 to unsubscribe.

**Notes:** AC-MD-01 — initial snapshot delivered immediately on subscribe.

---

#### ST-014 — Market data snapshot updates after order rests

**ACs:** AC-MD-02
**Topology:** A
**Test method:** `snapshotUpdatesAfterOrderRests()`

**Setup:** `CLIENT1` (order session), `MarketDataTestClient` (market data session), instrument `AAPL`.

**Steps:**
- Subscribe to `AAPL` market data; await initial snapshot
- Send (CLIENT1): `NewOrderSingle` buy limit 100 @ 99.00
- Assert (MarketDataTestClient): Next `MarketDataSnapshotFullRefresh` for AAPL received within timeout containing bid entry at price 99.00, MDEntrySize=100

**Teardown:** Unsubscribe.

**Notes:** AC-MD-02 — each book-changing operation produces a new snapshot.

---

#### ST-015 — MarketDataRequest for unknown symbol returns MarketDataRequestReject

**ACs:** AC-MD-03
**Topology:** A
**Test method:** `unknownSymbolRejected()`

**Setup:** `MarketDataTestClient`.

**Steps:**
- Send: `MarketDataRequest` — Symbol=UNKNOWN_SYM
- Assert: `MarketDataRequestReject` (35=Y) received with MDReqID echoed, MDReqRejReason=0 (UnknownSymbol)

**Teardown:** None.

---

#### ST-016 — Market data snapshot contains correct depth levels after multiple orders

**ACs:** AC-MD-04
**Topology:** A
**Test method:** `depthLevelsCorrectInSnapshot()`

**Setup:** `CLIENT1`, `MarketDataTestClient`, instrument `AAPL`. Market depth configured to 5 levels.

**Steps:**
- Subscribe to `AAPL` market data; await initial snapshot
- Send (CLIENT1): Three buy limit orders at different prices: 99.00/200, 98.00/150, 97.00/100
- Assert (MarketDataTestClient): `MarketDataSnapshotFullRefresh` received with 3 bid levels in descending price order (99.00, 98.00, 97.00) with correct MDEntrySize values

**Teardown:** Unsubscribe.

---

#### ST-017 — Market data snapshot bid/ask levels contain MDEntryType, MDEntryPx, MDEntrySize

**ACs:** AC-MD-22, AC-MD-23, AC-MD-24, AC-MD-25
**Topology:** A
**Test method:** `snapshotFieldGroupsPopulated()`

**Setup:** `CLIENT1`, `MarketDataTestClient`, instrument `AAPL`.

**Steps:**
- Subscribe to `AAPL`
- Send (CLIENT1): buy limit 100 @ 100.00; sell limit 100 @ 101.00
- Assert: `MarketDataSnapshotFullRefresh` with bid entry (MDEntryType=0, MDEntryPx=100.00, MDEntrySize=100) and ask entry (MDEntryType=1, MDEntryPx=101.00, MDEntrySize=100)

**Teardown:** Unsubscribe.

---

#### ST-018 — Unsubscribe stops snapshot delivery

**ACs:** AC-MD-06
**Topology:** A
**Test method:** `unsubscribeStopsDelivery()`

**Setup:** `CLIENT1`, `MarketDataTestClient`, instrument `AAPL`. Subscribe, confirm delivery.

**Steps:**
- Subscribe to `AAPL`; await initial snapshot
- Send: `MarketDataRequest` — SubscriptionRequestType=2 (unsubscribe)
- Send (CLIENT1): buy limit 100 @ 99.00 (book-changing event)
- Assert: No further `MarketDataSnapshotFullRefresh` received within 1 second after unsubscribe

**Teardown:** None.

---

### `MarketDataAfterFillSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-019 — Market data snapshot updates after fill removes level

**ACs:** AC-MD-02 (fill-triggered update)
**Topology:** A
**Test method:** `snapshotUpdatesAfterFillRemovesLevel()`

**Setup:** `CLIENT1`, `CLIENT2`, `MarketDataTestClient`, instrument `AAPL`.

**Steps:**
- Subscribe to `AAPL`; await initial snapshot
- Send (CLIENT1): sell limit 100 @ 100.00; await snapshot showing ask @ 100.00
- Send (CLIENT2): buy limit 100 @ 100.00 (fills the resting ask)
- Assert: `MarketDataSnapshotFullRefresh` received with ask level at 100.00 absent (level fully consumed)

**Teardown:** Unsubscribe.

---

### `SessionLogonLogoutSystemTest`

**Extends:** `TopologyASystemTest` and/or `TopologyBSystemTest`

---

#### ST-020 — Double logon with FORCE_LOGOUT_OLD forces old session out, new session accepted

**ACs:** AC-FS-10
**Topology:** A
**Test method:** `doubleLogonForcesOldSessionOut()`

**Setup:** Session config: `double-logon-policy=FORCE_LOGOUT_OLD`. `CLIENT1` connected.

**Steps:**
- Establish first connection as `CLIENT1` (session already connected)
- Establish second connection as `CLIENT1` (same CompID)
- Assert: First session receives FIX Logout message
- Assert: Second session is established successfully (receives Logon acknowledgement)
- Send on new session: `NewOrderSingle`; Assert: ExecType=New

**Teardown:** Logout new session.

**Notes:** AC-FS-10 specifies old session is logged out. The test verifies both the old session Logout and the new session's ability to receive an ER.

---

#### ST-021 — NewOrderSingle for unknown symbol returns BusinessMessageReject

**ACs:** AC-FS-12
**Topology:** A
**Test method:** `unknownSymbolBusinessReject()`

**Setup:** Single session `CLIENT1`. Symbol `NOSYM` not configured.

**Steps:**
- Send: `NewOrderSingle` — ClOrdID=ORD1, Symbol=NOSYM, Side=Buy, OrdType=Limit, Price=100.00, OrderQty=100
- Assert: `BusinessMessageReject` (35=j) or `ExecutionReport` ExecType=8 with OrdRejReason=2 (Unknown or missing symbol). Per FIX session spec: unknown symbol rejects with `BusinessMessageReject`, BusinessRejectReason=2

**Teardown:** None.

---

#### ST-022 — MarketDataRequest on order entry port returns BusinessMessageReject

**ACs:** AC-FS-14
**Topology:** A
**Test method:** `marketDataRequestOnOrderPortRejected()`

**Setup:** Single session `CLIENT1` on order entry port.

**Steps:**
- Send: `MarketDataRequest` (35=V) on order entry port
- Assert: `BusinessMessageReject` (35=j) received with BusinessRejectReason=3 (UnsupportedMessageType) or 4 (ApplicationNotAvailable)

**Teardown:** None.

---

#### ST-023 — NewOrderSingle on market data port returns BusinessMessageReject

**ACs:** AC-FS-15
**Topology:** A
**Test method:** `newOrderOnMarketDataPortRejected()`

**Setup:** `MarketDataTestClient` on market data port.

**Steps:**
- Send `NewOrderSingle` via `MarketDataTestClient` on market data port
- Assert: `BusinessMessageReject` (35=j) received indicating wrong port/unsupported message type

**Teardown:** None.

---

#### ST-024 — Order for non-authorized symbol returns rejection when allowlist configured

**ACs:** AC-FS-17
**Topology:** A
**Test method:** `nonAuthorizedSymbolRejected()`

**Setup:** Session `CLIENT1` configured with `authorized-symbols=[AAPL]`. Attempt to trade `MSFT`.

**Steps:**
- Send: `NewOrderSingle` — Symbol=MSFT
- Assert: `ExecutionReport` ExecType=8, OrdRejReason=1 (BrokerCredit / UnknownSymbol) — per AC-PT-39 it's OrdRejReason=1

**Teardown:** None.

---

#### ST-025 — Malformed FIX message (missing required field) returns BusinessMessageReject or session-level reject

**ACs:** AC-FS-13
**Topology:** A
**Test method:** `malformedMessageRejected()`

**Setup:** Single session `CLIENT1`.

**Steps:**
- Send: `NewOrderSingle` with missing mandatory field `Side` (tag 54)
- Assert: `BusinessMessageReject` (35=j) received or session-level `Reject` (35=3) with descriptive text

**Teardown:** None.

**Notes:** AC-FS-13 — malformed messages result in session-level or application-level rejection depending on whether QFJ parses it.

---

### `CancelOnDisconnectSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-026 — Clean Logout cancels all resting orders

**ACs:** AC-COD-01
**Topology:** A
**Test method:** `cleanLogoutCancelsRestingOrders()`

**Setup:** Two sessions: `CLIENT1` (will disconnect) and `OBSERVER` (receives cancel ERs). Instrument `AAPL`.

**Steps:**
- Send (CLIENT1): buy limit 100 @ 99.00 (resting); Assert: ExecType=New
- Send (CLIENT1): buy limit 100 @ 98.00 (resting); Assert: ExecType=New
- Send (CLIENT1): FIX Logout (clean disconnect)
- Assert (CLIENT1 session, via gap-fill or pending buffer): Two `ExecutionReport` messages with ExecType=4 (Cancelled) for both resting orders
- Alternatively, assert via OBSERVER on a shared market data subscription that book empties

**Teardown:** None.

**Notes:** AC-COD-01 — clean Logout triggers CancelAll for that session. ERs are sent on the session before TCP close; test may need to capture with a brief buffer window.

---

#### ST-027 — Unclean TCP disconnect cancels all resting orders

**ACs:** AC-COD-02
**Topology:** A
**Test method:** `uncleanDisconnectCancelsRestingOrders()`

**Setup:** Two sessions: `CLIENT1` (will simulate unclean disconnect) and `OBSERVER`. Market data subscription on `AAPL`.

**Steps:**
- Send (CLIENT1): buy limit 100 @ 99.00; Assert: snapshot shows bid @ 99.00
- Call `fixTestClient.simulateDisconnect()` on CLIENT1 connection
- Assert (MarketDataTestClient / OBSERVER): `MarketDataSnapshotFullRefresh` received with empty book (bid level at 99.00 absent) within 2 seconds

**Teardown:** None.

**Notes:** AC-COD-02 — TCP disconnect triggers CancelAll. Verified via market data feed showing book clears, since ERs cannot be received on a disconnected session.

---

### `MultiSessionSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-028 — Multiple sessions can independently route orders and receive fills

**ACs:** AC-OL-01, AC-OL-03 (multi-session context)
**Topology:** A
**Test method:** `multipleSessionsIsolatedOrders()`

**Setup:** Three sessions: `CLIENT1`, `CLIENT2`, `CLIENT3`.

**Steps:**
- Send (CLIENT1): buy limit 100 @ 100.00; Assert (CLIENT1): ExecType=New
- Send (CLIENT2): buy limit 100 @ 99.00; Assert (CLIENT2): ExecType=New
- Send (CLIENT3): sell limit 100 @ 100.00 (fills CLIENT1's order)
- Assert (CLIENT1): ExecType=F, LeavesQty=0, OrdStatus=2
- Assert (CLIENT2): No fill received
- Assert (CLIENT3): ExecType=F

**Teardown:** None.

---

#### ST-029 — Duplicate ClOrdID in same session is rejected

**ACs:** AC-PT-42
**Topology:** A
**Test method:** `duplicateClOrdIdRejected()`

**Setup:** Single session `CLIENT1`.

**Steps:**
- Send: `NewOrderSingle` — ClOrdID=ORD1, buy limit 100 @ 99.00
- Assert: ExecType=New
- Send: `NewOrderSingle` — ClOrdID=ORD1 (same), buy limit 100 @ 98.00
- Assert: `ExecutionReport` ExecType=8 (Rejected), OrdRejReason=6 (DuplicateOrder), Text contains "Duplicate ClOrdID"

**Teardown:** None.

---

#### ST-030 — Same ClOrdID in different sessions is accepted (session-scoped dedup)

**ACs:** AC-PT-43
**Topology:** A
**Test method:** `sameClOrdIdDifferentSessionsAccepted()`

**Setup:** Two sessions `CLIENT1` and `CLIENT2`.

**Steps:**
- Send (CLIENT1): `NewOrderSingle` — ClOrdID=ORD1
- Assert (CLIENT1): ExecType=New
- Send (CLIENT2): `NewOrderSingle` — ClOrdID=ORD1 (same value, different session)
- Assert (CLIENT2): ExecType=New (not rejected)

**Teardown:** None.

---

### `IOCOrderSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-031 — IOC order fills immediately available quantity, residual cancelled

**ACs:** AC-IOC-01, AC-IOC-02
**Topology:** A
**Test method:** `iocFillsAvailableCancelsResidue()`

**Setup:** `CLIENT1` (resting), `CLIENT2` (IOC aggressor).

**Steps:**
- Send (CLIENT1): sell limit 50 @ 100.00 (resting)
- Assert (CLIENT1): ExecType=New
- Send (CLIENT2): buy limit 100 @ 100.00, TimeInForce=IOC
- Assert (CLIENT2): `ExecutionReport` ExecType=F, OrdStatus=1 (PartiallyFilled), CumQty=50, LeavesQty=50
- Assert (CLIENT2): `ExecutionReport` ExecType=4 (Cancelled), OrdStatus=4 (Cancelled), LeavesQty=0, CumQty=50 (residual cancel)

**Teardown:** None.

**Notes:** AC-IOC-01/02 — IOC sweeps available qty then immediately cancels residual. Two ERs expected: one partial fill, one cancel.

---

#### ST-032 — IOC order with no available liquidity is fully cancelled

**ACs:** AC-IOC-03
**Topology:** A
**Test method:** `iocNoLiquidityFullyCancelled()`

**Setup:** `CLIENT1`, empty book. Market configured: `market-order-no-liquidity=HOLD` (IOC only cares about matching, not market order mode).

**Steps:**
- Send (CLIENT1): buy limit 100 @ 100.00, TimeInForce=IOC, empty sell side
- Assert (CLIENT1): `ExecutionReport` ExecType=4 (Cancelled), OrdStatus=4 (Cancelled), CumQty=0, LeavesQty=0

**Teardown:** None.

**Notes:** AC-IOC-03 — IOC against empty book cancels immediately.

---

#### ST-033 — IOC fully fills and receives single ExecType=Fill (no cancel)

**ACs:** AC-IOC-04
**Topology:** A
**Test method:** `iocFullFillNoResidualCancel()`

**Setup:** `CLIENT1` (resting), `CLIENT2` (IOC aggressor).

**Steps:**
- Send (CLIENT1): sell limit 100 @ 100.00 (resting)
- Send (CLIENT2): buy limit 100 @ 100.00, TimeInForce=IOC
- Assert (CLIENT2): Single `ExecutionReport` ExecType=F, OrdStatus=2 (Filled), CumQty=100 — no cancel ER follows

**Teardown:** None.

**Notes:** AC-IOC-04 — fully filled IOC produces only a fill ER, no trailing cancel.

---

#### ST-034 — IOC sweeps multiple price levels

**ACs:** AC-IOC-05
**Topology:** A
**Test method:** `iocSweepsMultipleLevels()`

**Setup:** `CLIENT1` (sell @ 100.00 x 50), `CLIENT2` (sell @ 100.05 x 50), `CLIENT3` (IOC buyer).

**Steps:**
- Send (CLIENT1): sell 50 @ 100.00
- Send (CLIENT2): sell 50 @ 100.05
- Send (CLIENT3): buy 200 @ 100.10, TimeInForce=IOC
- Assert (CLIENT3): `ExecutionReport` ExecType=F partial, CumQty=50, LastPx=100.00
- Assert (CLIENT3): `ExecutionReport` ExecType=F partial, CumQty=100, LastPx=100.05
- Assert (CLIENT3): `ExecutionReport` ExecType=4 (Cancelled), CumQty=100, LeavesQty=0 (residual of 100 cancelled)

**Teardown:** None.

---

#### ST-035 — IOC cancel of residual has correct OrdStatus=Cancelled with CumQty reflecting fills

**ACs:** AC-IOC-06
**Topology:** A
**Test method:** `iocResidualCancelCarriesCumQty()`

**Setup:** `CLIENT1` (sell 30 @ 100.00), `CLIENT2` (IOC buy 100 @ 100.00).

**Steps:**
- Send (CLIENT1): sell 30 @ 100.00
- Send (CLIENT2): buy 100 @ 100.00, TimeInForce=IOC
- Assert (CLIENT2): Last ER has ExecType=4, OrdStatus=4, CumQty=30, LeavesQty=0

**Teardown:** None.

---

#### ST-036 — FOK order fully fills when exact liquidity available

**ACs:** AC-FOK-01
**Topology:** A
**Test method:** `fokFullFillWhenExactLiquidity()`

**Setup:** `CLIENT1` (sell 100 @ 100.00), `CLIENT2` (FOK buy 100 @ 100.00).

**Steps:**
- Send (CLIENT1): sell 100 @ 100.00
- Send (CLIENT2): buy 100 @ 100.00, TimeInForce=FOK
- Assert (CLIENT2): `ExecutionReport` ExecType=F, OrdStatus=2 (Filled), CumQty=100

**Teardown:** None.

---

#### ST-037 — FOK order fully fills when excess liquidity available (no residual)

**ACs:** AC-FOK-02
**Topology:** A
**Test method:** `fokFullFillWithExcessLiquidity()`

**Setup:** `CLIENT1` (sell 200 @ 100.00), `CLIENT2` (FOK buy 100 @ 100.00).

**Steps:**
- Send (CLIENT1): sell 200 @ 100.00
- Send (CLIENT2): buy 100 @ 100.00, TimeInForce=FOK
- Assert (CLIENT2): `ExecutionReport` ExecType=F, OrdStatus=2 (Filled), LeavesQty=0
- Assert: No residual cancel ER for CLIENT2

**Teardown:** None.

---

#### ST-038 — FOK order fully cancelled when insufficient liquidity

**ACs:** AC-FOK-03
**Topology:** A
**Test method:** `fokCancelledWhenInsufficientLiquidity()`

**Setup:** `CLIENT1` (sell 50 @ 100.00), `CLIENT2` (FOK buy 100 @ 100.00, needs 100 but only 50 available).

**Steps:**
- Send (CLIENT1): sell 50 @ 100.00
- Send (CLIENT2): buy 100 @ 100.00, TimeInForce=FOK
- Assert (CLIENT2): `ExecutionReport` ExecType=4 (Cancelled), OrdStatus=4, CumQty=0, LeavesQty=0

**Teardown:** None.

**Notes:** AC-FOK-03 — FOK dry-run fails (insufficient qty), no fill occurs, single cancel ER.

---

#### ST-039 — FOK order fully cancelled against empty book

**ACs:** AC-FOK-04
**Topology:** A
**Test method:** `fokCancelledOnEmptyBook()`

**Setup:** `CLIENT1`, empty book.

**Steps:**
- Send (CLIENT1): buy 100 @ 100.00, TimeInForce=FOK
- Assert (CLIENT1): `ExecutionReport` ExecType=4 (Cancelled), OrdStatus=4, CumQty=0

**Teardown:** None.

---

#### ST-040 — FOK fills across multiple levels when aggregate >= orderQty

**ACs:** AC-FOK-05
**Topology:** A
**Test method:** `fokFillsAcrossMultipleLevels()`

**Setup:** `CLIENT1` (sell 60 @ 100.00), `CLIENT2` (sell 60 @ 100.05), `CLIENT3` (FOK buy 100 @ 100.05).

**Steps:**
- Send (CLIENT1): sell 60 @ 100.00
- Send (CLIENT2): sell 60 @ 100.05
- Send (CLIENT3): buy 100 @ 100.05, TimeInForce=FOK (100 available in aggregate)
- Assert (CLIENT3): Two `ExecutionReport` messages with ExecType=F; total CumQty=100, OrdStatus=2 (Filled) on last

**Teardown:** None.

---

#### ST-041 — FOK cancelled when multi-level aggregate < orderQty

**ACs:** AC-FOK-06
**Topology:** A
**Test method:** `fokCancelledInsufficientMultiLevelLiquidity()`

**Setup:** `CLIENT1` (sell 40 @ 100.00), `CLIENT2` (sell 40 @ 100.05), `CLIENT3` (FOK buy 100 @ 100.05; only 80 available).

**Steps:**
- Send (CLIENT1): sell 40 @ 100.00
- Send (CLIENT2): sell 40 @ 100.05
- Send (CLIENT3): buy 100 @ 100.05, TimeInForce=FOK
- Assert (CLIENT3): `ExecutionReport` ExecType=4 (Cancelled), CumQty=0 (dry-run failed, no fills)

**Teardown:** None.

---

#### ST-042 — FOK does not produce residual cancel after partial fill check — only single cancel when dry-run fails

**ACs:** AC-FOK-12
**Topology:** A
**Test method:** `fokSingleCancelNeverPartialFill()`

**Setup:** `CLIENT1` (sell 50 @ 100.00), `CLIENT2` (FOK buy 100).

**Steps:**
- Send (CLIENT1): sell 50 @ 100.00
- Send (CLIENT2): buy 100 @ 100.00, TimeInForce=FOK
- Assert (CLIENT2): Exactly one `ExecutionReport` received: ExecType=4, CumQty=0
- Assert (CLIENT2): No `ExecutionReport` with ExecType=F (no partial fill on failed FOK)

**Teardown:** None.

**Notes:** AC-FOK-12 — FOK dry-run failure never results in partial fill. Uses `awaitReports(ORD2, 1)` with a timeout asserting no second ER.

---

#### ST-043 — FOK fully fills and resting order side is partially consumed

**ACs:** AC-FOK-13
**Topology:** A
**Test method:** `fokFillReducesRestingOrderQty()`

**Setup:** `CLIENT1` (sell 200 @ 100.00), `CLIENT2` (FOK buy 100 @ 100.00).

**Steps:**
- Send (CLIENT1): sell 200 @ 100.00
- Send (CLIENT2): buy 100 @ 100.00, TimeInForce=FOK
- Assert (CLIENT2): ExecType=F, OrdStatus=2, CumQty=100
- Assert (CLIENT1): `ExecutionReport` ExecType=F, OrdStatus=1 (Partially Filled), CumQty=100, LeavesQty=100

**Teardown:** None.

---

### `StopOrderSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-044 — Stop order accepted then triggered: two ExecType=New reports

**ACs:** AC-ST-05
**Topology:** A
**Test method:** `stopOrderTwoNewReportsOnTrigger()`

**Setup:** `CLIENT1` (stop order placer), `CLIENT2` (trade trigger), `CLIENT3` (contra for trigger trade), instrument `AAPL`.

**Steps:**
- Send (CLIENT1): `NewOrderSingle` — ClOrdID=STOP1, Symbol=AAPL, Side=Buy, OrdType=3 (Stop), StopPx=101.00, OrderQty=100, TimeInForce=Day
- Assert (CLIENT1): `ExecutionReport` ExecType=New, OrdStatus=0, OrdType=3 (Stop) — acceptance report
- Send (CLIENT2): sell limit 100 @ 100.00 (resting)
- Send (CLIENT3): buy limit 100 @ 100.00 (fills CLIENT2, establishing last trade price 100.00 — trigger still not crossed)
- Send (CLIENT2b): sell limit 100 @ 101.00 (resting)
- Send (CLIENT3b): buy limit 100 @ 101.00 (fills CLIENT2b, establishes last trade price 101.00 >= stopPx, triggers stop)
- Assert (CLIENT1): `ExecutionReport` ExecType=New, OrdStatus=0, OrdType reflecting converted order (OrdType=1 Market or OrdType=2 Limit, depending on stop config) — trigger entry report

**Teardown:** None.

**Notes:** AC-ST-05 — two ExecType=New reports. First at acceptance with original OrdType (Stop), second at trigger with converted OrdType. Stop price condition: stop-buy triggers when last trade >= StopPx. This is PARTIAL: the trigger ExecType=New carries the new OrdType which requires knowing config to predict.

---

#### ST-045 — Stop-limit order accepted and rests in stop list (not book)

**ACs:** AC-ST-05 (acceptance report only, trigger deferred to integration tests)
**Topology:** A
**Test method:** `stopLimitOrderAcceptedNotInBook()`

**Setup:** `CLIENT1`, `MarketDataTestClient`, instrument `AAPL`.

**Steps:**
- Subscribe to `AAPL` market data; await initial (empty) snapshot
- Send (CLIENT1): stop-limit order, StopPx=101.00, LimitPx=101.00, Side=Buy
- Assert (CLIENT1): ExecType=New
- Assert (MarketDataTestClient): No market data snapshot change (stop order does not appear in bid depth)

**Teardown:** Unsubscribe.

**Notes:** PARTIAL — verified via absence of book change in market data.

---

### `PreTradeCheckSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-046 — Tick-size violation on limit order: ExecType=Rejected, OrdRejReason=0

**ACs:** AC-PT-01
**Topology:** A
**Test method:** `tickSizeViolationRejected()`

**Setup:** Single session `CLIENT1`, instrument `AAPL`, `tick: "0.05"`.

**Steps:**
- Send: `NewOrderSingle` — ClOrdID=ORD1, Side=Buy, OrdType=Limit, Price=100.01 (not multiple of 0.05)
- Assert: `ExecutionReport` ExecType=8, OrdRejReason=0, Text contains "tick"

**Teardown:** None.

---

#### ST-047 — Price above highest-price: ExecType=Rejected, OrdRejReason=3

**ACs:** AC-PT-05
**Topology:** A
**Test method:** `priceBeyondMaxPriceBandRejected()`

**Setup:** Single session `CLIENT1`, instrument `AAPL` with `highest-price: "200.00"`.

**Steps:**
- Send: `NewOrderSingle` — Price=250.00
- Assert: `ExecutionReport` ExecType=8, OrdRejReason=3

**Teardown:** None.

---

#### ST-048 — Instrument in HALTED state: NewOrderSingle rejected with OrdRejReason=2

**ACs:** AC-PT-29
**Topology:** A
**Test method:** `haltedInstrumentRejectsNewOrder()`

**Setup:** Single session `CLIENT1`. Instrument `AAPL` configured in `HALTED` state (via `market.instruments.*.initial-state=HALTED`).

**Steps:**
- Send: `NewOrderSingle` — Symbol=AAPL
- Assert: `ExecutionReport` ExecType=8, OrdRejReason=2

**Teardown:** None.

---

#### ST-049 — Cancel request accepted for HALTED instrument

**ACs:** AC-PT-32
**Topology:** A
**Test method:** `haltedInstrumentAcceptsCancel()`

**Setup:** Start with `CLIENT1`, instrument `AAPL` in CONTINUOUS state.

**Steps:**
- Send (CLIENT1): buy limit 100 @ 99.00; capture `OrderID` = OID1
- Transition instrument to HALTED (via config — restart with halted state, or rely on test ordering if static config)
- Send (CLIENT1): `OrderCancelRequest` for OID1
- Assert: `ExecutionReport` ExecType=4 (Cancelled) — cancel succeeds in HALTED state

**Teardown:** None.

**Notes:** AC-PT-32 specifies cancels exempt from I-1 rule. Two-step test: resting order placed before halt, cancel issued during halt.

---

#### ST-050 — Duplicate ClOrdID after cancel still rejected

**ACs:** AC-PT-44
**Topology:** A
**Test method:** `duplicateClOrdIdAfterCancelRejected()`

**Setup:** Single session `CLIENT1`.

**Steps:**
- Send: buy limit 100 @ 99.00 — ClOrdID=ORD1; Assert: ExecType=New
- Cancel ORD1; Assert: ExecType=4
- Send: buy limit 100 @ 98.00 — ClOrdID=ORD1 (reuse of cancelled order's ClOrdID)
- Assert: `ExecutionReport` ExecType=8, OrdRejReason=6

**Teardown:** None.

---

#### ST-051 — Rate limit exceeded: ExecType=Rejected, OrdRejReason=0, Text contains "rate limit"

**ACs:** AC-PT-49 (Feature 004 R-1) / AC-RL-02 (Feature 027)
**Topology:** A
**Test method:** `rateLimitExceededRejected()`

**Setup:** Single session `CLIENT1`, rate limit: capacity=2, refill-per-second=1.

**Steps:**
- Send: `NewOrderSingle` #1; Assert: ExecType=New
- Send: `NewOrderSingle` #2; Assert: ExecType=New
- Send: `NewOrderSingle` #3 (exceeds bucket); Assert: `ExecutionReport` ExecType=8, OrdRejReason=0, Text contains "rate limit"

**Teardown:** None.

---

#### ST-052 — Max resting orders reached: ExecType=Rejected, OrdRejReason=3

**ACs:** AC-PT-51
**Topology:** A
**Test method:** `maxRestingOrdersRejected()`

**Setup:** Single session `CLIENT1`, `max-resting-orders=2`, instrument `AAPL`.

**Steps:**
- Send: buy limit 100 @ 99.00; Assert: ExecType=New (count=1)
- Send: buy limit 100 @ 98.00; Assert: ExecType=New (count=2)
- Send: buy limit 100 @ 97.00 (exceeds limit); Assert: ExecType=8, OrdRejReason=3, Text contains "resting orders"

**Teardown:** None.

---

#### ST-053 — Instrument in SUSPENDED state: NewOrderSingle rejected

**ACs:** AC-PT-30
**Topology:** A
**Test method:** `suspendedInstrumentRejectsNewOrder()`

**Setup:** Single session `CLIENT1`. Instrument `AAPL` configured `initial-state=SUSPENDED`.

**Steps:**
- Send: `NewOrderSingle` — Symbol=AAPL
- Assert: `ExecutionReport` ExecType=8, OrdRejReason=2

**Teardown:** None.

---

#### ST-054 — Order quantity below min-qty rejected

**ACs:** AC-PT-11
**Topology:** A
**Test method:** `orderQtyBelowMinQtyRejected()`

**Setup:** Single session `CLIENT1`, `min-qty=10`.

**Steps:**
- Send: `NewOrderSingle` — OrderQty=5
- Assert: `ExecutionReport` ExecType=8, OrdRejReason=3

**Teardown:** None.

---

#### ST-055 — Order quantity not a multiple of lot-size rejected

**ACs:** AC-PT-13
**Topology:** A
**Test method:** `orderQtyNotLotSizeMultipleRejected()`

**Setup:** Single session `CLIENT1`, `lot-size=100`.

**Steps:**
- Send: `NewOrderSingle` — OrderQty=150
- Assert: `ExecutionReport` ExecType=8, OrdRejReason=0

**Teardown:** None.

---

#### ST-056 — Cancel/replace changing price off the tick: OrderCancelReject

**ACs:** AC-PT-26
**Topology:** A
**Test method:** `cancelReplaceNonTickPriceRejected()`

**Setup:** Single session `CLIENT1`, `tick: "0.05"`.

**Steps:**
- Send: buy limit 100 @ 100.00; Assert: ExecType=New
- Send: `OrderCancelReplaceRequest` — new Price=100.01 (not a tick multiple)
- Assert: `OrderCancelReject` (35=9) received with CxlRejReason indicating pre-trade check failure

**Teardown:** None.

---

### `MarketPhasesSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-057 — PRE_OPEN: limit order accepted, market order rejected

**ACs:** AC-MP-01, AC-MP-02
**Topology:** A
**Test method:** `preOpenAcceptsLimitRejectsMarket()`

**Setup:** Instrument configured `initial-state=PRE_OPEN`. Single session `CLIENT1`.

**Steps:**
- Send: `NewOrderSingle` — OrdType=Limit, Price=100.00, OrderQty=100; Assert: ExecType=New (limit accepted)
- Send: `NewOrderSingle` — OrdType=Market, OrderQty=100; Assert: ExecType=8, OrdRejReason=2

**Teardown:** None.

---

#### ST-058 — PRE_OPEN: IOC and FOK orders rejected

**ACs:** AC-MP-03
**Topology:** A
**Test method:** `preOpenRejectsIocAndFok()`

**Setup:** Instrument `initial-state=PRE_OPEN`.

**Steps:**
- Send: buy limit 100 @ 100.00, TimeInForce=IOC; Assert: ExecType=8, OrdRejReason=2
- Send: buy limit 100 @ 100.00, TimeInForce=FOK; Assert: ExecType=8, OrdRejReason=2

**Teardown:** None.

---

#### ST-059 — PRE_OPEN: cancel/replace of resting order accepted

**ACs:** AC-MP-04
**Topology:** A
**Test method:** `preOpenAcceptsCancelReplace()`

**Setup:** Instrument `initial-state=PRE_OPEN`, `CLIENT1`.

**Steps:**
- Send: buy limit 100 @ 99.00; Assert: ExecType=New
- Send: `OrderCancelReplaceRequest` new Price=98.00; Assert: ExecType=Replace

**Teardown:** None.

---

#### ST-060 — PRE_CLOSE: limit orders accepted, market orders rejected

**ACs:** AC-MP-23
**Topology:** A
**Test method:** `preCloseAcceptsLimitRejectsMarket()`

**Setup:** Instrument `initial-state=PRE_CLOSE`.

**Steps:**
- Send: buy limit 100 @ 99.00; Assert: ExecType=New
- Send: buy market 100; Assert: ExecType=8, OrdRejReason=2

**Teardown:** None.

---

#### ST-061 — HALTED to CONTINUOUS resume: orders accepted after resume

**ACs:** AC-MP-33
**Topology:** A
**Test method:** `haltedResumeContinuousAcceptsOrders()`

**Setup:** Instrument `initial-state=HALTED`. Then instrument transitions to CONTINUOUS (via operator or scheduled time — in Topology A this requires config restart or runtime state injection via admin test hook).

**Steps:**
- Verify instrument HALTED: Send order; Assert: ExecType=8
- (Trigger resume to CONTINUOUS — test-only hook)
- Send: buy limit 100 @ 100.00; Assert: ExecType=New

**Teardown:** None.

**Notes:** PARTIAL — the resume mechanism requires either a config change or an admin command not fully wired in Phase 1 test context. Deferred if admin command path not available in Topology A.

---

#### ST-062 — OPENING_AUCTION disabled: PRE_OPEN transitions directly to CONTINUOUS

**ACs:** AC-MP-06
**Topology:** A
**Test method:** `preOpenTransitsToContinuousWhenAuctionDisabled()`

**Setup:** Instrument `initial-state=PRE_OPEN`, `market.schedule.auction-open=false`. Test triggers a manual open transition (via test clock or scheduled state injection).

**Steps:**
- In PRE_OPEN: send limit order; Assert: ExecType=New, no match
- Trigger open time; instrument should transition to CONTINUOUS
- Send aggressor order; Assert: match occurs (ExecType=F on resting order)

**Teardown:** None.

**Notes:** PARTIAL — requires test clock control or short schedule windows in YAML to be deterministic.

---

#### ST-063 — CLOSING_AUCTION: book frozen, all orders rejected

**ACs:** AC-MP-07
**Topology:** A
**Test method:** `closingAuctionFreezesBokRejectsAll()`

**Setup:** Instrument `initial-state=CLOSING_AUCTION`.

**Steps:**
- Send: buy limit 100 @ 100.00; Assert: ExecType=8, OrdRejReason=2
- Send: `OrderCancelRequest` for a (hypothetical) existing order; Assert: `OrderCancelReject`

**Teardown:** None.

---

### `DropCopySystemTest`

**Extends:** `TopologyASystemTest` (requires port C configuration)

**Note:** Drop copy requires a third FIX port (C) configured in the test YAML. Deferred unless port C is wired in topology-a test profile. Scenarios ST-064 through ST-070 are PARTIAL — verifiable only when drop copy port is wired in system test YAML.

---

#### ST-064 — Fill event triggers TradeCaptureReport on drop copy port

**ACs:** AC-DC-01
**Topology:** A (with drop copy port)
**Test method:** `fillTriggersTradeCaptureReport()`

**Setup:** `CLIENT1` (order entry), `CLIENT2` (order entry), `DropCopyTestClient` on port C, instrument `AAPL`.

**Steps:**
- Send (CLIENT1): sell limit 100 @ 100.00 (resting)
- Send (CLIENT2): buy limit 100 @ 100.00 (fill)
- Assert (DropCopyTestClient): `TradeCaptureReport` (35=AE) received with TradeReportType=0 (New), Symbol=AAPL

**Teardown:** None.

---

#### ST-065 — TradeCaptureReport NoSides group contains both buyer and seller fields

**ACs:** AC-DC-02
**Topology:** A (with drop copy port)
**Test method:** `tradeCaptureReportHasBothSides()`

**Setup:** Same as ST-064.

**Steps:**
- Execute a buy/sell match as in ST-064
- Assert (DropCopyTestClient): `TradeCaptureReport` has `NoSides=2` with one entry for Side=Buy and one for Side=Sell

**Teardown:** None.

---

#### ST-066 — Non-fill ExecutionReport (cancel) does not appear on drop copy port

**ACs:** AC-DC-09
**Topology:** A (with drop copy port)
**Test method:** `nonFillEventsNotInDropCopy()`

**Setup:** `CLIENT1`, `DropCopyTestClient`.

**Steps:**
- Send (CLIENT1): buy limit 100 @ 99.00; Assert (CLIENT1): ExecType=New
- Send (CLIENT1): `OrderCancelRequest`; Assert (CLIENT1): ExecType=4 (Cancelled)
- Assert (DropCopyTestClient): No `TradeCaptureReport` received within 500 ms (only fills go to drop copy)

**Teardown:** None.

---

#### ST-067 — NOS on drop copy port returns BusinessMessageReject

**ACs:** AC-DC-03
**Topology:** A (with drop copy port)
**Test method:** `nosOnDropCopyPortRejected()`

**Setup:** `DropCopyTestClient` on port C.

**Steps:**
- Send `NewOrderSingle` on drop copy port
- Assert: `BusinessMessageReject` or `ExecutionReport` ExecType=8 indicating wrong port

**Teardown:** None.

---

#### ST-068 — Drop copy gap-fill on reconnect delivers missed TradeCaptureReports

**ACs:** AC-DC-06
**Topology:** A (with drop copy port)
**Test method:** `dropCopyGapFillOnReconnect()`

**Setup:** `CLIENT1`, `CLIENT2`, `DropCopyTestClient`.

**Steps:**
- Disconnect `DropCopyTestClient` (simulate TCP disconnect)
- Execute a match between CLIENT1 and CLIENT2 while disconnected
- Reconnect `DropCopyTestClient` with previous sequence number (FIX ResendRequest)
- Assert: `TradeCaptureReport` for the missed fill is delivered via FIX gap-fill

**Teardown:** None.

---

#### ST-069 — OrderCancelReject on drop copy port rejected

**ACs:** AC-DC-04
**Topology:** A (with drop copy port)
**Test method:** `cancelRejectOnDropCopyPortRejected()`

**Setup:** `DropCopyTestClient` on port C.

**Steps:**
- Send `OrderCancelRequest` on drop copy port
- Assert: `BusinessMessageReject` (35=j)

**Teardown:** None.

---

#### ST-070 — ExecutionReport on drop copy port rejected

**ACs:** AC-DC-05
**Topology:** A (with drop copy port)
**Test method:** `execReportOnDropCopyPortRejected()`

**Setup:** `DropCopyTestClient` on port C.

**Steps:**
- Send `ExecutionReport` (35=8) on drop copy port
- Assert: `BusinessMessageReject` (35=j)

**Teardown:** None.

---

### `KillSwitchSystemTest`

**Extends:** `TopologyASystemTest` (requires admin command path)

**Note:** Kill switch requires routing Admin API commands in the test context. These scenarios are PARTIAL — the admin command injection mechanism must be wired in system test YAML (via REST admin endpoint or test-local admin bean). Deferred per system-tests.md Gaps section if admin API not wired in Phase 1.

---

#### ST-071 — Kill switch activation: TradingSessionStatus received before cancel reports

**ACs:** AC-KS-08
**Topology:** A
**Test method:** `killSwitchTradingSessionStatusBeforeCancels()`

**Setup:** `CLIENT1` with two resting orders. Admin endpoint wired in test context.

**Steps:**
- Send (CLIENT1): two resting buy limit orders
- Call admin endpoint: `POST /admin/kill-switch/session` with sessionId=CLIENT1
- Assert (CLIENT1): `TradingSessionStatus` (35=h) with TradSesStatus=2 (Halted) received BEFORE cancel ERs
- Assert (CLIENT1): Two `ExecutionReport` ExecType=4 (Cancelled) received after the TradingSessionStatus

**Teardown:** Unblock via admin API.

---

#### ST-072 — Kill switch active: new orders rejected with ExecType=Rejected

**ACs:** AC-KS-02
**Topology:** A
**Test method:** `killSwitchActiveRejectsNewOrders()`

**Setup:** `CLIENT1` with kill switch active (from ST-071 or independently via admin).

**Steps:**
- Activate kill switch for CLIENT1 via admin endpoint
- Send (CLIENT1): `NewOrderSingle` buy limit 100 @ 99.00
- Assert (CLIENT1): `ExecutionReport` ExecType=8 (Rejected), Text contains "kill switch" or similar blocking message

**Teardown:** Unblock via admin API.

---

### `TradeBustSystemTest`

**Extends:** `TopologyASystemTest` (requires admin command path)

**Note:** Trade bust/correction requires the Admin API. These scenarios are PARTIAL — deferred if admin path not wired in Phase 1 test context.

---

#### ST-073 — Trade bust sends ExecType=H to both sides with ExecRefID referencing original fill

**ACs:** AC-TB-01, AC-TB-02
**Topology:** A (admin wired)
**Test method:** `tradeBustSendsExecTypeHBothSides()`

**Setup:** `CLIENT1`, `CLIENT2`, fill already executed. Admin endpoint wired.

**Steps:**
- Execute a buy/sell match; capture `ExecID` of fill ER for both sides
- Call admin endpoint: `POST /admin/trades/{execId}/bust`
- Assert (CLIENT1): `ExecutionReport` ExecType=H (TradeCancelReverse), ExecRefID=original ExecID of CLIENT1's fill ER
- Assert (CLIENT2): `ExecutionReport` ExecType=H, ExecRefID=original ExecID of CLIENT2's fill ER

**Teardown:** None.

---

#### ST-074 — Trade correction sends ExecType=G with corrected LastPx/LastQty

**ACs:** AC-TB-11, AC-TB-12
**Topology:** A (admin wired)
**Test method:** `tradeCorrectionSendsExecTypeGWithNewFields()`

**Setup:** `CLIENT1`, `CLIENT2`, fill executed. Admin endpoint wired.

**Steps:**
- Execute a fill at LastPx=100.00, LastQty=100
- Call admin endpoint: `POST /admin/trades/{execId}/correct` with correctedPrice=100.05, correctedQty=100
- Assert (CLIENT1): `ExecutionReport` ExecType=G (TradeCorrect), LastPx=100.05, ExecRefID=original ExecID
- Assert (CLIENT2): `ExecutionReport` ExecType=G, LastPx=100.05

**Teardown:** None.

---

### `IcebergOrderSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-075 — Iceberg order rests with only displayQty visible in market data

**ACs:** AC-ICE-01, AC-ICE-23
**Topology:** A
**Test method:** `icebergDisplayQtyVisibleInMarketData()`

**Setup:** `CLIENT1`, `MarketDataTestClient`, instrument `AAPL`.

**Steps:**
- Subscribe to `AAPL` market data
- Send (CLIENT1): `NewOrderSingle` — Side=Sell, OrderQty=500, MaxFloor=100 (tag 210=100), OrdType=Limit, Price=101.00
- Assert (CLIENT1): ExecType=New
- Assert (MarketDataTestClient): `MarketDataSnapshotFullRefresh` with ask level at 101.00, MDEntrySize=100 (only displayQty, not 500)

**Teardown:** Unsubscribe.

---

#### ST-076 — Iceberg order fully filled: OrdStatus=Filled, CumQty=total order qty

**ACs:** AC-ICE-06, AC-ICE-07
**Topology:** A
**Test method:** `icebergFullyFilledCumQtyMatchesTotalOrderQty()`

**Setup:** `CLIENT1` (iceberg seller 500/100 display @ 101.00), multiple buyers.

**Steps:**
- Send (CLIENT1): iceberg sell 500 total, display=100 @ 101.00
- Send buyers (five separate buy orders of 100 @ 101.00 each)
- Assert (CLIENT1): Receives fill ERs for each clip; final ER has OrdStatus=2 (Filled), CumQty=500, LeavesQty=0

**Teardown:** None.

**Notes:** AC-ICE-07 — CumQty and LeavesQty are based on total order qty, not displayQty.

---

#### ST-077 — Iceberg refill does not produce a new ExecutionReport

**ACs:** AC-ICE-08
**Topology:** A
**Test method:** `icebergRefillNoExecutionReport()`

**Setup:** `CLIENT1` (iceberg seller 500/100 display), `CLIENT2` (buyer 100 @ ask price).

**Steps:**
- Send (CLIENT1): iceberg sell 500, display=100 @ 101.00
- Send (CLIENT2): buy 100 @ 101.00 (fills one clip)
- Assert (CLIENT1): One fill ER (ExecType=F, CumQty=100, LeavesQty=400)
- Assert (CLIENT1): No additional ER for the refill event (hidden reserve refills silently)
- Wait 200ms; Assert (CLIENT1): No second ER received (awaitReports timeout check)

**Teardown:** None.

---

#### ST-078 — MaxFloor (tag 210) echoed in ExecType=New ExecutionReport

**ACs:** AC-ICE-25
**Topology:** A
**Test method:** `icebergMaxFloorEchoedInNewReport()`

**Setup:** Single session `CLIENT1`.

**Steps:**
- Send: `NewOrderSingle` — iceberg order, MaxFloor=100 (tag 210=100), OrderQty=500, OrdType=Limit, Price=101.00, Side=Sell
- Assert: `ExecutionReport` ExecType=New has MaxFloor=100 (tag 210) present and equal to 100

**Teardown:** None.

---

#### ST-079 — IOC + MaxFloor combination is rejected

**ACs:** AC-ICE-09
**Topology:** A
**Test method:** `iocIcebergCombinationRejected()`

**Setup:** Single session `CLIENT1`.

**Steps:**
- Send: `NewOrderSingle` — TimeInForce=IOC, MaxFloor=100, OrderQty=500
- Assert: `ExecutionReport` ExecType=8, OrdRejReason contains appropriate rejection reason

**Teardown:** None.

---

#### ST-080 — FOK + MaxFloor combination is rejected

**ACs:** AC-ICE-10
**Topology:** A
**Test method:** `fokIcebergCombinationRejected()`

**Setup:** Single session `CLIENT1`.

**Steps:**
- Send: `NewOrderSingle` — TimeInForce=FOK, MaxFloor=100, OrderQty=500
- Assert: `ExecutionReport` ExecType=8

**Teardown:** None.

---

#### ST-081 — Market order + MaxFloor combination is rejected

**ACs:** AC-ICE-11
**Topology:** A
**Test method:** `marketOrderIcebergCombinationRejected()`

**Setup:** Single session `CLIENT1`.

**Steps:**
- Send: `NewOrderSingle` — OrdType=Market, MaxFloor=100, OrderQty=500
- Assert: `ExecutionReport` ExecType=8

**Teardown:** None.

---

#### ST-082 — Iceberg: CumQty and LeavesQty track total quantity, not displayed

**ACs:** AC-ICE-07
**Topology:** A
**Test method:** `icebergQtyFieldsTrackTotalNotDisplay()`

**Setup:** `CLIENT1` (iceberg sell 300/100 display), `CLIENT2` (buyer 100).

**Steps:**
- Send (CLIENT1): iceberg sell 300, display=100 @ 101.00
- Send (CLIENT2): buy 100 @ 101.00
- Assert (CLIENT1): ExecType=F, CumQty=100, LeavesQty=200 (total 300 - 100 = 200, not 0)

**Teardown:** None.

---

#### ST-083 — Iceberg: book depth shows only displayed qty, not hidden reserve

**ACs:** AC-ICE-23
**Topology:** A
**Test method:** `icebergBookDepthShowsDisplayOnly()`

**Setup:** `CLIENT1`, `MarketDataTestClient`.

**Steps:**
- Subscribe to `AAPL`
- Send (CLIENT1): iceberg sell 1000, display=100 @ 101.00
- Assert (MarketDataTestClient): ask level at 101.00 shows MDEntrySize=100 (not 1000)

**Teardown:** Unsubscribe.

---

#### ST-084 — Iceberg after one clip consumed: market data still shows display qty (refill)

**ACs:** AC-ICE-01, AC-ICE-08 (observable via market data depth)
**Topology:** A
**Test method:** `icebergRefillDepthRestored()`

**Setup:** `CLIENT1` (iceberg sell 500/100 display), `CLIENT2` (buyer 100), `MarketDataTestClient`.

**Steps:**
- Subscribe; iceberg places ask at 101.00, depth shows 100
- Send (CLIENT2): buy 100 @ 101.00 (consume one clip)
- Assert (MarketDataTestClient): After fill, market data snapshot for AAPL still shows ask @ 101.00 with MDEntrySize=100 (refill happened)

**Teardown:** Unsubscribe.

---

### `MinQtyOrderSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-085 — MinQty order skips resting orders smaller than MinQty

**ACs:** AC-MQ-02
**Topology:** A
**Test method:** `minQtySkipsSmallRestingOrders()`

**Setup:** `CLIENT1` (sell 50 @ 100.00), `CLIENT2` (buy 100 with MinQty=100, needs exactly 100 to fill).

**Steps:**
- Send (CLIENT1): sell 50 @ 100.00 (resting, insufficient for MinQty=100)
- Send (CLIENT2): buy 100, MinQty (tag 110)=100, Price=100.00
- Assert (CLIENT2): No fill ER (MinQty not satisfied); order rests or cancels per TIF
- Assert (CLIENT1): No fill ER (skipped, not cancelled)

**Teardown:** None.

**Notes:** AC-MQ-02 — skip, not cancel. Resting order with qty < MinQty is skipped.

---

#### ST-086 — MinQty order fills when resting order >= MinQty

**ACs:** AC-MQ-03
**Topology:** A
**Test method:** `minQtyFillsWhenRestingQtySufficient()`

**Setup:** `CLIENT1` (sell 150 @ 100.00), `CLIENT2` (buy 100, MinQty=100).

**Steps:**
- Send (CLIENT1): sell 150 @ 100.00 (sufficient for MinQty=100)
- Send (CLIENT2): buy 100, MinQty=100, Price=100.00
- Assert (CLIENT2): ExecType=F, CumQty=100 (fills)
- Assert (CLIENT1): ExecType=F partial fill

**Teardown:** None.

---

#### ST-087 — MinQty > OrderQty is rejected

**ACs:** AC-MQ-11
**Topology:** A
**Test method:** `minQtyGreaterThanOrderQtyRejected()`

**Setup:** Single session `CLIENT1`.

**Steps:**
- Send: `NewOrderSingle` — OrderQty=100, MinQty=150 (MinQty > OrderQty)
- Assert: `ExecutionReport` ExecType=8

**Teardown:** None.

---

#### ST-088 — Market order + MinQty combination is rejected

**ACs:** AC-MQ-12
**Topology:** A
**Test method:** `marketOrderWithMinQtyRejected()`

**Setup:** Single session `CLIENT1`.

**Steps:**
- Send: `NewOrderSingle` — OrdType=Market, MinQty=50, OrderQty=100
- Assert: `ExecutionReport` ExecType=8

**Teardown:** None.

---

#### ST-089 — FOK + MinQty combination is rejected

**ACs:** AC-MQ-13
**Topology:** A
**Test method:** `fokWithMinQtyRejected()`

**Setup:** Single session `CLIENT1`.

**Steps:**
- Send: `NewOrderSingle` — TimeInForce=FOK, MinQty=50, OrderQty=100
- Assert: `ExecutionReport` ExecType=8

**Teardown:** None.

---

#### ST-090 — IOC + MinQty: fills only if resting >= MinQty, cancels residual

**ACs:** AC-MQ-14
**Topology:** A
**Test method:** `iocWithMinQtyFillsSufficientCancelsResidue()`

**Setup:** `CLIENT1` (sell 150 @ 100.00), `CLIENT2` (IOC buy 200, MinQty=100).

**Steps:**
- Send (CLIENT1): sell 150 @ 100.00 (>= MinQty=100)
- Send (CLIENT2): buy 200, TimeInForce=IOC, MinQty=100
- Assert (CLIENT2): ExecType=F, CumQty=150
- Assert (CLIENT2): ExecType=4 (Cancelled) for residual 50 (IOC residual cancel after fill)

**Teardown:** None.

---

#### ST-091 — MinQty not visible in market data depth (order size still shown as full qty)

**ACs:** AC-MQ-21
**Topology:** A
**Test method:** `minQtyNotInMarketData()`

**Setup:** `CLIENT1` (limit order with MinQty), `MarketDataTestClient`.

**Steps:**
- Subscribe to `AAPL`
- Send (CLIENT1): buy 100 @ 99.00, MinQty=50
- Assert (MarketDataTestClient): snapshot shows bid @ 99.00, MDEntrySize=100 (full quantity, MinQty not exposed)

**Teardown:** Unsubscribe.

---

### `PegOrderSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-092 — Peg order rests at reference price (bid peg rests at best bid)

**ACs:** AC-PEG-01
**Topology:** A
**Test method:** `pegOrderRestsAtReferenceBidPrice()`

**Setup:** `CLIENT1` (resting bid @ 99.00), `CLIENT2` (peg buy), `MarketDataTestClient`.

**Steps:**
- Subscribe to `AAPL`; Send (CLIENT1): buy 100 @ 99.00 (establishes best bid = 99.00)
- Send (CLIENT2): buy 100, OrdType=Peg (OrdType=P or vendor code), PegPriceType=1 (Bid), PegOffsetValue=0 (tag 211)
- Assert (CLIENT2): ExecType=New
- Assert (MarketDataTestClient): bid depth at 99.00 shows combined qty 200 (peg is at effective price 99.00)

**Teardown:** None.

---

#### ST-093 — Peg order rests at reference price with offset

**ACs:** AC-PEG-02
**Topology:** A
**Test method:** `pegOrderWithOffsetRestsAtOffsetPrice()`

**Setup:** `CLIENT1` (ask @ 100.00), `CLIENT2` (peg buy with -0.05 offset from ask).

**Steps:**
- Send (CLIENT1): sell 100 @ 100.00 (best ask = 100.00)
- Send (CLIENT2): buy 100, PegPriceType=2 (Mid or Offer/Ask), PegOffsetValue=-0.05 (peg below ask)
- Assert (CLIENT2): ExecType=New
- Assert (MarketDataTestClient): bid level at 99.95 present

**Teardown:** None.

---

#### ST-094 — Peg + IOC combination is rejected

**ACs:** AC-PEG-17
**Topology:** A
**Test method:** `pegIocCombinationRejected()`

**Setup:** Single session.

**Steps:**
- Send: `NewOrderSingle` — OrdType=Peg, TimeInForce=IOC
- Assert: ExecType=8

**Teardown:** None.

---

#### ST-095 — Peg + FOK combination is rejected

**ACs:** AC-PEG-18
**Topology:** A
**Test method:** `pegFokCombinationRejected()`

**Setup:** Single session.

**Steps:**
- Send: `NewOrderSingle` — OrdType=Peg, TimeInForce=FOK
- Assert: ExecType=8

**Teardown:** None.

---

#### ST-096 — Peg + market order type combination is rejected

**ACs:** AC-PEG-19
**Topology:** A
**Test method:** `pegMarketCombinationRejected()`

**Setup:** Single session.

**Steps:**
- Send: `NewOrderSingle` — OrdType=Market, PegPriceType=1 (invalid: market + peg)
- Assert: ExecType=8

**Teardown:** None.

---

#### ST-097 — Unsupported peg type is rejected

**ACs:** AC-PEG-22
**Topology:** A
**Test method:** `unsupportedPegTypeRejected()`

**Setup:** Single session. Peg-type=99 (unsupported vendor value).

**Steps:**
- Send: `NewOrderSingle` — OrdType=Peg, PegPriceType=99
- Assert: ExecType=8

**Teardown:** None.

---

#### ST-098 — ACCEPT_AND_HOLD dormant peg activates when reference price available

**ACs:** AC-PEG-23
**Topology:** A
**Test method:** `pegAcceptAndHoldDormantActivates()`

**Setup:** `CLIENT1` (peg buy, no reference price initially). Config: `peg-mode=ACCEPT_AND_HOLD`.

**Steps:**
- Send (CLIENT1): peg buy, PegPriceType=Bid, ACCEPT_AND_HOLD mode; Assert: ExecType=New (dormant)
- Send reference order: sell limit @ 100.00 (establishes ask/price reference)
- Assert (CLIENT1): No rejection; peg order activates (no ExecType=8); visible in book depth via market data

**Teardown:** None.

**Notes:** AC-PEG-23 — ACCEPT_AND_HOLD remains dormant until reference price available, then activates. PARTIAL — activation is inferred from market data depth change.

---

#### ST-099 — REJECT mode peg rejected when no reference price available

**ACs:** AC-PEG-24
**Topology:** A
**Test method:** `pegRejectModeRejectsOnNoReference()`

**Setup:** Empty book, no reference price. Config: `peg-mode=REJECT`. Single session.

**Steps:**
- Send: peg buy order, PegPriceType=Bid, with empty book (no best bid)
- Assert: ExecType=8 (rejected because REJECT mode and no reference)

**Teardown:** None.

---

#### ST-100 — Peg order market data shows effective price, not raw order price

**ACs:** AC-PEG-37, AC-PEG-38
**Topology:** A
**Test method:** `pegOrderDepthShowsEffectivePrice()`

**Setup:** `CLIENT1` (resting bid @ 99.00), `CLIENT2` (peg buy at bid), `MarketDataTestClient`.

**Steps:**
- Send (CLIENT1): buy 100 @ 99.00 (establishes best bid)
- Send (CLIENT2): peg buy 100 at bid (no offset)
- Assert (MarketDataTestClient): Bid level at 99.00 with MDEntrySize=200 (both orders at effective price 99.00)
- (No separate bid level visible for peg's "internal" price)

**Teardown:** None.

---

#### ST-101 — Peg FIX encoding: PegPriceType, PegOffsetValue echoed in ExecType=New

**ACs:** AC-PEG-40, AC-PEG-41
**Topology:** A
**Test method:** `pegFIXFieldsEchoedInAck()`

**Setup:** Single session `CLIENT1`, reference price established.

**Steps:**
- Send: peg buy, PegPriceType=1 (Bid), PegOffsetValue=-0.05 (tag 211), PegLimitPrice=98.00 (tag 1096)
- Assert: ExecType=New contains PegPriceType=1 (tag 1094), PegOffsetValue=-0.05 (tag 211)

**Teardown:** None.

---

#### ST-102 — Peg FIX encoding: PegLimitPrice echoed in ExecType=New

**ACs:** AC-PEG-42
**Topology:** A
**Test method:** `pegLimitPriceEchoedInAck()`

**Setup:** Single session `CLIENT1`.

**Steps:**
- Send: peg buy with PegLimitPrice=98.00 (tag 1096=98.00)
- Assert: ExecType=New contains tag 1096=98.00

**Teardown:** None.

---

#### ST-103 — Peg order offset not a multiple of tick size is rejected

**ACs:** AC-PEG-12, AC-PEG-13
**Topology:** A
**Test method:** `pegOffsetNotTickMultipleRejected()`

**Setup:** Single session `CLIENT1`, `tick: "0.05"`.

**Steps:**
- Send: peg buy, PegOffsetValue=-0.03 (not multiple of 0.05)
- Assert: ExecType=8, OrdRejReason=0, Text contains "peg offset" or "tick size"

**Teardown:** None.

---

#### ST-104 — Peg order fills when crossed by opposite resting order

**ACs:** AC-PEG-51
**Topology:** A
**Test method:** `pegOrderFillsWhenCrossed()`

**Setup:** `CLIENT1` (peg buy at bid 99.00), `CLIENT2` (sell 100 @ 99.00 or below).

**Steps:**
- Establish best bid = 99.00 via a separate resting order
- Send (CLIENT1): peg buy 100 at bid (effective price = 99.00); Assert: ExecType=New
- Send (CLIENT2): sell 100 @ 99.00 (aggressor)
- Assert (CLIENT1): ExecType=F, CumQty=100

**Teardown:** None.

---

#### ST-105 — Peg order + Stop type combination is rejected

**ACs:** AC-PEG-20
**Topology:** A
**Test method:** `pegStopCombinationRejected()`

**Setup:** Single session.

**Steps:**
- Send: `NewOrderSingle` — OrdType=Stop, PegPriceType=1
- Assert: ExecType=8

**Teardown:** None.

---

#### ST-106 — Peg order + Iceberg combination is rejected

**ACs:** AC-PEG-21
**Topology:** A
**Test method:** `pegIcebergCombinationRejected()`

**Setup:** Single session.

**Steps:**
- Send: `NewOrderSingle` — OrdType=Peg, MaxFloor=100, OrderQty=500
- Assert: ExecType=8

**Teardown:** None.

---

#### ST-107 — Peg order reprices after book changes: depth reflects new effective price

**ACs:** AC-PEG-37 (reprice after book change)
**Topology:** A
**Test method:** `pegOrderRepricingReflectedInDepth()`

**Setup:** `CLIENT1` (resting bid @ 99.00 establishing reference), `CLIENT2` (peg buy at bid), `MarketDataTestClient`.

**Steps:**
- Establish best bid = 99.00; Send (CLIENT2): peg buy at bid
- Assert depth: bid @ 99.00 with combined qty
- Cancel CLIENT1's bid (removes reference at 99.00); new best bid becomes 98.00 (if another resting order exists at 98.00) or book becomes empty
- Assert (MarketDataTestClient): peg's effective price changes reflected in new snapshot

**Teardown:** None.

**Notes:** PARTIAL — reprice is confirmed indirectly via market data depth changes.

---

### `IncrementalMarketDataSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-108 — MDUpdateType=1 request delivers initial snapshot then incremental deltas

**ACs:** AC-IMD-01, AC-IMD-02
**Topology:** A
**Test method:** `incrementalSubscribeDeliverSnapshotThenDeltas()`

**Setup:** `MarketDataTestClient` with incremental feed enabled (`market.market-data.incremental.enabled=true`).

**Steps:**
- Send: `MarketDataRequest` — MDUpdateType=1 (tag 265=1), Symbol=AAPL
- Assert: `MarketDataSnapshotFullRefresh` (35=W) received first (initial baseline)
- Send (CLIENT1): buy limit 100 @ 99.00 (book-changing event)
- Assert: `MarketDataIncrementalRefresh` (35=X) received with RptSeq = baseline_RptSeq + 1, MDUpdateAction=0 (New), MDEntryType=0 (Bid), MDEntryPx=99.00, MDEntrySize=100

**Teardown:** Unsubscribe.

---

#### ST-109 — 35=X contains MDUpdateAction=2 (Delete) when level fully consumed

**ACs:** AC-IMD-05
**Topology:** A
**Test method:** `incrementalDeleteWhenLevelFullyConsumed()`

**Setup:** `CLIENT1` (resting sell), `CLIENT2` (buyer), `MarketDataTestClient` (incremental subscriber).

**Steps:**
- Subscribe incremental; receive initial snapshot showing ask at 101.00
- Send (CLIENT2): buy 100 @ 101.00 (fully consumes ask at 101.00)
- Assert: `MarketDataIncrementalRefresh` (35=X) with MDUpdateAction=2 (Delete), MDEntryType=1 (Offer), MDEntryPx=101.00, MDEntrySize=0

**Teardown:** Unsubscribe.

---

#### ST-110 — Snapshot subscriber and incremental subscriber coexist on same instrument

**ACs:** AC-IMD-07
**Topology:** A
**Test method:** `snapshotAndIncrementalSubscribersCoexist()`

**Setup:** Two `MarketDataTestClient` instances: one snapshot (MDUpdateType=0), one incremental (MDUpdateType=1).

**Steps:**
- Both subscribe to `AAPL`
- Send a book-changing order
- Assert (snapshot subscriber): Receives `35=W` snapshot
- Assert (incremental subscriber): Receives `35=X` delta — no `35=W` from book change

**Teardown:** Unsubscribe both.

---

#### ST-111 — Incremental: MDUpdateType=1 for unknown symbol returns MarketDataRequestReject

**ACs:** AC-IMD-21
**Topology:** A
**Test method:** `incrementalUnknownSymbolRejected()`

**Setup:** `MarketDataTestClient`.

**Steps:**
- Send: `MarketDataRequest` — MDUpdateType=1, Symbol=NOSYM
- Assert: `MarketDataRequestReject` (35=Y), MDReqRejReason=0

**Teardown:** None.

---

#### ST-112 — Incremental disabled: MDUpdateType=1 returns MarketDataRequestReject

**ACs:** AC-IMD-22
**Topology:** A (with `incremental.enabled=false`)
**Test method:** `incrementalDisabledRequestRejected()`

**Setup:** Market configured with `market.market-data.incremental.enabled=false`.

**Steps:**
- Send: `MarketDataRequest` — MDUpdateType=1, Symbol=AAPL
- Assert: `MarketDataRequestReject` (35=Y), Text contains "Incremental feed not enabled"

**Teardown:** None.

---

#### ST-113 — A session holds snapshot for instrument A and incremental for instrument B

**ACs:** AC-IMD-08
**Topology:** A
**Test method:** `mixedSnapshotAndIncrementalInSameSession()`

**Setup:** Single `MarketDataTestClient` session. Two instruments: `AAPL`, `MSFT`.

**Steps:**
- Send: `MarketDataRequest` for AAPL with MDUpdateType=0 (snapshot)
- Send: `MarketDataRequest` for MSFT with MDUpdateType=1 (incremental)
- Send book-changing orders on both AAPL and MSFT
- Assert: AAPL produces `35=W`; MSFT produces `35=X`

**Teardown:** Unsubscribe both.

---

#### ST-114 — Subscription limit exceeded with MDUpdateType=1 returns MarketDataRequestReject

**ACs:** AC-IMD-20
**Topology:** A (with `max-subscriptions-per-session=2`)
**Test method:** `incrementalSubscriptionLimitRejected()`

**Setup:** Market configured with `max-subscriptions-per-session=2`. Three instruments: `AAPL`, `MSFT`, `GOOG`.

**Steps:**
- Subscribe incrementally to AAPL; Assert: initial snapshot received
- Subscribe incrementally to MSFT; Assert: initial snapshot received
- Subscribe incrementally to GOOG (exceeds limit); Assert: `MarketDataRequestReject` (35=Y), MDReqRejReason=2

**Teardown:** Unsubscribe all.

---

### `RateLimitSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-115 — Session rate limit: burst accepted, overflow rejected with correct Text

**ACs:** AC-RL-02, AC-RL-04
**Topology:** A
**Test method:** `sessionRateLimitBurstThenReject()`

**Setup:** Session `CLIENT1`, capacity=3, refill-per-second=1.

**Steps:**
- Send 3 orders rapidly; Assert: all 3 receive ExecType=New (within burst capacity)
- Send 4th order; Assert: ExecType=8, OrdRejReason=0, Text contains "Session message rate limit exceeded" (or "rate limit")

**Teardown:** None.

---

#### ST-116 — Rate limit warning threshold: TradingSessionStatus sent when bucket low

**ACs:** AC-RL-16
**Topology:** A
**Test method:** `rateLimitWarningTradingSessionStatus()`

**Setup:** Session `CLIENT1`, capacity=10, refill=1, `warning-threshold-pct=20` (warn when < 2 tokens).

**Steps:**
- Send 9 orders (consume 9 of 10 tokens); Assert: 9 accepted
- Assert: `TradingSessionStatus` (35=h) received with TradSesStatus=101 (vendor rate limit warning), Text contains "Rate limit warning"

**Teardown:** None.

---

#### ST-117 — Cancel request does not consume rate limit tokens

**ACs:** AC-RL-05 (implicit: cancel weight configurable, default consumes 1 but exempt from Feature 004 R-1)
**Topology:** A
**Test method:** `cancelDoesNotConsumeDefaultToken_Feature004()`

**Setup:** Session `CLIENT1`, orders-per-second=1 (Feature 004 R-1 style, not weight-based). Two orders resting.

**Steps:**
- Send an order; Assert: accepted (1 token consumed)
- Send a cancel immediately after; Assert: Cancel succeeds (cancel exempt from R-1 per Feature 004)
- Send another order immediately; Assert: ExecType=8 rate limit (session bucket depleted by first order, cancel did not consume)

**Teardown:** None.

**Notes:** AC-PT-50 / Feature 004 R-1 — `OrderCancelRequest` does not consume a rate-limit token.

---

#### ST-118 — OrderCancelReplaceRequest is rate-limited like NewOrderSingle

**ACs:** AC-RL-05 (ORC consumes tokens)
**Topology:** A
**Test method:** `cancelReplaceConsumesRateToken()`

**Setup:** Session `CLIENT1`, capacity=1. One resting order.

**Steps:**
- Send: `OrderCancelReplaceRequest` (consume the 1 token); Assert: ExecType=Replace
- Send: `NewOrderSingle` immediately; Assert: ExecType=8, OrdRejReason=0, Text contains "rate limit"

**Teardown:** None.

---

#### ST-119 — Rate-limited rejection does not consume bucket tokens (RL-7)

**ACs:** AC-RL-15
**Topology:** A
**Test method:** `rejectedMessageDoesNotConsumeTokens()`

**Setup:** `CLIENT1`, capacity=1. An order has already consumed the bucket.

**Steps:**
- Send order #1 (valid); Assert: ExecType=New (1 token consumed)
- Send order #2 immediately; Assert: ExecType=8, OrdRejReason=0 (rate limit, no token consumed)
- Wait for 1-second refill
- Send order #3; Assert: ExecType=New (token refilled; RL-7 — rejection did not drain extra token)

**Teardown:** None.

---

#### ST-120 — Rate limit disabled: all orders accepted when no config present

**ACs:** AC-RL-29
**Topology:** A
**Test method:** `rateLimitDisabledAllAccepted()`

**Setup:** Session `CLIENT1`, no rate limit configured.

**Steps:**
- Send 50 orders rapidly
- Assert: All 50 receive ExecType=New (no rate limit rejects)

**Teardown:** None.

---

### `EodProcessingSystemTest`

**Extends:** `TopologyASystemTest` (EOD scenarios are PARTIAL — require filesystem access)

---

#### ST-121 — Day orders cancelled after EOD CancelAll(Day): ExecType=Cancelled received

**ACs:** AC-EOD-04
**Topology:** A
**Test method:** `dayOrdersCancelledAfterEodCut()`

**Setup:** `CLIENT1`, instrument `AAPL`, two resting Day orders. EOD trigger wired in test context (administrative-cut or test-driven CancelAll injection).

**Steps:**
- Send (CLIENT1): two buy limit Day orders; Assert: ExecType=New for both
- Trigger EOD CancelAll(Day) via test hook or configured admin-cut-time passing
- Assert (CLIENT1): Two `ExecutionReport` ExecType=4 (Cancelled) received

**Teardown:** None.

**Notes:** AC-EOD-04 — Day orders absent from book after CancelAll. Verifiable via FIX wire (ERs).

---

#### ST-122 — GTD orders past expiry cancelled by CancelAll(Day): ExecType=Cancelled received

**ACs:** AC-EOD-05
**Topology:** A
**Test method:** `pastGtdOrderCancelledByEodCut()`

**Setup:** `CLIENT1`, GTD order with ExpireDate = today (past expiry relative to cut time).

**Steps:**
- Send (CLIENT1): buy limit GTD, ExpireDate=today; Assert: ExecType=New
- Trigger EOD CancelAll(Day) via test hook
- Assert (CLIENT1): ExecType=4 (Cancelled) — GTD order past expiry is included in CancelAll(Day)

**Teardown:** None.

---

#### ST-123 — Settlement file produced in output directory

**ACs:** AC-EOD-01 (PARTIAL — filesystem)
**Topology:** A
**Test method:** `settlementFileProducedInOutputDir()`

**Setup:** `CLIENT1`, `CLIENT2`, configured output directory. EOD trigger wired.

**Steps:**
- Execute a buy/sell fill between CLIENT1 and CLIENT2
- Trigger EOD run (scheduled-close or admin-cut)
- Assert (filesystem): File `settlement_<businessDate>_0.csv` exists in configured output directory within 5 seconds of trigger
- Assert (filesystem): File is non-empty and contains at least one data row

**Teardown:** Delete test output file.

**Notes:** PARTIAL — filesystem observable, but requires test to read filesystem, not FIX wire.

---

#### ST-124 — Settlement file contains correct CSV columns

**ACs:** AC-EOD-12
**Topology:** A
**Test method:** `settlementFileCsvColumnsCorrect()`

**Setup:** Same as ST-123 with a fill executed.

**Steps:**
- Trigger EOD; await settlement file
- Assert (filesystem): CSV file has header row with columns: businessDate, accountId, instrumentId, symbol, longQty, shortQty, netQty, grossTraded, settledFillCount, settlementDate
- Assert: Data row for executed fill has correct longQty/shortQty values matching fill quantities

**Teardown:** Delete test output file.

---

#### ST-125 — Settlement file written atomically (not observable as partial)

**ACs:** AC-EOD-11
**Topology:** A
**Test method:** `settlementFileAtomicWrite()`

**Setup:** Same as ST-123.

**Steps:**
- Trigger EOD
- Poll output directory while file is being written
- Assert: Only completed file visible at final path (no partial `.tmp` file at final path)
- Assert: File at final path is complete and parseable

**Teardown:** Delete test output file.

**Notes:** PARTIAL — verifies atomic write observable property (temp-then-rename).

---

#### ST-126 — GTC orders also cancelled at EOD

**ACs:** AC-PT-22 (GTC cancelled at market close same as Day)
**Topology:** A
**Test method:** `gtcOrderCancelledAtEod()`

**Setup:** `CLIENT1`, GTC resting order.

**Steps:**
- Send (CLIENT1): buy limit GTC; Assert: ExecType=New
- Trigger scheduled market close / EOD CancelAll
- Assert (CLIENT1): ExecType=4 (Cancelled) — GTC treated same as Day at close

**Teardown:** None.

---

### `RiskLimitsSystemTest`

**Extends:** `TopologyASystemTest`

---

#### ST-127 — Position limit exceeded: NewOrderSingle rejected with OrdRejReason=3

**ACs:** AC-PT-61 (N-3 max-net-long)
**Topology:** A
**Test method:** `positionLimitExceededRejectsBuyOrder()`

**Setup:** `CLIENT1`, `CLIENT2` (market maker). Config: `max-net-long-position=100` for CLIENT1.

**Steps:**
- Execute buy fill of 100 for CLIENT1 (via CLIENT1 buy + CLIENT2 sell match)
- Send (CLIENT1): another buy order OrderQty=1 (would push net-long to 101)
- Assert (CLIENT1): ExecType=8, OrdRejReason=3, Text contains "Position limit"

**Teardown:** None.

---

#### ST-128 — Open order exposure limit exceeded: NewOrderSingle rejected

**ACs:** AC-PT-58 (N-2)
**Topology:** A
**Test method:** `openExposureLimitExceededRejectsOrder()`

**Setup:** `CLIENT1`, `max-open-exposure=10000` (price × qty). Single session.

**Steps:**
- Send: buy limit 100 @ 99.00 (notional=9900, within limit)
- Send: buy limit 100 @ 50.00 (notional=5000, cumulative 14900 > 10000)
- Assert: Second order ExecType=8, OrdRejReason=3, Text contains "exposure"

**Teardown:** None.

---

#### ST-129 — Fill reduces resting count, allows previously blocked order

**ACs:** AC-PT-53 (fill reduces resting count, subsequent order accepted)
**Topology:** A
**Test method:** `fillReducesRestingCountAllowsNewOrder()`

**Setup:** `CLIENT1`, `CLIENT2` (contra), `max-resting-orders=1`.

**Steps:**
- Send (CLIENT1): buy limit 100 @ 99.00 (count=1, at limit); Assert: ExecType=New
- Send (CLIENT1): buy limit 100 @ 98.00 (count would be 2, exceeds limit); Assert: ExecType=8
- Send (CLIENT2): sell limit 100 @ 99.00 (fills CLIENT1's resting order, count drops to 0)
- Send (CLIENT1): buy limit 100 @ 97.00 (count=0, now within limit); Assert: ExecType=New

**Teardown:** None.

---

### `TopologyBTransportSystemTest`

**Extends:** `TopologyBSystemTest`

---

#### ST-130 — Topology B: order flows end-to-end over loopback sockets

**ACs:** Topology B transport (system-tests.md §3.5)
**Topology:** B
**Test method:** `topologyBOrderFlowsOverLoopback()`

**Setup:** Two Spring Boot contexts over loopback: session process and matching process. `CLIENT1` FIX session.

**Steps:**
- Send (CLIENT1): `NewOrderSingle` — buy limit 100 @ 100.00
- Assert (CLIENT1): `ExecutionReport` ExecType=New received across the loopback transport

**Teardown:** None.

**Notes:** Verifies TextCodec + SocketTransport end-to-end. Basic smoke test for Topology B.

---

#### ST-131 — Topology B: fill events route back to originating session

**ACs:** Topology B transport (system-tests.md §3.5)
**Topology:** B
**Test method:** `topologyBFillRoutedToSession()`

**Setup:** Two contexts over loopback. Two sessions: `CLIENT1` and `CLIENT2`.

**Steps:**
- Send (CLIENT1): sell 100 @ 100.00; Assert: ExecType=New
- Send (CLIENT2): buy 100 @ 100.00; Assert: ExecType=F (match)
- Assert (CLIENT1): ExecType=F received on CLIENT1's session (fill ER routed back via loopback)

**Teardown:** None.

---

#### ST-132 — Topology B: market data subscriptions work over loopback

**ACs:** Topology B market data transport
**Topology:** B
**Test method:** `topologyBMarketDataOverLoopback()`

**Setup:** Two contexts over loopback. `MarketDataTestClient` on market data port.

**Steps:**
- Subscribe to `AAPL` market data
- Assert: `MarketDataSnapshotFullRefresh` received (initial snapshot)
- Send order; Assert: Updated snapshot received

**Teardown:** Unsubscribe.

---

## Exchange Spec Gap Scenarios

Scenarios ST-133 through ST-168 were derived from an exchange spec gap analysis conducted on 2026-03-21. They cover ACs that were previously absent from the scenario catalog — either because they were wrongly classified INTERNAL_STATE (the three SMP ACs), or because the original catalog pass did not enumerate wire-observable behaviour in Feature 001 (CLOB), Feature 005 (FIX Session), Feature 006/026 (Market Data), Feature 016 (Market Phases), and Feature 024 (Min Qty).

Scenarios are grouped by test class following the same conventions as the main catalog.

---

### `SelfMatchPreventionSystemTest`

**Extends:** `TopologyASystemTest` and `TopologyBSystemTest`

**Note:** All SMP scenarios are verifiable on the FIX wire. AC-CLOB-12, AC-CLOB-13, and AC-CLOB-14 were previously classified INTERNAL_STATE in error; they are reclassified here as WIRE_OBSERVABLE.

---

#### ST-133 — SMP CANCEL_AGGRESSIVE: incoming same-account order cancelled

**ACs:** AC-CLOB-12
**Topology:** Both
**Test method:** `should_cancelIncomingOrder_when_smpCancelAggressiveAndSameAccount`

**Setup:** Instrument `AAPL`, session `CLIENT1` with Account=`ACCT1`.

**Steps:**
- Send: `NewOrderSingle` — Side=Buy, OrdType=Limit, Price=99.00, OrderQty=100, Account=ACCT1 → Assert: ExecType=New
- Send: `NewOrderSingle` — Side=Sell, OrdType=Limit, Price=99.00, OrderQty=100, Account=ACCT1 (would self-match, SMP=CANCEL_AGGRESSIVE)
- Assert: ExecType=4 (Cancelled), CumQty=0 on incoming sell — incoming order cancelled
- Assert: MarketData still shows buy @ 99.00 (resting order survives)

**Teardown:** Cancel resting buy.

**Notes:** ExecType=4 on the incoming order is FIX-wire-observable. Reclassified from INTERNAL_STATE.

---

#### ST-134 — SMP CANCEL_RESTING: resting same-account order cancelled; incoming fills elsewhere

**ACs:** AC-CLOB-13
**Topology:** Both
**Test method:** `should_cancelRestingOrderAndFillIncoming_when_smpCancelRestingAndSameAccount`

**Setup:** Instrument `AAPL`; `CLIENT1` (ACCT1), `CLIENT2` (ACCT2).

**Steps:**
- Send (CLIENT1): `NewOrderSingle` — Side=Sell, Price=100.00, Qty=100, Account=ACCT1 → Assert: ExecType=New
- Send (CLIENT2): `NewOrderSingle` — Side=Sell, Price=100.00, Qty=100, Account=ACCT2 → Assert: ExecType=New
- Send (CLIENT1): `NewOrderSingle` — Side=Buy, Price=100.00, Qty=100, Account=ACCT1, SMP=CANCEL_RESTING
- Assert (CLIENT1 resting sell): ExecType=4 (Cancelled), CumQty=0
- Assert (CLIENT1 incoming buy): ExecType=F (Filled), AvgPx=100.00, fills against CLIENT2's sell
- Assert (CLIENT2 sell): ExecType=F (Filled)

**Teardown:** None (all orders consumed).

**Notes:** Two observable FIX reports: cancel ER to resting sell, fill ER to incoming buy. Reclassified from INTERNAL_STATE.

---

#### ST-135 — SMP CANCEL_BOTH: aggressor and resting same-account orders both cancelled

**ACs:** AC-CLOB-14
**Topology:** Both
**Test method:** `should_cancelBothOrders_when_smpCancelBothAndSameAccount`

**Setup:** Instrument `AAPL`, `CLIENT1` with Account=`ACCT1`.

**Steps:**
- Send: `NewOrderSingle` — Side=Buy, Price=100.00, Qty=100, Account=ACCT1 → Assert: ExecType=New
- Send: `NewOrderSingle` — Side=Sell, Price=100.00, Qty=100, Account=ACCT1, SMP=CANCEL_BOTH
- Assert (resting buy): ExecType=4 (Cancelled), CumQty=0
- Assert (incoming sell): ExecType=4 (Cancelled), CumQty=0
- Assert: MarketData shows empty book (both cancelled)

**Teardown:** None.

**Notes:** Both cancel ERs are FIX-wire-visible. Market data confirming empty book is also observable. Reclassified from INTERNAL_STATE.

---

#### ST-136 — SMP CANCEL_RESTING with multiple same-account restings: engine skips cancelled and fills next eligible

**ACs:** AC-CLOB-13
**Topology:** Both
**Test method:** `should_skipSmpCancelledAndFillNextEligible_when_multipleRestingsSameAccount`

**Setup:** Instrument `AAPL`; `CLIENT1` (ACCT1), `CLIENT3` (ACCT3).

**Steps:**
- Send (CLIENT1): `NewOrderSingle` — Side=Sell, Price=100.00, Qty=100, Account=ACCT1 → ExecType=New (resting-1)
- Send (CLIENT1): `NewOrderSingle` — Side=Sell, Price=100.00, Qty=100, Account=ACCT1 → ExecType=New (resting-2)
- Send (CLIENT3): `NewOrderSingle` — Side=Sell, Price=100.00, Qty=100, Account=ACCT3 → ExecType=New (resting-3)
- Send (CLIENT1): `NewOrderSingle` — Side=Buy, Price=100.00, Qty=100, Account=ACCT1, SMP=CANCEL_RESTING
- Assert: resting-1 ExecType=4 (Cancelled); resting-2 ExecType=4 (Cancelled)
- Assert: incoming buy ExecType=F (Filled), fills against CLIENT3's resting-3
- Assert: CLIENT3 resting-3 ExecType=F (Filled)

**Teardown:** None.

**Notes:** Exercises the "continue to next eligible" rule. Three FIX reports total.

---

#### ST-168 — Firm-level SMP: same firm triggers cancel; different firm does not

**ACs:** Feature 001 SMP FIRM key
**Topology:** A
**Test method:** `should_triggerSmpForSameFirmButNotCrossFirm_when_smpKeyIsFirm`

**Setup:** ACCT1 (FIRM_A), ACCT2 (FIRM_A), ACCT3 (FIRM_B); config: `smp-key=FIRM`.

**Steps:**
- Send (ACCT1/FIRM_A): `NewOrderSingle` — Side=Buy, Price=100.00, Qty=100, Account=ACCT1 → resting
- Send (ACCT2/FIRM_A): `NewOrderSingle` — Side=Sell, Price=100.00, Qty=100, Account=ACCT2, SMP=CANCEL_AGGRESSIVE
- Assert: ACCT2 incoming sell → ExecType=4 (Cancelled) — same firm triggers SMP
- Send (ACCT3/FIRM_B): `NewOrderSingle` — Side=Sell, Price=100.00, Qty=100, Account=ACCT3 (different firm)
- Assert: Fill occurs — ACCT1 buy ExecType=F, ACCT3 sell ExecType=F (different firms, no SMP)

**Teardown:** None.

---

### `OrderCancelSystemTest` (gap additions)

---

#### ST-137 — Second cancel while first pending: OrderCancelReject CxlRejReason=3

**ACs:** Feature 005 Rule pending-cancel gate
**Topology:** Both
**Test method:** `should_rejectSecondCancel_when_firstCancelAlreadyPending`

**Setup:** Instrument `AAPL`, `CLIENT1` with a resting limit order.

**Steps:**
- Send: `NewOrderSingle` → ExecType=New, resting
- Send: `OrderCancelRequest` (cancel-1) — do not wait for reply
- Send: `OrderCancelRequest` (cancel-2) for same OrderID immediately
- Assert: `OrderCancelReject` for cancel-2, CxlRejReason=3 (OrderAlreadyInPendingStatus)
- Assert: First cancel proceeds normally → ExecType=4

**Teardown:** None.

**Notes:** FIX spec mandates CxlRejReason=3 for this case. cancel-2 must arrive before cancel-1 is acknowledged.

---

#### ST-151 — Cross-session cancel isolation: CxlRejReason=1

**ACs:** Session isolation guarantee
**Topology:** Both
**Test method:** `should_rejectCancel_when_targetOrderBelongsToAnotherSession`

**Setup:** `CLIENT1` and `CLIENT2` both connected.

**Steps:**
- Send (CLIENT1): `NewOrderSingle` — Side=Buy, Price=99.00, Qty=100 → ExecType=New
- Send (CLIENT2): `OrderCancelRequest` — OrigClOrdID=CLIENT1's ClOrdID
- Assert (CLIENT2): `OrderCancelReject`, CxlRejReason=1 (UnknownOrder — not visible to CLIENT2)
- Assert: CLIENT1's order remains active (no spurious cancel)

**Teardown:** Cancel CLIENT1's order via CLIENT1.

---

### `OrderCancelReplaceSystemTest` (gap additions)

---

#### ST-138 — Second cancel-replace while first pending: OrderCancelReject CxlRejReason=3

**ACs:** api-contracts.md pendingReplace gate
**Topology:** Both
**Test method:** `should_rejectSecondReplace_when_firstReplaceAlreadyPending`

**Setup:** Instrument `AAPL`, `CLIENT1` with a resting limit order.

**Steps:**
- Send: `NewOrderSingle` → ExecType=New, resting
- Send: `OrderCancelReplaceRequest` (replace-1, new qty=200) — do not wait for reply
- Send: `OrderCancelReplaceRequest` (replace-2, new qty=300) for same OrigClOrdID immediately
- Assert: `OrderCancelReject` for replace-2, CxlRejReason=3 (OrderAlreadyInPendingStatus)
- Assert: First replace succeeds → ExecType=5 (Replace)

**Teardown:** Cancel replaced order.

---

#### ST-139 — Cancel-replace qty increase loses time priority (RESET_ON_ANY_CHANGE)

**ACs:** AC-CLOB-09
**Topology:** Both
**Test method:** `should_loseTimePriority_when_cancelReplaceIncreasesQuantity`

**Setup:** Instrument `AAPL`; `CLIENT1`, `CLIENT2`; config: `cancel-replace-priority=RESET_ON_ANY_CHANGE`.

**Steps:**
- Send (CLIENT1): `NewOrderSingle` — Side=Buy, Price=99.00, Qty=100 → ExecType=New (t=1, ahead of CLIENT2)
- Send (CLIENT2): `NewOrderSingle` — Side=Buy, Price=99.00, Qty=100 → ExecType=New (t=2)
- Send (CLIENT1): `OrderCancelReplaceRequest` — OrderQty=200 (increase); Assert: ExecType=5 (Replace)
- Send (CLIENT3): `NewOrderSingle` — Side=Sell, Price=99.00, Qty=100 → fills against best-priority buy
- Assert: CLIENT2 receives ExecType=F (Fill) — has time priority over CLIENT1's replaced order
- Assert: CLIENT1 receives no fill (replaced order is behind CLIENT2)

**Teardown:** Cancel CLIENT1's replaced resting order.

---

#### ST-140 — Cancel-replace qty decrease preserves time priority (PRESERVE_ON_DECREASE_ONLY)

**ACs:** AC-CLOB-08
**Topology:** Both
**Test method:** `should_preserveTimePriority_when_cancelReplaceDecreasesQuantityOnly`

**Setup:** Instrument `AAPL`; `CLIENT1`, `CLIENT2`; config: `cancel-replace-priority=PRESERVE_ON_DECREASE_ONLY`.

**Steps:**
- Send (CLIENT1): `NewOrderSingle` — Side=Buy, Price=99.00, Qty=200 → ExecType=New (t=1)
- Send (CLIENT2): `NewOrderSingle` — Side=Buy, Price=99.00, Qty=100 → ExecType=New (t=2)
- Send (CLIENT1): `OrderCancelReplaceRequest` — OrderQty=100 (decrease only); Assert: ExecType=5 (Replace) with priority preserved
- Send (CLIENT3): `NewOrderSingle` — Side=Sell, Price=99.00, Qty=100
- Assert: CLIENT1 receives ExecType=F (Fill) — time priority preserved after decrease
- Assert: CLIENT2 receives no fill

**Teardown:** None.

---

#### ST-146 — Cancel-replace changing Side rejected: OrderCancelReject

**ACs:** FIX 4.4 immutable field
**Topology:** Both
**Test method:** `should_rejectReplace_when_sideChangedFromBuyToSell`

**Setup:** `CLIENT1` with resting buy limit order.

**Steps:**
- Send: `NewOrderSingle` — Side=Buy, Price=99.00, Qty=100 → ExecType=New
- Send: `OrderCancelReplaceRequest` — Side=Sell (changed from Buy)
- Assert: `OrderCancelReject` received (Side is an immutable field)

**Teardown:** Cancel resting order.

---

#### ST-147 — Cancel-replace changing Symbol rejected: OrderCancelReject

**ACs:** FIX 4.4 immutable field
**Topology:** Both
**Test method:** `should_rejectReplace_when_symbolChanged`

**Setup:** `CLIENT1` with resting order on `AAPL`.

**Steps:**
- Send: `NewOrderSingle` — Symbol=AAPL, Side=Buy, Price=99.00, Qty=100 → ExecType=New
- Send: `OrderCancelReplaceRequest` — Symbol=MSFT (changed)
- Assert: `OrderCancelReject` received

**Teardown:** Cancel resting order.

---

### `NewOrderSystemTest` (gap additions)

---

#### ST-141 — ExecType=C (Expired) for GTD order: distinct from ExecType=4 (Cancelled)

**ACs:** AC-EOD-05
**Topology:** A
**Test method:** `should_sendExecTypeExpired_when_gtdOrderExpiresAtEod`

**Setup:** Instrument `AAPL`, `CLIENT1`; EOD run triggered via admin.

**Steps:**
- Send: `NewOrderSingle` — TimeInForce=6 (GTD), ExpireDate=today, Side=Buy, Price=99.00, Qty=100 → ExecType=New
- Trigger EOD run (admin hook)
- Assert: ExecType=C (wire value `C` — Expired), OrdStatus=C (Expired) — NOT ExecType=4 (Cancelled)

**Teardown:** None.

**Notes:** FIX 4.4 requires ExecType=C for TIF-expiry, distinct from user-cancel ExecType=4.

---

#### ST-142 — No Restated ER sent for GTC order at day start

**ACs:** Feature 005 Rule GTC
**Topology:** A
**Test method:** `should_notSendRestatedEr_when_gtcOrderSurvivesDayBoundary`

**Setup:** `CLIENT1` with resting GTC order.

**Steps:**
- Send: `NewOrderSingle` — TimeInForce=1 (GTC), Side=Buy, Price=98.00, Qty=100 → ExecType=New
- Trigger EOD run and day-start reset (admin hook)
- Assert: No ExecType=D (Restated) ER received for the GTC order
- Assert: GTC order remains active (can still be cancelled)

**Teardown:** Cancel GTC order.

**Notes:** System does not produce GTC renewal Restated ERs; this test confirms the absence.

---

#### ST-143 — Market order HOLD mode: rests until liquidity arrives

**ACs:** Feature 001 Rule R-8 (HOLD mode)
**Topology:** A
**Test method:** `should_holdMarketOrderAndFillWhenLiquidityArrives_when_noLiquidityModeIsHold`

**Setup:** Instrument `AAPL`, empty sell side; config: `market-order-no-liquidity=HOLD`.

**Steps:**
- Send: `NewOrderSingle` — OrdType=1 (Market), Side=Buy, OrderQty=100
- Assert: ExecType=New (order accepted and held, not cancelled)
- Send: `NewOrderSingle` — OrdType=2 (Limit), Side=Sell, Price=101.00, OrderQty=100 (liquidity arrives)
- Assert: CLIENT1 buy receives ExecType=F (Filled), AvgPx=101.00

**Teardown:** None.

---

#### ST-144 — Market order CANCEL mode: cancelled immediately when no liquidity

**ACs:** Feature 001 Rule R-8 (CANCEL mode)
**Topology:** A
**Test method:** `should_cancelMarketOrder_when_noLiquidityModeIsCancel`

**Setup:** Instrument `AAPL`, empty sell side; config: `market-order-no-liquidity=CANCEL`.

**Steps:**
- Send: `NewOrderSingle` — OrdType=1 (Market), Side=Buy, OrderQty=100
- Assert: ExecType=4 (Cancelled), CumQty=0 — immediate cancel

**Teardown:** None.

**Notes:** Distinct from REJECT_IF_EMPTY (ExecType=8 Rejected). CANCEL mode produces ExecType=4.

---

#### ST-145 — Untriggered stop order cancelled at EOD

**ACs:** AC-EOD-04
**Topology:** A
**Test method:** `should_cancelUntriggeredStopOrder_when_eodRunsAndStopNeverTriggered`

**Setup:** Instrument `AAPL`; last trade price never reaches stop level.

**Steps:**
- Send: `NewOrderSingle` — OrdType=3 (Stop), StopPx=101.00, Side=Buy, TimeInForce=0 (Day), OrderQty=100 → ExecType=New
- Trigger EOD run (admin hook) — last trade was at 99.00, stop never triggered
- Assert: ExecType=4 (Cancelled) received for the stop order as part of Day order cancellation sweep

**Teardown:** None.

---

#### ST-148 — HandlInst≠1 on NewOrderSingle rejected: OrdRejReason=11

**ACs:** Feature 005 Rule F-01
**Topology:** Both
**Test method:** `should_rejectOrder_when_handlInstIsManual`

**Setup:** `CLIENT1`.

**Steps:**
- Send: `NewOrderSingle` — HandlInst=2 (ManualOrder), Side=Buy, OrdType=Limit, Price=99.00, Qty=100
- Assert: ExecType=8 (Rejected), OrdRejReason=11 (UnsupportedOrderCharacteristic)

**Teardown:** None.

---

#### ST-149 — Stop+IOC combination rejected: OrdRejReason=0

**ACs:** Feature 005 Rule F-12
**Topology:** Both
**Test method:** `should_rejectOrder_when_stopWithIocTimeInForce`

**Setup:** `CLIENT1`.

**Steps:**
- Send: `NewOrderSingle` — OrdType=3 (Stop), TimeInForce=3 (IOC), Side=Buy, StopPx=101.00, Qty=100
- Assert: ExecType=8 (Rejected), OrdRejReason=0 (BrokerExchangeOption — unsupported combination)

**Teardown:** None.

---

#### ST-150 — Collar breach: partial fill then cancel

**ACs:** AC-CLOB-16
**Topology:** A
**Test method:** `should_partiallyFillThenCancel_when_marketOrderBreachesCollarBand`

**Setup:** Instrument `AAPL`; config: `market-order-price-protection=COLLAR`, `collar-band=5%`; reference price=100.00; book: sell 100 @ 100.00 (within collar), sell 100 @ 110.00 (outside collar).

**Steps:**
- Send: `NewOrderSingle` — OrdType=1 (Market), Side=Buy, OrderQty=200
- Assert: ExecType=F (Partial Fill) — CumQty=100, AvgPx=100.00 (fill within collar)
- Assert: ExecType=4 (Cancelled) — remaining 100 qty cancelled (collar breach)

**Teardown:** None.

**Notes:** The two-ER sequence (fill then cancel) is fully FIX-wire-observable.

---

#### ST-152 — Unsupported TimeInForce rejected: OrdRejReason=11

**ACs:** Feature 005 Rule F-01
**Topology:** Both
**Test method:** `should_rejectOrder_when_timeInForceIsUnsupportedValue`

**Setup:** `CLIENT1`.

**Steps:**
- Send: `NewOrderSingle` — TimeInForce=7 (At the Close — unsupported), Side=Buy, OrdType=Limit, Price=99.00, Qty=100
- Assert: ExecType=8 (Rejected), OrdRejReason=11 (UnsupportedOrderCharacteristic)

**Teardown:** None.

---

### `SessionLogonLogoutSystemTest` (gap additions)

---

#### ST-153 — REJECT_NEW double-logon: second logon rejected, first session undisturbed

**ACs:** Feature 005 AC-FS-11
**Topology:** Both
**Test method:** `should_rejectSecondLogon_when_duplicateCompIdAlreadyConnected`

**Setup:** `CLIENT1` connected and active; config: `double-logon-policy=REJECT_NEW`.

**Steps:**
- Assert: CLIENT1 can submit order → ExecType=New
- Open second connection with same SenderCompID=CLIENT1
- Assert: Second connection receives Logout (not accepted)
- Assert: CLIENT1 original session still active — send order, receive ExecType=New

**Teardown:** None.

---

#### ST-154 — ResetSeqNumFlag=Y allows reuse of previously used ClOrdID

**ACs:** Feature 005 Rule S-05
**Topology:** Both
**Test method:** `should_acceptDuplicateClOrdId_when_sessionResetWithResetSeqNumFlag`

**Setup:** `CLIENT1`.

**Steps:**
- Send: `NewOrderSingle` ClOrdID=ORD-RESET-1 → ExecType=New
- Cancel order
- Disconnect CLIENT1; reconnect with ResetSeqNumFlag=Y in Logon
- Send: `NewOrderSingle` ClOrdID=ORD-RESET-1 (same as step 1)
- Assert: ExecType=New (accepted — ClOrdID registry cleared by reset)

**Teardown:** Cancel order.

---

#### ST-155 — PossDupFlag=Y bypasses duplicate ClOrdID check

**ACs:** Feature 005 Rule D-1
**Topology:** Both
**Test method:** `should_handlePossDupReplayIdempotently_when_possDupFlagIsY`

**Setup:** `CLIENT1`.

**Steps:**
- Send: `NewOrderSingle` ClOrdID=ORD-POSDDUP-1 → ExecType=New
- Resend same `NewOrderSingle` with PossDupFlag=Y and ClOrdID=ORD-POSDDUP-1
- Assert: No ExecType=8 (Rejected) with OrdRejReason=6 (DuplicateOrder) — PossDupFlag bypasses dedup
- Assert: No additional order created (idempotent)

**Teardown:** Cancel original order.

**Notes:** System must handle PossDupFlag=Y replays idempotently per FIX session layer requirements.

---

#### ST-156 — Stale SendingTime triggers Reject + Logout

**ACs:** FIX session validation
**Topology:** Both
**Test method:** `should_sendRejectThenLogout_when_sendingTimeExceedsThreshold`

**Setup:** `CLIENT1` connected.

**Steps:**
- Send: `NewOrderSingle` with SendingTime (tag 52) set 10 minutes in the past
- Assert: Reject (35=3) with SessionRejectReason=10 (SendingTime Accuracy Problem)
- Assert: Logout follows

**Teardown:** Reconnect CLIENT1.

---

#### ST-157 — TestRequest / Heartbeat round trip

**ACs:** FIX session layer baseline
**Topology:** Both
**Test method:** `should_receiveHeartbeatWithMatchingTestReqId_when_testRequestSent`

**Setup:** `CLIENT1` connected.

**Steps:**
- Send: `TestRequest` (35=1), TestReqID=PING-001
- Assert: `Heartbeat` (35=0) received with TestReqID=PING-001

**Teardown:** None.

**Notes:** Fundamental FIX liveness probe. Present in all exchange certification suites.

---

### `IncrementalMarketDataSystemTest` (gap additions)

---

#### ST-158 — MDUpdateAction=1 (Change) on partial consumption of a price level

**ACs:** AC-IMD-04
**Topology:** Both
**Test method:** `should_sendMdUpdateActionChange_when_priceLevelPartiallyConsumed`

**Setup:** Instrument `AAPL`; `CLIENT1` resting sell 200 @ 101.00; `MarketDataTestClient` subscribed.

**Steps:**
- Send: `NewOrderSingle` — Side=Buy, OrdType=Limit, Price=101.00, OrderQty=100 (partial aggressor)
- Assert incremental update (35=X): MDUpdateAction=1 (Change), MDEntryPx=101.00, MDEntrySize=100 (remaining qty)
- Assert: NOT MDUpdateAction=2 (Delete) — level still exists

**Teardown:** Cancel resting sell.

---

#### ST-159 — MDUpdateAction=2 (Delete) on cancel of sole order at price level

**ACs:** AC-IMD-05
**Topology:** Both
**Test method:** `should_sendMdUpdateActionDelete_when_onlyOrderAtLevelCancelled`

**Setup:** Instrument `AAPL`; `CLIENT1` resting sell 100 @ 101.00 (sole order at this level); `MarketDataTestClient` subscribed.

**Steps:**
- Send: `OrderCancelRequest` for the resting sell
- Assert: ExecType=4 (Cancelled) received by CLIENT1
- Assert incremental update (35=X): MDUpdateAction=2 (Delete), MDEntryPx=101.00

**Teardown:** None.

**Notes:** Tests Delete triggered by user cancel, distinct from ST-109 which tests Delete via fill.

---

#### ST-160 — Market data snapshot correct after cancel-replace price change

**ACs:** Feature 006 / Feature 026
**Topology:** Both
**Test method:** `should_updateSnapshotCorrectly_when_cancelReplaceChangesPriceLevel`

**Setup:** Instrument `AAPL`; `CLIENT1` resting sell 100 @ 102.00; `MarketDataTestClient` subscribed.

**Steps:**
- Request snapshot — Assert: ask @ 102.00, MDEntrySize=100
- Send: `OrderCancelReplaceRequest` — Price=103.00 (price change)
- Assert incremental update or new snapshot: ask @ 102.00 absent; ask @ 103.00 present with MDEntrySize=100

**Teardown:** Cancel order at 103.00.

---

#### ST-161 — Market data aggregation: multiple orders at same price level

**ACs:** AC-MD-04
**Topology:** Both
**Test method:** `should_showAggregateSize_when_multipleOrdersAtSamePriceLevel`

**Setup:** Instrument `AAPL`; `CLIENT1` resting sell 100 @ 101.00; `CLIENT2` resting sell 150 @ 101.00.

**Steps:**
- Request `MarketDataRequest` for AAPL full snapshot
- Assert: Ask entry at 101.00, MDEntrySize=250 (aggregate of both orders)

**Teardown:** Cancel both orders.

---

#### ST-162 — RptSeq is monotonically increasing across multiple book events

**ACs:** AC-IMD-02
**Topology:** Both
**Test method:** `should_incrementRptSeqMonotonically_when_multipleBookEventsOccur`

**Setup:** Instrument `AAPL`; `MarketDataTestClient` subscribed to incremental feed.

**Steps:**
- Send 5 sequential `NewOrderSingles` at 5 distinct price levels
- Assert: Each 35=X message has RptSeq = prior RptSeq + 1 (no gaps across 5 events)

**Teardown:** Cancel all 5 orders.

---

#### ST-163 — Late market data subscription: snapshot contains pre-existing orders

**ACs:** AC-MD-01
**Topology:** Both
**Test method:** `should_returnFullBookSnapshot_when_subscribingAfterOrdersAlreadyResting`

**Setup:** Instrument `AAPL`; `CLIENT1` places 3 orders at 3 different price levels BEFORE subscription.

**Steps:**
- (Pre-subscription) Send 3 `NewOrderSingles` at prices 99.00, 100.00, 101.00 — all resting
- Send: `MarketDataRequest` for AAPL (snapshot, depth=3) — subscribed AFTER orders placed
- Assert: Snapshot contains all 3 price levels with correct sizes

**Teardown:** Cancel 3 orders.

---

#### ST-164 — Market data snapshot correct after cancel-on-disconnect clears book

**ACs:** Feature 008 AC-CoD-01 / Feature 006 AC-MD-01
**Topology:** Both
**Test method:** `should_showEmptyBook_when_snapshotRequestedAfterCancelOnDisconnect`

**Setup:** Instrument `AAPL`; `CLIENT1` places 2 resting orders; `MarketDataTestClient` subscribed.

**Steps:**
- Send: `NewOrderSingle` x2 → 2 resting orders, 2 depth levels visible in market data
- Disconnect CLIENT1 (unclean / TCP close without Logout)
- Wait for cancel-on-disconnect processing (poll until market data clears)
- Assert: Snapshot shows empty book for AAPL (all CLIENT1 orders cancelled)

**Teardown:** None.

---

### `MarketPhasesSystemTest` (gap additions)

---

#### ST-165 — GTC order rests through phase transition and fills in CONTINUOUS

**ACs:** Feature 016 / Feature 003
**Topology:** A
**Test method:** `should_fillGtcOrderAfterPhaseTransitionToContinuous_when_gtcOrderPlacedInPreOpen`

**Setup:** Instrument `AAPL`; phase=PRE_OPEN; config allows admin phase transition.

**Steps:**
- Send: `NewOrderSingle` — TimeInForce=1 (GTC), Side=Buy, Price=100.00, Qty=100 in PRE_OPEN → ExecType=New (resting)
- Admin: trigger phase transition to CONTINUOUS
- Send (CLIENT2): `NewOrderSingle` — Side=Sell, Price=100.00, Qty=100 (CONTINUOUS phase)
- Assert: CLIENT1 GTC buy receives ExecType=F (Filled) — survived phase transition

**Teardown:** None.

---

#### ST-166 — IOC order during OPENING_AUCTION phase: rejected

**ACs:** Feature 016 AC-MP-03
**Topology:** A
**Test method:** `should_rejectIocOrder_when_instrumentInOpeningAuctionPhase`

**Setup:** Instrument `AAPL`; phase=OPENING_AUCTION (admin hook).

**Steps:**
- Send: `NewOrderSingle` — TimeInForce=3 (IOC), Side=Buy, Price=100.00, Qty=100
- Assert: ExecType=8 (Rejected), OrdRejReason=2 (BrokerExchangeOption — phase restriction)

**Teardown:** None.

---

### `MinQtyOrderSystemTest` (gap additions)

---

#### ST-167 — IOC + MinQty: no resting order meets MinQty; entire IOC cancelled with zero fills

**ACs:** AC-MQ-14
**Topology:** A
**Test method:** `should_cancelIocWithZeroFills_when_noRestingOrderMeetsMinQty`

**Setup:** Instrument `AAPL`; `CLIENT1` resting sell 50 @ 100.00 (qty < MinQty threshold).

**Steps:**
- Send: `NewOrderSingle` — Side=Buy, TimeInForce=3 (IOC), Price=100.00, Qty=200, MinQty=100
- Assert: ExecType=4 (Cancelled), CumQty=0 — no fills (no resting order meets MinQty=100)

**Teardown:** Cancel CLIENT1's resting sell.

---

## Deferred ACs

The following ACs are INTERNAL_STATE only or require infrastructure not present in Phase 1 system tests. They are deferred to integration tests, unit tests, or a future test tier.

| Feature | AC IDs | Classification | Reason |
|---------|--------|----------------|--------|
| 001 — CLOB Matching Engine | AC-CLOB-01 through AC-CLOB-11, AC-CLOB-15, AC-CLOB-17 through AC-CLOB-30 | INTERNAL_STATE | Matching layer internals (price-time priority, pool sizing, collar) — unit and property-based tests |
| 001 — CLOB Matching Engine | AC-CLOB-12, AC-CLOB-13, AC-CLOB-14 | **Reclassified WIRE_OBSERVABLE** — see ST-133, ST-134/136, ST-135 | SMP ExecType=4 cancel ERs are FIX-wire-observable; previously wrongly classified INTERNAL_STATE |
| 002 — Order Lifecycle | AC-OL-09, AC-OL-10, AC-OL-12–14, AC-OL-16–19 | INTERNAL_STATE | OrderContextStore persistence, SBE encoding, stop-list internals |
| 003 — IOC/FOK | AC-IOC-07–10, AC-FOK-07–11, AC-FOK-14–15 | INTERNAL_STATE | SBE-level dry-run, matching-layer FOK validation path |
| 004 — Pre-Trade | AC-PT-06–10, AC-PT-15–25, AC-PT-27–28, AC-PT-34–41, AC-PT-45–48, AC-PT-52–53, AC-PT-55–57a, AC-PT-59–80, AC-PT-81–134 | INTERNAL_STATE (Unit) | Most pre-trade rules verified in unit tests without full system context |
| 005 — FIX Session | AC-FS-01–09, AC-FS-11, AC-FS-16, AC-FS-18–20 | INTERNAL_STATE | Heartbeat timing, seq-num reset policy, QFJ session state |
| 006 — Market Data | AC-MD-05, AC-MD-07–21, AC-MD-26–57 | INTERNAL_STATE | Relay topology, HA failover, high-depth configurations |
| 007 — Stop Order | AC-ST-01–04, AC-ST-06–23 | INTERNAL_STATE / Unit | Matching-layer stop list, trigger price logic |
| 008 — Cancel-on-Disconnect | AC-COD-03–10 | INTERNAL_STATE | CoD gating, PendingCancelAll, logon delay |
| 009 — Persistence | AC-P-01 through AC-P-21 | INTERNAL_STATE | Chronicle Queue, watermark files, snapshots |
| 010 — Observability | AC-OB-01 through AC-OB-09 | INTERNAL_STATE | Off-heap counters, MetricsReporter, Prometheus endpoint |
| 011 — RFQ Engine | AC-RFQ-01 through AC-RFQ-69 | INTERNAL_STATE | RFQ engine not wired in Phase 1 system test context — deferred per system-tests.md Gaps |
| 012 — Matching HA | All | INTERNAL_STATE | Process crash/restart, etcd lease — not testable in single-JVM system test |
| 013 — Market Data HA | All | INTERNAL_STATE | Standby tailing, planned handoff — not testable in single-JVM |
| 014 — Session HA | All | INTERNAL_STATE | Session failover, standby seq-num recovery |
| 015 — Audit HA | All | INTERNAL_STATE | EventLog tailer, watermark durability |
| 016 — Market Phases | AC-MP-05, AC-MP-08–14, AC-MP-15–22, AC-MP-24, AC-MP-25–32, AC-MP-34–42 | INTERNAL_STATE / Integration | Auction uncross algorithm, circuit breaker, scheduled transitions |
| 017 — Drop Copy | AC-DC-07, AC-DC-08, AC-DC-10–16 | INTERNAL_STATE or requires port C wiring | Firm association, reconnect gap-fill detail, port C not in default topology-a YAML |
| 018 — Pre-Trade Risk | AC-018-07 through AC-018-35 | INTERNAL_STATE | PositionStore persistence, JDBC config reload, firm-level aggregation |
| 020 — Kill Switch | AC-KS-03–07, AC-KS-09, AC-KS-11–26 | INTERNAL_STATE / requires admin path | KillSwitchRegistry, blocking mechanism, firm/account-scoped kill switch |
| 021 — Operator Admin API | All | INTERNAL_STATE | REST/FIX admin messages, not wired in Phase 1 test context |
| 022 — Trade Bust/Correction | AC-TB-03–10, AC-TB-13–28 | INTERNAL_STATE | Order state restoration, audit trail, drop copy notification, admin API |
| 023 — Iceberg | AC-ICE-02–05, AC-ICE-12–22, AC-ICE-24, AC-ICE-26–27 | INTERNAL_STATE | SBE refill encoding, matching-layer clip management |
| 024 — Min Qty | AC-MQ-01, AC-MQ-04–10, AC-MQ-15–20, AC-MQ-22–24 | INTERNAL_STATE | Matching-layer skip logic, queue position preservation |
| 025 — Peg Orders | AC-PEG-03–11, AC-PEG-14–16, AC-PEG-25–36, AC-PEG-39, AC-PEG-44–50, AC-PEG-52 | INTERNAL_STATE | Cascade reprice, dormancy states, GTD expiry, SBE fields |
| 026 — Incremental MD | AC-IMD-09–15, AC-IMD-16–19, AC-IMD-23–28, AC-IMD-29–34 | INTERNAL_STATE | Coalescing, relay DELTA frames, HA failover, auction uncross deltas |
| 027 — Rate Limiting | AC-RL-06–14, AC-RL-19–28, AC-RL-30 | INTERNAL_STATE (Unit) | Token weight arithmetic, firm bucket concurrency, OTR monitoring |
| 028 — Order Audit Trail | All | INTERNAL_STATE | DB rows, timestamps, two-timestamp pairs, compliance mode |
| 029 — EOD Processing | AC-EOD-02, AC-EOD-03, AC-EOD-06–10, AC-EOD-13–25 | INTERNAL_STATE / Integration | Sequencer log position, EOD processor internals, Settlement computation accuracy |

---

## Additional Scenarios (Implementation-Driven)

Scenarios ST-200 through ST-219 were identified during implementation review. They cover edge cases, error paths, and common exchange scenarios that the original catalog and gap analysis missed. All scenarios are testable with the existing Topology A setup (no admin API, no special config beyond standard instrument/session configuration).

---

### `OrderCancelReplaceSystemTest` (additional scenarios)

---

#### ST-200 — Cancel/replace of partially filled order: CumQty preserved, LeavesQty adjusted

**ACs:** AC-OL-08 (cancel/replace), AC-OL-02 (partial fill state)
**Topology:** A
**Test method:** `cancelReplacePartiallyFilledOrderPreservesCumQty()`

**Setup:** Two sessions `CLIENT1` (resting), `CLIENT2` (aggressor), instrument `AAPL`.

**Steps:**
- Send (CLIENT1): buy limit 200 @ 100.00; Assert: ExecType=New
- Send (CLIENT2): sell limit 50 @ 100.00 (partial fill on CLIENT1's order)
- Assert (CLIENT1): ExecType=F, OrdStatus=1 (PartiallyFilled), CumQty=50, LeavesQty=150
- Send (CLIENT1): `OrderCancelReplaceRequest` — new Price=99.00, OrderQty=200
- Assert (CLIENT1): ExecType=5 (Replace), OrdStatus=1 (PartiallyFilled), CumQty=50, LeavesQty=150, Price=99.00

**Teardown:** Cancel replaced order.

**Notes:** Verifies that cancel/replace on a partially filled order preserves CumQty from prior fills and recalculates LeavesQty correctly. OrdStatus remains PartiallyFilled (1), not New (0).

---

#### ST-201 — Cancel/replace reducing OrderQty below CumQty rejected

**ACs:** AC-OL-08, FIX 4.4 immutable quantity floor
**Topology:** A
**Test method:** `cancelReplaceQtyBelowCumQtyRejected()`

**Setup:** Two sessions `CLIENT1` (resting), `CLIENT2` (aggressor), instrument `AAPL`.

**Steps:**
- Send (CLIENT1): buy limit 200 @ 100.00; Assert: ExecType=New
- Send (CLIENT2): sell limit 150 @ 100.00 (partial fill, CumQty=150)
- Assert (CLIENT1): ExecType=F, CumQty=150, LeavesQty=50
- Send (CLIENT1): `OrderCancelReplaceRequest` — OrderQty=100 (less than CumQty=150)
- Assert (CLIENT1): `OrderCancelReject` (35=9) received — cannot reduce qty below already-filled amount

**Teardown:** None.

**Notes:** FIX 4.4 requires that amended OrderQty >= CumQty. Reducing below already-filled quantity is nonsensical and must be rejected.

---

#### ST-202 — Cancel/replace changing OrdType rejected

**ACs:** FIX 4.4 immutable field
**Topology:** A
**Test method:** `cancelReplaceChangingOrdTypeRejected()`

**Setup:** Single session `CLIENT1`, instrument `AAPL`.

**Steps:**
- Send: `NewOrderSingle` — OrdType=Limit, Price=99.00, OrderQty=100, Side=Buy; Assert: ExecType=New
- Send: `OrderCancelReplaceRequest` — OrdType=Market (changed from Limit)
- Assert: `OrderCancelReject` (35=9) received — OrdType is immutable on cancel/replace

**Teardown:** Cancel resting order.

**Notes:** OrdType, like Side and Symbol, is an immutable field on OrderCancelReplaceRequest per FIX 4.4.

---

### `PartialMatchSystemTest` (additional scenarios)

---

#### ST-203 — Multiple partial fills: AvgPx is weighted average across fill prices

**ACs:** AC-OL-02, AC-OL-03
**Topology:** A
**Test method:** `multiplePartialFillsAvgPxWeightedCorrectly()`

**Setup:** Three sessions: `CLIENT1` (resting buyer), `CLIENT2` (seller at level 1), `CLIENT3` (seller at level 2). Instrument `AAPL`.

**Steps:**
- Send (CLIENT1): buy limit 200 @ 100.10; Assert: ExecType=New
- Send (CLIENT2): sell limit 100 @ 100.00 (fills 100 at 100.00)
- Assert (CLIENT1): ExecType=F, LastPx=100.00, LastQty=100, CumQty=100, AvgPx=100.00
- Send (CLIENT3): sell limit 100 @ 100.05 (fills remaining 100 at 100.05)
- Assert (CLIENT1): ExecType=F, LastPx=100.05, LastQty=100, CumQty=200, AvgPx=100.025 (weighted: (100*100.00 + 100*100.05) / 200)

**Teardown:** None.

**Notes:** AvgPx is computed from cumNotional/cumQty per api-contracts. This test verifies the weighted average calculation is correct when fills occur at different price levels.

---

#### ST-204 — Partial fill followed by another aggressor: second partial fill fields correct

**ACs:** AC-OL-02
**Topology:** A
**Test method:** `secondPartialFillFieldsCorrect()`

**Setup:** Three sessions: `CLIENT1` (resting), `CLIENT2` (first aggressor), `CLIENT3` (second aggressor). Instrument `AAPL`.

**Steps:**
- Send (CLIENT1): buy limit 300 @ 100.00; Assert: ExecType=New
- Send (CLIENT2): sell limit 100 @ 100.00; Assert (CLIENT1): ExecType=F, CumQty=100, LeavesQty=200, OrdStatus=1
- Send (CLIENT3): sell limit 100 @ 100.00; Assert (CLIENT1): ExecType=F, CumQty=200, LeavesQty=100, OrdStatus=1
- Assert: Both fill ERs on CLIENT1 have ExecType=F (not C or D), and OrdStatus transitions correctly: 1 (PartiallyFilled) on both since LeavesQty > 0

**Teardown:** Cancel CLIENT1's remaining order.

**Notes:** Verifies cumulative field arithmetic is correct across multiple partial fills from different aggressors. CumQty must increment, LeavesQty must decrement, OrdStatus stays PartiallyFilled until fully consumed.

---

### `FullMatchSystemTest` (additional scenarios)

---

#### ST-205 — Aggressor at better price fills at resting order's price (price improvement)

**ACs:** AC-OL-03 (fill price = resting order's price)
**Topology:** A
**Test method:** `aggressorAtBetterPriceFillsAtRestingPrice()`

**Setup:** Two sessions `CLIENT1` (resting seller), `CLIENT2` (aggressor buyer). Instrument `AAPL`.

**Steps:**
- Send (CLIENT1): sell limit 100 @ 100.00 (resting ask)
- Assert (CLIENT1): ExecType=New
- Send (CLIENT2): buy limit 100 @ 100.50 (willing to pay more)
- Assert (CLIENT1): ExecType=F, LastPx=100.00 (filled at resting price, not aggressor's limit)
- Assert (CLIENT2): ExecType=F, LastPx=100.00 (price improvement: paid 100.00, not 100.50), AvgPx=100.00

**Teardown:** None.

**Notes:** CLOB rule: trade price = resting order's price. The aggressor receives price improvement. Existing ST-009 tests same-price; this test verifies different-price crossing.

---

### `PreTradeCheckSystemTest` (additional scenarios)

---

#### ST-206 — OrderQty of zero rejected

**ACs:** Pre-trade qty validation (implicit)
**Topology:** A
**Test method:** `zeroQuantityOrderRejected()`

**Setup:** Single session `CLIENT1`, instrument `AAPL`.

**Steps:**
- Send: `NewOrderSingle` — Side=Buy, OrdType=Limit, Price=100.00, OrderQty=0
- Assert: `ExecutionReport` ExecType=8 (Rejected) or session-level `Reject` (35=3) — zero quantity is invalid

**Teardown:** None.

**Notes:** Zero quantity is universally invalid for any order type. Either pre-trade checks or FIX session validation should reject it.

---

#### ST-207 — Limit order with Price=0 rejected

**ACs:** Pre-trade price validation (implicit, lowest-price check)
**Topology:** A
**Test method:** `zeroLimitPriceRejected()`

**Setup:** Single session `CLIENT1`, instrument `AAPL`.

**Steps:**
- Send: `NewOrderSingle` — Side=Buy, OrdType=Limit, Price=0, OrderQty=100
- Assert: `ExecutionReport` ExecType=8 (Rejected), OrdRejReason=3 or session-level reject

**Teardown:** None.

**Notes:** A limit order with Price=0 is economically nonsensical. Should be caught by lowest-price validation or explicit zero-price guard.

---

#### ST-208 — Quantity above max-qty rejected

**ACs:** AC-PT-12
**Topology:** A
**Test method:** `orderQtyAboveMaxQtyRejected()`

**Setup:** Single session `CLIENT1`, instrument `AAPL` with `max-qty=1000`.

**Steps:**
- Send: `NewOrderSingle` — OrderQty=1001, Side=Buy, OrdType=Limit, Price=100.00
- Assert: `ExecutionReport` ExecType=8, OrdRejReason=3

**Teardown:** None.

**Notes:** Complements ST-054 (min-qty) by testing the upper bound. AC-PT-12 specifies Qty above max-qty is rejected with OrdRejReason=3.

---

#### ST-209 — Price below lowest-price rejected

**ACs:** AC-PT-04
**Topology:** A
**Test method:** `priceBelowMinPriceRejected()`

**Setup:** Single session `CLIENT1`, instrument `AAPL` with `lowest-price: "1.00"`.

**Steps:**
- Send: `NewOrderSingle` — Price=0.50, Side=Buy, OrdType=Limit, OrderQty=100
- Assert: `ExecutionReport` ExecType=8, OrdRejReason=3

**Teardown:** None.

**Notes:** Complements ST-047 (highest-price) by testing the lower bound. AC-PT-04 specifies Price below lowest-price is rejected with OrdRejReason=3.

---

### `MarketDataDepthSystemTest` (additional scenarios)

---

#### ST-210 — Market data snapshot with orders on both bid and ask sides

**ACs:** AC-MD-02, AC-MD-04
**Topology:** A
**Test method:** `snapshotShowsBothBidAndAskSides()`

**Setup:** Two sessions `CLIENT1` (buyer) and `CLIENT2` (seller), `MarketDataTestClient`, instrument `AAPL`.

**Steps:**
- Subscribe to `AAPL` market data; await initial snapshot
- Send (CLIENT1): buy limit 100 @ 99.00 (bid)
- Send (CLIENT2): sell limit 100 @ 101.00 (ask)
- Assert (MarketDataTestClient): `MarketDataSnapshotFullRefresh` containing both bid entry (MDEntryType=0, MDEntryPx=99.00, MDEntrySize=100) and ask entry (MDEntryType=1, MDEntryPx=101.00, MDEntrySize=100) in the same snapshot

**Teardown:** Unsubscribe, cancel both orders.

**Notes:** ST-017 places both sides from the same session. This test uses separate sessions and explicitly verifies a two-sided book from the subscriber's perspective with different session origins.

---

#### ST-211 — Market data snapshot after partial fill shows reduced qty at level

**ACs:** AC-MD-02 (partial fill book update)
**Topology:** A
**Test method:** `snapshotShowsReducedQtyAfterPartialFill()`

**Setup:** `CLIENT1` (resting seller 200), `CLIENT2` (partial buyer 50), `MarketDataTestClient`, instrument `AAPL`.

**Steps:**
- Subscribe to `AAPL`; await initial snapshot
- Send (CLIENT1): sell limit 200 @ 101.00; Assert snapshot: ask @ 101.00, MDEntrySize=200
- Send (CLIENT2): buy limit 50 @ 101.00 (partial fill consumes 50 from the ask)
- Assert (MarketDataTestClient): `MarketDataSnapshotFullRefresh` with ask @ 101.00, MDEntrySize=150 (200 - 50 = 150 remaining)

**Teardown:** Unsubscribe, cancel CLIENT1's remaining order.

**Notes:** Complements ST-019 (fill removes level entirely) by verifying partial consumption updates the quantity without removing the level.

---

#### ST-212 — Cancel removes correct level from multi-level book

**ACs:** AC-MD-02 (cancel-triggered book update)
**Topology:** A
**Test method:** `cancelRemovesCorrectLevelFromMultiLevelBook()`

**Setup:** `CLIENT1`, `MarketDataTestClient`, instrument `AAPL`.

**Steps:**
- Subscribe to `AAPL`; await initial snapshot
- Send (CLIENT1): sell 100 @ 101.00; sell 100 @ 102.00; sell 100 @ 103.00
- Assert snapshot: 3 ask levels (101.00, 102.00, 103.00)
- Cancel the middle order (@ 102.00)
- Assert (MarketDataTestClient): Snapshot with 2 ask levels (101.00 and 103.00); 102.00 level absent

**Teardown:** Unsubscribe, cancel remaining orders.

**Notes:** Verifies that cancelling an order at a specific level removes only that level, leaving adjacent levels intact.

---

### `MultiSessionSystemTest` (additional scenarios)

---

#### ST-213 — Two aggressors fill against same resting order sequentially

**ACs:** AC-OL-02, AC-OL-03 (concurrent aggressor interaction)
**Topology:** A
**Test method:** `twoAggressorsSequentiallyFillSameRestingOrder()`

**Setup:** Three sessions: `CLIENT1` (resting), `CLIENT2` (first aggressor), `CLIENT3` (second aggressor). Instrument `AAPL`.

**Steps:**
- Send (CLIENT1): buy limit 200 @ 100.00; Assert: ExecType=New
- Send (CLIENT2): sell limit 100 @ 100.00 (fills 100 from CLIENT1)
- Assert (CLIENT1): ExecType=F, CumQty=100, LeavesQty=100, OrdStatus=1
- Assert (CLIENT2): ExecType=F, CumQty=100, OrdStatus=2
- Send (CLIENT3): sell limit 100 @ 100.00 (fills remaining 100 from CLIENT1)
- Assert (CLIENT1): ExecType=F, CumQty=200, LeavesQty=0, OrdStatus=2 (Filled)
- Assert (CLIENT3): ExecType=F, CumQty=100, OrdStatus=2

**Teardown:** None.

**Notes:** Verifies that a resting order can be filled by multiple different aggressors from different sessions with correct cumulative field tracking.

---

### `NewOrderSystemTest` (additional scenarios)

---

#### ST-214 — New limit sell order acknowledged with correct fields

**ACs:** AC-OL-01
**Topology:** A
**Test method:** `newLimitSellOrderAcknowledged()`

**Setup:** Single session `CLIENT1`, instrument `AAPL`, empty book.

**Steps:**
- Send: `NewOrderSingle` — ClOrdID=ORD1, Symbol=AAPL, Side=Sell, OrdType=Limit, Price=101.00, OrderQty=100, TimeInForce=Day
- Assert: `ExecutionReport` received with ExecType=0 (New), OrdStatus=0 (New), LeavesQty=100, CumQty=0, OrderQty=100, Side=2 (Sell), Price=101.00
- Assert: `OrderID` field (tag 37) is populated

**Teardown:** Cancel resting order.

**Notes:** ST-001 covers buy side only. This verifies the sell-side acknowledgement echoes correct fields including Side.

---

#### ST-215 — Limit order with missing Price field rejected

**ACs:** FIX 4.4 required field validation
**Topology:** A
**Test method:** `limitOrderMissingPriceRejected()`

**Setup:** Single session `CLIENT1`, instrument `AAPL`.

**Steps:**
- Send: `NewOrderSingle` — Side=Buy, OrdType=Limit, OrderQty=100, Symbol=AAPL (Price tag 44 omitted)
- Assert: `ExecutionReport` ExecType=8 (Rejected) or session-level `Reject` (35=3) — Price is required for limit orders

**Teardown:** None.

**Notes:** Price (tag 44) is conditionally required when OrdType=Limit. Missing it should be caught by FIX validation or pre-trade checks.

---

### `SessionLogonLogoutSystemTest` (additional scenarios)

---

#### ST-216 — ClOrdID with maximum length accepted

**ACs:** AC-PT-42 (ClOrdID handling)
**Topology:** A
**Test method:** `longClOrdIdAccepted()`

**Setup:** Single session `CLIENT1`, instrument `AAPL`.

**Steps:**
- Send: `NewOrderSingle` — ClOrdID = 20-character alphanumeric string (e.g., "ABCDEFGHIJ1234567890"), Side=Buy, OrdType=Limit, Price=99.00, OrderQty=100
- Assert: `ExecutionReport` ExecType=New, ClOrdID echoed back exactly as sent

**Teardown:** Cancel order.

**Notes:** Verifies that the system handles ClOrdID values at the upper end of typical length without truncation or corruption. The echoed ClOrdID must match exactly.

---

#### ST-217 — ClOrdID with special characters accepted

**ACs:** AC-PT-42 (ClOrdID handling)
**Topology:** A
**Test method:** `specialCharacterClOrdIdAccepted()`

**Setup:** Single session `CLIENT1`, instrument `AAPL`.

**Steps:**
- Send: `NewOrderSingle` — ClOrdID = "ORD-2026/04.05_A" (contains hyphens, slashes, dots, underscores), Side=Buy, OrdType=Limit, Price=99.00, OrderQty=100
- Assert: `ExecutionReport` ExecType=New, ClOrdID echoed back exactly as "ORD-2026/04.05_A"

**Teardown:** Cancel order.

**Notes:** FIX allows printable ASCII in ClOrdID. Special characters should not cause parsing issues or corruption in the session layer or OrderContextStore.

---

### `CancelOnDisconnectSystemTest` (additional scenarios)

---

#### ST-218 — Cancel-on-disconnect does not cancel other sessions' orders

**ACs:** AC-COD-01 (session-scoped CoD)
**Topology:** A
**Test method:** `cancelOnDisconnectDoesNotAffectOtherSessions()`

**Setup:** Two sessions: `CLIENT1` (will disconnect) and `CLIENT2` (observer with resting order), `MarketDataTestClient`, instrument `AAPL`.

**Steps:**
- Send (CLIENT1): buy limit 100 @ 99.00; Assert: ExecType=New
- Send (CLIENT2): sell limit 100 @ 101.00; Assert: ExecType=New
- Assert (MarketDataTestClient): Snapshot shows bid @ 99.00 and ask @ 101.00
- Call `fixTestClient.simulateDisconnect()` on CLIENT1
- Assert (MarketDataTestClient): After CoD processing, bid @ 99.00 absent (CLIENT1's order cancelled)
- Assert (MarketDataTestClient): Ask @ 101.00 still present (CLIENT2's order NOT cancelled)
- Assert (CLIENT2): No ExecType=4 (Cancelled) received — CLIENT2's order survives

**Teardown:** Cancel CLIENT2's order.

**Notes:** Critical isolation test. Cancel-on-disconnect must only cancel orders belonging to the disconnected session, not other sessions' orders on the same instrument.

---

### `IcebergOrderSystemTest` (additional scenarios)

---

#### ST-219 — Iceberg order cancel: entire remaining quantity cancelled including hidden reserve

**ACs:** AC-ICE-06 (iceberg lifecycle)
**Topology:** A
**Test method:** `icebergCancelCancelsEntireRemainingQuantity()`

**Setup:** `CLIENT1` (iceberg sell 500/100 display @ 101.00), `CLIENT2` (buyer 100), instrument `AAPL`.

**Steps:**
- Send (CLIENT1): iceberg sell 500, display=100 @ 101.00; Assert: ExecType=New
- Send (CLIENT2): buy 100 @ 101.00 (consume one clip)
- Assert (CLIENT1): ExecType=F, CumQty=100, LeavesQty=400
- Send (CLIENT1): `OrderCancelRequest` for the iceberg order
- Assert (CLIENT1): ExecType=4 (Cancelled), CumQty=100, LeavesQty=0 — entire remaining quantity (400 including hidden reserve) is cancelled
- Assert (MarketDataTestClient): Ask @ 101.00 absent from book (no displayed or hidden qty remains)

**Teardown:** None.

**Notes:** Verifies that cancelling a partially filled iceberg cancels both the displayed clip and the hidden reserve. LeavesQty on the cancel ER must be 0, not just the displayed portion.