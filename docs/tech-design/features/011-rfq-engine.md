# Feature Implementation Design: 011 — RFQ Engine

> Source: docs/system-design/features/011-rfq-engine/
> Status: Design complete (requirements.md and design.md finalized)

---

## Summary

Feature 011 delivers the complete RFQ (Request-for-Quote) lifecycle engine for the `market-rfq` module. The engine manages multi-dealer and single-dealer RFQ workflows: collecting quotes from eligible dealers, ranking and presenting them to the requester, and executing the selected trade. It runs on a dedicated FIX 4.4 port, is fully isolated from the CLOB order book, and is topology-transparent — it runs in-process in Topology A and as a separate deployable in Topology B/C.

The design draws on the module blueprints already established in `docs/tech-design/modules/market-rfq.md` and `docs/tech-design/modules/market-session.md`. This document cross-references those designs and identifies the precise set of classes, SBE extensions, configuration additions, and behavioral rules that must be implemented.

The major implementation work is concentrated in three areas:

1. **`market-rfq`** — the RFQ lifecycle engine itself (new module, all classes new)
2. **`market-session`** — additions for the dedicated RFQ FIX acceptor, FIX translation of RFQ messages, `PendingWithdrawAll` gating, and RFQ pre-trade rules
3. **`market-api`** — new RFQ domain interfaces (`RfqCommand`, `RfqEvent`, `Quote`, strategy interfaces, enums) that are already partially inventoried in the module design

---

## Affected Modules

| Module | Impact | Notes |
|--------|--------|-------|
| `market-api` | New interfaces and types | `RfqCommand`, `RfqEvent`, `Quote`, `QuoteWindowStrategy`, `QuoteSelectionStrategy`, `RfqDisclosure` (T-0313), `RfqCommandType`, `RfqEventType`, `RfqSessionState`, `RfqSide`, `TimerType`, `FillEvent`, `TradingMode` enum value `BOTH` |
| `market-rfq` | New module, all classes new | Full lifecycle engine; see Class Inventory below |
| `market-session` | Modified | Second FIX acceptor on RFQ port; `FIXTranslator` extended for RFQ messages; `ParticipantRegistry` roles; `PreTradeValidator` RFQ rules RF-1..RF-6; `PendingWithdrawAll` gating on dealer CoD; `SessionHandler` RFQ event drain |
| `market-transport` | SBE schema additions | `RfqCommand` (templateId=5, 72 bytes), `RfqEvent` (templateId=6, 48 bytes) added to `market-messages.xml` |
| `market-app` | Wiring | `TopologyAConfiguration` and `TopologyBCConfiguration` wire `RfqEngine` dependencies; `MarketConfigValidator` gains RFQ startup validations; `MarketProperties` gains `RfqProperties` sub-record |
| `market-matching` | No change | RFQ and CLOB are fully isolated; `LastTradePriceCache` slot segmentation is an existing design |
| `market-marketdata` | Minor addition | Consumes `FillEvent` (source=RFQ) from `RfqTradeReporter`; `BookChangeConsumer.drainFillEvents()` handles RFQ trade prints |

---

## SBE Wire Format Changes

Two new messages are added to `market-transport/src/main/resources/market-messages.xml`. These schemas are already specified in `docs/tech-design/serialization.md §1.2`.

### RfqCommand (templateId=5, blockLength=72)

```xml
<sbe:message name="RfqCommand" id="5" blockLength="72">
  <field name="commandType"   id="1"  type="uint8"  offset="0"/>
  <field name="sessionId"     id="2"  type="uint16" offset="1"/>
  <field name="side"          id="3"  type="uint8"  offset="3"/>
  <field name="timerType"     id="4"  type="uint8"  offset="4"/>
  <!-- 3 bytes padding at offset 5-7 -->
  <field name="rfqId"         id="5"  type="int64"  offset="8"/>
  <field name="quoteId"       id="6"  type="int64"  offset="16"/>
  <field name="instrumentId"  id="7"  type="int32"  offset="24"/>
  <!-- 4 bytes padding at offset 28-31 -->
  <field name="bidPrice"      id="8"  type="int64"  offset="32"/>
  <field name="askPrice"      id="9"  type="int64"  offset="40"/>
  <field name="bidQuantity"   id="10" type="int64"  offset="48"/>
  <field name="askQuantity"   id="11" type="int64"  offset="56"/>
  <field name="quantity"      id="12" type="int64"  offset="64"/>
</sbe:message>
```

**`commandType` field values:**

| Value | Name | FIX origin |
|-------|------|-----------|
| 1 | `QUOTE_REQUEST` | QuoteRequest (35=R) |
| 2 | `QUOTE` | Quote (35=S) |
| 3 | `QUOTE_CANCEL` | QuoteCancel (35=Z) |
| 4 | `QUOTE_RESPONSE` | QuoteResponse (35=AJ) |
| 5 | `TIMER_EXPIRY` | Synthetic (timer thread) |
| 6 | `WITHDRAW_ALL_QUOTES` | Synthetic (dealer CoD) |

**`timerType` field values** (present only when `commandType=5`):

| Value | Name |
|-------|------|
| 1 | `WINDOW_EXPIRED` |
| 2 | `QUOTE_EXPIRED` |
| 3 | `SELECTION_TIMEOUT` |
| 4 | `NEGOTIATION_TIMEOUT` |

### RfqEvent (templateId=6, blockLength=48)

```xml
<sbe:message name="RfqEvent" id="6" blockLength="48">
  <field name="eventType"       id="1"  type="uint8"  offset="0"/>
  <field name="targetSessionId" id="2"  type="uint16" offset="1"/>
  <field name="status"          id="3"  type="uint8"  offset="3"/>
  <!-- 4 bytes padding at offset 4-7 -->
  <field name="rfqId"           id="4"  type="int64"  offset="8"/>
  <field name="quoteId"         id="5"  type="int64"  offset="16"/>
  <field name="instrumentId"    id="6"  type="int32"  offset="24"/>
  <field name="side"            id="7"  type="uint8"  offset="28"/>
  <!-- 3 bytes padding at offset 29-31 -->
  <field name="price"           id="8"  type="int64"  offset="32"/>
  <field name="quantity"        id="9"  type="int64"  offset="40"/>
</sbe:message>
```

**`eventType` field values:**

| Value | Name | FIX message sent by session layer |
|-------|------|----------------------------------|
| 1 | `DEALER_INVITED` | QuoteStatusReport (35=AI, QuoteStatus=16 Active) to dealer |
| 2 | `QUOTE_ACK` | QuoteStatusReport (35=AI, QuoteStatus=0 Accepted) to dealer |
| 3 | `QUOTE_REJECTED` | QuoteStatusReport (35=AI, QuoteStatus=5 Rejected) to dealer |
| 4 | `QUOTE_EXPIRED_EARLY` | QuoteStatusReport (35=AI, QuoteStatus=7 Expired) to dealer |
| 5 | `QUOTES_PRESENTED` | QuoteStatusReport (35=AI) per quote to requester |
| 6 | `TRADE_EXECUTED` | ExecutionReport (35=8, ExecType=Trade) to requester or dealer |
| 7 | `NON_WINNER_NOTIFY` | By the RFQ's dealer-feedback level (T-0314): `NONE` QuoteStatusReport 297=6 to a dealer with a live quote; `TRADED_AWAY` QuoteResponse 694=5; `COVER` 694=4 to the cover dealer (the best-execution record's cover), 5 to the others; `BEST` the same with Price (44) the traded price. A dealer that never quoted gets QuoteStatusReport 6 "Done away" except under `NONE`. No notice names the winner. |
| 8 | `RFQ_EXPIRED` | QuoteStatusReport (35=AI) to requester |
| 9 | `RFQ_CANCELLED` | QuoteStatusReport (35=AI, QuoteStatus=7) to requester and active dealers |
| 10 | `RFQ_ACCEPTED_ACK` | QuoteStatusReport (35=AI, QuoteStatus=16) to requester on RFQ open |
| 11 | `COUNTER_RECEIVED` | QuoteResponse (35=AJ, QuoteRespType=2) to targeted dealer |
| 12 | `QUOTE_REQUEST_REJECT` | QuoteRequestReject (35=AG) to requester |

**TextCodec restriction:** `TextCodec` does not encode or decode `RfqCommand` or `RfqEvent`. These message types use `SbeCodec` in Topology B/C and direct object references in Topology A. The `SbeCodec` implementation must guard against these templates when `TextCodec` is configured.

---

## New Classes

### market-api

All RFQ domain types required by both `market-session` and `market-rfq`. These interfaces are annotation-free and have no third-party dependencies.

| Class / Interface | Package | Responsibility |
|-------------------|---------|----------------|
| `RfqCommand` | `com.soliscode.market.api` | Accessor interface for inbound commands; flyweight in Topology B/C, POJO in Topology A |
| `RfqEvent` | `com.soliscode.market.api` | Accessor interface for outbound events |
| `Quote` | `com.soliscode.market.api` | Value object interface: `quoteId()`, `dealerSessionId()`, `bidPrice()`, `askPrice()`, `quantity()` |
| `FillEvent` | `com.soliscode.market.api` | Carries `instrumentId`, `price`, `quantity`, `source` (CLOB=0, RFQ=1) to the market-data consumer |
| `QuoteWindowStrategy` | `com.soliscode.market.api` | `onRfqOpened(rfqId, instrumentId, requestedExpiry) → long`; `onQuoteReceived(rfqId, quoteCount) → boolean` |
| `QuoteSelectionStrategy` | `com.soliscode.market.api` | `rank(List<Quote> quotes, Side side) → List<Quote>` |
| `RfqDisclosure` | `com.soliscode.market.api` | Enum (T-0313, RQ-13): `FULL_DISCLOSURE`, `ANONYMOUS`, `POST_TRADE`; `namesWhileQuoting()`, `namesOnTheFill()`. `RfqEvent.counterpartyId()` carries the other side's participant id when the model names it, else 0 |
| `RfqCommandType` | `com.soliscode.market.api` | Enum: `QUOTE_REQUEST(1)`, `QUOTE(2)`, `QUOTE_CANCEL(3)`, `QUOTE_RESPONSE(4)`, `TIMER_EXPIRY(5)`, `WITHDRAW_ALL_QUOTES(6)` |
| `RfqEventType` | `com.soliscode.market.api` | Enum: `DEALER_INVITED(1)` through `QUOTE_REQUEST_REJECT(12)` |
| `RfqSessionState` | `com.soliscode.market.api` | Enum: `OPEN`, `QUOTES_PRESENTED`, `NEGOTIATING`, `EXECUTED`, `EXPIRED`, `CANCELLED` |
| `RfqSide` | `com.soliscode.market.api` | Enum: `BUY(0)`, `SELL(1)`, `TWO_WAY(2)` |
| `TimerType` | `com.soliscode.market.api` | Enum: `WINDOW_EXPIRED(1)`, `QUOTE_EXPIRED(2)`, `SELECTION_TIMEOUT(3)`, `NEGOTIATION_TIMEOUT(4)` |
| `TradingMode` | `com.soliscode.market.api` | Enum: `ORDER`, `RFQ`, `BOTH` (may already exist; add `RFQ` and `BOTH` values if `ORDER` is the only current value) |

