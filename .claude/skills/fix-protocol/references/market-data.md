# FIX Protocol — Market Data Messages

Market data messages were introduced in FIX 4.2. FIX 4.4 added instrument component consolidation. FIX 5.0 added incremental updates to snapshots and additional entry types.

---

## MarketDataRequest (35=V)

Subscribes or unsubscribes from market data for one or more instruments.

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 262 | MDReqID | String | Y | Client-assigned unique request identifier |
| 263 | SubscriptionRequestType | Char | Y | `0`=Snapshot, `1`=SnapshotAndUpdates, `2`=Unsubscribe |
| 264 | MarketDepth | Int | Y | `0`=FullBook, `1`=TopOfBook, N=N levels |
| 265 | MDUpdateType | Int | C | `0`=FullRefresh, `1`=IncrementalRefresh; required for SubscriptionRequestType=1 |
| 266 | AggregatedBook | Boolean | N | `Y`=aggregate by price level |
| 267 | NoMDEntryTypes | NumInGroup | Y | Entry types being requested |
| 269 | MDEntryType | Char | Y | Within NoMDEntryTypes group; see enumeration |
| 146 | NoRelatedSym | NumInGroup | Y | Instruments being subscribed |
| 55 | Symbol | String | C | Within NoRelatedSym group |
| 48 | SecurityID | String | N | |
| 22 | SecurityIDSource | String | N | |

### MDEntryType (tag 269) Values

| Value | Name | Description |
|-------|------|-------------|
| 0 | Bid | Best bid price/size |
| 1 | Offer | Best offer/ask price/size |
| 2 | Trade | Last trade price/size |
| 3 | IndexValue | Index value |
| 4 | OpeningPrice | |
| 5 | ClosingPrice | |
| 6 | SettlementPrice | |
| 7 | TradingSessionHighPrice | |
| 8 | TradingSessionLowPrice | |
| 9 | TradingSessionVWAPPrice | |
| A | Imbalance | |
| B | TradeVolume | |
| C | OpenInterest | |
| D | CompositeUnderlyingPrice | FIX 4.4+ |
| E | SimulatedSellPrice | FIX 4.4+ |
| F | SimulatedBuyPrice | FIX 4.4+ |
| G | MarginRate | FIX 4.4+ |
| H | MidPrice | FIX 4.4+ |
| J | EmptyBook | FIX 4.4+ — signals the book is empty |
| K | SettleHighPrice | FIX 5.0+ |
| L | SettleLowPrice | FIX 5.0+ |
| M | PriorSettlePrice | FIX 5.0+ |
| N | SessionHighBid | FIX 5.0+ |
| O | SessionLowOffer | FIX 5.0+ |
| P | EarlyPrices | FIX 5.0+ |
| Q | AuctionClearingPrice | FIX 5.0+ |
| R | SwapValueFactor | FIX 5.0 SP1+ |
| S | DailyValueAdjustmentForLongPositions | FIX 5.0 SP1+ |
| T | CumulativeValueAdjustmentForLongPositions | FIX 5.0 SP1+ |
| U | DailyValueAdjustmentForShortPositions | FIX 5.0 SP1+ |
| V | CumulativeValueAdjustmentForShortPositions | FIX 5.0 SP1+ |
| W | FixingPrice | FIX 5.0 SP1+ |
| X | CashRate | FIX 5.0 SP2+ |
| Y | OfferSize | FIX 5.0 SP2+ |

---

## MarketDataSnapshotFullRefresh (35=W)

Sends a complete snapshot of the current market data for one instrument.

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 262 | MDReqID | String | N | Present if response to a request |
| 55 | Symbol | String | C | |
| 48 | SecurityID | String | N | |
| 22 | SecurityIDSource | String | N | |
| 83 | RptSeq | Int | N | Sequence number for this instrument's updates |
| 268 | NoMDEntries | NumInGroup | Y | Number of market data entries |
| 269 | MDEntryType | Char | Y | Per entry |
| 270 | MDEntryPx | Price | C | Price at this level |
| 271 | MDEntrySize | Qty | N | Size/quantity at this level |
| 272 | MDEntryDate | UTCDateOnly | N | |
| 273 | MDEntryTime | UTCTimeOnly | N | |
| 274 | TickDirection | Char | N | `0`=Plus, `1`=ZeroPlus, `2`=Minus, `3`=ZeroMinus |
| 275 | MDMkt | Exchange | N | Market/venue for this entry |
| 276 | QuoteCondition | MultipleCharValue | N | Quote condition flags |
| 277 | TradeCondition | MultipleCharValue | N | Trade condition flags |
| 278 | MDEntryID | String | N | Unique identifier for this entry (for incremental updates) |
| 282 | MDEntryOriginator | String | N | |
| 283 | LocationID | String | N | |
| 284 | DeskID | String | N | |
| 286 | OpenCloseSettlFlag | MultipleCharValue | N | |
| 290 | MDEntryRefID | String | N | References another MDEntryID |

---

## MarketDataIncrementalRefresh (35=X)

