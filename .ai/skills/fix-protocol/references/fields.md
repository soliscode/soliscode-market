# FIX Protocol — Field Tag Reference

All standard FIX fields used across FIX 4.4, FIX 5.0, and FIXT 1.1. Fields marked 4.4 were present in FIX 4.4; fields marked 5.0 were added in FIX 5.0 or 5.0 SP2; FIXT 1.1 session-layer fields are noted in the Session column.

---

## Session-Layer Fields (FIXT 1.1 / all versions)

| Tag | Name | Type | Notes |
|-----|------|------|-------|
| 8 | BeginString | String | `FIX.4.4` or `FIXT.1.1` |
| 9 | BodyLength | Length | Byte count from after tag 9 to tag 10 delimiter |
| 10 | CheckSum | String | 3-digit modulo 256 |
| 34 | MsgSeqNum | SeqNum | Starts at 1 per session; wraps at max |
| 35 | MsgType | String | Message type identifier; see enumerations |
| 36 | NewSeqNo | SeqNum | Used in SequenceReset |
| 43 | PossDupFlag | Boolean | `Y`=possible duplicate |
| 45 | RefSeqNum | SeqNum | Message sequence number being referenced |
| 49 | SenderCompID | String | Sender identifier |
| 50 | SenderSubID | String | Sub-identifier for sender |
| 52 | SendingTime | UTCTimestamp | UTC; format `YYYYMMDD-HH:MM:SS.sss` |
| 56 | TargetCompID | String | Receiver identifier |
| 57 | TargetSubID | String | Sub-identifier for receiver |
| 58 | Text | String | Free-form text |
| 91 | SecureDataLen | Length | Length of SecureData |
| 92 | SecureData | Data | Encrypted data |
| 93 | SignatureLength | Length | |
| 94 | Signature | Data | |
| 95 | RawDataLength | Length | |
| 96 | RawData | Data | |
| 97 | PossResend | Boolean | `Y`=this is a resend |
| 108 | HeartBtInt | Int | Heartbeat interval in seconds |
| 112 | TestReqID | String | Echoed by Heartbeat in response to TestRequest |
| 115 | OnBehalfOfCompID | String | |
| 116 | OnBehalfOfSubID | String | |
| 122 | OrigSendingTime | UTCTimestamp | Original time before resend |
| 128 | DeliverToCompID | String | |
| 129 | DeliverToSubID | String | |
| 141 | ResetSeqNumFlag | Boolean | `Y`=reset sequence numbers in SequenceReset/Logon |
| 142 | SenderLocationID | String | |
| 143 | TargetLocationID | String | |
| 144 | OnBehalfOfLocationID | String | |
| 145 | DeliverToLocationID | String | |
| 212 | XmlDataLen | Length | FIX 5.0 XML body length |
| 213 | XmlData | Data | FIX 5.0 XML payload |
| 347 | MessageEncoding | String | Non-ASCII character encoding |
| 369 | LastMsgSeqNumProcessed | SeqNum | Used in session messages |
| 371 | RefTagID | Int | Tag number causing Reject |
| 372 | RefMsgType | String | MsgType causing Reject |
| 373 | SessionRejectReason | Int | See enumerations |
| 380 | BusinessRejectReason | Int | See enumerations |
| 381 | GrossTradeAmt | Amt | |
| 383 | MaxMessageSize | Length | Advertised in Logon |
| 384 | NoMsgTypes | NumInGroup | Logon message type subscriptions |
| 385 | MsgDirection | Char | `S`=Send, `R`=Receive |
| 464 | TestMessageIndicator | Boolean | FIXT 1.1: cert/test environment |
| 553 | Username | String | FIXT 1.1 Logon |
| 554 | Password | String | FIXT 1.1 Logon |
| 789 | NextExpectedMsgSeqNum | SeqNum | FIXT 1.1 Logon |
| 1128 | ApplVerID | String | FIXT 1.1: application version for this message; see enumerations |
| 1137 | DefaultApplVerID | String | FIXT 1.1 Logon: default application version |
| 1156 | ApplExtID | Int | FIX 5.0 SP1 application extension identifier |
| 1407 | ApplVerReqGrp | NumInGroup | FIXT 1.1 Logon: list of supported ApplVerIDs |

---

## Instrument Fields

