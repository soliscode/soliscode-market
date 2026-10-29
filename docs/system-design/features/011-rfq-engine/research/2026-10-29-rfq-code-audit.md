> Research note for T-0299, 2026-10-29: the RFQ code against Feature 011 at master 03ffe0e5 (release 0.1.24). File:line references are to that commit. Not maintained: the roadmap's tasks change the code it describes.

# RFQ implementation audit (Feature 011) — code vs design

Scope: `market-rfq`, the RFQ paths in `market-session`, wiring in `market-app`, the SBE schema, and the RFQ system tests. Read-only audit; no files edited and no git or `mvn install` run. All paths are relative to the repository root.

Legend: **WIRED** = implemented and reachable from FIX in the running venue. **NOT-WIRED** = engine code exists but nothing calls it or it never reaches the wire. **NOT IMPL** = no code. Test column: U = unit test in `market-rfq`; S = system test over FIX (`market-system-tests`); — = none.

## Summary table

| Rule group | Status | Tests | Key evidence |
|---|---|---|---|
| RF-FIX (dedicated RFQ port) | NOT IMPL | — | `rfqPort` is bound (`ArtioProperties.java:202-218`, `application.yml:187`) but no acceptor uses it. RFQ messages are dispatched on the order-entry acceptor (`ArtioMarketAcceptor.java:1019-1034`), and the system tests send RFQ over `artioOrderEntryClient` (`RfqSystemTest.java:38`). |
| RF-QSR (QuoteStatusRequest 35=a) | NOT IMPL | — | 35=a is only feature-gated (`SessionMsgTypeFeatureMap.java:47`); otherwise it hits "Unsupported message type" (`ArtioMarketAcceptor.java:1044-1048`). There is no `RfqStateCache` (grep finds none). |
| RF-WF (multi/single dealer, dealer list) | partial | — | No dealer list is decoded from the QuoteRequest (`ArtioFixDecoders.java:161-237`). Fan-out always goes to the configured allowlist (`RfqProcessor.java:62-66`). |
| RF-TM (ORDER/RFQ/BOTH) | WIRED | S (MSFT is `BOTH`) | `PreTradeValidator.java:952-957` (QuoteRequest), `PreTradeValidator.java:1251-1256` (NOS on an RFQ-only instrument). The reject is an ExecutionReport, not 35=AG (see Q3). |
| RF-PR (participant roles) | NOT IMPL | — | `ParticipantRole` is never referenced in main code. Any session can send R, S, Z or AJ. |
| RF-D-1 (duplicate QuoteReqID) | NOT IMPL | — | `quoteReqIdToRfqId.put` overwrites silently, keyed globally rather than per session (`ArtioFixTranslator.java:1093-1096`). |
| RF-D-2 (concurrent per requester+instrument) | NOT IMPL | — | No code, and no property in `RfqProperties`. |
| RF-7 (zero eligible dealers → 35=AG) | NOT IMPL | — | `open()` claims a processor and arms the window even when the dealer list is empty (`RfqEngine.java:207-214`, `RfqProcessor.java:60-66`). |
| RF-LC requester ack (QSR 16 on NEW_RFQ) | NOT IMPL | — | `open()` publishes only dealer broadcasts (`RfqProcessor.java:51-67`). |
| RF-LC dealer invitation (QSR 10) | WIRED (degraded) | S | `ArtioRfqResponsePoller.java:256-261` sets only QuoteReqID (the internal rfqId) and 297=10. There is no Symbol, Side, Qty or Text. |
| RF-LC eager EXPIRED | NOT IMPL | — | Nothing checks "all dealers terminal". `onQuoteExpired` expires the RFQ only from `QUOTES_PRESENTED` (`RfqProcessor.java:281-286`). |
| W-1 timer | WIRED | U, S | `QuoteWindowManager.java:58-70`, `RfqTimerThread.java`, `RfqProcessor.java:262-267`. |
| W-1 ExpireTime override + cap | NOT-WIRED | U only | Tag 126 is not decoded. `openWindow(rfqId, instrumentId, 0)` hard-codes 0 (`RfqProcessor.java:60`). The cap is a hard-coded 300 s (`RfqConfiguration.java:70,301`), not `max-timer-seconds`. |
| W-2 min-dealer | WIRED | U, S | `MinDealerWindowStrategy`, `PerInstrumentWindowStrategy.java:62-82`; `RfqMinDealerWindowSystemTest`, `TopologyCRfqMinDealerWindowSystemTest`. The startup WARNs are not implemented (`MarketConfigValidator` has no such check). |
| W-3 requester close | NOT IMPL (behaves as TIMER) | — | The strategy exists, but HIT_LIFT/COUNTER in OPEN is rejected (`RfqProcessor.java:152-157`), so nothing can close the window early. |
| W-4 first response | partial | U | `FirstResponseStrategy`. The single-dealer validation is not implemented. Under `PerInstrumentWindowStrategy`, FIRST_RESPONSE waits for `RFQ_MIN_DEALERS` quotes (`PerInstrumentWindowStrategy.java:69-76`). |
| Q-S-1 quote within window | WIRED (degraded) | U | `RfqProcessor.java:79-83`. The rejection QSR has 297=5 but no Text (the publisher drops it, `RfqEventPublisher.java:63-68,167-170`). |
| Q-S-1 allowlist / invited check on Quote | NOT IMPL | — | No check that the quoting session was invited or is allowlisted (`ArtioFixTranslator.java:1121-1167`, `RfqProcessor.java:76-118`). |
| Q-S-2 single active quote / update | NOT-WIRED (config) | U | Logic is in `QuoteCollector.java:71-89`, but `allowDealerQuoteUpdate=false` is hard-coded (`RfqConfiguration.java:261`), against the documented default of `true`. |
| Q-S-3 dealer withdrawal (QuoteCancel) | NOT IMPL (and a bug) | — | Every QuoteCancel cancels the whole RFQ: `fromRequester = ... \|\| true` (`RfqEngine.java:254-260`). A dealer's QuoteCancel kills the requester's RFQ. QuoteID and QuoteCancelType on 35=Z are not decoded (`ArtioFixDecoders.java:331-360`). |
| Q-S-4 dealer pass (297=11 on 35=S) | NOT-WIRED | U (collector) | `QuoteCollector.passByDealer` is never called. Tag 297 is not decoded on Quote. |
| Q-S-5 two-sided / one-sided | NOT IMPL (and a bug) | — | No side validation. A one-sided bid-only quote on a buy RFQ has ask=0, ranks best (`BestPriceStrategy` ascending ask), and executes at price 0 (`RfqProcessor.java:434-436`). Price 0 passes `validateRfqPrice` (`PreTradeValidator.java:1071-1073`). |
| Q-S-6 ValidUntilTime | NOT-WIRED | U (monitor) | Tag 62 is not decoded. `addOrReplace(..., 0 /* validUntilTime */ ...)` (`RfqProcessor.java:99-102`). `PerQuoteExpiryMonitor.schedule` is never called. |
| QT-1 QuoteType policy | partial | U, S (`RfqQuoteTypeSystemTest`) | The default is honoured (`RfqConfiguration.java:93-99`). `require-dealer-specification` is hard-coded false (`RfqConfiguration.java:91`) and not a property. Values other than 0/1/2 are not rejected (`QuoteEntry` treats any non-zero as tradeable). |
| QT-2 indicative not executable | WIRED | U, S | `RfqProcessor.java:159-164`. The text says "Quote no longer active" rather than "indicative only", and Text is dropped on the wire anyway. |
| QP-1 ranking | NOT-WIRED (EXPLICIT); AUTO_BEST only | U | `QuoteSelector` is used only in `autoExecuteBest` (`RfqProcessor.java:356`). WEIGHTED weights are hard-coded 0.7/0.3 (`RfqConfiguration.java:393`). |
| QP-2 quote presentation | NOT-WIRED | — | `publishQuotePresented` is never called (grep). The poller would send 297=0 with no price or size (`ArtioRfqResponsePoller.java:277-285`). |
| QP-3 select any tradeable | WIRED | S | `onHitLift` takes any QuoteID. The requester must learn the QuoteID out of band: the tests hard-code "7001" (`RfqSystemTest.java:46,61-63`). |
| TE-1 EXPLICIT HIT_LIFT | WIRED (degraded) | U, S | `RfqProcessor.java:149-188`. The ER is thin (see Q3). The winner's ER is misrouted under ANONYMOUS/POST_TRADE (below). |
| TE-2 AUTO_BEST | NOT-WIRED | U (FirstResponse only) | `autoExecuteBest` sends no ERs and no non-winner notices (`RfqProcessor.java:348-373`). On TIMER-window expiry `onTimerExpiry` never calls `autoExecute`, so the RFQ stalls in QUOTES_PRESENTED (`RfqEngine.java:292-310` against `RfqEngine.java:242-245`). |
| TE-3 quote no longer valid | WIRED | U | `RfqProcessor.java:159-164`. |
| TE-4 quantity matching | NOT-WIRED | U (EXACT) | The policy is hard-coded EXACT (`RfqConfiguration.java:264`). `resolveExecQuantity` always returns requestedQuantity (`RfqProcessor.java:438-441`), so DEALER_QUANTITY and MINIMUM cannot work even if configured. |
| TE-5 done-away / non-winner | WIRED | S (Topology C; Topology A `@Disabled`) | `RfqProcessor.java:420-432` → `ArtioRfqResponsePoller.java:308-318`. Non-winners with done-away=false get **297=8 (Query)**, not 7 (`RfqEventPublisher.java:176-179` publishes event 2, status 8, and `buildQuoteStatusUpdate` echoes it). |
| TE-6 requester PASS | WIRED | U | FIX 6 → engine 6 → `onRequesterPass` (`ArtioFixTranslator.java:1243-1247`, `RfqEngine.java:283`). The requester gets no confirmation. Dealers get 297=8 (above). |
| TE-7 COVER | NOT IMPL | — | FIX 4 → engine 4 → "Unknown QuoteRespType" warn log (`RfqEngine.java:284`). Nothing goes on the wire. |
| TE-8 selection timeout | NOT-WIRED | U | `SelectionTimeoutMonitor.arm` is never called. `closeWindow` does not arm it (`RfqProcessor.java:131-140`). The config also substitutes 10 s for 0 (`RfqConfiguration.java:266-267`). |
| TE-9 unsupported QuoteRespType | NOT IMPL (contradicted) | U contradicts the spec | 5 (DoneAway) is treated as PASS (`RfqEngine.java:283`), and a unit test asserts this (`RfqEngineEndToEndTest.should_cancelRfq_whenRequesterSendsDoneAway`). 3 and 7 are logged only, with no BMR. A missing 694 defaults to 0, which is HIT_LIFT (`ArtioFixTranslator.java:1241-1247`). |
| TE-10/10a premature HIT_LIFT | partial | U | The reject is QSR 297=5 to the requester (`RfqProcessor.java:152-157`), not BMR 35=j. |
| NEG-0 / NEG counter | NOT-WIRED (mostly) | U | `allow-negotiation` is not a property; `allowNegotiation = executionMode==EXPLICIT`, so it is **on by default** (`RfqConfiguration.java:262`). The counter relay goes out as 297=6 (RemovedFromMarket) with no price (`RfqEventPublisher.java:146-150`). A dealer's updated quote never returns the RFQ to QUOTES_PRESENTED. The negotiation timer is never armed. The negotiation timeout expires the RFQ instead of reverting it (`RfqProcessor.java:305-315`). |
| TC terminal cleanup | partial | U | Active-quote dealers are notified. INVITED dealers without a quote are not notified (TC-7): `forEachActiveDealer` iterates quotes only (`QuoteCollector.java:190-196`). The requester gets no notice on cancel or pass. |
| DC-1 requester disconnect | NOT IMPL | — | `onDisconnect` runs only order CoD (`ArtioMarketAcceptor.java:852-870`). RFQs stay open, and the pool slot leaks in EXPLICIT mode with no selection timer. |
| DC-2 dealer disconnect CoD | NOT-WIRED | — | `RfqProcessor.onDealerWithdrawAll` is never called. There is no `WithdrawAllQuotes` command type (`RfqCommandType.java`). |
| DC-3 PendingWithdrawAll logon gate | NOT IMPL | — | No code. |
| MD-1 trade print | NOT-WIRED | — | `RfqTradeReporter` is built with a null queue (`RfqConfiguration.java:220-229`), and no `MutableFillEvent` consumer exists outside market-rfq. |
| MD-2 quote privacy | trivially satisfied | — | Nothing RFQ-related reaches market data at all. |
| MD-3 LastTradePriceCache RFQ slot | NOT-WIRED | — | `LastTradePriceCache.updateRfq` (`LastTradePriceCache.java:45`) has no callers. |
| RH-01..RH-12 HA/recovery | NOT IMPL (scaffolding only) | U (tracker, lease holder) | All topologies use `InProcessTransport` and `InMemoryLeaseManager` (`TopologyAConfiguration.java:130-150`, `TopologyBCConfiguration.java:165-192`). `RfqTimerStateTracker` and `RfqLeaseHolder.tryAcquire` are never used. `RfqCommandConsumer`'s B/C fallback is an orphan queue nobody writes to (`RfqConfiguration.java:127-128`). |
| AC-RFQ-87 pool exhaustion | WIRED (wrong message) | U | `publishReject` → event 5 → **QSR 297=7 Expired** (`RfqEventPublisher.java:157-160`, `ArtioRfqResponsePoller.java:308-318`), not 35=AG. |
| Startup validator rules (AUTO_BEST+INDICATIVE FATAL, done-away WARNs, AUTO_BEST+W-3, WEIGHTED weights…) | NOT IMPL | — | `MarketConfigValidator` RFQ checks cover only the per-instrument quote-window duration and the legacy flag (`MarketConfigValidator.java:799-804,880-883`). |

