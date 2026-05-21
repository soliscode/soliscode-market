# FIX Protocol — Enumeration Reference

All field value enumerations, organized by domain. Version columns indicate in which FIX versions a value is valid. Blank = valid in all versions covered (4.4, 5.0, FIXT 1.1).

---

## MsgType (tag 35)

### Session Messages

| Value | Name | Version |
|-------|------|---------|
| 0 | Heartbeat | all |
| 1 | TestRequest | all |
| 2 | ResendRequest | all |
| 3 | Reject | all |
| 4 | SequenceReset | all |
| 5 | Logout | all |
| A | Logon | all |
| j | BusinessMessageReject | all |

### Order Messages

| Value | Name | Version |
|-------|------|---------|
| D | NewOrderSingle | all |
| E | NewOrderList | all |
| F | OrderCancelRequest | all |
| G | OrderCancelReplaceRequest | all |
| H | OrderStatusRequest | all |
| K | ListCancelRequest | all |
| L | ListExecuteRequest | all |
| M | ListStatusRequest | all |
| N | ListStatus | all |
| 8 | ExecutionReport | all |
| 9 | OrderCancelReject | all |
| AB | NewOrderMultileg | 4.4+ |
| AC | MultilegOrderCancelReplace | 4.4+ |
| AF | OrderMassStatusRequest | 4.4+ |
| AI | QuoteStatusReport | 4.4+ |
| CA | OrderMassActionRequest | 5.0+ |
| CB | OrderMassActionReport | 5.0+ |
| Q | DontKnowTrade | all |
| P | Allocation (legacy) | 4.2/4.3 |
| J | AllocationInstruction | 4.4+ |
| AS | AllocationReport | 4.4+ |
| AT | AllocationReportAck | 4.4+ |
| P | AllocationInstructionAlert | 5.0 SP1+ |

### Market Data Messages

| Value | Name | Version |
|-------|------|---------|
| V | MarketDataRequest | all |
| W | MarketDataSnapshotFullRefresh | all |
| X | MarketDataIncrementalRefresh | all |
| Y | MarketDataRequestReject | all |
| c | SecurityDefinitionRequest | all |
| d | SecurityDefinition | all |
| e | SecurityStatusRequest | all |
| f | SecurityStatus | all |
| g | TradingSessionStatusRequest | all |
| h | TradingSessionStatus | all |
| BE | UserRequest | 4.4+ |
| BF | UserResponse | 4.4+ |

### RFQ / Quote Messages

| Value | Name | Version |
|-------|------|---------|
| R | QuoteRequest | all |
| S | Quote | all |
| Z | QuoteCancel | 4.3+ |
| a | QuoteStatusRequest | 4.4+ |
| AG | QuoteRequestReject | 4.4+ |
| AH | RFQRequest | 4.4+ |
| AJ | QuoteResponse | 4.4+ |
| b | MassQuoteAcknowledgement | 4.4+ |
| i | MassQuote | 4.4+ |

> **Note:** `MassQuoteAcknowledgement (35=b)` is used exclusively to acknowledge `MassQuote (35=i)` messages. For individual quote acknowledgement in the RFQ flow, this system uses `QuoteStatusReport (35=AI)` with `QuoteStatus` (tag 297) to convey acceptance, rejection, or expiry.

### Trade Capture Messages

| Value | Name | Version |
|-------|------|---------|
| AD | TradeCaptureReportRequest | 4.4+ |
| AE | TradeCaptureReport | 4.3+ |
| AR | TradeCaptureReportAck | 4.4+ |
| AQ | TradeCaptureReportRequestAck | 5.0+ |

### Confirmation Messages

| Value | Name | Version |
|-------|------|---------|
| AK | Confirmation | 4.4+ |
| AL | PositionMaintenanceRequest | 4.4+ |
| AM | PositionMaintenanceReport | 4.4+ |
| AN | RequestForPositions | 4.4+ |
| AO | RequestForPositionsAck | 4.4+ |
| AP | PositionReport | 4.4+ |
| BH | ConfirmationRequest | 4.4+ |
| BI | ConfirmationAck | 4.4+ |

### Settlement / Collateral

| Value | Name | Version |
|-------|------|---------|
| AV | SettlementInstructions | 4.4+ |
| BG | CollateralRequest | 5.0+ |
| BB | CollateralAssignment | 5.0+ |
| BC | CollateralResponse | 5.0+ |
| BD | CollateralReport | 5.0+ |

