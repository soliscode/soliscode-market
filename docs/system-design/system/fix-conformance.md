# FIX conformance: FIX 4.4 and FIX 5.0 SP2

What the venue takes and sends of each FIX application message, on FIX 4.4 and on FIX 5.0 SP2
(FIXT.1.1, `ApplVerID` 9), and the task for each gap. Written by T-0552 (2026-12-04) as the map
for the drive toward a full implementation of FIX 5.0 SP2. **Each missing feature has one task
for both versions** (the user's decision on #552).

This document says what is built and where it is decided. How a built message behaves is in
`api-contracts.md` and the feature designs, which this document cites and does not repeat.
Session-level messages (Logon, Heartbeat, ResendRequest and the rest) are Artio's and are not
listed.

## How to read it

| Mark | Meaning |
|------|---------|
| **Built** | Taken or sent as FIX defines it, within the limits the cited design states |
| **Partial** | Built with a gap that is named, and the task for the gap |
| **Missing** | Not built. The task column names the task that builds it |
| **Decided** | Not built by a recorded decision, which is cited |
| **Not now** | Not supported at this time, by the user's decision of 2026-12-04 (#576): only the rows marked so, which are allocations, confirmations, settlement instructions, and participants' trade-report requests and acknowledgements. Their tasks are closed unbuilt. Drop copy, its `TradeCaptureReport`s included, is not affected |
| **Not the venue's** | A message for a role the venue does not play (a clearing house, a broker to its client, a custodian). Not filed; see "Not the venue's role" |
| n/a | The message does not exist in that version |

**The ports.** Port A is order entry (`ArtioMarketAcceptor`), port B is market data
(`MdArtioSessionHandler`), and the admin port is the operator's FIX interface (Feature 021, FIX 4.4
only). Drop copy has a port and engine of its own (port C, Feature 017); the order-entry port
refuses a drop-copy session.

**How port A routes a message.** `D`, `F`, `G` and `q` go to the session's dialect, which declares
them in `OeCapabilities` (Feature 040). SP2 also declares `BE` in and `BF` and `CB` out. Every other
message type goes to the acceptor itself, whatever the version: a message type gated by the
feature catalog and turned off gets a `35=j` with the catalog's text, and one that nothing handles
gets `35=j`, `380=3` (`ArtioMarketAcceptor.dispatchOtherMessage`). Outbound messages that the
acceptor builds with the FIX 4.4 encoders are framed again for an SP2 session (`8=FIXT.1.1`,
`1128=9`; `FixtEncodedMessage`, `OeOutboundSender`).

**Binary order entry** (FIXP over SBE, Feature 042) has `D`, `F`, `G`, `q` in and `8`, `9`, `r`, `j`
out, with FIX 4.4 values, and nothing else (`features/042-binary-order-entry/design.md`, the
templates). It is not counted below; binary plugins are #414.

## Order entry