Bottom line: on the wire today, one EXPLICIT, TIMER or MIN_DEALER, single-instrument RFQ can be opened, invited, quoted, hit (with a QuoteID the requester learns out of band), cancelled by anyone, or left to expire. Most of the rest of Feature 011 is either engine-only or absent.

---

## Q1. Rule-by-rule classification

See the table above. Notes on test coverage:

- **System tests over FIX.** These are `RfqSystemTest` (Topology A, 5 tests, `rfq_doneAwayResponse_handled` `@Disabled` at `RfqSystemTest.java:164-171`), `TopologyCRfqSystemTest` (5 tests), `RfqMinDealerWindowSystemTest` and its Topology C port, `PerInstrumentRfqWindowSystemTest`, and `RfqQuoteTypeSystemTest`.
  - The tests assert mostly that *a* message of a type arrived (`assertThat(broadcast).isNotNull()`, `awaitMessage("8")`), not its contents. Examples: `RfqSystemTest.java:43-44,55,67,89,108`.
  - The anonymization test passes trivially, because no dealer identity is ever sent to the requester (`RfqSystemTest.java:150-158`).
  - No system test checks the dealer's ER.
- **The design's own acceptance footnote is stale.** `requirements.md:704` (`[^p9-deferred]`) lists five wiring gaps, and three are now closed:
  - a translator exists (`ArtioFixTranslator.java:1041-1268`);
  - events are queued (`RfqEventPublisher.java:181-189`);
  - the engine thread is started (`RfqConfiguration.java:329-335`).