---

## OrdStatus (tag 39)

| Value | Name | Description |
|-------|------|-------------|
| 0 | New | Order accepted, no fills |
| 1 | PartiallyFilled | One or more fills, quantity remains |
| 2 | Filled | All quantity filled |
| 3 | DoneForDay | Order active but no more fills expected today |
| 4 | Cancelled | Order cancelled by client or venue |
| 5 | Replaced | Previous order cancelled; new order created |
| 6 | PendingCancel | Cancel request received; awaiting processing |
| 7 | Stopped | Order guaranteed a fill at or better than stated price |
| 8 | Rejected | Order rejected; not entered into book |
| 9 | Suspended | Order saved but not active |
| A | PendingNew | Order received; not yet processed |
| B | Calculated | Order filled at a calculated (non-market) price |
| C | Expired | Order expired per TimeInForce rules |
| D | AcceptedForBidding | Order accepted for a bidding process |
| E | PendingReplace | Replace request received; awaiting processing |

---

## ExecType (tag 150)

| Value | Name | Description |
|-------|------|-------------|
| 0 | New | Order accepted; OrdStatus=New |
| 1 | PartialFill | Fill; remaining quantity |
| 2 | Fill | Complete fill; OrdStatus=Filled |
| 3 | DoneForDay | End of day for a resting order |
| 4 | Cancelled | Order cancelled |
| 5 | Replaced | Order replaced (new ClOrdID) |
| 6 | PendingCancel | Acknowledges cancel request receipt |
| 7 | Stopped | Stopped order |
| 8 | Rejected | Order rejected |
| 9 | Suspended | Order suspended |
| A | PendingNew | Acknowledges new order receipt before processing |
| B | Calculated | Calculated fill price |
| C | Expired | Order expired |
| D | Restated | Order restated (correction without trader action) |
| E | PendingReplace | Acknowledges replace request receipt |
| F | Trade | A trade was executed (TradeCaptureReport) |
| G | TradeCorrect | Correction to a previous trade |
| H | TradeCancel | Cancel of a previous trade |
| I | OrderStatus | Status-only report; no state change |
| W | Triggered | FIX 5.0+: stop order triggered, becomes market/limit |

---

## OrdType (tag 40)

| Value | Name | Description |
|-------|------|-------------|
| 1 | Market | Execute at best available price |
| 2 | Limit | Execute at specified price or better |
| 3 | Stop | Becomes market order when StopPx reached |
| 4 | StopLimit | Becomes limit order when StopPx reached |
| 5 | MarketOnClose | Execute at closing price (FIX 4.2/4.3 legacy) |
| 6 | WithOrWithout | |
| 7 | LimitOrBetter | |
| 8 | LimitWithOrWithout | |
| 9 | OnBasis | |
| A | OnClose | Execute at close |
| B | LimitOnClose | |
| C | ForexMarket | |
| D | PreviouslyQuoted | |
| E | PreviouslyIndicated | |
| F | ForexLimit | |
| G | ForexSwap | |
| H | ForexPreviouslyQuoted | |
| I | Funari | Limit order executed as market at close if unfilled |
| J | MarketIfTouched | Becomes market when price touches trigger |
| K | MarketWithLeftOverAsLimit | |
| L | PreviousFundValuationPoint | |
| M | NextFundValuationPoint | |
| P | Pegged | Price pegged to reference (e.g. midpoint, best bid/ask) |
| Q | CounterOrderSelection | FIX 5.0 SP1 |

---

## TimeInForce (tag 59)

| Value | Name | Description |
|-------|------|-------------|
| 0 | Day | Active until end of trading day |
| 1 | GoodTillCancel | Active until explicitly cancelled |
| 2 | AtTheOpening | Execute at opening or cancel |
| 3 | ImmediateOrCancel | Fill any available quantity; cancel remainder immediately |
| 4 | FillOrKill | Fill entire quantity immediately or cancel entirely |
| 5 | GoodTillCrossing | |
| 6 | GoodTillDate | Active until specified date/time (tag 126 ExpireTime or tag 432 ExpireDate) |
| 7 | AtTheClose | Execute at close or cancel |
| 8 | GoodThroughCrossing | FIX 4.4+ |
| 9 | AtCrossing | FIX 4.4+ |
| A | GoodForTime | FIX 5.0 SP2 |