### market-rfq

All classes are new (new module). The complete class inventory is specified in `docs/tech-design/modules/market-rfq.md §2–5`. Key classes are summarized here with the design decisions that are not obvious from the module doc.

| Class | Key Design Decision |
|-------|---------------------|
| `RfqEngine` | Top-level orchestrator. Owns one `RfqCommandConsumer` loop on `rfq-consumer` thread (T12). Dispatches by `commandType`. On `QUOTE_REQUEST` claims from `RfqProcessorPool`; on terminal state returns to pool. In `AUTO_BEST` mode calls `autoExecuteBest()` after every window-close transition. T-0363: on `SESSION_DOWN` it records what the disconnect ended (the requester's RFQs, the dealer's withdrawn quotes) in `endedByParticipant`, keyed by `RfqCommand.participantId()` (from `RfqIds.participantId(compId)`, the same on every logon; RFQ's own numbering, not ADR 023's `ParticipantIdAllocator`, which is optional), and drops records whose RFQ the session layer has forgotten (`setRememberedRfqs`, wired to `RfqIds.REMEMBERED_RFQS`); `STATUS_REQUEST` reports the open RFQs (`RfqProcessor.reportStatus`), then the records, narrowed by `rfqId`, `quoteId` and `instrumentId`. |
| `RfqProcessor` | Pooled per-RFQ state machine. `reset()` clears all fields including the `QuoteCollector` and timer handles. `rfqReqId` (FIX tag 131) stored on `open()` for echoing in all outbound `QuoteStatusReport` messages per FIX 4.4 requirement. |
| `RfqProcessorPool` | Array-backed stack (`RfqProcessor[]` + `int top`). `claim()` returns null on exhaustion (no allocation). Pool size = `market.rfq.max-concurrent-rfqs`. |
| `RfqRegistry` | Agrona `LongHashMap<RfqProcessor>` (keyed on `rfqId`). Also maintains a secondary `LongHashMap<int[]>` mapping `(requesterSessionId << 32 | instrumentId) → rfqId[]` to enforce the per-requester-per-instrument concurrent limit (Rule RF-D-2). |
| `QuoteCollector` | Pre-allocated arrays sized to `market.rfq.max-dealers`. Uses two 65536-element `boolean[]` arrays (`passedDealers`, `counteredDealers`) for O(1) lookup by `dealerSessionId`. `reset()` only clears entries for dealers that were actually used (`count` entries), not all 65536. |
| `QuoteEntry` | Implements `Quote`. Mutable value holder; no per-quote heap allocation. State field: `0=ACTIVE_INDICATIVE`, `1=ACTIVE_TRADEABLE`, `2=PASSED`, `3=WITHDRAWN`, `4=QUOTE_EXPIRED`. |
| `QuoteTypeEnforcer` | Reads `require-dealer-specification` and `default` from injected config. When `default=INDICATIVE` and `execution-mode=AUTO_BEST`, startup is rejected by `MarketConfigValidator` (Rule QT-1 FATAL). |
| `QuoteWindowManager` | Holds the `QuoteWindowStrategy`. Calls `timerPublisher.scheduleWindowExpiry(rfqId, deadlineMs)`. For W-4 (`FIRST_RESPONSE`) combined with `AUTO_BEST`, window close and execution are handled in a single atomic step by `RfqEngine.onQuote()` without a synthetic `TIMER_EXPIRY` command. |
| `PerQuoteExpiryMonitor` | `PriorityQueue<TimerEntry>` on `rfq-timer` thread (T13). On `ValidUntilTime` expiry fires `QUOTE_EXPIRED` synthetic command via `RfqTimerCommandPublisher`. On window close, `QuoteWindowManager` cancels all outstanding per-quote timers for the closing RFQ (removes from the priority queue by `rfqId`) before invoking `QuoteCollector.snapshotActiveQuotes()` to prevent spurious `QUOTE_EXPIRED` events for quotes whose `ValidUntilTime == windowCloseTime`. |
| `SelectionTimeoutMonitor` | Arms a per-RFQ selection timer on entering `QUOTES_PRESENTED` (when `selection-timeout-seconds > 0`). T-0357: armed again, for its full length, each time the RFQ returns from `NEGOTIATING` (Rule NEG item 4); the timer command carries the RFQ's selection generation (`RfqProcessor.selectionGeneration`) in its quote id, so a timer armed before a counter is stale. `timeoutMs()` is a counter's reply window when `negotiation-timeout-seconds` is 0. |
| `NegotiationTimeoutMonitor` | T-0357: arms a counter's reply window (`negotiation-timeout-seconds`, else the RFQ's selection timeout) through `arm(rfqId, quoteId, timeoutMs)`, the timer command carrying the countered quote's id. On fire, `RfqProcessor.onNegotiationTimeout(quoteId)` ends that counter if still outstanding: the quote stands, both sides told 297=0 "Counter expired: the quote stands". The selection timer is suspended while negotiating, so the two never race. |
| `DealerPolicy` | The engine's view of an instrument's dealer bounds (T-0310, ADR 065: served by `EntryPolicy` from the QuoteRequest entry's facts and the logons', keyed by RFQ participant number; `RfqDealerPolicy` is read by the gateway's `RfqGatewayTerms`, not by the engine). T-0313: `disclosure(instrumentId)` and `anonymousMinDealers(instrumentId)`, resolved instrument → group → venue by `RfqDealerPolicy` (market-app). `RfqProcessor` keeps the RFQ's model from `prepare` and passes the counterparty on invitations, presented quotes, status answers restating them, and fills. Under `ANONYMOUS` a request reaching fewer dealer firms than the minimum is refused (658=8). `RfqEngine.onQuoteList` refuses a list mixing models (658=99). |
| `DealerRouter` | Two forms (T-0304). Fixed: `Map<Integer, int[]>` (instrumentId → dealer ids) with a fallback list, for tests. Resolved: asks a `DealerRouter.Resolver` on every QuoteRequest; `market-app` wires `RfqDealerLists`, which reads the instrument's `RFQ_DEALERS` from `InstrumentEffectiveConfigResolver` (instrument, then the `rfq_dealer_allowlist` rows, then group), caches the ids per instrument until its effective config object changes, and answers `EVERY_DEALER` when none is named (or `NO_DEALER_LIST` with `market.rfq.no-dealer-list: REJECT`, T-0352, which `RfqProcessor.open` refuses 658=8, "No dealer list for this instrument"); `RfqEngine` reads `EVERY_DEALER` as every dealer logged on (its `SESSION_UP` set). *T-0310 (ADR 065):* the engine no longer asks a resolver. The gateway's `RfqGatewayTerms` reads `RfqDealerLists` (its `Dealers`: the kind and the CompIDs, sorted) when it sends the QuoteRequest and carries the list in the entry; `EntryPolicy` gives the processor a fixed router over it, each CompID a logon has numbered as its participant number, in CompID order (one no logon named cannot be asked). The dealer ids and `DealerListLoader.dealerIdFor` are gone. |
| `RfqTradeReporter` | On `TRADE_EXECUTED`: claims a pre-allocated `FillEvent` from its pool, populates `source=RFQ`, `instrumentId`, `price`, `quantity`, and calls `fillEventQueue.offer(fillEvent)` (non-blocking; drop + increment `rfq.fill.dropped` on full). Also emits `LastTradePriceUpdate` (updates the RFQ venue slot in `LastTradePriceCache` for the session layer). Does not update the CLOB slot. |
| `RfqTimerCommandPublisher` | Primary role only. Submits pre-allocated synthetic `RfqCommand` frames to the RFQ sequencer's inbound MPSC queue. Timer command objects are pre-allocated at startup (pool size bounded by `max-concurrent-rfqs`). |
| `RfqTimerStateTracker` | Standby role only. On timer fire, records `(rfqId, timerType)` in a `LongHashMap<int>`. On lease acquisition, `RfqEngine` flushes all records as synthetic commands before resuming log tailing. Cleared after flush. |
| `RfqLeaseHolder` | Topology A: wraps `InMemoryLeaseManager` (always held). Topology B/C: wraps `EtcdLeaseManager` with lease key `market/rfq/lease/shard-{N}`. Heartbeats on `rfq-lease-heartbeat` thread (T15). |
| `RfqCommandConsumer` | Topology A since T-0614 (on RFQ's cluster the service applies each log entry; T-0617 removed the Chronicle command log). Drains the in-process inbound transport (`InProcessTransport`, MPSC) in every topology. `RfqEngine.onCommand` then numbers each command, appends it to the `RfqCommandLog` (T-0306, ADR 048: `ChronicleRfqCommandLog` under `<event-log-path>-rfq/commands` with persistence, `RfqCommandLog.NONE` without) with `VenueClock.millis()`, and applies it. |
| `RfqEventPublisher` | Appends every `RfqEvent` to the `RfqEventJournal` (T-0306: `ChronicleRfqEventJournal`, `-rfq/events`, with persistence, gone since T-0617, where RFQ's cluster's output is the record; `InMemoryRfqEventJournal` in Topology A), each naming its target's RFQ participant number (T-0310: the engine's `RfqParticipants`, by CompID; it also journals the `PARTICIPANT`, `RFQ_CONTEXT`, `RISK_CHECK` and `RISK_RESOLVED` records, and in a start's replay compares each event with the journal's instead of writing it). `beginCommand(seqNo)` and `nextTradeId()` number trades `(15 << 59) \| (seqNo << 20) \| n`, the same id on both legs. Checks the lease before each write. |
| `RfqStores` (`market-app`) | Gone (T-0617, ADR 067): the gateway's directory and its reported position are `RfqGatewayDir`, its reader of RFQ's output `RfqOutputEvents`. Was: T-0306, T-0310: opens RFQ's stores: with `market.persistence.enabled`, the command log (also read from its start as an `RfqCommandSource`), event journal and the poller's reported position (`SessionJournalPosition`) under `<event-log-path>-rfq/`; otherwise an in-memory journal. There is no context log (ADR 065). At start-up `RfqConfiguration.start` runs `RfqEngine.start`: the command log replayed against the journal (`RfqStores.ENCODED` compares the bytes; a difference refuses the start), then the start command (`VENUE_RESTARTED`, with the run's `RfqRunSettings`), which ends what was open under END and keeps it under REBUILD. The poller then takes in the journal's `PARTICIPANT` and `RFQ_CONTEXT` records (`takeInContext`) and runs `catchUp()`; `sessionContextRecoveryHook` waits for the poller before opening logons. |

**Strategy implementations** (all in `com.soliscode.market.rfq.strategy`):

| Class | Interface | Behavior |
|-------|-----------|---------|
| `TimerWindowStrategy` | `QuoteWindowStrategy` | Window closes after configured seconds; `onQuoteReceived` always returns false |
| `MinDealerWindowStrategy` | `QuoteWindowStrategy` | `onQuoteReceived` returns true when `quoteCount >= minDealerCount`; timer is outer bound |
| `RequesterControlledStrategy` | `QuoteWindowStrategy` | `onQuoteReceived` always returns false; requester's `QuoteResponse`/`QuoteCancel` drives close |
| `FirstResponseStrategy` | `QuoteWindowStrategy` | `onQuoteReceived` always returns true; `maxTimerSeconds` still applies as safety bound |
| `BestPriceStrategy` | `QuoteSelectionStrategy` | Sort by price (ascending ask for BUY, descending bid for SELL); time-order tiebreak |
| `BestPriceAndSizeStrategy` | `QuoteSelectionStrategy` | Price-first; largest quantity wins among ties |
| `WeightedStrategy` | `QuoteSelectionStrategy` | Compute `normalizedPrice` and `normalizedSize` once at window close over the final quote set; `score = priceWeight × normalizedPrice + sizeWeight × normalizedSize`; for BUY, lower ask scores higher (normalization inverted) |

The disclosure model is not a strategy class: it is the `RfqDisclosure` enum, read per instrument through `DealerPolicy` (T-0313).

---

## Modified Classes

### market-session

#### `MarketAcceptor`

- Add a second `SocketAcceptor` bound to `market.rfq.fix-port` (separate from the order-entry acceptor on `market.order-entry.port`).
- Both acceptors share `ParticipantRegistry` and `InstrumentStateStore`.
- Add injection of `Transport<RfqCommand, RfqEvent> rfqTransport` (already present in the constructor signature in `market-session.md §5.1`).
- `onLogout()` extended: if the disconnecting session is a DEALER with `rfq-cancel-on-disconnect=true`, submit `WITHDRAW_ALL_QUOTES` `RfqCommand` to `rfqTransport` and register in a new `PendingWithdrawAllRegistry` (analogous to `PendingCancelAllRegistry`). Logon for the same `SenderCompID/TargetCompID` pair is gated until the registry entry is cleared (Rule DC-3).
- Gate RFQ-port Logons: a dealer with a `PendingWithdrawAll` entry is rejected until all quotes are resolved.

#### `SessionHandler`

- Routes inbound RFQ FIX messages to `FIXTranslator.translateRfqMessage()`:
  - `QuoteRequest (35=R)` → `RfqCommand(QUOTE_REQUEST)`
  - `Quote (35=S)` → `RfqCommand(QUOTE)` or `RfqCommand(QUOTE_CANCEL)` when `QuoteStatus=11 (Pass)`
  - `QuoteCancel (35=Z)` → `RfqCommand(QUOTE_CANCEL)`
  - `QuoteResponse (35=AJ)` → `RfqCommand(QUOTE_RESPONSE)` with `QuoteRespType` encoded in a sub-field; unsupported `QuoteRespType` values (3, 5, 7) produce `BusinessMessageReject` (Rule TE-9)
- Extends `drainEvents()` to process `RfqEvent` objects arriving on the RFQ per-session SPSC queue. Maps `RfqEventType` to outgoing FIX messages:
  - `DEALER_INVITED` → `QuoteStatusReport (35=AI, QuoteStatus=16)` to dealer
  - `QUOTE_ACK` → `QuoteStatusReport (35=AI, QuoteStatus=0)` to dealer
  - `QUOTE_REJECTED` → `QuoteStatusReport (35=AI, QuoteStatus=5)` to dealer
  - `QUOTES_PRESENTED` → one `QuoteStatusReport (35=AI)` per quote to requester (echoes `QuoteReqID` tag 131)
  - `TRADE_EXECUTED` → `ExecutionReport (35=8, ExecType=F Trade)` to requester and winning dealer
  - `NON_WINNER_NOTIFY` → by the RFQ's dealer-feedback level (T-0314; Feature 011 design "What losing dealers learn"): QuoteStatusReport 6 (`NONE`), QuoteResponse 5 (`TRADED_AWAY`), 4 to the cover dealer and 5 to the others (`COVER`), the same with Price (44) the traded price (`BEST`). Done-away messages never name the winner.
  - `RFQ_EXPIRED`, `RFQ_CANCELLED` → `QuoteStatusReport (35=AI)` to affected sessions
  - `RFQ_ACCEPTED_ACK` → `QuoteStatusReport (35=AI, QuoteStatus=16)` to requester
  - `COUNTER_RECEIVED` → `QuoteResponse (35=AJ, QuoteRespType=2)` to targeted dealer
  - `QUOTE_REQUEST_REJECT` → `QuoteRequestReject (35=AG)` to requester

#### `FIXTranslator`

- Add `translateRfqMessage(Message, SessionID) → RfqCommand`:
  - Validates `QuoteReqID` (tag 131), `Symbol` (tag 55), `Side` (tag 54), `OrderQty` (tag 38) for `QuoteRequest (35=R)`
  - For `Quote (35=S)`: validates `QuoteID` (tag 117), maps `BidPx`/`OfferPx` to `bidPrice`/`askPrice`; reads `QuoteType` (tag 537) and passes raw value through (not substituted — Rule QT-1 note); reads `ValidUntilTime` (tag 62) and converts to epoch ms
  - For `QuoteResponse (35=AJ)`: validates `QuoteRespType` (tag 694); values 3, 7 produce `BusinessMessageReject`; value 5 is filtered (informational, not forwarded)
  - Applies pre-trade RFQ rules RF-1..RF-6 via `PreTradeValidator.validateRfq()`

#### `PreTradeValidator`

- Add RFQ pre-trade rules (RF-1..RF-6) as a new sequential method chain section:
  - **RF-1** — Instrument trading mode: `QuoteRequest` on `ORDER`-mode instrument → `QuoteRequestReject`
  - **RF-2** — Participant role: `REQUESTER` may send `QuoteRequest`; `DEALER` may send `Quote`; wrong-role messages produce `QuoteRequestReject`
  - **RF-3** — Dealer allowlist: dealer not in per-instrument allowlist → `QuoteRequestReject (QuoteReqRejReason=5 NotAuthorizedToQuoteSecurity)`
  - **RF-4** — Duplicate `QuoteReqID` (Rule RF-D-1): active RFQ with same `rfqId` → `QuoteRequestReject (QuoteReqRejReason=99, Text="Duplicate QuoteReqID...")`
  - **RF-5** — Per-requester-per-instrument concurrent limit (Rule RF-D-2): checked via `RfqRegistry` secondary index
  - **RF-6** — Notional cap (Rule RF-N-1D, per-order notional): `price × quantity` vs. per-firm `max-order-notional`; rejects with `QuoteRequestReject` if exceeded

#### `ParticipantRegistry`

- Add `participantRole` field per session entry (enum: `ORDER_ENTRY`, `DEALER`, `REQUESTER`, `BOTH`; `rfqCancelOnDisconnect` boolean).
- Read from JDBC `market_sessions` table (new columns `participant_role`, `rfq_cancel_on_disconnect`) or from YAML `market.sessions[].participant-role` / `market.sessions[].rfq-cancel-on-disconnect`.
- Methods: `isRequester(sessionId)`, `isDealer(sessionId)`, `isRfqEnabled(sessionId)`, `rfqCancelOnDisconnect(sessionId)`.

#### `InstrumentRegistry`

- Add `tradingMode` field per instrument (`ORDER` | `RFQ` | `BOTH`).
- Add per-instrument `rfqQuoteWindowType` (optional override of global default).
- Add per-instrument `rfqDealerList` (`int[]` of eligible dealer session IDs; null if no per-instrument allowlist).

### market-marketdata

#### `BookChangeConsumer`

- Add `drainFillEvents()` to consume `FillEvent` objects from the `SpscArrayQueue<FillEvent>` wired by `market-app` from `RfqTradeReporter`.
- On each `FillEvent` with `source=RFQ`:
  - Update `DepthCacheEntry.lastPx`, `lastQty` (when `LAST_TRADE` group is configured).
  - Update `DepthCacheEntry.totalVolume`, `highPx`, `lowPx`, `openPx` (when `SESSION_STATS` group is configured, Feature 006 §RFQ Trade Print Delivery).
  - Trigger `SnapshotPublisher` to re-encode and dispatch for affected instrument subscribers.
  - Release the `FillEvent` back to `RfqTradeReporter`'s pool via `fillEventPool.release()`.

---

## Data Flow

### Multi-Dealer RFQ (EXPLICIT mode, timer window, ANONYMOUS disclosure)

```
Requester FIX Client                        RFQ Session Layer
  QuoteRequest (35=R) ──► FIXTranslator.translateRfqMessage()
                            PreTradeValidator.validateRfq() [RF-1..RF-6]
                            encode RfqCommand(QUOTE_REQUEST) onto pre-allocated UnsafeBuffer
                            SessionDispatcher.sendRfqCommand(rfqCommand)
                                     │
                         ┌──── Topology A ──────────────────────┐
                         │  MpscArrayQueue<RfqCommand>           │
                         │  rfq-consumer thread polls            │
                         └──────────────────────────────────────┘
                         ┌──── Topology B/C (T-0306) ───────────┐
                         │  MpscArrayQueue<RfqCommand> as above │
                         │  RfqEngine numbers each command and  │
                         │  appends it to rfq/commands first    │
                         └──────────────────────────────────────┘
                                     │
RfqEngine.onCommand(QUOTE_REQUEST)
  RfqProcessorPool.claim()
  RfqProcessor.open(command, dealerRouter, windowManager, eventPublisher)
    DealerRouter.resolveEligibleDealers(instrumentId) → [dealerSessionId...]
    QuoteWindowManager.openWindow(rfqId, instrumentId, requestedExpiry)
      TimerWindowStrategy.onRfqOpened() → deadlineMs
      RfqTimerCommandPublisher.scheduleWindowExpiry(rfqId, deadlineMs) [primary only]
    eventPublisher.publishQuoteRequestBroadcast(dealerSessionId, ...) × N
    eventPublisher.publishRfqAcceptedAck(requesterSessionId, rfqId, ...)
  RfqRegistry.put(rfqId, processor)

Dealer FIX Clients
  QuoteStatusReport (35=AI, QuoteStatus=16) ← per dealer (DEALER_INVITED event)
  Quote (35=S) ──► RfqCommand(QUOTE) ──► rfq-consumer
                                              │
  RfqEngine.onCommand(QUOTE)
    RfqProcessor.onQuote(command, windowManager, publisher, allowUpdate, quantityPolicy)
      QuoteTypeEnforcer.enforceQuoteType(command)
      QuoteCollector.addOrReplace(...)
      publisher.publishQuoteStatusUpdate(dealer, rfqId, quoteId, 0=Accepted, null)
      windowManager.onQuoteReceived(rfqId, tradeableCount)
        MinDealerWindowStrategy.onQuoteReceived() → true/false
      [if window closes → processor.closeWindow(publisher)]
        QuoteSelector.rank(tradeableQuotes, side) [at window close]
        [ANONYMOUS: counterpartyId 0 on each quote, no Parties (453)]
        eventPublisher.publishQuotePresented(requesterSessionId, ...) × M

Requester FIX Client
  QuoteStatusReport (35=AI) × M ← QUOTES_PRESENTED events
  QuoteResponse (35=AJ, QuoteRespType=1 HIT_LIFT) ──► RfqCommand(QUOTE_RESPONSE)
                                              │
  RfqEngine.onCommand(QUOTE_RESPONSE) → onHitLift
    RfqProcessor.onHitLift(quoteId, publisher, nowMs, responseRef, responseSide, quantity)
      QuoteEntry.isTradeable() check
      resolveExecPrice(quote), resolveExecQuantity(quote)
      both legs held in RfqSelection (RISK_PENDING), RISK_CHECK journaled, risk timer armed  [T-0310]
  ... the requester's gateway answers: RfqCommand(RISK_ANSWER)  [T-0310, ADR 065 section 6]
  RfqEngine.onRiskAnswer → resolve
    PASS: RfqProcessor.executeHeld(publisher, reporter, checkId)
      state = EXECUTED
      publisher.publishTradeExecuted(requesterSessionId, ...) → ExecutionReport
      publisher.publishTradeExecuted(dealerSessionId, ...) → ExecutionReport
      RfqTradeReporter.reportTrade(instrumentId, price, qty)
        fillEventQueue.offer(fillEvent [source=RFQ])    → market-data consumer
        lastTradePriceUpdateQueue.offer(priceUpdate)    → session layer RFQ slot
      notifyNonWinners(winner, tradedPrice)  // by the RFQ's dealer-feedback level
      RISK_RESOLVED journaled after both legs
    refusal: RfqProcessor.refuseHeld(verdict, text, publisher), RISK_RESOLVED
    then the effects that waited, in log order
    releaseProcessor(processor)

Market Data Layer
  BookChangeConsumer.drainFillEvents() consumes FillEvent(source=RFQ)
    DepthCacheEntry updated (lastPx, lastQty, SESSION_STATS fields)
    SnapshotPublisher.publish() → MarketDataSnapshotFullRefresh to subscribers
```

### Timer-Driven Window Close (W-1)

```
rfq-timer thread (T13):
  PriorityQueue fires: deadlineMs <= now
  [Primary role]
    RfqTimerCommandPublisher.publish(WINDOW_EXPIRED, rfqId)
      → the inbound MpscArrayQueue (numbered and logged by the engine, T-0306)
  [Standby role]
    RfqTimerStateTracker.record(rfqId, WINDOW_EXPIRED)

rfq-consumer thread (T12):
  commandType=TIMER_EXPIRY, timerType=WINDOW_EXPIRED
  RfqEngine.onTimerExpiry(command)
    RfqProcessor.onWindowExpired(publisher)
      if state != OPEN → return (idempotent)
      closeWindow(publisher)  [as above]
```

### Dealer Disconnect (cancel-on-disconnect=true)

```
QFJ acceptor thread:
  MarketAcceptor.onLogout(dealerSessionID)
    rfqTransport.send(RfqCommand(WITHDRAW_ALL_QUOTES, dealerSessionId))
    PendingWithdrawAllRegistry.register(dealerSessionId)

rfq-consumer thread:
  RfqEngine.onCommand(WITHDRAW_ALL_QUOTES)
    for each rfqId in RfqRegistry:
      processor.onDealerWithdrawAll(dealerSessionId, publisher)
        QuoteCollector.withdrawByDealer(dealerSessionId)
        [if NEGOTIATING and dealer == counterTarget]
          → back to QUOTES_PRESENTED or EXPIRED
        [if QUOTES_PRESENTED and 0 tradeable quotes remain]
          → EXPIRED
    eventPublisher.publishQuoteStatusExpired(dealerSessionId, rfqId) × affected RFQs
  PendingWithdrawAllRegistry.clear(dealerSessionId)  [sent as RfqEvent back to session]
```

---

## Configuration

As built (T-0304). `RfqProperties` (`market-app`) binds the `market.rfq.*` keys, with
`@Value` for the nested ones added later (`quote-window.max-timer-seconds`,
`quote-type.require-dealer-specification`, `quote-type.request-default`, `quote-selection.weighted.*`,
`allow-dealer-quote-update`, `max-concurrent-rfqs-per-requester-instrument`). `RfqSettingsValidator`
(`market-app`, run by `MarketConfigValidator`) holds Feature 011's start-up rules and the refused
keys. The generated catalog `docs/tech-design/reference/settings.md` has every key and default.

| Key | Type | Default | Validation |
|-----|------|---------|-----------|
| `market.rfq.enabled` | boolean | `false` | Legacy alias of `RFQ` in `market.features.quote-management` |
| `market.rfq.fix-port`, `market.artio.session.rfq-port` | — | — | Retired (ADR 047); refused at start-up |
| `market.rfq.quote-window.default-type` | enum | `TIMER` | One of `TIMER`, `MIN_DEALER`, `REQUESTER_CLOSE`, `FIRST_RESPONSE`; FATAL with `AUTO_BEST` if `REQUESTER_CLOSE` |
| `market.rfq.quote-window.timer-seconds` | int | 30 | 0 or less means 30 |
| `market.rfq.quote-window.max-timer-seconds` | long | 120 | 0 or less means 120 |
| `market.rfq.quote-window.min-timer-seconds` | long | 0 | T-0361 (Rule W-1): read by `@Value`, set by `RfqEngine.setMinWindowSeconds`; `QuoteWindowManager.openWindow` raises a requested expiry to it. FATAL when negative, above the maximum in effect, or above a set `list.quote-window-seconds` |
| `market.rfq.quote-window.min-dealers` | int | 2 | 0 or less means 2; WARN per MIN_DEALER instrument above its eligible dealers, or 1 with several (Rule W-2). `min-dealer-count` is refused |
| `market.rfq.quote-type.require-dealer-specification` | boolean | `false` | — |
| `market.rfq.quote-type.default-value` | enum | `TRADEABLE` | FATAL if `INDICATIVE` and `execution-mode=AUTO_BEST` |
| `market.rfq.quote-type.request-default` | enum | `TRADEABLE` | T-0342: what a QuoteRequest without 537 asks for. FATAL if neither `TRADEABLE` nor `INDICATIVE`; WARN if `TRADEABLE` with `default-value=INDICATIVE` |
| `market.rfq.quote-selection.strategy` | enum | `BEST_PRICE` | One of `BEST_PRICE`, `BEST_PRICE_AND_SIZE`, `WEIGHTED` |
| `market.rfq.quote-selection.weighted.price-weight`, `.size-weight` | double | — | Both required when strategy=WEIGHTED; each 0.0–1.0 |
| `market.rfq.anonymization.strategy` | enum | `ANONYMOUS` | The venue's disclosure model (T-0313); a group's `rfq-anonymization-strategy` and an instrument's `rfq.anonymization-strategy` override it |
| `market.rfq.anonymization.min-dealers` | int | 1 | 1 to `max-dealers`; the fewest dealer firms an `ANONYMOUS` request must reach; a group's `rfq-anonymization-min-dealers` and an instrument's `rfq.anonymization-min-dealers` override it |
| `market.rfq.execution-mode` | enum | `EXPLICIT` | FATAL if `AUTO_BEST` + `allow-negotiation=true`, + `INDICATIVE` default, or + a `REQUESTER_CLOSE` window (venue or instrument) |
| `market.rfq.max-concurrent-rfqs` | int | 1024 | Governs `RfqProcessorPool` size |
| `market.rfq.max-concurrent-rfqs-per-requester-instrument` | int | 1 | 0 = no limit |
| `market.rfq.max-dealers` | int | 64 | Governs `QuoteCollector` pre-allocated array size |
| `market.rfq.quantity-matching` | enum | `EXACT` | WARN per RFQ instrument if `AUTO_BEST` + `DEALER_QUANTITY` |
| `market.rfq.allow-dealer-quote-update` | boolean | `true` | — |
| `market.rfq.allow-negotiation` | boolean | `false` | FATAL with `AUTO_BEST` |
| `market.rfq.negotiation-timeout-seconds` | int | 0 | A counter's reply window; 0 takes the selection timeout's. FATAL if negative; WARN with `allow-negotiation` and both it and `selection-timeout-seconds` 0 (T-0357) |
| `market.rfq.selection-timeout-seconds` | int | 0 | (T-0357: the WARN against `negotiation-timeout-seconds` is retired) |
| `market.rfq.timer-batch-size`, `.expiry-batch-size` | int | 50 | Timers, and quote expiries, fired per `RfqTimerThread` tick; 0 or less means 50 |
| `market.rfq.dealer-feedback` (group `rfq-dealer-feedback`, instrument `rfq.dealer-feedback`) | `NONE`, `TRADED_AWAY`, `COVER`, `BEST` | `TRADED_AWAY` | WARN per multi-dealer RFQ instrument whose resolved level is `NONE` (also with `FULL_DISCLOSURE` or `POST_TRADE`). Replaces `done-away-notification`, refused at start-up (T-0314) |
| `market.rfq.recovery-timeout-seconds` | — | — | Not built; FATAL naming the task (RQ-10) |
| `market.rfq.show-size-to-dealers` (group `rfq-show-size-to-dealers`, instrument `rfq.show-size-to-dealers`) | boolean | `true` | Built by T-0312 (RQ-12; was FATAL as not built): whether invitations carry OrderQty, resolved per RFQ through `DealerPolicy.showsSize`. WARN per RFQ instrument whose resolved setting hides the size under `quantity-matching: EXACT`; projected into `market_instrument_groups` (V19) |
| `market.rfq.min-quote-size` (group `rfq-min-quote-size`, instrument `rfq.min-quote-size`) | long | `0` | T-0358 (Feature 011 design "Partial sizes"): the quote's and the acceptance's floor, resolved per RFQ through `DealerPolicy.minQuoteSize`; the rules in `QuoteSizes`. FATAL when negative at any tier; projected into `market_instrument_groups` (V20) |
| `market.rfq.quote-life` (group `rfq-quote-life`, instrument `rfq.quote-life`) | `PAST_CLOSE`, `END_AT_CLOSE` | `PAST_CLOSE` | T-0361 (Feature 011 design "Timers set by the requester and the dealer"): whether a ValidUntilTime may fall after quoting's close, resolved per RFQ through `DealerPolicy.quoteLife`; `RfqEngine.onQuote` applies Rule Q-S-6's refusal only under `END_AT_CLOSE`; projected into `market_instrument_groups` (V21) |
| `market.rfq.dealers-per-request.min`, `.max` | int | 1, `max-dealers` | T-0311: read by `@Value` (venue defaults of the group-able fields `RFQ_DEALERS_PER_REQUEST_MIN`/`MAX`). FATAL below 1, a max above `max-dealers`, an instrument's resolved min above its max, or above 1 under FIRST_RESPONSE; the Feature 033 services refuse the same on every change |
| `market.instrument-groups.groups[].rfq-dealers-per-request-min`, `-max` | Integer | (venue) | T-0311: `GroupConfig`; projected into `market_instrument_groups` (V13) |
| `market.instruments[].rfq.dealers-per-request-min`, `-max` | Integer | (group, then venue) | T-0311: `RfqInstrumentConfig`, seeded into the instrument's overrides |
| `market.firms[].rfq-dealer-firms` | list<Integer> | none (any) | T-0311: `FirmsProperties.Firm`; JDBC `market_firm_rfq_dealer_firms` (V14); `RfqDealerRelationships`. FATAL for an id no firm has, or the firm's own |
| `market.rfq.id-retention` | — | — | Retired; FATAL |
| `market.sessions[].rfq-cancel-on-disconnect` | boolean | `true` | Per session |
| `market.instruments[].trading-mode` | enum | `ORDER` | One of `ORDER`, `RFQ`, `BOTH` |
| `market.instruments[].rfq.quote-window-type` | enum | (group, then venue) | Seeded into the instrument's overrides; checked against `AUTO_BEST` |
| `market.rfq.no-dealer-list` | enum | `EVERYONE` | T-0352: `EVERYONE` or `REJECT` for an instrument naming no list; WARN per unlisted RFQ instrument under `REJECT` |
| `market.instruments[].rfq.dealers` | list<String> | (group's, else `no-dealer-list`) | Seeded into the instrument's overrides (`InstrumentConfigOverrides.rfqDealers`) |

### Flyway Migrations

New SQL migration `V5__add_rfq_config.sql` (or appropriate next version):

```sql
-- Session participant role and RFQ CoD configuration
ALTER TABLE market_sessions
    ADD COLUMN participant_role      VARCHAR(20) NOT NULL DEFAULT 'ORDER_ENTRY',
    ADD COLUMN rfq_cancel_on_disconnect BOOLEAN NOT NULL DEFAULT TRUE;

-- Instrument trading mode and per-instrument RFQ config
ALTER TABLE market_instruments
    ADD COLUMN trading_mode         VARCHAR(10) NOT NULL DEFAULT 'ORDER',
    ADD COLUMN rfq_quote_window_type VARCHAR(20),
    ADD COLUMN rfq_dealer_list      TEXT;  -- comma-separated SenderCompIDs or NULL

CREATE TABLE market_instrument_rfq_dealers (
    instrument_id  INTEGER    NOT NULL REFERENCES market_instruments(id),
    sender_comp_id VARCHAR(64) NOT NULL,
    PRIMARY KEY (instrument_id, sender_comp_id)
);
```

---

## Error Handling

All error responses and the class responsible for producing them:

| Condition | Response | Producer |
|-----------|---------|---------|
| `QuoteRequest` on `ORDER`-mode instrument (RF-1) | `QuoteRequestReject (35=AG, QuoteReqRejReason=1)` | `PreTradeValidator.validateRfq()` |
| `QuoteRequest` from `DEALER`-only session (RF-2) | `QuoteRequestReject (35=AG, QuoteReqRejReason=5)` | `PreTradeValidator.validateRfq()` |
| `Quote` from `REQUESTER`-only session (RF-2) | `QuoteStatusReport (35=AI, QuoteStatus=5)` | `PreTradeValidator.validateRfq()` |
| Dealer not in per-instrument allowlist (RF-3) | `QuoteStatusReport (35=AI, QuoteStatus=5, QuoteRejectReason=9)` | `PreTradeValidator.validateRfq()` |
| Duplicate `QuoteReqID` for active RFQ (RF-D-1) | `QuoteRequestReject (35=AG, QuoteReqRejReason=99, Text="Duplicate QuoteReqID...")` | `RfqEngine.onQuoteRequest()` |
| Concurrent RFQ limit exceeded (RF-D-2) | `QuoteRequestReject (35=AG, QuoteReqRejReason=99, Text="Concurrent RFQ limit exceeded...")` | `RfqEngine.onQuoteRequest()` |
| `RfqProcessorPool` exhausted | `QuoteRequestReject (35=AG, QuoteReqRejReason=99, Text="RFQ capacity exceeded")` | `RfqEngine.onQuoteRequest()` |
| Quote submitted after window closes (Q-S-1) | `QuoteStatusReport (35=AI, QuoteStatus=5, QuoteRejectReason=0 Other, Text="Quote window has closed")` | `RfqProcessor.onQuote()` |
| Quote update when `allow-dealer-quote-update=false` (Q-S-2) | `QuoteStatusReport (35=AI, QuoteStatus=5, QuoteRejectReason=6 DuplicateQuote)` | `QuoteCollector.addOrReplace()` |
| Passed dealer attempts resubmit | `QuoteStatusReport (35=AI, QuoteStatus=5, Text="Already passed on this RFQ")` | `QuoteCollector.addOrReplace()` |
| `ValidUntilTime` > window close (Q-S-6) | `QuoteStatusReport (35=AI, QuoteStatus=5)` | `RfqProcessor.onQuote()` |
| `QuoteType` required but absent (QT-1) | `QuoteStatusReport (35=AI, QuoteStatus=5, Text="QuoteType required")` | `QuoteTypeEnforcer` |
| `HIT_LIFT` on `ACTIVE_INDICATIVE` quote (QT-2) | `QuoteStatusReport (35=AI, QuoteStatus=5, Text="Quote is indicative only")` | `RfqProcessor.onHitLift()` |
| `HIT_LIFT` on withdrawn/passed/expired quote (TE-3) | `QuoteStatusReport (35=AI, Text="Quote no longer active")` | `RfqProcessor.onHitLift()` |
| `HIT_LIFT` while `OPEN` (W-1/W-2/W-4) (TE-10) | `BusinessMessageReject (35=j, BusinessRejectReason=4, Text="Quotes have not been presented...")` | `RfqProcessor.onHitLift()` |
| `COUNTER` while `NEGOTIATING` (NEG) | `QuoteStatusReport (35=AI, QuoteStatus=5, Text="Counter already outstanding")`, the counter's QuoteRespID (T-0357) | `RfqProcessor.onCounter()` |
| `COUNTER` on `ACTIVE_INDICATIVE` quote (NEG) | `QuoteStatusReport (35=AI, QuoteStatus=5, Text="Cannot counter an indicative quote")` | `RfqProcessor.onCounter()` |
| `COUNTER` while negotiation disabled (NEG-0) | `BusinessMessageReject (35=j, BusinessRejectReason=0, Text="Negotiation is not enabled for this venue")` (T-0357) | `ArtioQuoteResponseTranslator.refuseCounter()`; the engine's check (`RfqProcessor.onCounter()`, QuoteStatusReport 5) is the backstop |
| `COVER` while `NEGOTIATING` (NEG-9) | `BusinessMessageReject (35=j, BusinessRejectReason=5, Text="COVER not permitted while NEGOTIATING")` | `RfqProcessor.onQuoteResponse()` |
| `QuoteRespType=3` (Expired) inbound (TE-9) | `BusinessMessageReject (35=j, BusinessRejectReason=0, Text="QuoteRespType=3 not supported...")` | `FIXTranslator` |
| `QuoteRespType=5` (Done Away) inbound (TE-9) | `BusinessMessageReject (35=j)` | `FIXTranslator` |
| `QuoteRespType=7` (End) inbound (TE-9) | `BusinessMessageReject (35=j, BusinessRejectReason=0, Text="QuoteRespType=7 not supported")` | `FIXTranslator` |
| W-4 targeting multiple dealers | `QuoteRequestReject (35=AG, QuoteReqRejReason=99, Text="FIRST_RESPONSE window type requires single-dealer RFQ")` | `DealerRouter` |
| `AUTO_BEST` + `REQUESTER_CLOSE` (global or per-instrument) | FATAL at startup | `MarketConfigValidator` |
| `AUTO_BEST` + `allow-negotiation=true` | FATAL at startup | `MarketConfigValidator` |
| `AUTO_BEST` + `quote-type.default-value=INDICATIVE` | FATAL at startup | `MarketConfigValidator` |
| `WEIGHTED` strategy without weight keys | FATAL at startup | `MarketConfigValidator` |
| `dealer-feedback=NONE` (an instrument's resolved level) + multi-dealer instrument | WARN at startup: "dealer-feedback=NONE for multi-dealer RFQ instrument {instrumentId} — losing dealers are told only that their quote was removed …" | `RfqSettingsValidator` |
| `FULL_DISCLOSURE` or `POST_TRADE` (an instrument's resolved model) + `dealer-feedback=NONE` | WARN at startup | `RfqSettingsValidator` |
| Resolved anonymous minimum below 1 or above `max-dealers`, or above 1 for an `ANONYMOUS` instrument under a FIRST_RESPONSE window | FATAL at startup and on every instrument or group change (T-0313) | `RfqDealerBoundsCheck` |
| `ANONYMOUS` request reaching fewer dealer firms than the anonymous minimum | `QuoteRequestReject (35=AG, 658=8, Text="Too few dealers for an anonymous request: k can be asked, at least m are needed")` | `RfqProcessor` |
| List whose lines resolve to different models | `QuoteRequestReject (35=AG, 658=99, Text="Line k: lines j and k have different disclosure models")` | `RfqEngine.onQuoteList` |
| `AUTO_BEST` + `quantity-matching=DEALER_QUANTITY` | WARN at startup | `MarketConfigValidator` |
| `allow-negotiation=true` with `negotiation-timeout-seconds` and `selection-timeout-seconds` both 0 (T-0357; replaces the retired "selection below negotiation" WARN) | WARN at startup | `RfqSettingsValidator` |
| `min-dealer-count` > eligible dealers for any instrument | WARN at startup | `MarketConfigValidator` |
| RFQ inbound queue full | `BusinessMessageReject (35=j, BusinessRejectReason=4, Text="RFQ queue full")` | `SessionHandler` |

---

## Acceptance Criteria Mapping

All 90 ACs are covered. The table below maps each AC to the implementing class(es):

| AC | Key Rule | Implementing Class(es) |
|----|---------|----------------------|
| AC-RFQ-01 | RF-1 trading mode | `PreTradeValidator.validateRfq()` |
| AC-RFQ-02 | RF-TM, RFQ enters OPEN | `RfqEngine.onQuoteRequest()`, `RfqProcessor.open()` |
| AC-RFQ-03 | RF-PR, DEALER cannot request | `PreTradeValidator.validateRfq()` |
| AC-RFQ-04 | RF-PR, REQUESTER cannot quote | `PreTradeValidator.validateRfq()` |
| AC-RFQ-05 | RF-3 allowlist | `PreTradeValidator.validateRfq()`, `DealerRouter` |
| AC-RFQ-06 | Q-S-1 quote accepted | `RfqProcessor.onQuote()`, `QuoteCollector.addOrReplace()` |
| AC-RFQ-07 | Q-S-1 too late | `RfqProcessor.onQuote()` |
| AC-RFQ-08 | RF-FIX dual ports | `MarketAcceptor` (two `SocketAcceptor` instances) |
| AC-RFQ-09 | W-1 timer | `TimerWindowStrategy`, `QuoteWindowManager`, `PerQuoteExpiryMonitor`, timer thread T13 |
| AC-RFQ-10..11 | W-1 ExpireTime override, cap | `QuoteWindowManager.openWindow()` |
| AC-RFQ-12 | W-2 min-dealer | `MinDealerWindowStrategy` |
| AC-RFQ-13 | W-3 requester-controlled | `RequesterControlledStrategy`, `RfqProcessor.onQuoteResponse()` |
| AC-RFQ-14 | W-4 first-response | `FirstResponseStrategy` |
| AC-RFQ-15..16 | Q-S-2 update / no-update | `QuoteCollector.addOrReplace()` |
| AC-RFQ-17 | Q-S-3 withdrawal | `QuoteCollector.withdrawByDealer()`, `RfqProcessor.onDealerWithdrawAll()` |
| AC-RFQ-18..19 | Q-S-4 dealer pass | `QuoteCollector.passByDealer()` |
| AC-RFQ-20 | QT-2 zero tradeable at close | `RfqProcessor.closeWindow()` |
| AC-RFQ-21..23 | QT-1 QuoteType policy | `QuoteTypeEnforcer` |
| AC-RFQ-24 | QT-2 HIT_LIFT on indicative | `RfqProcessor.onHitLift()` |
| AC-RFQ-25 | QP-1 ranking | `QuoteSelector` |
| AC-RFQ-26..27 | Q-S-6 ValidUntilTime | `RfqProcessor.onQuote()` |
| AC-RFQ-28..29 | Q-S-6 per-quote expiry | `PerQuoteExpiryMonitor`, `RfqProcessor.onQuoteExpired()` |
| AC-RFQ-30 | QP-1 BEST_PRICE | `BestPriceStrategy` |
| AC-RFQ-31 | QP-2 ANONYMOUS | `RfqProcessor` (counterparty 0), `ArtioRfqResponsePoller` (no Parties) |
| AC-RFQ-32 | QP-2 POST_TRADE | `RfqDisclosure.namesOnTheFill()`, `RfqProcessor`, `ArtioRfqResponsePoller.counterpartyPartyId` |
| AC-RFQ-33 | TE-1 HIT_LIFT → ExecutionReport | `RfqProcessor.onHitLift()`, `SessionHandler` (builds FIX ExecReport) |
| AC-RFQ-34 | TE-3 withdrawn quote | `RfqProcessor.onHitLift()` |
| AC-RFQ-35 | TE-2 AUTO_BEST | `RfqEngine.autoExecute()`, `RfqProcessor.autoExecuteBest()` |
| AC-RFQ-36..38, 148..150 | TE-5 non-winner notify by dealer-feedback level (T-0314) | `RfqProcessor.notifyNonWinners()`, `BestExecutionLog.executed()` (the cover), `RfqEventPublisher`, `ArtioRfqResponsePoller.buildDealerNotice()` (Price 44) |
| AC-RFQ-39..41 | TE-6 requester PASS / QuoteCancel | `RfqProcessor.onRequesterPass()`, `RfqProcessor.onRequesterCancel()` |
| AC-RFQ-42 | TE-7 COVER | `RfqProcessor.onQuoteResponse()` (COVER branch) |
| AC-RFQ-43..44 | NEG negotiation, second counter | `RfqProcessor.onCounter()` |
| AC-RFQ-45 | NEG negotiation timer | `NegotiationTimeoutMonitor`, `RfqProcessor.onNegotiationTimeout()` |
| AC-RFQ-46..47 | MD-1, MD-3 trade print / last price | `RfqTradeReporter`, `BookChangeConsumer.drainFillEvents()` |
| AC-RFQ-48 | RF-TM BOTH mode isolation | Layer isolation (no shared state between `market-rfq` and `market-matching`) |
| AC-RFQ-49 | QP-3 non-best selection | `RfqProcessor.onHitLift()` (any `ACTIVE_TRADEABLE` quoteId) |
| AC-RFQ-50 | W-4 + dealer pass | `FirstResponseStrategy`, Eager EXPIRED rule in `RfqProcessor.closeWindow()` |
| AC-RFQ-51 | NEG → EXECUTED via other dealer | `RfqProcessor.onHitLift()` (while NEGOTIATING, non-counter-target) |
| AC-RFQ-52..53 | NEG → CANCELLED | `RfqProcessor.onRequesterCancel()`, `RfqProcessor.onRequesterPass()` |
| AC-RFQ-54..54a | NEG timer, quotes remain / 0 | `RfqProcessor.onNegotiationTimeout()` |
| AC-RFQ-55 | Window timer backstop during NEG | `RfqProcessor.onWindowExpired()` (idempotent guard: if not OPEN → transitions to EXPIRED from any non-terminal state) |
| AC-RFQ-56 | Dealer responds to stale counter | `RfqProcessor.onQuote()` (rejects when state is terminal or EXPIRED) |
| AC-RFQ-57..58 | TE-8 selection timeout | `SelectionTimeoutMonitor`, `RfqProcessor.onSelectionTimeout()` |
| AC-RFQ-59 | DC-1 requester disconnect | `MarketAcceptor.onLogout()` → `RfqCommand(QUOTE_CANCEL/CANCEL_RFQ)` |
| AC-RFQ-60..68 | DC-2, DC-3 dealer CoD logic | `MarketAcceptor.onLogout()`, `RfqEngine.onCommand(WITHDRAW_ALL_QUOTES)`, `PendingWithdrawAllRegistry` |
| AC-RFQ-69 | Sequential processing | Single `rfq-consumer` thread (T12) |
| AC-RFQ-70..72 | TE-9 unsupported QuoteRespType | `FIXTranslator` |
| AC-RFQ-73 | NEG second COUNTER different dealer | `RfqProcessor.onCounter()` |
| AC-RFQ-74..80 | TE-4 quantity matching policies | `RfqProcessor.validateQuantityPolicy()`, `RfqProcessor.resolveExecQuantity()` |
| AC-RFQ-81..84 | TE-10 premature HIT_LIFT/COUNTER in OPEN | `RfqProcessor.onHitLift()`, `RfqProcessor.onCounter()` |
| AC-RFQ-85..86 | Q-S-1 quote in QUOTES_PRESENTED | `RfqProcessor.onQuote()` |
| AC-RFQ-87 | Pool exhaustion message | `RfqEngine.onQuoteRequest()` |
| AC-RFQ-88..90 | Config validation | `MarketConfigValidator` |

---

## Dealer selection (T-0311, RQ-11)

As built; the rules are in Feature 011 design, "Dealer selection".

| Where | Class | What |
|-------|-------|------|
| market-session | `ArtioFixDecoders.PartiesReader` | Reads the QuoteRequest's Parties field by field (the parser has no dictionary): PartyID begins an entry; keeps the PartyRole 35 firms, each once, or the first problem |
| market-session | `ArtioFixTranslator.translateQuoteRequest` | After the QuoteType check, before `RfqIds.openRfq`: refuses a Parties problem (658=99) or more firms than `setMaxNamedDealers` (`market.rfq.max-dealers`, 658=8); puts `firmId` and the named firms on `MutableRfqCommand` |
| market-session | `SessionRegistry` | The CompID index is a `ConcurrentHashMap`; `version()` rises after every register and unregister; `sessions()` copies them |
| market-session | `ValidationCauses` | `inferValidationCause`, moved out of the translator to keep it under the file-length limit |
| market-api | `RfqCommand.firmId()`, `namedDealerCount()`, `namedDealer(i)` | Defaults 0, 0 and none |
| market-transport | `RfqCommandCodec`, `ChronicleRfqCommandLog` (gone, T-0617) | Schema version 10: `firmId` at offset 92, group `namedDealers`; entries read by their own length, a 112-byte (version 9) entry as naming none |
| market-rfq | `DealerPolicy` | The firm of a dealer (since T-0310 its RFQ participant number, from its logon), whether a firm is a dealer firm, `mayAsk`, the bounds, whether the window is FIRST_RESPONSE; `DealerPolicy.OPEN` when none is wired. T-0310: implemented by `EntryPolicy` from the entry |
| market-rfq | `RfqProcessor.open(command, router, online, everyDealer, policy, …)` | The checks in order; candidates, then the firm-by-firm fill of `max-dealers` sessions into pre-allocated arrays (grown only for a longer list); the refusals |
| market-rfq | `EntryPolicy` (T-0310; `RfqEngine.setDealerPolicy` before it) | Set for each request or line from its entry; the dealers logged on (from the `SESSION_UP`s in the log) for an `EVERY_DEALER` instrument |
| market-app | `RfqDealerPolicy` | Read by the gateway's `RfqGatewayTerms` (T-0310), not the engine: a CompID's firm from the registry, the dealer firms rebuilt on the registry's version, the bounds and window type from `InstrumentEffectiveConfigResolver`; what it resolves travels in the QuoteRequest entry |
| market-app | `RfqDealerRelationships` | From `market.firms[*].rfq-dealer-firms`, or the `market_firm_rfq_dealer_firms` table on the JDBC source |
| market-app | `RfqSettingsValidator` | The FATAL and WARN rules above |

## Counters (T-0357, RQ-18)

Feature 011 design "Counters"; api-contracts "8. Counter".

- **Session layer.** `ArtioQuoteResponseTranslator` (split out of `ArtioFixTranslator`, which was at its
  2,000-line limit) translates every QuoteResponse. A QuoteID naming one of the session's own quotes as a
  dealer (`RfqIds.dealerQuote`) is a dealer's answer: 1 accepts, 6 declines, sent as QUOTE_RESPONSE with
  `side` `RfqCommand.RESPONSE_DEALER_ACCEPTS` (2) or `RESPONSE_DEALER_DECLINES` (3) under the session's number
  (T-0310: the engine knows its participant from the logon), the accept's Price in `bidPrice` and its
  QuoteRespID as the command's client id (T-0310: the engine gives the reference and checks the repeat). A QuoteID both readings
  resolve is refused unless QuoteReqID settles it. A counter is refused while `allow-negotiation` is off
  (`ArtioFixTranslator.setAllowNegotiation`, wired in `SessionConfiguration`), and its price is checked and
  put on the command: `askPrice` for a buy, `bidPrice` for a sell (T-0312: on a two-way request by the
  Side it names, which the command carries in `responseSide`; T-0357 put a two-way's OfferPx in
  `askPrice` too). Every counter's QuoteRespID is registered (`RfqIds.registerResponse`). *(T-0310: it travels as the command's client id; the engine checks it and journals it as an `RFQ_CONTEXT` record, from which `RfqIds` learns it.)*
- **Engine.** `RfqProcessor` keeps the counter (`counterDealer`, `counterQuoteId`, `counterPrice`,
  `counterOffer`, `counterRef`) and `quotingOpen` apart from the state; `onCounter`, `onCounterAccepted`,
  `onCounterDeclined`, `onNegotiationTimeout(quoteId)`, and `endCounter`, which returns the RFQ to `OPEN`
  or `QUOTES_PRESENTED`. `onQuote` takes the countered dealer's quote as its re-quote. `execute` takes the
  requester's and the dealer's references. `RfqEngine.afterCommand` arms the selection timer
  (`takeSelectionDue`, with the generation) and the reply window (`takeReplyWindowDue`).
- **Events.** `RfqEventPublisher.publishCounter` (DEALER_NOTICE 2: price, side, quantity, a two-way's
  offer), `publishCounterStatus` (QUOTE_STATUS with the counter's reference), `publishQuotePresented` with
  a reference, `publishStatusReport` with `counterPrice` (RfqEvent schema 14).
- **Poller.** `buildDealerNotice` writes a counter's Price, Side, OrderQty, and BidPx and OfferPx on a
  two-way request; `buildPresentedQuote` and `buildQuoteStatus` the counter's QuoteRespID; `buildTradeExecuted`
  the dealer's accept's QuoteRespID; `buildStatusReport` Price from `counterPrice`.

## Two-way requests and size disclosure (T-0312, RQ-12)

Feature 011 design "Two-way requests and size disclosure"; api-contracts "5. Acceptance", "8. Counter".

- **Session layer.** `ArtioQuoteResponseTranslator.sideProblem` checks a hit's and a counter's Side (54)
  before the QuoteRespID is claimed: required on a two-way request (BusinessMessageReject 380=5, else 0
  for a value other than 1 or 2), the request's own on a one-way request (380=0). The chosen side goes on
  the command as `RfqCommand.responseSide()` (FIX's 1 or 2, 0 none; `MutableRfqCommand.responseSide`);
  `tradeSide` picks a counter's price field and its tick check's field name.
- **Command log.** `RfqCommand` schema 15 adds `responseSide` (uint8 at offset 116, the block's padding,
  `sinceVersion="15"`); `RfqCommandCodec.Logged` carries it, an older entry and a version 9 one reading 0.
- **Engine.** `RfqProcessor` passes the traded side as a parameter: `onHitLift(…, responseSide)` and
  `onCounterAccepted` (from `counterSide`) through the risk check, `resolveExecPrice(quote, tradeSide)` and
  `execute(…, tradeSide)` (fills, trade print, trades in flight, `BestExecutionLog.executed`). `prepare`
  refuses a two-way request under AUTO_BEST and keeps `showSize` (`DealerPolicy.showsSize`); every
  invitation goes through `invite`, flagged `RfqEvent.INVITATION_SIZE_HIDDEN` with the true quantity.
  `QuoteEntry.statedQuantity` keeps what the dealer stated; `quantity` is the size taken (stated, else the
  requested size). `refuseAcceptance` carries the hit's side, as does the engine's refusal on an ended
  RFQ. The static dealer-choice helpers moved to `DealerChoice` (RfqProcessor was at the 2,000-line limit).
- **Partial sizes (T-0358).** `QuoteSizes` holds the per-side size rules and the floors; `QuoteEntry`
  keeps each side's stated and taken size (`statedQuantity` went), `Quote.quantity(Side)` ranks by the
  side; `onHitLift` and `onCounter` bound the command's OrderQty; `execute` takes the size accepted; the
  minimum comes from `DealerPolicy.minQuoteSize` at `prepare`. See market-rfq 5.11c.
- **Client- and dealer-set timers (T-0361).** `QuoteWindowManager.setMinTimerSeconds` floors a requested
  expiry before the strategy and the cap; `RfqProcessor` keeps `RfqQuoteLife` from `DealerPolicy.quoteLife`
  at `prepare` (`quotesEndAtClose()`); `RfqEngine.armQuoteExpiry` arms a quote's timer at most
  `max-timer-seconds` ahead and `onQuoteExpiryTimer` re-arms it until `liveQuoteValidUntil` has passed;
  `RfqTimerCommandPublisher`'s entries order equal deadlines by timer type. See market-rfq 5.11d.
- **Events.** `publishInvitation(…, sizeHidden)`, `publishDealerNotice(…, tradedSide)` (Side under
  `BEST`), `publishStatusReport(…, counterPrice, counterSide)`; a counter event has one price and its
  side, quantity 0 when the size is hidden. No RfqEvent field is new; its entries are written as schema 15.
- **Best-execution record.** `RfqBestExecutionView.tradeSide()` (`TRADE_SIDE_NONE`, `_BUY`, `_SELL`;
  `tradeSideName`, `tradeSideOf`), `RfqBestExecution.tradeSide` (int8 at offset 150 of template 11,
  id 62, read from a version 15 entry only); the cover and a traded RFQ's strategy rank on the traded
  side. A crash-rule partial record took it from the requester's journaled fill (T-0310: no partial records; the start's replay holds the whole RFQ).
  The audit JSON writes it as a number; the admin API as `trade.side`.
- **Poller.** `invitationEntry` leaves OrderQty out on the flag; `buildStatusReport` and
  `buildPresentedQuote` write BidSize and OfferSize only above 0; Side (54) with a counter's Price on a
  status answer and with the traded price on QuoteResponse 4 and 5, only for an event of schema version
  0 or 15 on (`carriesTradedSide`); a counter journaled before T-0312 with side 2 is still written with
  BidPx and OfferPx.
- **Settings.** `GroupableField.RFQ_SHOW_SIZE_TO_DEALERS`, the records' new component and their
  pre-T-0312 constructors, `InstrumentEffectiveConfigResolver` (instrument → group → venue),
  `RfqDealerPolicy.showsSize`, `RfqProperties.showSizeToDealers`, the group and instrument properties,
  migration V19 (`InstrumentGroupJdbcDualWriter`, `JdbcUpsert.Value.flag`), the admin `rfqShowSizeToDealers`,
  `RfqSettingsValidator`'s WARN.

## Concurrency Notes

The RFQ engine adds two new threads to the system (T12 and T13) plus conditional threads T15 (`rfq-lease-heartbeat`) and T3 (one per RFQ FIX session). These are documented in `docs/tech-design/concurrency.md §1`.

### Thread ownership

| State | Owner | Locking |
|-------|-------|---------|
| `RfqRegistry` | `rfq-consumer` (T12) | None |
| `RfqProcessor` (per-RFQ state machine) | `rfq-consumer` (T12) | None |
| `QuoteWindowManager` timer deadlines | `rfq-timer` (T13) writes, `rfq-consumer` (T12) reads via queue | None (queue handoff) |
| `RfqTimerStateTracker` | `rfq-timer` (T13) writes (standby only), `rfq-consumer` (T12) flushes on lease acquisition | None (single-threaded per role) |
| `PendingWithdrawAllRegistry` | Session threads (T3) write, `MarketAcceptor` reads on Logon | `ConcurrentHashMap` |

### Timer flush on lease acquisition

When `RfqLeaseHolder` transitions from standby to primary (lease acquired), the `rfq-consumer` thread (T12) drains `RfqTimerStateTracker.firedPending` before resuming normal command log tailing. This flush submits synthetic `RfqCommand` frames to the RFQ sequencer. Idempotency is guaranteed: the `RfqProcessor` state machine guards against duplicate timer events (e.g. `onWindowExpired()` has `if state != OPEN → return`).

### Allocation-free hot path (N-10)

In Topology B/C the `rfq-consumer` thread must allocate zero objects per `RfqCommand`:

| Hot-path operation | Allocation mechanism |
|-------------------|----------------------|
| `RfqProcessor` per NEW_RFQ | `RfqProcessorPool` (pre-allocated array-backed stack) |
| `QuoteCollector` per RFQ | Pre-allocated inside `RfqProcessor`; arrays sized to `market.rfq.max-dealers` |
| `QuoteEntry` per dealer quote | Pre-allocated array inside `QuoteCollector` |
| `RfqEvent` outbound | SBE flyweight over pre-allocated `UnsafeBuffer` per publisher write |
| Timer command objects | Pre-allocated pool in `RfqTimerCommandPublisher` |
| `FillEvent` objects | Pre-allocated pool in `RfqTradeReporter` (size: `market.rfq.max-concurrent-rfqs`) |
| `LongHashMap` operations | Agrona (no boxing) |
| Pool exhaustion on NEW_RFQ | Return null → reject, no heap allocation |

In Topology A, allocation is best-effort relaxed per constitution §3 (N-10). `RfqProcessorPool.claim()` may allocate a new `RfqProcessor` on exhaustion with a WARN log.

### W-4 + AUTO_BEST atomic processing

For `execution-mode=AUTO_BEST` combined with W-4 (`FIRST_RESPONSE`), receipt of the dealer's `Quote` triggers window close and auto-execution in a **single processing step** on the `rfq-consumer` thread. No `TIMER_EXPIRY` synthetic command is submitted to the RFQ sequencer for this path. This is the explicit exception noted in `docs/system-design/features/011-rfq-engine/design.md §Timer Synthetic Commands`.

### W-4 + PASS Eager EXPIRED rule

In strategy W-4 (`FIRST_RESPONSE`), the window closes on the first dealer response (quote or pass). If that response is a PASS and no other dealer has already submitted a quote, the RFQ has no `ACTIVE_TRADEABLE` quotes and must immediately expire. The Eager EXPIRED rule handles this as a **single EXPIRED transition** — it avoids a window-close event followed by an immediate zero-tradeable-quotes expiry. `RfqProcessor.closeWindow()` checks the quote count after applying the PASS and, if zero tradeable quotes remain, transitions directly to EXPIRED without emitting a separate window-close event. No duplicate EXPIRED event is emitted.

### Timer mutual cancellation

When both the selection timer (T-TE-8) and the negotiation timer (T-NEG-6) are armed concurrently, each timer thread cancels the other's `TimerEntry` from its priority queue when it fires. The cancel is a queue removal by `(rfqId, timerType)` key. Because both timers run on the same `rfq-timer` thread (T13), there is no race condition — the cancel is applied on the same thread before producing the synthetic command.

---

## Phase 9 wiring gaps (system-test deferral)

The six `RfqSystemTest` scenarios planned by Phase 9 of `docs/test-coverage-plan.md` are **deferred**. Engine-level lifecycle, disclosure, pool exhaustion and cancel paths are unit-tested by [`RfqEngineEndToEndTest`](../../../market-rfq/src/test/java/com/soliscode/market/rfq/RfqEngineEndToEndTest.java), [`RfqEngineDisclosureTest`](../../../market-rfq/src/test/java/com/soliscode/market/rfq/RfqEngineDisclosureTest.java) and [`RfqProcessorPoolDispatchTest`](../../../market-rfq/src/test/java/com/soliscode/market/rfq/RfqProcessorPoolDispatchTest.java), but the end-to-end FIX-wire path cannot be exercised in topology-A today because of five wiring gaps documented in the Phase 9 progress entry:

1. **`market.rfq.enabled` is unset in `application-topology-a.yml`.** Both [`RfqConfiguration`](../../../market-app/src/main/java/com/soliscode/market/app/config/RfqConfiguration.java#L42) and the [`rfqTransport`](../../../market-app/src/main/java/com/soliscode/market/app/config/TopologyAConfiguration.java#L73) bean are gated by `@ConditionalOnProperty(name="market.rfq.enabled", havingValue="true")`, so the entire RFQ subsystem (engine, transport, lease manager, processor pool, builder beans) is absent from the system-test Spring context.
2. **No FIX→`RfqCommand` translator in `market-session`.** `SessionHandler` and `FIXTranslator` do not parse `QuoteRequest` (35=R), `Quote` (35=S), `QuoteCancel` (35=Z), or `QuoteResponse` (35=AJ). Nothing in `MarketAcceptor.fromApp` routes RFQ messages to the `rfqTransport` queue, so even if the engine were running, no real FIX client could feed it commands.
3. **`RfqEventPublisher.publish` is broken.** [`RfqEventPublisher.publish`](../../../market-rfq/src/main/java/com/soliscode/market/rfq/RfqEventPublisher.java#L100) calls `transport.send(null)` for every event — the inline comment admits "the actual direction semantics are enforced by market-app wiring." No `RfqEvent` is ever serialized onto a session-side queue, so the engine cannot deliver `QuoteRequestBroadcast`, `QuoteStatusUpdate`, `QuotePresented`, or `TradeExecuted` events to any FIX client.
4. **`DealerRouter` bean in topology-A is empty.** [`RfqConfiguration.dealerRouter`](../../../market-app/src/main/java/com/soliscode/market/app/config/RfqConfiguration.java#L99) constructs a `DealerRouter` with `Collections.emptyMap()` and `int[0]`. A QuoteRequest broadcast resolves zero eligible dealers — no dealer ever sees the request, so no quote is ever submitted.
5. **`RfqEngine.run()` is never started.** The `rfqEngine` bean is created in `RfqConfiguration` but no production code anywhere in `market-app` calls `rfqEngine.run()` or starts a daemon thread for the engine's busy-loop drain. The bean is functionally dead — even with all four issues above fixed, the engine would never drain its inbound queue.

### AC mapping (additions)

| AC ID | Implementation Point |
|-------|---------------------|
| AC-RFQ-31 | T-0313: under `ANONYMOUS` [`RfqProcessor`](../../../market-rfq/src/main/java/com/soliscode/market/rfq/RfqProcessor.java) passes counterparty 0 on every event, so the session layer sends no Parties (453) and each firm's drop copy leaves out the other side's Account and ClOrdID. Verified by `RfqEngineDisclosureTest` and `RfqDisclosureSystemTest`. |
| AC-RFQ-32 | T-0313: under `POST_TRADE` (`RfqDisclosure.namesOnTheFill()`) `RfqProcessor` passes the counterparty on the fills only; `ArtioRfqResponsePoller` names the dealer on the requester's fill (PartyRole 35) and the requester on the dealer's (PartyRole 17). Verified by `RfqEngineDisclosureTest`, `ArtioRfqResponsePollerPartiesTest` and `RfqDisclosureSystemTest`. |
| AC-RFQ-33 | [`RfqEngine.onCommand`](../../../market-rfq/src/main/java/com/soliscode/market/rfq/RfqEngine.java#L119) → `onQuoteResponse` → [`RfqProcessor.onHitLift`](../../../market-rfq/src/main/java/com/soliscode/market/rfq/RfqProcessor.java#L134) publishes two `TradeExecuted` events. Verified by `RfqEngineEndToEndTest.shouldCompleteFullLifecycleQuoteRequestQuoteHitLiftEndsWithTradeExecuted`. |
| AC-RFQ-39 | [`RfqProcessor.onRequesterPass`](../../../market-rfq/src/main/java/com/soliscode/market/rfq/RfqProcessor.java#L234) marks `CANCELLED` and notifies all active dealers. Verified by `RfqEngineEndToEndTest.shouldCancelRfqWhenRequesterSendsPass`. |
| AC-RFQ-40 | [`RfqProcessor.onRequesterCancel`](../../../market-rfq/src/main/java/com/soliscode/market/rfq/RfqProcessor.java#L223) marks `CANCELLED` from any non-terminal state. Verified by `RfqEngineEndToEndTest.should_cancelRfq_whenRequesterSendsQuoteCancelWhileOpen`. |
| AC-RFQ-87 | [`RfqEngine.onQuoteRequest`](../../../market-rfq/src/main/java/com/soliscode/market/rfq/RfqEngine.java#L131) checks `processorPool.claim() == null` and emits `publishReject(..., "RFQ capacity exceeded")`. Verified by `RfqEngineEndToEndTest.shouldRejectQuoteRequestWhenProcessorPoolExhausted` and `RfqProcessorPoolDispatchTest.shouldRejectFurtherRequestsWhenPoolFullySaturatedAndNoneTerminal`. |

---

## Dependencies on Other Features

| Feature | Dependency | Notes |
|---------|-----------|-------|
| Feature 004 — Pre-Trade Checks | Shared `PreTradeValidator` | RFQ rules RF-1..RF-6 added as a new section to the sequential method chain |
| Feature 005 — FIX Session | Dual FIX 4.4 acceptors | Both ports share `ParticipantRegistry` and `InstrumentStateStore` |
| Feature 006 — Market Data | RFQ trade print delivery | `RfqTradeReporter` → `FillEvent` queue → `BookChangeConsumer.drainFillEvents()` |
| Feature 008 — Cancel-on-Disconnect | Dealer CoD pattern | `PendingWithdrawAllRegistry` analogous to `PendingCancelAllRegistry`; DC-2/DC-3 rules |
| Feature 009 — Persistence | RFQ sequencer log, standby tailing | Topology B/C only; same `SequencerLogTransport` pattern as matching layer |
| Feature 012 — Matching HA | Lease management | Same `LeaseManager` interface; separate etcd lease key `market/rfq/lease/shard-N`; `EtcdLeaseManager` reused |