- **Unit tests.** There are 182 tests across 28 classes in `market-rfq/target/surefire-reports` (an existing report; this audit did not re-run the build).
  - They exercise the engine with engine-level codes, so they cannot catch the FIX-mapping bugs below.
  - One unit test enshrines a spec violation: `RfqEngineEndToEndTest.should_cancelRfq_whenRequesterSendsDoneAway` treats QuoteRespType 5 as PASS, against TE-9 and AC-RFQ-72.

Additional engine-level defects found while classifying:

1. **No ownership or authorization on any RFQ action.**
   - `onQuoteResponse` and `onQuoteCancel` never compare `command.sessionId()` with `requesterSessionId` (`RfqEngine.java:248-290`).
   - `resolveRfqId` accepts the numeric internal rfqId (`ArtioFixTranslator.java:1291-1305`), and every invited dealer receives that id as QuoteReqID.
   - So a dealer can send 35=AJ HIT_LIFT or 35=Z for an RFQ it was invited to. The trade's "requester" leg still goes to the original requester.
2. **QuoteReqID collisions across sessions.** `quoteReqIdToRfqId` is one global map (`ArtioFixTranslator.java:141-147,1094`). Requester B reusing requester A's QuoteReqID silently repoints A's later AJ or Z messages at B's RFQ.
3. **Misrouted winner fill under ANONYMOUS (the default) and POST_TRADE.** The dealer-leg ER goes to `quoteId & 0xFFFF` (`AnonymousStrategy`, `RfqProcessor.java:180-183`), which is a real session id space (`allocateSessionId`, `ArtioMarketAcceptor.java:1608-1622`).
   - If no session has that id, the poller's `resolveByFirmId` fallback (`ArtioRfqResponsePoller.java:213-221`) can match a **firm id**. The fill can then reach an unrelated participant.
   - Otherwise it waits 5 s and is dropped (`ArtioRfqResponsePoller.java:150-155`).
   - POST_TRADE's `shouldDisclose(TRADE_EXECUTION)` is true, so POST_TRADE routes correctly. Only ANONYMOUS misroutes.
   - Correction to the known issue: POST_TRADE is not dropped. ANONYMOUS is misrouted rather than merely dropped.