---

## Side (tag 54)

| Value | Name |
|-------|------|
| 1 | Buy |
| 2 | Sell |
| 3 | BuyMinus |
| 4 | SellPlus |
| 5 | SellShort |
| 6 | SellShortExempt |
| 7 | Undisclosed |
| 8 | Cross |
| 9 | CrossShort |
| A | CrossShortExempt |
| B | AsDefined |
| C | Opposite |
| D | Subscribe |
| E | Redeem |
| F | Lend |
| G | Borrow |

---

## OrdRejReason (tag 103)

| Value | Name |
|-------|------|
| 0 | BrokerCredit |
| 1 | UnknownSymbol |
| 2 | ExchangeClosed |
| 3 | OrderExceedsLimit |
| 4 | TooLateToEnter |
| 5 | UnknownOrder |
| 6 | DuplicateOrder |
| 7 | DuplicateOfVerbally |
| 8 | StaleOrder |
| 9 | TradeAlongRequired |
| 10 | InvalidInvestorID |
| 11 | UnsupportedOrderCharacteristic |
| 12 | SurveillanceOption |
| 13 | IncorrectQuantity |
| 14 | IncorrectAllocatedQuantity |
| 15 | UnknownAccount |
| 16 | PriceExceedsCurrentPriceBand |
| 18 | InvalidPriceIncrement |
| 99 | Other |

---

## CxlRejReason (tag 102)

| Value | Name |
|-------|------|
| 0 | TooLateToCancel |
| 1 | UnknownOrder |
| 2 | BrokerCredit |
| 3 | OrderAlreadyInPendingStatus |
| 4 | UnableToProcessMassCancel |
| 5 | OrigOrdModTime |
| 6 | DuplicateClOrdID |
| 99 | Other |

---

## SessionRejectReason (tag 373)

| Value | Name |
|-------|------|
| 0 | InvalidTagNumber |
| 1 | RequiredTagMissing |
| 2 | TagNotDefinedForThisMessageType |
| 3 | UndefinedTag |
| 4 | TagSpecifiedWithoutAValue |
| 5 | ValueIsIncorrect |
| 6 | IncorrectDataFormatForValue |
| 7 | DecryptionProblem |
| 8 | SignatureProblem |
| 9 | CompIDProblem |
| 10 | SendingTimeAccuracyProblem |
| 11 | InvalidMsgType |
| 12 | XMLValidationError |
| 13 | TagAppearsMoreThanOnce |
| 14 | TagSpecifiedOutOfRequiredOrder |
| 15 | RepeatingGroupFieldsOutOfOrder |
| 16 | IncorrectNumInGroupCountForRepeatingGroup |
| 17 | NonDataValueIncludesFieldDelimiter |
| 18 | InvalidUnsupportedApplicationVersion |
| 99 | Other |

---

## BusinessRejectReason (tag 380)

| Value | Name |
|-------|------|
| 0 | Other |
| 1 | UnknownID |
| 2 | UnknownSecurity |
| 3 | UnsupportedMessageType |
| 4 | ApplicationNotAvailable |
| 5 | ConditionallyRequiredFieldMissing |
| 6 | NotAuthorized |
| 7 | DeliverToFirmNotAvailable |
| 18 | InvalidPriceIncrement |

---

## QuoteStatus (tag 297)

| Value | Name | Direction | Description |
|-------|------|-----------|-------------|
| 0 | Accepted | Exchange→Dealer | Quote accepted |
| 1 | CancelForSymbol | Exchange→Dealer | All dealer quotes cancelled for instrument |
| 2 | CancelledForSecurityType | Exchange→Dealer | All dealer quotes cancelled for security type |
| 3 | CancelledForUnderlying | Exchange→Dealer | All dealer quotes cancelled for underlying |
| 4 | CancelledAll | Exchange→Dealer | All dealer quotes cancelled |
| 5 | Rejected | Exchange→Dealer | Quote rejected |
| 6 | RemovedFromMarket | Exchange→Dealer | Quote removed |
| 7 | Expired | Exchange→Dealer | Quote expired |
| 8 | Query | System→Dealer | Status query; not a state change |
| 9 | QuoteNotFound | Exchange→Dealer | Quote not found |
| 10 | Pending | Exchange→Dealer | Quote received; under evaluation |
| 11 | Pass | Dealer→Exchange/Initiator | Dealer passes (will not quote) |
| 12 | LockedMarketWarning | Exchange→Dealer | Locked market warning |
| 13 | CrossMarketWarning | Exchange→Dealer | Crossed market warning |
| 14 | CanceledDueToLockMarket | Exchange→Dealer | |
| 15 | CanceledDueToCrossMarket | Exchange→Dealer | |
| 16 | Active | Exchange→Dealer | Quote is active |
| 17 | Canceled | Exchange→Dealer | Quote cancelled |
| 18 | UnsolicitedQuoteCancellation | Exchange→Dealer | Venue cancelled the quote |
| 19 | PendingEndTrade | Exchange→Dealer | Pending end trade |
| 20 | TooLateToEnd | Exchange→Dealer | |

