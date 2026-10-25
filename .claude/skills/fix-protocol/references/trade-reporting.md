# FIX Protocol — Trade Reporting and Post-Trade Messages

Post-trade messages handle give-up/take-up allocation, confirmation, settlement instructions, and trade capture reporting. Introduced progressively from FIX 4.2 through FIX 5.0 SP2.

---

## TradeCaptureReport (35=AE) — FIX 4.3+

Reports a trade to a counterparty or trade repository. Used for give-up/take-up, exchange-reported trades, and regulatory reporting.

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 571 | TradeReportID | String | Y | Unique trade report identifier |
| 487 | TradeReportTransType | Int | Y | `0`=New, `1`=Cancel, `2`=Replace, `3`=Release, `4`=Reverse, `5`=CancelDueToBackOutOfTrade |
| 856 | TradeReportType | Int | N | `0`=Submit, `1`=Alleged, `2`=Accept, `3`=Decline, `5`=NoToken, `6`=TradeBreak, `7`=Defaulted, `9`=AdvisoryForwarders |
| 568 | TradeRequestID | String | N | References a TradeCaptureReportRequest |
| 150 | ExecType | Char | Y | `F`=Trade |
| 17 | ExecID | String | Y | |
| 31 | LastPx | Price | Y | Trade price |
| 32 | LastQty | Qty | Y | Trade quantity |
| 60 | TransactTime | UTCTimestamp | Y | |
| 55 | Symbol | String | C | |
| 48 | SecurityID | String | N | |
| 453 | NoPartyIDs | NumInGroup | N | Parties to the trade (buyer, seller, broker) |
| 448 | PartyID | String | C | Per party; party identifier |
| 447 | PartyIDSource | Char | C | Per party; how to interpret PartyID |
| 452 | PartyRole | Int | C | Per party; see PartyRole enumeration |
| 54 | Side | Char | Y | |
| 1 | Account | String | N | |
| 63 | SettlType | Char | N | |
| 64 | SettlDate | LocalMktDate | N | |

---

## TradeCaptureReportRequest (35=AD) — FIX 4.4+

Requests one or more trade capture reports.

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 568 | TradeRequestID | String | Y | |
| 569 | TradeRequestType | Int | Y | `0`=AllTrades, `1`=MatchedUnsettledTrades, `2`=UnmatchedUnsettledTrades, `3`=UnreportedTrades, `4`=AdvisoryTrades |
| 55 | Symbol | String | N | Filter by instrument |
| 1 | Account | String | N | Filter by account |
| 11 | ClOrdID | String | N | Filter by order |

---

## TradeCaptureReportAck (35=AR) — FIX 4.4+

Acknowledges receipt of a `TradeCaptureReport`.

| Tag | Field | Notes |
|-----|-------|-------|
| 571 | TradeReportID | Echo |
| 487 | TradeReportTransType | Echo |
| 939 | TradeReportStatus | `0`=Accepted, `1`=Rejected |
| 751 | TradeReportRejectReason | Present if rejected |

---

## AllocationInstruction (35=J) — formerly Allocation

Submits an allocation of a block trade across multiple accounts.

| Tag | Field | Type | Req | Notes |
|-----|-------|------|-----|-------|
| 70 | AllocID | String | Y | Unique allocation identifier |
| 71 | AllocTransType | Char | Y | `0`=New, `1`=Replace, `2`=Cancel |
| 626 | AllocType | Int | Y | `1`=Calculated, `2`=Preliminary, `5`=ReadyToBook |
| 55 | Symbol | String | C | |
| 54 | Side | Char | Y | |
| 53 | Quantity | Qty | Y | Total quantity being allocated |
| 6 | AvgPx | Price | Y | Average fill price |
| 75 | TradeDate | LocalMktDate | Y | |
| 78 | NoAllocs | NumInGroup | Y | Number of sub-accounts |
| 79 | AllocAccount | String | Y | Per sub-account |
| 80 | AllocShares | Qty | Y | Per sub-account; quantity allocated |

---

## AllocationReport (35=AS) — FIX 4.4+

Confirms or provides details of an allocation. Sent by exchange/broker in response to AllocationInstruction.

| Tag | Field | Notes |
|-----|-------|-------|
| 755 | AllocReportID | Unique report ID |
| 70 | AllocID | References the AllocationInstruction |
| 794 | AllocReportType | `2`=SellsideCalculatedUsingPreliminary, `3`=SellsideCalculatedWithoutPreliminary, `4`=WarehouseRecap, `8`=RequestedDetails |
| 87 | AllocStatus | `0`=Accepted, `1`=BlockLevelReject, `2`=AccountLevelReject, `3`=Received, `4`=Incomplete, `5`=RejectedByIntermediary |
| 88 | AllocRejCode | Rejection reason if AllocStatus=1 or 2 |

---

## ConfirmationRequest (35=BH) — FIX 4.4+

Requests trade confirmation for one or more allocations.

---

## Confirmation (35=AK) — FIX 4.4+

Sends or acknowledges a trade confirmation (DTC-style affirm/disaffirm).

| Tag | Field | Notes |
|-----|-------|-------|
| 664 | ConfirmID | |
| 666 | ConfirmStatus | `0`=Received, `1`=MissingAccount, `2`=MissingSettlInst, `3`=Confirmed, `4`=RequestRejected |
| 773 | ConfirmTransType | `0`=New, `1`=Replace, `2`=Cancel |
| 797 | CopyMsgIndicator | `Y`=for information only |

---

## PartyRole (tag 452) Values — Commonly Used

| Value | Name |
|-------|------|
| 1 | ExecutingFirm |
| 2 | BrokerOfCredit |
| 3 | ClientID |
| 4 | ClearingFirm |
| 5 | InvestorID |
| 6 | IntroducingFirm |
| 7 | EnteringFirm |
| 8 | Locate/LendingFirm |
| 9 | FundManagerClientID |
| 10 | SettlementLocation |
| 11 | OrderOriginationTrader |
| 12 | ExecutingTrader |
| 13 | OrderOriginationFirm |
| 14 | GiveupClearingFirm |
| 15 | CorrespondantClearingFirm |
| 16 | ExecutingSystem |
| 17 | ContraFirm |
| 18 | ContraClearingFirm |
| 19 | SponsoringFirm |
| 20 | UnderlyingContraFirm |
| 21 | ClearingOrganization |
| 22 | Exchange |
| 24 | CustomerAccount |
| 25 | CorrespondentClearingOrganization |
| 26 | CorrespondentBroker |
| 27 | BuyerSellerReceiverDeliver |
| 28 | Custodian |
| 29 | Intermediary |
| 30 | Agent |
| 36 | AllocatingAgency |
| 45 | RequestingParty |
| 46 | SalesPerson |