Sends incremental updates to a previously sent snapshot. Preferred for high-frequency updates.

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 262 | MDReqID | String | N | |
| 268 | NoMDEntries | NumInGroup | Y | |
| 279 | MDUpdateAction | Char | Y | Per entry: `0`=New, `1`=Change, `2`=Delete |
| 278 | MDEntryID | String | C | Required for Change and Delete |
| 55 | Symbol | String | C | |
| 48 | SecurityID | String | N | |
| 83 | RptSeq | Int | N | |
| 269 | MDEntryType | Char | Y | Per entry |
| 270 | MDEntryPx | Price | C | |
| 271 | MDEntrySize | Qty | N | |
| 272 | MDEntryDate | UTCDateOnly | N | |
| 273 | MDEntryTime | UTCTimeOnly | N | |
| 274 | TickDirection | Char | N | |
| 276 | QuoteCondition | MultipleCharValue | N | |
| 277 | TradeCondition | MultipleCharValue | N | |
| 290 | MDEntryRefID | String | N | |

---

## MarketDataRequestReject (35=Y)

Rejects a `MarketDataRequest`.

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 262 | MDReqID | String | Y | Echo from the request |
| 281 | MDReqRejReason | Char | N | See enumeration below |
| 58 | Text | String | N | |

### MDReqRejReason (tag 281) Values

| Value | Name |
|-------|------|
| 0 | UnknownSymbol |
| 1 | DuplicateMDReqID |
| 2 | InsufficientBandwidth |
| 3 | InsufficientPermissions |
| 4 | UnsupportedSubscriptionRequestType |
| 5 | UnsupportedMarketDepth |
| 6 | UnsupportedMDUpdateType |
| 7 | UnsupportedAggregatedBook |
| 8 | UnsupportedMDEntryType |
| 9 | UnsupportedTradingSessionID |
| A | UnsupportedScope |
| B | UnsupportedOpenCloseSettlFlag |
| C | UnsupportedMDImplicitDelete |

---

## SecurityDefinitionRequest (35=c) / SecurityDefinition (35=d)

Used to request and receive instrument reference data (contract specifications, multipliers, settlement details).

**SecurityDefinitionRequest key fields:** `320` (SecurityReqID), `321` (SecurityRequestType), `55` (Symbol), `48` (SecurityID).

**SecurityDefinition key fields:** `320` (SecurityReqID), `322` (SecurityResponseID), `323` (SecurityResponseType), instrument fields, `200` (MaturityMonthYear), `202` (StrikePrice), `206` (PutOrCall), `231` (ContractMultiplier).

---

## SecurityStatusRequest (35=e) / SecurityStatus (35=f)

Requests and receives the current trading status of an instrument.

**SecurityStatus key fields:**
| Tag | Field | Notes |
|-----|-------|-------|
| 324 | SecurityStatusReqID | |
| 55 | Symbol | |
| 326 | SecurityTradingStatus | Trading state of the instrument |
| 291 | FinancialStatus | `1`=Bankrupt, `2`=PendingDelisting, `3`=Restricted |
| 292 | CorporateAction | Corporate action flags |
| 327 | HaltReasonChar | Reason for halt |

### SecurityTradingStatus (tag 326) Values

| Value | Name |
|-------|------|
| 1 | OpeningDelay |
| 2 | TradingHalt |
| 3 | Resume |
| 4 | IsFastMarket (No Longer Used) |
| 5 | UnknownOrInvalid |
| 6 | PreOpen |
| 7 | RandomOpeningClose |
| 8 | DueToRelatedSecurity |
| 9 | InReserve |
| 10 | NewsInfluenced |
| 11 | OrderImbalance |
| 12 | LullinBuying |
| 13 | NoneSellers |
| 14 | OpeningRotation |
| 15 | FireDrill |
| 16 | PreCross |
| 17 | Cross |
| 18 | PostClose |
| 19 | NoMarket |
| 20 | UnknownOrInvalid |
| 21 | ReadyToTrade |
| 22 | NotAvailableForTrading |
| 23 | NotTradedOnThisMarket |
| 24 | UnknownOrInvalid |
| 25 | PreClose |

---

## TradingSessionStatusRequest (35=g) / TradingSessionStatus (35=h)

Requests and receives the status of a named trading session (e.g., pre-open, continuous, closing auction).

**TradingSessionStatus key fields:**
| Tag | Field | Notes |
|-----|-------|-------|
| 336 | TradingSessionID | Session name (e.g., "OPEN", "CLOSE") |
| 340 | TradingSessionSubID | Sub-session |
| 341 | TradSesStatus | See enumeration below |
| 342 | TradSesStartTime | UTC time session started |
| 343 | TradSesOpenTime | |
| 344 | TradSesPreCloseTime | |
| 345 | TradSesCloseTime | |
| 346 | TradSesEndTime | |

### TradSesStatus (tag 341) Values

| Value | Name |
|-------|------|
| 0 | Unknown |
| 1 | Halted |
| 2 | Open |
| 3 | Closed |
| 4 | PreOpen |
| 5 | PreClose |
| 6 | RequestRejected |