---

## QuoteType (tag 537)

| Value | Name | Description |
|-------|------|-------------|
| 0 | Indicative | For informational purposes; not tradeable |
| 1 | Tradeable | Firm, tradeable quote |
| 2 | RestrictedTradeable | Tradeable subject to conditions (consent, size, credit) |
| 3 | Counter | Counter-offer in negotiation |

---

## QuoteRespType (tag 694)

| Value | Name | Description |
|-------|------|-------------|
| 1 | HitLift | Aggressor accepts the quote (Buy hits ask; Sell lifts bid) |
| 2 | Counter | Initiator makes a counter-offer |
| 3 | Expired | Initiator acknowledges quote has expired |
| 4 | Cover | Designate as backup quote; no trade |
| 5 | DoneAway | Initiator dealt away; no trade with this dealer |
| 6 | Pass | Initiator passes without dealing |
| 7 | End | Initiator terminates the RFQ session |

---

## QuoteRequestRejectReason (tag 658)

| Value | Name |
|-------|------|
| 1 | UnknownSymbol |
| 2 | Exchange |
| 3 | QuoteRequestExceedsLimit |
| 4 | TooLateToEnter |
| 5 | InvalidPrice |
| 6 | NotAuthorizedToRequestQuote |
| 7 | NoBidForInstrument |
| 8 | NoOfferForInstrument |
| 9 | OutsidePriceBounds |
| 10 | OrderIsFirmQuantity |
| 11 | OrderHasAlreadyBeenFilled |
| 12 | NoMarketForInstrument |
| 13 | NoInventory |
| 14 | Pass |
| 15 | InsufficientCredit |
| 99 | Other |

---

## MDEntryType (tag 269)

| Value | Name | Description |
|-------|------|-------------|
| 0 | Bid | Best bid price |
| 1 | Offer | Best ask/offer price |
| 2 | Trade | Last trade price |
| 3 | IndexValue | Index level |
| 4 | OpeningPrice | Opening price |
| 5 | ClosingPrice | Closing price |
| 6 | SettlementPrice | Settlement price |
| 7 | TradingSessionHighPrice | Session high |
| 8 | TradingSessionLowPrice | Session low |
| 9 | TradingSessionVWAPPrice | VWAP |
| A | Imbalance | Order imbalance |
| B | TradeVolume | Traded volume |
| C | OpenInterest | Open interest |
| D | CompositeUnderlyingPrice | Composite price for underlying |
| E | SimulatedSellPrice | FIX 4.4+ |
| F | SimulatedBuyPrice | FIX 4.4+ |
| G | MarginRate | FIX 4.4+ |
| H | MidPrice | FIX 4.4+ |
| J | EmptyBook | Book is empty |
| K | SettleHighPrice | FIX 5.0+ |
| L | SettleLowPrice | FIX 5.0+ |
| M | PriorSettlePrice | FIX 5.0+ |
| N | SessionHighBid | FIX 5.0+ |
| O | SessionLowOffer | FIX 5.0+ |
| P | Early | FIX 5.0+ early price |
| Q | SessionHighOfferPrice | FIX 5.0 SP1+ |
| R | SessionLowBidPrice | FIX 5.0 SP1+ |
| S | AuctionClearingPrice | FIX 5.0 SP1+ |
| T | SwapValueFactor | FIX 5.0 SP2 |
| U | DailyValueAdjustmentForLongPositions | FIX 5.0 SP2 |
| V | CumulativeValueAdjustmentForLongPositions | FIX 5.0 SP2 |
| W | DailyValueAdjustmentForShortPositions | FIX 5.0 SP2 |
| X | CumulativeValueAdjustmentForShortPositions | FIX 5.0 SP2 |
| Y | FixingPrice | FIX 5.0 SP2 |
| Z | CashRate | FIX 5.0 SP2 |