4. **`AnonymizationFilter.removeAll` clears the whole map** on any RFQ's release (`AnonymizationFilter.java:65-67`). This is harmless today only because `register()` is never called.
5. **Two-way RFQs.** Side absent maps to 2 (`ArtioFixTranslator.java:1090`). `resolveExecPrice` treats every side other than 0 as sell (bid), and the ER maps side 2 to '2'. Side (54) on QuoteResponse is not decoded, so the requester cannot choose a direction. A two-way RFQ always executes as "requester sells".
6. **Pool leak.** With EXPLICIT mode, no selection timer and no DC-1, an RFQ whose requester walks away stays in QUOTES_PRESENTED forever and holds an `RfqProcessor` slot (`RfqProcessorPool.java`). The documented Topology A fallback allocation is not implemented.

## Q2. Downstream of an RFQ trade

| Destination | Reached? | Evidence |
|---|---|---|
| (a) Sequencer, command log, event journal (ADR 045) | **No** | The RFQ transport is `InProcessTransport` in every topology (`TopologyAConfiguration.java:130-133`, `TopologyBCConfiguration.java:167-172`). `market-sequencer` has zero RFQ references. No Java SBE codec exists for `RfqCommand` or `RfqEvent`: the schema is at `market-messages.xml:157-192`, and grep finds no `RfqEventEncoder` or `RfqCommandEncoder`. ADR 045 mentions RFQ only as a client-send path that "is logged and dropped" on Artio refusal (`045-outbound-event-journal.md:48`). ExecID is `System.nanoTime()` (`ArtioRfqResponsePoller.java:291`), not journal-derived. |
| (b) Audit trade records | **No** | `market-audit/src/main` has no RFQ references. Audit consumes matching events only. |
| (c) EOD settlement | **No** | `market-eod/src/main` has no RFQ references. Settlement reads the matching event log (`SettlementEventLog`, ADR 045 §context), which RFQ never writes. |
| (d) Drop copy / TradeCaptureReport | **No** | `DropCopyDispatcher` and `ArtioTradeCaptureReportBuilder` are fed from the matching outbound path. The RFQ ER is sent directly by `ArtioRfqResponsePoller` via `SessionOutboundWriter` (`ArtioRfqResponsePoller.java:245-252`). DC-1's promised TCR (`requirements.md:498`) does not exist. |
| (e) Market-data trade print / last trade price | **No** | The fill queue is null (`RfqConfiguration.java:220-229`). `MutableFillEvent` and `returnToPool` have no consumer outside market-rfq. `LastTradePriceCache.updateRfq` has no callers. `market-marketdata` has no RFQ code (only FIX44.xml dictionary entries). |
| (f) Event feed | **No** | `market-event-feed-core` and `market-event-feed` have zero RFQ references. They tail the Chronicle event log only. |
| (g) Daily volume, positions, notional, pre-trade risk | **No** | `PositionFillHandler.onFill` → `positionStore` and `dailyVolumeStore` is driven only by `ArtioOutboundEventPoller` (matching events, `ArtioOutboundEventPoller.java:814`). The RFQ pre-trade check (`PreTradeValidator.validateRfqQuoteRequest`, `PreTradeValidator.java:949-991`) covers trading mode, firm suspension, kill switch, instrument state and market open. It has no role, notional, credit, position or daily-volume checks. RF-6 rate limiting is explicitly skipped (`PreTradeValidator.java:984-988`). Quotes and responses get only price-tick and min/max checks (`PreTradeValidator.java:1066-1088`). The dealer leg gets no check at all. |
| (h) Recovery after restart / HA failover | **No** | All RFQ state is in memory: `RfqRegistry`, the translator maps at `ArtioFixTranslator.java:141-160`, and the timer `PriorityBlockingQueue` (`RfqTimerCommandPublisher`). A restart loses every in-flight RFQ and resets `rfqIdCounter` to 0 (`ArtioFixTranslator.java:160,1093`), so old dealer-held QuoteReqIDs collide with new RFQs. Leases are in-memory only. There is no standby tailing, no FIRED_PENDING flush (`RfqTimerStateTracker` is unused) and no `recovery-timeout-seconds`. RFQ is not in the Aeron Cluster service (`market-cluster` has no RFQ references). |