| Tag | Name | Type | Notes |
|-----|------|------|-------|
| 55 | Symbol | String | Instrument ticker; `[N/A]` if using SecurityID |
| 48 | SecurityID | String | e.g. ISIN, CUSIP, RIC |
| 22 | SecurityIDSource | String | `1`=CUSIP, `2`=SEDOL, `4`=ISIN, `5`=RIC |
| 460 | Product | Int | `1`=AGENCY, `2`=COMMODITY, `4`=EQUITY, `6`=GOVT, `14`=OTHER |
| 167 | SecurityType | String | `CS`=CommonStock, `FUT`=Future, `OPT`=Option, `FX`=FX |
| 107 | SecurityDesc | String | Free-text description |
| 200 | MaturityMonthYear | MonthYear | For futures/options: YYYYMM |
| 205 | MaturityDay | Int | Optional maturity day |
| 231 | ContractMultiplier | Float | Futures multiplier |
| 461 | CFICode | String | ISO 10962 classification |
| 762 | SecuritySubType | String | Sub-type classification |
| 965 | SecurityStatus | String | FIX 5.0: `1`=Active, `2`=Inactive |
| 1151 | SecurityGroup | String | FIX 5.0 SP1 |

---

## Order Fields

| Tag | Name | Type | Notes |
|-----|------|------|-------|
| 1 | Account | String | Account identifier |
| 11 | ClOrdID | String | Client-assigned order ID; unique per session |
| 14 | CumQty | Qty | Cumulative filled quantity |
| 17 | ExecID | String | Unique execution report identifier |
| 18 | ExecInst | MultipleValueString | `6`=ParticipateDoNotInitiate, `f`=OptOutOfDefaultRoundLot, `o`=CancelOnConnectionLoss |
| 20 | ExecTransType | Char | **FIX 4.2/4.3 only**: `0`=New, `1`=Cancel, `2`=Correct, `3`=Status. **Removed in FIX 4.4** |
| 21 | HandlInst | Char | `1`=AutomatedPrivate, `2`=AutomatedPublic, `3`=Manual |
| 37 | OrderID | String | Exchange/system-assigned order ID |
| 38 | OrderQty | Qty | Total order quantity |
| 39 | OrdStatus | Char | See enumerations |
| 40 | OrdType | Char | See enumerations |
| 41 | OrigClOrdID | String | References the ClOrdID of the order being cancelled or replaced |
| 44 | Price | Price | Limit price |
| 54 | Side | Char | See enumerations |
| 59 | TimeInForce | Char | See enumerations |
| 60 | TransactTime | UTCTimestamp | Time of transaction |
| 63 | SettlType | Char | `0`=Regular, `1`=Cash, `2`=NextDay, `6`=FutureDate |
| 64 | SettlDate | LocalMktDate | Settlement date YYYYMMDD |
| 77 | PositionEffect | Char | `O`=Open, `C`=Close, `R`=Rolled, `F`=FIFO |
| 99 | StopPx | Price | Stop trigger price |
| 100 | ExDestination | Exchange | Routing destination |
| 102 | CxlRejReason | Int | See enumerations |
| 103 | OrdRejReason | Int | See enumerations |
| 111 | MaxFloor | Qty | Maximum displayable quantity (iceberg) |
| 114 | LocateReqd | Boolean | Short sell locate required `Y`/`N` |
| 126 | ExpireTime | UTCTimestamp | GTD expiry time |
| 150 | ExecType | Char | See enumerations |
| 151 | LeavesQty | Qty | Remaining unfilled quantity |
| 152 | CashOrderQty | Qty | Order quantity in cash terms |
| 168 | EffectiveTime | UTCTimestamp | Order effective time |
| 210 | MaxShow | Qty | Synonym for MaxFloor in some venues |
| 376 | ComplianceID | String | Compliance-assigned order identifier |
| 377 | SolicitedFlag | Boolean | `Y`=solicited |
| 378 | ExecRestatementReason | Int | Reason for ExecutionReport with ExecType=D |
| 528 | OrderCapacity | Char | `A`=Agency, `P`=Principal, `R`=Riskless |
| 529 | OrderRestrictions | MultipleCharValue | `5`=ActingAsMarketMaker |
| 575 | OddLot | Boolean | `Y`=odd lot |
| 577 | ClearingInstruction | Int | `0`=ProcessNormally, `14`=STP |
| 582 | CustOrderCapacity | Int | `1`=MemberTradingForOwnAccount |
| 635 | ClearingFeeIndicator | String | Clearing fee tier |
| 660 | AcctIDSource | Int | `1`=BIC, `5`=Firm account |
| 854 | QtyType | Int | `0`=Units, `1`=Contracts, `2`=Units of Measure |