---

## SecurityTradingStatus (tag 326)

| Value | Name |
|-------|------|
| 1 | OpeningDelay |
| 2 | TradingHalt |
| 3 | Resume |
| 4 | IsFrozen |
| 5 | OpeningRotation |
| 6 | FastMarket |
| 7 | PreOpen |
| 8 | PreCross |
| 9 | Cross |
| 10 | PostClose |
| 11 | NoCancel |
| 12 | IOCCross |
| 13 | PriceIndication |
| 14 | TradingRangeIndication |
| 15 | MarketImbalanceBuy |
| 16 | MarketImbalanceSell |
| 17 | MarketOnCloseImbalanceBuy |
| 18 | MarketOnCloseImbalanceSell |
| 20 | NoMarketImbalance |
| 21 | NoMarketOnCloseImbalance |
| 22 | ITSPreOpening |
| 23 | NewPriceIndication |
| 24 | TradeDisseminationTime |
| 25 | ReadyToTrade |
| 26 | NotAvailableForTrading |
| 27 | NotTradedOnThisMarket |
| 28 | UnknownOrInvalid |
| 29 | PreClose |
| 101 | BatchedSettlement |
| 201 | Halted |

---

## TradSesStatus (tag 340)

| Value | Name |
|-------|------|
| 0 | Unknown |
| 1 | Halted |
| 2 | Open |
| 3 | Closed |
| 4 | PreOpen |
| 5 | PreClose |
| 6 | RequestRejected |

---

## ExecInst (tag 18) — Multiple Values

| Value | Name | Description |
|-------|------|-------------|
| 1 | StayOnOfferside | |
| 2 | NotHeld | |
| 3 | Work | |
| 4 | GoAlong | |
| 5 | OverTheDay | |
| 6 | Held | |
| 7 | ParticipateDoNotInitiate | Passive only (no crossing) |
| 8 | StrictScale | |
| 9 | TryToScale | |
| A | CancelIfNotBest | |
| B | NonNegotiable | |
| C | OpeningPeggedToMarket | |
| D | StopPeggedToMarket | |
| E | OptionSaveOriginalPrice | |
| F | ScaleOut | |
| G | TradeAlongRequired | |
| H | TryToStopStock | |
| I | CancelIfNotBest | (duplicate alias) |
| J | StrictLimit | |
| K | IgnorePrice | |
| L | NoMidPrice | |
| M | OptionCancelOnTradeHalt | |
| N | CancelOnConnectionLoss | Cancel if FIX connection drops |
| O | Imbalance | |
| P | SingleExecutionRequestedForBlockTrade | |
| Q | BestExecution | MiFID II best execution requirement |
| f | OptOutOfDefaultRoundLot | FIX 4.4+ |
| o | CancelOnConnectionLoss | Alternate code |

---

## HandlInst (tag 21)

| Value | Name |
|-------|------|
| 1 | AutomatedExecutionNoIntervention |
| 2 | AutomatedExecutionInterventionOK |
| 3 | ManualOrder |

---

## OrderCapacity (tag 528)

| Value | Name |
|-------|------|
| A | Agency |
| G | Proprietary |
| I | Individual |
| P | Principal |
| R | RisklessPrincipal |
| W | AgentForOtherMember |

---

## SettlType (tag 63)

| Value | Name |
|-------|------|
| 0 | Regular |
| 1 | Cash |
| 2 | NextDay |
| 3 | T+2 |
| 4 | T+3 |
| 5 | T+4 |
| 6 | Future |
| 7 | WhenAndIfIssued |
| 8 | SellersOption |
| 9 | T+5 |
| A | T+1 |

---

## PositionEffect (tag 77)

| Value | Name |
|-------|------|
| O | Open |
| C | Close |
| R | Rolled |
| F | FIFO |

---

## ApplVerID (tag 1128) — FIXT 1.1

| Value | Name |
|-------|------|
| 0 | FIX27 |
| 1 | FIX30 |
| 2 | FIX40 |
| 3 | FIX41 |
| 4 | FIX42 |
| 5 | FIX43 |
| 6 | FIX44 |
| 7 | FIX50 |
| 8 | FIX50SP1 |
| 9 | FIX50SP2 |