| Message | FIX 4.4 | SP2 | Task | Source |
|---------|---------|-----|------|--------|
| `D` NewOrderSingle | Built | Built | fields below | Feature 040 design §6.2 |
| `F` OrderCancelRequest | Built | Built | | Feature 040 design §6.2 |
| `G` OrderCancelReplaceRequest | Built | Built | #220 (a replace that changes nothing; the check is shared, so both versions: comment) | Feature 040 design §6.2 |
| `8` ExecutionReport | Built | Built (`TrdMatchID` 880 where 4.4 has 571) | fields below | `api-contracts.md`, "Trade ids" |
| `9` OrderCancelReject | Built | Built | | `Fix50Sp2OeEncoders` |
| `j` BusinessMessageReject | Built | Built | | `api-contracts.md`, reject tables |
| `q` OrderMassCancelRequest | Partial: types 1 and 7 only | Partial: types 1 and 7 only; Parties, TargetParties, 1300 and 1301 refused | #480, #481, #447 | Feature 040 design §6.3 |
| `r` OrderMassCancelReport | Built | Built (with 1369) | | Feature 040 design §6.3 |
| `AF` OrderMassStatusRequest | Partial: `MassStatusReqType` (585) is not read; the answer is every open order of the session, filtered by `Symbol` only | Same (outside the dialect, FIX 4.4 decoder, answered through the session's encoder) | #553, #496 | `ArtioMarketAcceptor.handleMassStatus`; ADR 036 amendment 1 |
| `H` OrderStatusRequest | Missing | Missing | #553 | No handler: `35=j 380=3`. Feature 035's rules and `api-contracts.md` assume it exists |
| `E` NewOrderList | Missing | Missing | #68 (one-cancels-other), #69 (bracket) | Catalog `OCO` unimplemented |
| `K` ListCancelRequest, `L` ListExecute | Missing | Missing | #68 (comment) | |
| `M` ListStatusRequest, `N` ListStatus | Missing | Missing | #68 | |
| `AB` NewOrderMultileg, `AC` MultilegOrderCancelReplace | Missing | Missing | #31 | Catalog `MULTILEG` unimplemented |
| `s` NewOrderCross, `t` CrossOrderCancelReplaceRequest, `u` CrossOrderCancelRequest | Missing | Missing | #31 (comment for `t`, `u`) | Catalog `CROSS` unimplemented |
| `DS` CrossRequest, `DT` CrossRequestAck | n/a | Missing | #31 (comment) | |
| `CA` OrderMassActionRequest, `BZ` OrderMassActionReport | n/a (the admin port takes them as an extension of its FIX 4.4 dictionary, for the operator) | Missing for participants | #418 (participants' mass actions) | Feature 034 requirements ("operator only"); `ArtioAdminHandler` |
| `BN` ExecutionAck | n/a | Missing | #560 | |
| `Q` DontKnowTrade | Missing | Missing | #560 | |
| `DJ` MassOrder, `DK` MassOrderAck | n/a | Missing | #564 | |
| `BE` UserRequest, `BF` UserResponse, `CB` UserNotification | `BE`, `BF`: not on port A (`35=j`); `CB`: n/a | Built on a session with the throttle extension (T-0376); `35=j` on any other | | Feature 027 Rules TX-1 to TX-8 |

### The fields of `D`, `F`, `G` and `q`

SP2 refuses, rather than ignores, a field that could change how or when an order trades (Feature
040 design §6.2): `D` gets a `35=8` with `103=11`, `G` a `35=9` with `102=99`, and the text
`Unsupported on FIX 5.0 SP2: <name> (<tag>)`. FIX 4.4 ignores most fields it does not read. **The complete list of what SP2 refuses, by message, is
`market-session/src/main/resources/fixoe/fix50sp2-refused-fields.txt`** (checked against the
dictionaries by `Sp2CompletenessTest`); every field it refuses on `D` or `G` is in a row below.
"Ignored" below means taken without effect and without an error.

| Field or value | FIX 4.4 | SP2 | Task |
|----------------|---------|-----|------|
| `OrdType` 1, 2, 3, 4 | Built | Built | |
| `OrdType` M, C (the venue's MOO and MOC) | Built (with `59`=2 or 5) | Refused (other meanings in SP2; auctions use 1 or 2 with `59`=2 or 7) | Decided: Feature 040 design §6.2 |
| `OrdType` P (pegged) and the PegInstructions | Built (1094 and 1096 as venue extensions) | Refused | #479, #478, #70 |
| `OrdType` 6 (trailing stop) | Refused | Refused | #66 |
| `OrdType` D (previously quoted) | Refused | Refused | #315 |
| `TimeInForce` 0, 1, 2, 3, 4, 6 | Built | Built | |
| `TimeInForce` 5 and 7 (at the close) | 5 taken as at-close (non-standard); 7 refused | 7 taken; 5 refused | #337 |
| `TimeInForce` 8, 9, A, B, C | Refused (a non-digit read as Day) | Refused | #446 |
| `ExecInst` G, 6, E, F and cancel-if-not-best (`d` on 4.4, `Z` on SP2) | Built | Built | |
| `ExecInst` S (suspended) | Partial: taken, but never acknowledged, and a cancel neither answers nor closes it (`RELEASES.md` tells clients not to use it) | Same | #496 |
| `ExecInst` peg and ISO values (L, M, O, P, R, T, W, a, f) | Refused | Refused | #420, #479 |
| `Side` 1, 2 | Built | Built | |
| `Side` 5, 6 (short sales) | Refused (catalog `SELL_SHORT` unimplemented) | Refused | #26, #527, #489 |
| `PriceType` (423) | Built: 1 and 2 by the instrument's price basis, 4 and 5 on percentage-of-par instruments; the rest refused (13 to 19 until the specification says how a price is written with them) | Same | #482 |
| `QtyType` (854), `ContractMultiplier` (231) on `D`, `G` | Built: 1 on every instrument, 0 where the contract multiplier is 1; the rest refused, and a 231 other than the instrument's multiplier refused. Ignored on `R` (#567) | Same | #483 |
| `TargetStrategy` (847) | Ignored | Refused | #484 (comment) |
| `TradingSessionID` (336), `TradingSessionSubID` (625) on `D`, `G` (the `NoTradingSessions` group) | Built: one entry; 336=1 (the venue's one session); 625=2 as at-the-opening and 4 as at-the-close, with a time in force of Day or the auction's own and not on a pegged order; every other value and shape refused. Refused on `q` | Same | #485; #581 (replacing an auction order); #583 (FIX 4.4: a group after an unreadable field is lost) |
| Parties (453, 448, 447, 452) on `D`, `G` | Ignored | Refused (452) | #486 (comment) |
| TargetParties (1461 to 1464, 1818, 2433 to 2435) and `MarketSegmentID` (1300) on `D`, `G` | n/a | Refused | #486 (comment) |
| StrategyParameters (957 to 960) | n/a | Refused | #484 (comment) |
| Parties, TargetParties, 1300, 1301 on `q` | n/a (not in FIX 4.4's `q`) | Refused | #480 |
| `MaxFloor` (111) | Built (iceberg) | Built when 1138 is absent | |
| `DisplayQty` (1138) | n/a | Built | |
| Other DisplayInstruction fields (1082 to 1088, 1608) | n/a | Refused | #566 |
| `MinQty` (110) | Built (#495: an unreadable value is misread) | Built | #495 |
| `MinQtyMethod` (1822) | n/a | Refused | #566 |
| `ExpireTime` (126), `ExpireDate` (432) | Built; 126 never echoed on `8` | Built; 126 never echoed | #559 |
| `Account` (1) | Built | Built | #382 |
| `HandlInst` (21) | 1 only | 1 only | |
| `OrderCapacity` (528) | Ignored | Ignored | #566 |
| `OrderRestrictions` (529) | Ignored | Refused | #566 |
| `CashOrderQty` (152) | Ignored | Taken as a missing 38 | #566 |
| `SettlType` (63), `SettlDate` (64) | Ignored | Ignored | #566 (#359 is the RFQ's) |
| `TransactTime` (60) | Never read | Never read | #334 (comment: both versions) |
| `DiscretionInst` (388) and the discretion fields | Ignored | Refused | #67 |
| Self-match prevention fields (2362, 2964) | n/a | Refused | #27 |
| TriggeringInstruction (1100 to 1114, 1628) | n/a | Refused | #566 |
| `OrderOrigination` (1724 to 1726) | n/a | Ignored | #566 |
| Price protection: `MatchIncrement` (1089), `MaxPriceLevels` (1090), `PriceProtectionScope` (1092), `MaximumPriceDeviation` (2676), ValueChecks (1868 to 1870) | n/a | Refused | #570 |
| Auctions and exposure: `AuctionType` (1803), `AuctionAllocationPct` (1804), `AuctionInstruction` (1805), `ExposureDuration` (1629), `ExposureDurationUnit` (1916) | n/a | Refused | #571 |
| Matching and disclosure: MatchInst (1624 to 1627, 1673), DisclosureInstructions (1812 to 1814), OrderAttributes (2593 to 2595), TrdRegPublications (2668 to 2670) | n/a | Refused | #572 |
| References and ownership: `RefOrderID` (1080), `RefOrderIDSource` (1081), `RefClOrdID` (1806), `ReleaseInstruction` (1810), `ReleaseQty` (1811), `DuplicateClOrdIDIndicator` (2829), `OrderOwnershipIndicator` (2679), `CurrentDisplayPrice` (2828), `CopyMsgIndicator` (797), `ExDestinationType` (2704) | n/a | Refused | #573 |
| Fixed income and FX: Stipulations (232 to 234), RateSources (1445 to 1448, 2412), `TradePriceNegotiationMethod` (1740), `UpfrontPriceType` (1741), `UpfrontPrice` (1742), `FXBenchmarkRateFix` (2796) | Stipulations on `D`: ignored; the rest n/a | Refused | #574 |
| `ThrottleInst` (1685) | n/a | Built: chooses the action of a message over the limit (T-0376) | |
| A repeated field | The last value is used | Refused | #499 |
| An unreadable number | Misread (`44=1.2.3` as 12.3) | Refused | #495 |
| Text over 64 bytes (`ClOrdID`, `OrigClOrdID` and the rest) | Cut to 64, so a longer `OrigClOrdID` can name another of the participant's orders | Same | #508 |
| A data field's text read as fields | Yes | No | #498 |
| `MassCancelRequestType` (530) other than 1 and 7 | `531=0`, `532=0` | Same | #481 |

### What `8`, `9` and `r` carry

| Field or value | FIX 4.4 | SP2 | Task |
|----------------|---------|-----|------|
| `ExecType` 0, F, 4, 5, 8, C, H, G, 9, I | Sent | Sent | |
| `ExecType` D (restated) | Not sent | Not sent | #559 |
| `ExecType` 6 and E (pending cancel, pending replace) | Not sent | Not sent | None: the venue answers a cancel or replace in one step, so it has no pending state to report |
| `ExecRestatementReason` (378) | Not sent | Not sent | #559, #27 (self-match cancels) |
| `MatchType` (574) | Not sent | Not sent | #559 |
| `AggressorIndicator` (1057) | n/a | Not sent | #559 |
| `LastLiquidityInd` (851) | Not sent | Not sent | #422 (comment: both versions) |
| `OrdRejReason` (103), `CxlRejReason` (102), `CxlRejResponseTo` (434) | Sent | Sent | `reject-code-mapping.md` |
| `ThrottleStatus` (1609) | n/a | Built: on the report that answers a request released from the throttle's queue (T-0376) | |
| `MassActionReportID` (1369) on `r` | n/a | Sent | |

## Market data, trading status and reference data

| Message | FIX 4.4 | SP2 | Task | Source |
|---------|---------|-----|------|--------|
| `V` MarketDataRequest | Partial: 263=0 (snapshot only) dropped with no answer. `MarketDepth` (264) is taken and ignored by decision (Feature 006 requirements; the constitution keeps per-subscriber depth out of v1) | Same | #557 | `MdArtioSessionHandler` |
| `W` MarketDataSnapshotFullRefresh | Built | Partial: `LastUpdateTime` (779), required on SP2's `W`, is not sent | #557 | ADR 035 §3 |
| `X` MarketDataIncrementalRefresh | Built | Built | #400 | ADR 035 |
| `Y` MarketDataRequestReject | Built | Built | | `api-contracts.md`, "Requests the venue refuses" |
| A message port B does not handle | Ignored, no `35=j` (`api-contracts.md` says `35=j`) | Same | #557 | `MdArtioSessionHandler.onMessage` |
| `RptSeq` (83) | At message level: the documented extension | Same; SP2 has it in each entry | Decided: ADR 035, amendment T-0215 | `api-contracts.md`, "One documented extension" |
| `e` SecurityStatusRequest | Partial: port A (and the admin port, as an operator's halt or resume), no 324 echo | Same | #345 (comment: both versions) | `ArtioSecurityStatusRequestHandler` |
| `f` SecurityStatus | Partial: no 324 or 325; 326 values 9, 20, 22 with other FIX meanings | Same | #345, #340 (comment: both versions); #436 (SBE) | |
| `g` TradingSessionStatusRequest | Admin port only; `35=j` on port A, ignored on port B | Same | #558 | `ArtioAdminHandler` |
| `h` TradingSessionStatus | Partial: a market-state change is sent as 340=6, which FIX defines as a rejected request (0, unknown, is sent for an unknown event) | Same | #558 | `MdFixAcceptorBridge` |
| `c` SecurityDefinitionRequest, `d` SecurityDefinition | Built, ports A and B | Port A built; port B sends the FIX 4.4 body under `FIXT.1.1` | #557 | Feature 041 |
| `x` SecurityListRequest, `y` SecurityList | Built (559 = 0 and 4) | Port A built; port B as for `d` | #557 | Feature 041 |
| `BK` SecurityListUpdateReport, `BP` SecurityDefinitionUpdateReport | n/a | Missing | #561 | Feature 041 (a change reaches market data at a restart) |
| `v` SecurityTypeRequest, `w` SecurityTypes | Missing | Missing | #561 | |
| `CN` SecurityMassStatusRequest, `CO` SecurityMassStatus | n/a | Missing | #561 | |
| `BI`, `BJ`, `BS` TradingSessionList | n/a | Missing | #562 | |
| `BT`, `BU`, `BV` MarketDefinition | n/a | Missing | #562 | |
| `DO` MarketDataStatisticsRequest, `DP` MarketDataStatisticsReport, `DR` MarketDataReport | n/a | Missing (ADR 035 §4: deferred, "no driver"; the SP2 drive is one) | #563 | ADR 035 §4 |
| `BW`, `BX`, `BY` application messages | n/a (4.4 replays by `35=V` with 1182, 1183) | Built on port B only | | ADR 035 §2 |
| `CC`, `CD`, `CE` StreamAssignment | n/a | Not the venue's | | |
| `z`, `AA`, `BR` DerivativeSecurityList | Decided | Decided | | Feature 041 requirements (spread and strategy instruments are out of scope); #31 |
| `B` News | Missing | Missing | #568 | |
| `6` IndicationOfInterest | Missing | Missing | #360 (comment: both versions) | |
| `7` Advertisement, `C` Email | Not the venue's | Not the venue's | | |

Indicative auction prices and imbalances: #331. The SBE market-data feed (Feature 037): #411, #415, #100.

## RFQ and quotes

RFQ runs on SP2 in both directions: inbound fields are read by tag and the groups walked for SP2,
and the outbound messages are the FIX 4.4 bodies framed for FIXT.1.1 (Feature 040 design §6.2;
`Fix50Sp2RfqSystemTest`).

| Message | FIX 4.4 | SP2 | Task | Source |
|---------|---------|-----|------|--------|
| `R` QuoteRequest, in and out | Built | Built | #380, #498 | ADR 047; `api-contracts.md` RFQ |
| `S` Quote, in and out | Built | Built | #498 | |
| `AG` QuoteRequestReject, in (a pass) and out | Built | Built | | |
| `AI` QuoteStatusReport | Built | Built; `QuoteRejectReason` (300) not sent | #567 | ADR 047 |
| `AJ` QuoteResponse, in and out | Built | Built | #315 (acceptance by `D`) | |
| `a` QuoteStatusRequest | Built (snapshot only) | Built | | |
| `Z` QuoteCancel | Partial: dealers only, 298 = 1 or 4; another 298 is taken as 1 | Same; not in the SP2 system test | #32 (other scopes), #567 (refusal, test) | `ArtioQuoteTranslator` |
| `QuoteType` (537) 2 on a Quote | Taken as tradeable, not refused | Same | #567 | `RfqRefusals` |
| `i` MassQuote, `b` MassQuoteAcknowledgement | Missing | Missing | #32 | Catalog `MASS_QUOTE` unimplemented |
| `CW` QuoteAck | n/a | Missing | #567 (with #32, whose scope has a per-quote acknowledgement) | |
| `AH` RFQRequest (a liquidity provider subscribes to quote requests) | Missing | Missing | #575 | The venue sends no `AH` and uses `RFQReqID` (644) for a list's id (`api-contracts.md` RFQ); nothing decides against taking it |
| `8` fills, `j` | Built | Built | | |

## Drop copy, trade capture and user messages

| Message | FIX 4.4 | SP2 | Task | Source |
|---------|---------|-----|------|--------|
| Drop-copy session | Built | Missing: drop copy is FIX 4.4 whatever the default dialect | #554 | `api-contracts.md`, drop copy |
| `AE` TradeCaptureReport | Partial: new trades only (487=0); no bust or correction report; #382 | Missing (no SP2 drop copy) | #555, #554, #382, #474, #524; the legs of a multileg trade were #33's (not now) | Feature 017; Feature 022 requirements (487=1, 2 designed) |
| `8` copied on drop copy | Missing | Missing | #412, #416 | Feature 017 design sends trade reports only; the constitution puts every execution report of a firm in v1 (see below) |
| `AD` TradeCaptureReportRequest, `AQ` …RequestAck | Not now (participants); #537 decides the admin port's use for busts | Not now | #556 (closed), #537 | Feature 022 requirements |
| `AR` TradeCaptureReportAck | Not now | Not now | #556 (closed) | |
| Allocations `J`, `P`, `AS`, `AT`; confirmations `AK`, `AU`, `BH`; `T` SettlementInstructions | Not now | Not now | #33 (closed) | Catalog `ALLOCATION`, `CONFIRMATION` unimplemented (`SessionMsgTypeFeatureMap`) |
| `DC`, `DD` TradeMatchReport (to a central counterparty) | n/a | Decided: clearing submission waits for v2 | | Feature 029 requirements, Rule EOD-6a |
| `DW`, `DX` TradeAggregation | n/a | Not the venue's | | |
| `BE`, `BF` on the admin port | Partial: types 4 to 13; no target; type 30 not mapped | Decided: the admin port is FIX 4.4 | #201, #249 | Feature 021 requirements |
| `BC`, `BD` NetworkStatus | Not the venue's | Not the venue's | | |
| `BW`, `BX`, `BY` on port A | n/a | Not the venue's (order entry recovers by the session's resend and the read-back, ADR 056) | | |

## Parties, risk and entitlements (SP2 only)

| Message | SP2 | Task |
|---------|-----|------|
| `CL`, `CM`, `CR`, `CS`, `CT`, `DE`, `DF`, `DG` PartyRiskLimits | Missing | #419 |
| `CF`, `CG`, `CK` PartyDetailsList; `CX`, `CY` PartyDetailsDefinition | Missing | #565 |
| `CU`, `CV`, `CZ` PartyEntitlements; `DA`, `DB` PartyEntitlementsDefinition | Missing | #565 |
| `DH`, `DI` PartyAction (suspend or halt a party) | Missing (the operator's kill switch is the admin port's `BE` and `CA`) | #565, #418 |

## Not the venue's role

The venue is an exchange: it matches, reports trades and publishes market data. It is not a
clearing house, a custodian or a participant's broker; settlement output is a file (Feature 029,
Rule EOD-6a) and clearing submission waits for v2 (Feature 029 requirements). These messages are
not filed:

- `BM`, `DU`, `DV` (allocation alerts). The allocations and confirmations themselves are "not now" (above).
- Settlement `AV`, `BQ`; positions `AL`, `AM`, `AN`, `AO`, `AP`, `BL`; `AW` AssignmentReport;
  `BO` ContraryIntentionReport; collateral `AX`, `AY`, `AZ`, `BA`, `BB`, `BG`, `DQ`; margin `CH`, `CI`,
  `CJ`; `CQ` AccountSummaryReport; position transfer `DL`, `DM`, `DN`; pay management `DY`, `DZ`,
  `EA`, `EB`; registration `o`, `p`: a clearing house's or a custodian's.
- `k` BidRequest, `l` BidResponse, `m` ListStrikePrice: program trading between a client and its
  broker.
- `7` Advertisement, `C` Email: a broker's messages to its clients.
- `BC`, `BD` NetworkStatus, `CC`, `CD`, `CE` StreamAssignment: between networks and price
  distributors.
- `DW`, `DX` TradeAggregation: a clearing service's.

## Where the documents and the code disagree

- `OrderStatusRequest (35=H)` is assumed by Feature 035's rules and tests and by `api-contracts.md`,
  but nothing handles it (#553 builds it).
- `api-contracts.md` (the catalog table) promises `35=j`, `380=6` for a `CA` on a participant
  session with `MASS_ACTION` on. `SessionMsgTypeFeatureMap.isAdminOnly` is never called, so the
  answer is `380=3` (#569).
- `api-contracts.md` gives `103=8` for a turned-off `TimeInForce`; the code sends `103=11` (#569).
- Port B ignores a message it does not handle, where `api-contracts.md` says `35=j` (#557).
- The constitution puts a drop copy of every execution report of a firm in v1; Feature 017's design
  sends trade reports only. #412 builds the copy of execution reports.

## Tasks filed by T-0552

Each covers FIX 4.4 and SP2, as far as the message exists in each.

| Issue | Task |
|-------|------|
| #553 | Order status: `OrderStatusRequest` (`35=H`), and the scopes of `OrderMassStatusRequest` (`35=AF`) |
| #554 | Drop copy on FIX 5.0 SP2 sessions |
| #555 | Drop copy reports busts and corrections (`487` 1 and 2) |
| #556 | Participants ask for their trade reports (`AD`, `AQ`) and acknowledge them (`AR`). Closed unbuilt: not now (#576) |
| #557 | The market-data port: `35=j` for what it does not handle, an answer to a snapshot-only request, SP2 bodies for `d` and `y`, and the required `LastUpdateTime` on SP2 |
| #558 | Trading session status for participants (`g`), and the right `TradSesStatus` for a market-state change on `h` |
| #559 | Execution reports: restatements, `MatchType`, `AggressorIndicator`, `ExpireTime` |
| #560 | Participants acknowledge execution reports (`BN`) and refuse them (`Q`) |
| #561 | Reference data: security types, security mass status, and list and definition updates |
| #562 | Trading session list and market definition |
| #563 | Market data statistics and reports (`DO`, `DP`, `DR`) |
| #564 | MassOrder (`DJ`, `DK`) |
| #565 | Party details, entitlements and party actions |
| #566 | Order fields: 528, 529, 1822, 152, 63, 64, DisplayInstruction, TriggeringInstruction, OrderOrigination |
| #567 | RFQ: refuse the quote values the venue does not handle, `QuoteRejectReason`, `QuoteAck` |
| #568 | Venue announcements as `News (35=B)` |
| #569 | `api-contracts.md` and the code disagree on two refusals |
| #570 | Price protection on orders: 1089, 1090, 1092, 2676, ValueChecks |
| #571 | Auction instructions and exposure duration on orders |
| #572 | Matching and disclosure instructions, order attributes and trade publication flags on orders |
| #573 | Order references, release and ownership fields |
| #574 | Fixed income and FX order fields: Stipulations, RateSources, upfront price, FX benchmark |
| #575 | RFQRequest (`AH`): liquidity providers subscribe to quote requests |