---

## Execution / Fill Fields

| Tag | Name | Type | Notes |
|-----|------|------|-------|
| 6 | AvgPx | Price | Volume-weighted average fill price |
| 31 | LastPx | Price | Price of last fill |
| 32 | LastQty | Qty | Quantity of last fill (was LastShares tag 32 in FIX 4.2/4.3) |
| 75 | TradeDate | LocalMktDate | Trade date YYYYMMDD |
| 76 | ExecBroker | String | FIX 4.x: executing broker |
| 84 | CxlQty | Qty | Quantity cancelled |
| 136 | NoMiscFees | NumInGroup | Number of miscellaneous fee entries |
| 137 | MiscFeeAmt | Amt | Fee amount per entry |
| 138 | MiscFeeCurr | Currency | Fee currency |
| 139 | MiscFeeType | Char | `1`=Regulatory, `2`=Tax, `7`=Other |
| 381 | GrossTradeAmt | Amt | Gross trade value |
| 404 | DayOrderQty | Qty | Day order quantity |
| 405 | DayCumQty | Qty | Day cumulative filled quantity |
| 406 | DayAvgPx | Price | Day average price |
| 442 | MultiLegReportingType | Char | `1`=SingleSecurity, `2`=IndividualLeg, `3`=MultiLegSecurity |
| 527 | SecondaryExecID | String | Secondary execution identifier |
| 570 | PreviouslyReported | Boolean | For TradeCaptureReport |
| 828 | TrdType | Int | Trade type: `0`=RegularTrade, `1`=BlockTrade, `2`=EFP |
| 829 | TrdSubType | Int | Trade sub-type |
| 830 | TransferReason | String | Reason for transfer |
| 880 | SecondaryTradeReportID | String | Secondary trade report ID |

---

## Quantity Fields

| Tag | Name | Type | Notes |
|-----|------|------|-------|
| 38 | OrderQty | Qty | Total order quantity |
| 53 | Quantity | Qty | Block trade quantity |
| 110 | MinQty | Qty | Minimum quantity to fill |
| 111 | MaxFloor | Qty | Maximum displayable size (reserve/iceberg) |

---

## Parties Component (FIX 4.3+)

| Tag | Name | Type | Notes |
|-----|------|------|-------|
| 453 | NoPartyIDs | NumInGroup | Number of party entries |
| 448 | PartyID | String | Per entry: party identifier value |
| 447 | PartyIDSource | Char | Per entry: `B`=BIC, `C`=GeneralIdentifier, `D`=Proprietary, `E`=ISO3166Country, `F`=SettlementEntity, `G`=MIC, `H`=CSD, `I`=TaxID |
| 452 | PartyRole | Int | Per entry: see PartyRole enumeration in trade-reporting.md |
| 2376 | PartyRoleQualifier | Int | FIX 5.0 SP2: qualifies PartyRole |
| 523 | PartySubID | String | Sub-identifier for a party |
| 803 | PartySubIDType | Int | Sub-ID type |

---

## RFQ / Quote Fields