---

## AllocStatus (tag 87)

| Value | Name |
|-------|------|
| 0 | Accepted |
| 1 | BlockLevelReject |
| 2 | AccountLevelReject |
| 3 | Received |
| 4 | Incomplete |
| 5 | RejectedByIntermediary |
| 6 | AcceptedWithErrors |
| 7 | Declined |

---

## ConfirmStatus (tag 665)

| Value | Name |
|-------|------|
| 0 | Received |
| 1 | MissingAccount |
| 2 | MissingSettlInst |
| 3 | Confirmed |
| 4 | RequestRejected |

---

## MDReqRejReason (tag 281)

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
| B | UnsupportedOpenCloseSettleFlag |
| C | UnsupportedMDImplicitDelete |
| D | FilterNotSupported |
| 99 | Other |

---

## TradeReportTransType (tag 487)

| Value | Name |
|-------|------|
| 0 | New |
| 1 | Cancel |
| 2 | Replace |
| 3 | Release |
| 4 | Reverse |
| 5 | CancelDueToBackOutOfTrade |

---

## TradeReportType (tag 856)

| Value | Name |
|-------|------|
| 0 | Submit |
| 1 | Alleged |
| 2 | Accept |
| 3 | Decline |
| 5 | NoToken |
| 6 | TradeBreak |
| 7 | Defaulted |
| 8 | Invalid |
| 9 | AdvisoryForwarders |
| 10 | Settle |

---

## QuoteCancelType (tag 298)

| Value | Name |
|-------|------|
| 1 | CancelForSymbol |
| 2 | CancelForSecurityType |
| 3 | CancelForUnderlying |
| 4 | CancelAllQuotes |
| 5 | CancelSpecifiedQuote |

---

## MDUpdateAction (tag 279)

| Value | Name |
|-------|------|
| 0 | New |
| 1 | Change |
| 2 | Delete |
| 3 | DeleteThru |
| 4 | DeleteFrom |
| 5 | Overlay |

---

## TickDirection (tag 274)

| Value | Name |
|-------|------|
| 0 | PlusTick |
| 1 | ZeroPlusTick |
| 2 | MinusTick |
| 3 | ZeroMinusTick |

---

## ExecRestatementReason (tag 378)

| Value | Name |
|-------|------|
| 0 | GTOrderRestatement |
| 1 | PartialFillRemainder |
| 2 | AssignedFill |
| 3 | RepresentationOfOrder |
| 4 | Restatement |
| 5 | NoSystem |
| 6 | PartialDecline |
| 7 | ExchangeRestatement |
| 99 | Other |

---

## MultiLegReportingType (tag 442)

| Value | Name |
|-------|------|
| 1 | SingleSecurity |
| 2 | IndividualLegOfAMultiLegSecurity |
| 3 | MultiLegSecurity |

---

## TrdType (tag 828)

| Value | Name |
|-------|------|
| 0 | RegularTrade |
| 1 | BlockTrade |
| 2 | EFP |
| 3 | Transfer |
| 4 | LateTrade |
| 5 | T |
| 6 | WeightedAveragePriceTrade |
| 7 | BunchedTrade |
| 8 | LateBunchedTrade |
| 9 | PriorReferencePriceTrade |
| 10 | AfterHoursTrade |
| 11 | ExchangeForRisk |
| 12 | ExchangeForSwap |
| 13 | ExchangeOfFutures |
| 14 | ExchangeOfOptions |
| 15 | TradingAtSettlement |
| 16 | AllOrNone |
| 17 | FuturesLargeOrderExecution |
| 18 | ExchangeOfFuturesForFutures |
| 19 | OptionExercise |
| 20 | OptionExpiration |
| 21 | EndOfDaySummary |

---

## Notes

- **Multiple value fields** (ExecInst, OrderRestrictions, QuoteCondition, TradeCondition) accept space-delimited lists of values.
- Values listed as FIX 4.4+ are not valid in FIX 4.2 or 4.3 — agents reviewing FIX 4.2 sessions must exclude them.
- Values listed as FIX 5.0+ are available only when `ApplVerID=7` (FIX50), `8` (FIX50SP1), or `9` (FIX50SP2) in FIXT 1.1 sessions.
- `ExecType=W` (Triggered) requires FIX 5.0+ (`ApplVerID ≥ 7`); it is not available on a FIX 4.4 session.