## Q3. FIX messages actually handled

### Inbound (all on the order-entry acceptor, `ArtioMarketAcceptor.java:1019-1034`)

| Msg | Accepted? | Fields actually decoded | Missing vs a standard FIX 4.4 RFQ client |
|---|---|---|---|
| QuoteRequest 35=R | Yes, feature-gated by `QuoteFeature.RFQ` | 131, 55, 48, 22, 54, 38 (`ArtioFixDecoders.java:161-237`) | NoRelatedSym (146) is flattened, so a multi-instrument request keeps the last value. Not read: ExpireTime (126), QuoteRequestType (303), QuoteType (537), ValidUntilTime (62), Parties/dealer targeting (453), Account (1), Currency (15), SettlType/SettlDate (63/64), PriceType (423), Text, legs (555), ClOrdID (11). |
| Quote 35=S | Yes | 131, 117 (parsed with `Long.parseLong`), 132, 133, 134, 135, 38, 537 (`ArtioFixDecoders.java:240-327`) | An alphanumeric QuoteID throws inside the decoder and is answered as "Internal error" (`ArtioFixTranslator.java:1163-1166`). Not read: QuoteStatus 297=11 (PASS), ValidUntilTime (62), Side, Symbol (only the QuoteReqID is used), QuoteRespID (693), yields (632/634), MinBidSize/MinOfferSize, legs. |
| QuoteCancel 35=Z | Yes | 131 only (`ArtioFixDecoders.java:331-360`) | QuoteID (117) and QuoteCancelType (298) are ignored. Every Z cancels the whole RFQ (`RfqEngine.java:254-260`). |
| QuoteResponse 35=AJ | Yes | 131 (a non-standard extension in the venue dictionary, `TopologyCRfqSystemTest.java:30-32`), 117 (parsed as long), 694, 132, 133, 38 (`ArtioFixDecoders.java:363-430`) | Requires QuoteReqID, which a standard client keys off QuoteID or QuoteRespID instead. Not read: QuoteRespID (693), ClOrdID (11, so the ER can't echo it), Side (54), Price (44). 694 is mapped 1→HIT, 2→COUNTER, 4→unknown, 6/5→PASS, 3/7→ignored, absent→HIT (`ArtioFixTranslator.java:1241-1247`, `RfqEngine.java:277-285`). |
| QuoteStatusRequest 35=a | No | — | Gated, then "Unsupported message type" BMR. |

### Outbound

| Msg | Emitted? | Fields actually set | Problems |
|---|---|---|---|
| QuoteRequestReject 35=AG | **Never** | — | No 35=AG encoder is used anywhere in main. Translator-level rejects (instrument, mode, kill switch, suspension, market closed, inexact qty) go out as **ExecutionReport ExecType=8** with OrderID 0, ExecID "0", and Side defaulted to Buy (`ArtioMarketAcceptor.java:1458-1462,1491-1527`). Pool exhaustion goes out as QSR 297=7. |
| QuoteStatusReport 35=AI | Yes | 131 = **internal rfqId** (`Long.toString(event.rfqId())`), 117 when > 0, 297. Text appears only on done-away (`ArtioRfqResponsePoller.java:256-330`). | The requester's own QuoteReqID is never echoed. No Symbol, SecurityID, Side, OrderQty, BidPx/OfferPx, ValidUntilTime, QuoteType or TransactTime. Status codes are wrong in places: 297=8 (Query) for "expired" notices, 297=6 for counter, 297=7 for capacity reject. The class comment says "FIX 4.4 schema does not declare those tags on QuoteStatusReport" (`ArtioRfqResponsePoller.java:30-38`). That is false for the venue's own dictionary: `market-session/src/main/resources/artio/FIX44.xml` QuoteStatusReport declares Instrument, Side, OrderQtyData, BidPx, OfferPx, BidSize, OfferSize, ValidUntilTime, QuoteType, Parties, TransactTime and Text. |
| QSR from the translator path | Yes, for an inexact or out-of-band Quote price | 131 (client value), 117, 297=5, 58 (`ArtioMarketAcceptor.java:1535-1551`) | This is the only RFQ message with a Text reason. |
| ExecutionReport 35=8 | Requester always. Dealer correct only under FULL_DISCLOSURE and POST_TRADE. | 37 = rfqId, 17 = `System.nanoTime()`, 150=F, 39=2, 54, 31, 32, 151=0, 14, 6 (`ArtioRfqResponsePoller.java:288-301`) | Missing: Symbol/SecurityID (the Instrument block), ClOrdID, OrderQty, TransactTime, TradeDate (TradingDates from T-0291 is not used), SettlDate, Currency, LastCapacity, Parties/ContraBroker (so POST_TRADE "reveal" has no field to reveal in), QuoteRespID, and a deterministic ExecID. AUTO_BEST sends none. |
| BusinessMessageReject 35=j | Only when the RFQ transport queue is full (`ArtioMarketAcceptor.java:1426-1439`) and for 35=a | — | None of the BMRs the spec requires (TE-9, TE-10, NEG-0, NEG-2/9, Q-S-3 COUNTERED, RF-QSR ownership). |

Standard-client comparison (`.claude/skills/fix-protocol/references/rfq-quotes.md`):

- A real 4.4 client correlates on its own QuoteReqID. It expects 35=AG on rejection, quotes presented to the requester as 35=S or 35=AI with prices, and an ER carrying Symbol, OrderQty, ClOrdID and a counterparty.
- None of those hold here. The requester never sees a price before trading, and the dealer never sees what instrument or size it is being asked to quote.

## Q4. Instrument and configuration

- **Making an instrument RFQ-tradeable.** Four things are required:
  - `market.instruments[].trading-mode: RFQ|BOTH` (`InstrumentConfiguration.java:226-231`; ORDER is the default). It is enforced on QuoteRequest and NOS (`PreTradeValidator.java:952-957,1251-1256`).
  - `market.rfq.enabled=true`.
  - The `rfq-active` or `rfq-standby` Spring profile (`RfqConfiguration.java:64-65`).
  - `QUOTE_MANAGEMENT.RFQ` in the feature set (`SessionMsgTypeFeatureMap.java:45`, `MarketConfigValidator.java:880-883`).

  There is no hybrid interaction: RFQ fills touch nothing in the CLOB, which is trivially compliant with RF-TM isolation.
- **Dealer allowlists.**
  - Configured as YAML `instruments[].rfq.dealers` or the JDBC `rfq_dealer_allowlist` table (`RfqConfiguration.java:171-204`, `DealerListLoader.loadFromJdbc`).
  - The list is built **once at startup** into an immutable `DealerRouter` (`RfqConfiguration.java:210-214`).
  - `GroupableField.RFQ_DEALERS` is resolved by `InstrumentEffectiveConfigResolver` (`InstrumentEffectiveConfigResolver.java:388,463`), but `DealerRouter` never reads it. Group and admin dealer changes have no effect.
  - The "all DEALER participants" fallback is actually the union of allowlisted CompIDs (`DealerListLoader.addDealer`), not role-based. With no allowlists anywhere, every RFQ invites zero dealers and just expires (RF-7 is missing).
  - Connected status is not considered. Invitations to offline dealers sit in the poller's pending list for 5 s, then drop.
- **Per-instrument windows.** These work via the three-tier resolver (`PerInstrumentWindowStrategy`, `GroupableField.RFQ_QUOTE_WINDOW_TYPE/RFQ_MIN_DEALERS/RFQ_QUOTE_WINDOW`), with system tests. When the resolver bean exists, the venue-level `quote-window.default-type` is ignored in favour of the resolver (`RfqConfiguration.java:373-375`).
- **Quote-type policy.** Only `default-value` is honoured. `require-dealer-specification` is absent from `RfqProperties` and hard-coded false.
- **Anonymization.** All three strategies are selectable (`RfqConfiguration.java:397-407`). None has a wire effect on presentation, because presentation is never sent. ANONYMOUS misroutes the winner's ER (Q1 #3).
- **Negotiation.** It is not configurable. It is on whenever execution mode is EXPLICIT (`RfqConfiguration.java:262`). On the wire the counter is unusable: no price, and the wrong status.
- **Multi-leg, list, package RFQs.** None. NoRelatedSym is flattened, legs are not decoded, and the design puts packages out of scope (`design.md` §Scope).
- **Two-way versus one-way.** Two-way is accepted as side 2 but executes only as "requester sells" (Q1 #5). One-sided opposite quotes are not rejected and can execute at 0 (table, Q-S-5).
- **Size disclosure.** None. The dealer never receives OrderQty: `publishQuoteRequestBroadcast` carries quantity (`RfqEventPublisher.java:50-54`), but the poller drops it (`ArtioRfqResponsePoller.java:256-261`). There is no disclosed or undisclosed-size option.
- **Yield or spread quoting.** None. PriceType (423), Yield (236), spread or benchmark fields are not decoded, and every price is an absolute 9-decimal price (`PriceScale`).

## Q5. Other notable findings

**Config keys documented but ignored.**

`RfqProperties` (`RfqProperties.java`) binds only these keys: `enabled`, `maxConcurrentRfqs`, `maxDealers`, `quoteWindow{defaultType, timerSeconds, minDealers}`, `quoteType{defaultValue}`, `quoteSelection{strategy}`, `anonymization{strategy}`, `executionMode`, `selectionTimeoutSeconds` and `doneAwayNotification`. Spring silently ignores every other documented key, including:

- `fix-port`
- `quote-window.max-timer-seconds`
- `quote-window.min-dealer-count` (the code calls it `min-dealers`)
- `quote-type.require-dealer-specification`
- `quote-selection.weighted.*`
- `max-concurrent-rfqs-per-requester-instrument`
- `quantity-matching`
- `allow-dealer-quote-update`
- `allow-negotiation`
- `negotiation-timeout-seconds`
- `recovery-timeout-seconds`
- `timer-batch-size`
- `expiry-batch-size`
- `sessions[].rfq-cancel-on-disconnect`

**Hard-coded overrides in `RfqConfiguration`.**
- `requireSpec=false` (line 91)
- `allowDealerQuoteUpdate=false` (261)
- `allowNegotiation=EXPLICIT` (262)
- `quantityMatchingPolicy=0` (264)
- selection timeout 10 s when configured 0 (266-267)
- negotiation timeout 5 s (268)
- max timer 300 s (70, 301)
- WEIGHTED 0.7/0.3 (393)

**Defaults that differ from the docs.**
- `quote-window.timer-seconds` is 15 in code (`RfqProperties` `DEFAULT_TIMER_SECONDS`) and 30 in the docs.
- min-dealers is 1 in code and 2 in the docs.
- `market.rfq.enabled` is false/absent in code and `true` in the docs.

**Wrong or stale comments.**
- The `RfqEngine.quoteTypeEnforcer` field is annotated "not yet wired" (`RfqEngine.java:42-43`). The enforcer is in fact used via `RfqProcessor` (`RfqProcessor.java:85`).
- `RfqEngine.java:276` documents QuoteRespType as "0=HIT/LIFT, 1=COUNTER, 5=PASS, 6=DONE_AWAY", which conflates engine codes with FIX values.
- `RfqProcessor.java:371`: "Notify both sides -- no publisher available here, delegated to RfqEngine". `RfqEngine` does not do it.
- Several comments still say "x 10,000" after ADR 046 moved prices to 9 decimals: `RfqTradeReporter.java:55`, `LastTradePriceCache.java:44`, `PreTradeValidator.java:1064`.
- `ArtioRfqResponsePoller.java:30-38` claims the schema forbids Symbol/Side/Qty on QSR, which is false (Q3).
- `RfqTimerThread`'s bean doc says "Daemon thread running the RFQ engine's drain loop" (`RfqConfiguration.java:305`). It is the timer thread.

**Dead code** (never called from production):
- `RfqEventPublisher.publishQuotePresented` and `publishRfqCancelled`
- `QuoteCollector.passByDealer`, `collectAllActiveQuotes`
- `RfqProcessor.onDealerWithdrawAll` and `onQuote(RfqCommand)` (an empty-body overload at `RfqProcessor.java:123-128`)
- `AnonymizationFilter.register` and `anonymize`
- `SelectionTimeoutMonitor.arm`, `NegotiationTimeoutMonitor.arm`, `PerQuoteExpiryMonitor.schedule`/`checkExpiry`
- `RfqTimerStateTracker` entirely
- `RfqLeaseHolder.tryAcquire`/`heartbeat`/`release`
- `ArtioFixTranslator.clearRfqMapping`
- `LastTradePriceCache.updateRfq`
- `QuiescenceMonitor` (no `new QuiescenceMonitor` in market-app)
- `RfqProcessor.windowCloseTimeEpochMs` and `counterTargetQuoteId` (`@SuppressWarnings("unused")`)

**Text is dropped everywhere.** Every `text` parameter on `RfqEventPublisher` is unused (`@SuppressWarnings("UnusedVariable")`, `RfqEventPublisher.java:63`). `RfqEvent` has no text field (`RfqEvent.java`, `market-messages.xml:179-192`). Every spec-mandated `Text=` string is therefore unimplementable as the code stands.

**RfqEvent can't carry what the spec needs.** It has one price field (`RfqEvent.java`, schema 48 bytes). Bid and offer can't both be carried for presentation or two-way counters (known issue #292, confirmed): the counter publishes bid only (`RfqEventPublisher.java:146-150`). It also has no QuoteType, ValidUntilTime, anonymized-counterparty, requester QuoteReqID or text.

**Doc-to-doc and doc-to-code mismatches.**
- `api-contracts.md:759-766` says QuoteCancel `quoteId=0` cancels the RFQ and a non-zero QuoteID cancels one quote. The code ignores QuoteID.
- `api-contracts.md:276-283` says DEALER_INVITED carries instrument, side and qty to the dealer. The poller drops them.
- The requirements specify `QuoteRejectReason (300)` on QuoteStatusReport throughout (Q-S-1 table, W-1, AC-RFQ-07). The venue's FIX44.xml has no tag 300 on QSR, and `ArtioMarketAcceptor.java:1531-1533` says as much. The fix-protocol reference lists 300 on QSR (`rfq-quotes.md:129`). The docs need reconciling.
- `requirements.md:14` and `architecture.md:44` describe QuickFIX/J acceptors and separate RFQ processes in B/C. The code is Artio, and RFQ is in-process in every topology.
- `requirements.md:704`: the footnote's gap list is partly stale (Q1).
- The design says `RfqProcessorPool.acquire()` with a Topology A fallback. The code has `claim()` with no fallback.

**Translator.** Unknown QuoteReqID on 35=S or 35=AJ is rejected via `rejectOrder`, so a dealer gets an ExecutionReport reject for a Quote (`ArtioFixTranslator.java:1131-1133,1228-1231`).

**Session gating.** Only 35=R is feature-gated (`SessionMsgTypeFeatureMap.java:45`). 35=S, 35=Z and 35=AJ are dispatched regardless of `QUOTE_MANAGEMENT.RFQ`.