| Tag | Name | Type | Notes |
|-----|------|------|-------|
| 117 | QuoteID | String | Exchange/engine-assigned quote identifier |
| 131 | QuoteReqID | String | Client-assigned RFQ identifier |
| 132 | BidPx | Price | Bid price in Quote |
| 133 | OfferPx | Price | Ask/offer price in Quote |
| 134 | BidSize | Qty | Bid quantity |
| 135 | OfferSize | Qty | Ask/offer quantity |
| 194 | BidSpotRate | Price | FX bid spot rate |
| 195 | OfferSpotRate | Price | FX offer spot rate |
| 196 | BidForwardPoints | Price | FX bid forward points |
| 197 | OfferForwardPoints | Price | FX offer forward points |
| 232 | NoStipulations | NumInGroup | Stipulations in RFQ |
| 233 | StipulationType | String | Per stipulation: type |
| 234 | StipulationValue | String | Per stipulation: value |
| 296 | NoQuoteEntries | NumInGroup | Number of quote entries in MassQuote |
| 297 | QuoteStatus | Int | See enumerations |
| 298 | QuoteCancelType | Int | `1`=CancelForOneOrMoreSecurities, `2`=CancelForSecurityType, `3`=CancelAllQuotes, `4`=CancelByQuoteSet |
| 299 | QuoteEntryID | String | Per entry in MassQuote |
| 300 | QuoteRejectReason | Int | Deprecated; use QuoteStatusReportReason |
| 301 | QuoteResponseLevel | Int | `0`=NoAcknowledgement, `1`=AcknowledgeOnlyNegativeOrErroneous, `2`=AcknowledgeEach |
| 302 | QuoteSetID | String | Set identifier in MassQuote |
| 303 | QuoteRequestType | Int | `1`=Manual, `2`=Automatic |
| 304 | TotNoQuoteEntries | Int | Total entries across all sets |
| 537 | QuoteType | Int | `0`=Indicative, `1`=Tradeable, `2`=RestrictedTradeable, `3`=Counter |
| 568 | TradeRequestID | String | Trade capture request identifier |
| 658 | QuoteRequestRejectReason | Int | See enumerations |
| 693 | QuoteRespID | String | Quote response identifier |
| 694 | QuoteRespType | Int | See enumerations |
| 695 | QuoteQualifier | Char | `A`=SystematicInternaliser, `R`=AllOrNone, `Y`=PerformingBestEffort |
| 711 | NoUnderlyings | NumInGroup | Number of underlying instruments |
| 735 | NoQuoteSets | NumInGroup | Number of sets in MassQuote |
| 760 | TotNoQuoteSets | Int | Total sets across MassQuote messages |
| 886 | UnsolicitedIndicator | Boolean | `Y`=quote was unsolicited |
| 1171 | ValidUntilTime | UTCTimestamp | Expiry time for a quote |

---

## Market Data Fields

| Tag | Name | Type | Notes |
|-----|------|------|-------|
| 262 | MDReqID | String | Unique market data request identifier |
| 263 | SubscriptionRequestType | Char | `0`=Snapshot, `1`=SnapshotAndUpdates, `2`=UnsubscribeFromUpdates |
| 264 | MarketDepth | Int | `0`=Full Book, `1`=Top Of Book, N=levels; default 0 |
| 265 | MDUpdateType | Int | `0`=FullRefresh, `1`=IncrementalRefresh |
| 266 | AggregatedBook | Boolean | `Y`=aggregate by price |
| 267 | NoMDEntryTypes | NumInGroup | Number of entry types requested |
| 268 | NoMDEntries | NumInGroup | Number of entries in snapshot/refresh |
| 269 | MDEntryType | Char | See enumerations |
| 270 | MDEntryPx | Price | Price for market data entry |
| 271 | MDEntrySize | Qty | Quantity for market data entry |
| 272 | MDEntryDate | UTCDateOnly | Date of entry |
| 273 | MDEntryTime | UTCTimeOnly | Time of entry |
| 274 | TickDirection | Char | `0`=PlusTick, `1`=ZeroPlus, `2`=Minus, `3`=ZeroMinus |
| 275 | MDMkt | Exchange | Market/exchange code |
| 276 | QuoteCondition | MultipleValueString | Quote condition flags |
| 277 | TradeCondition | MultipleValueString | Trade condition flags |
| 278 | MDEntryID | String | Unique entry identifier for incremental update |
| 279 | MDUpdateAction | Char | `0`=New, `1`=Change, `2`=Delete |
| 280 | MDEntryRefID | String | References MDEntryID being updated |
| 281 | MDReqRejReason | Char | See enumerations |
| 282 | MDEntryOriginator | String | Originator of entry |
| 283 | LocationID | String | Market location |
| 284 | DeskID | String | Desk identifier |
| 285 | DeleteReason | Char | `0`=Cancellation, `1`=Error` |
| 286 | OpenCloseSettlFlag | MultipleCharValue | Open/close/settlement flag |
| 287 | SellerDays | Int | Seller's days in `MD` |
| 288 | MDEntryBuyer | String | |
| 289 | MDEntrySeller | String | |
| 290 | MDEntryPositionNo | Int | Position in book |
| 291 | FinancialStatus | MultipleCharValue | |
| 292 | CorporateAction | MultipleValueString | |
| 293 | DefBidSize | Qty | Default bid size |
| 294 | DefOfferSize | Qty | Default offer size |
| 295 | QuoteAckStatus | Int | FIX 5.0 |
| 336 | TradingSessionID | String | Session ID (e.g. `1`=Day, `2`=HalfDay, `3`=Morning) |
| 340 | TradSesStatus | Int | See enumerations |
| 387 | TotalVolumeTraded | Qty | Total traded volume |
| 388 | TradSesOpenTime | UTCTimestamp | |
| 389 | TradSesCloseTime | UTCTimestamp | |
| 390 | TradSesPreCloseTime | UTCTimestamp | |
| 391 | TradSesMatchTime | UTCTimestamp | |
| 393 | DistribPaymentMethod | Int | |
| 394 | CashDistribCurr | Currency | |
| 332 | HighPx | Price | High price in market data |
| 333 | LowPx | Price | Low price in market data |
| 326 | SecurityTradingStatus | Int | See enumerations |

---

## Trade Reporting Fields

| Tag | Name | Type | Notes |
|-----|------|------|-------|
| 487 | TradeReportTransType | Int | `0`=New, `1`=Cancel, `2`=Replace, `3`=Release, `4`=Reverse |
| 570 | PreviouslyReported | Boolean | `Y` for previously reported trades |
| 571 | TradeReportID | String | Trade report identifier |
| 568 | TradeRequestID | String | References TradeCaptureReportRequest |
| 569 | TradeRequestType | Int | `0`=AllTrades, `1`=Matched, `2`=Unmatched, `3`=Unreported, `4`=Advisory |
| 570 | PreviouslyReported | Boolean | |
| 624 | LegSide | Char | Side for leg in multileg trade |
| 820 | TradeRequestResult | Int | `0`=Successful, `1`=InvalidOrUnknownInstrument |
| 821 | TradeRequestStatus | Int | `0`=Accepted, `1`=Completed, `2`=Rejected` |
| 856 | TradeReportType | Int | `0`=Submit, `1`=Alleged, `2`=Accept, `3`=Decline, `5`=NoToken, `6`=TradeBreak |
| 939 | TradeReportStatus | Int | `0`=Accepted, `1`=Rejected` |
| 940 | TradeReportRejectReason | Int | Present if rejected |
| 1003 | TradeID | String | FIX 5.0: unique trade identifier |
| 1038 | TradeHandlingInstr | Char | FIX 5.0 |

---

## Allocation Fields

| Tag | Name | Type | Notes |
|-----|------|------|-------|
| 70 | AllocID | String | Allocation instruction identifier |
| 71 | AllocTransType | Char | `0`=New, `1`=Replace, `2`=Cancel |
| 72 | RefAllocID | String | References a previous AllocID |
| 78 | NoAllocs | NumInGroup | Number of sub-account allocations |
| 79 | AllocAccount | String | Per entry: sub-account identifier |
| 80 | AllocShares | Qty | Per entry: allocated quantity |
| 81 | ProcessCode | Char | `0`=Regular, `1`=SoftDollar, `2`=StepIn, `3`=StepOut |
| 87 | AllocStatus | Int | `0`=Accepted, `1`=BlockReject, `2`=AccountReject, `3`=Received, `4`=Incomplete, `5`=RejectedByIntermediary |
| 88 | AllocRejCode | Int | Rejection reason |
| 161 | AllocText | String | |
| 626 | AllocType | Int | `1`=Calculated, `2`=Preliminary, `5`=ReadyToBook, `7`=Buyside, `8`=Sellside |
| 755 | AllocReportID | String | Allocation report identifier |
| 794 | AllocReportType | Int | `2`=SellsidePrelim, `3`=SellsideCalc, `4`=WarehouseRecap, `8`=RequestedDetails |
| 795 | AllocCancReplReason | Int | Reason for cancel/replace |

---

## Confirmation Fields

| Tag | Name | Type | Notes |
|-----|------|------|-------|
| 664 | ConfirmID | String | Confirmation identifier |
| 665 | ConfirmStatus | Int | `0`=Received, `1`=MissingAccount, `2`=MissingSettlInst, `3`=Confirmed, `4`=RequestRejected |
| 666 | ConfirmTransType | Int | `0`=New, `1`=Replace, `2`=Cancel |
| 773 | ConfirmTransType | Int | (see above) |
| 797 | CopyMsgIndicator | Boolean | `Y`=informational copy only |
| 773 | ConfirmReqID | String | Confirmation request identifier |

---

## Commission Fields

| Tag | Name | Type | Notes |
|-----|------|------|-------|
| 12 | Commission | Amt | Commission amount |
| 13 | CommType | Char | `1`=PerUnit, `2`=Percent, `3`=Absolute, `4`=PercentWaived, `5`=PercentAndBps, `6`=Bps |

---

## Settlement / Clearing Fields

| Tag | Name | Type | Notes |
|-----|------|------|-------|
| 63 | SettlType | Char | `0`=Regular, `1`=Cash, `2`=NextDay, `3`=T+2, `4`=T+3, `5`=T+4, `6`=Future |
| 64 | SettlDate | LocalMktDate | Settlement date |
| 169 | SettlDelivType | Int | `0`=vs. Payment, `1`=Free |
| 176 | SettlInstTransType | Char | `N`=New, `C`=Cancel, `R`=Replace |
| 192 | OrderQty2 | Qty | Order quantity for settlement |
| 193 | SettlDate2 | LocalMktDate | Second settlement date |
| 492 | SettlCurrAmt | Amt | Settlement amount in currency |
| 120 | SettlCurrency | Currency | Settlement currency |
| 155 | SettlCurrFxRate | Float | Settlement FX rate |
| 156 | SettlCurrFxRateCalc | Char | `M`=Multiply, `D`=Divide |

---

## FIX 5.0 / FIXT 1.1 Additional Fields

| Tag | Name | Type | Notes |
|-----|------|------|-------|
| 779 | LastUpdateTime | UTCTimestamp | FIX 5.0: last time record was updated |
| 790 | OrdStatusReqID | String | FIX 5.0: order status request identifier |
| 791 | SettlInstReqID | String | FIX 5.0 |
| 792 | SettlInstReqRejCode | Int | FIX 5.0 |
| 818 | ApplQueueDepth | Int | FIXT 1.1 |
| 819 | ApplQueueResolution | Int | FIXT 1.1 |
| 821 | TradeRequestStatus | Int | FIX 5.0 |
| 893 | LastFragment | Boolean | FIX 5.0: `Y`=last fragment of fragmented message |
| 894 | CollReqID | String | FIX 5.0 collateral |
| 1128 | ApplVerID | String | FIXT 1.1: application message version |
| 1129 | CstmApplVerID | String | FIXT 1.1: custom application version extension |
| 1130 | RefApplVerID | String | FIXT 1.1 |
| 1131 | RefCstmApplVerID | String | FIXT 1.1 |
| 1137 | DefaultApplVerID | String | FIXT 1.1 Logon: default ApplVerID |
| 1180 | ApplReqID | String | FIX 5.0 SP1 application-level resend |
| 1181 | ApplReqType | Int | FIX 5.0 SP1 |
| 1182 | ApplRespID | String | FIX 5.0 SP1 |
| 1183 | ApplRespType | Int | FIX 5.0 SP1 |
| 1184 | ApplTotalMessageCount | Int | FIX 5.0 SP1 |
| 1185 | ApplLastSeqNum | SeqNum | FIX 5.0 SP1 |
| 1186 | ApplResendFlag | Boolean | FIX 5.0 SP1 |
| 1351 | ApplReportID | String | FIX 5.0 SP2 |
| 1352 | ApplReportType | Int | FIX 5.0 SP2 |

---

## Notes on Field Types

| FIX Type | Description |
|----------|-------------|
| String | Printable ASCII string |
| Char | Single ASCII character |
| Int | Signed integer |
| Float | Floating-point decimal |
| Price | Decimal price (same as Float) |
| Qty | Decimal quantity |
| Amt | Decimal amount (price × quantity) |
| UTCTimestamp | `YYYYMMDD-HH:MM:SS` or `YYYYMMDD-HH:MM:SS.sss` |
| UTCDateOnly | `YYYYMMDD` |
| UTCTimeOnly | `HH:MM:SS` or `HH:MM:SS.sss` |
| LocalMktDate | `YYYYMMDD` local market date |
| MonthYear | `YYYYMM` or `YYYYMMwW` (week) |
| Boolean | `Y` or `N` |
| NumInGroup | Integer count for repeating group |
| Length | Integer byte count |
| Data | Raw bytes; always preceded by a Length field |
| SeqNum | Integer sequence number |
| Exchange | ISO 10383 MIC code |
| Currency | ISO 4217 3-letter currency code |
| MultipleValueString | Space-delimited list of string values |
| MultipleCharValue | Space-delimited list of char values |
