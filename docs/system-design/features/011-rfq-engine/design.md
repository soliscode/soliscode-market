# Feature 011 — RFQ Engine: Design

## Summary

The RFQ engine is a separate deployable component (`market-rfq`) that manages the full lifecycle of Request-for-Quote sessions: collecting quotes from dealers, ranking and presenting them to the requester, and executing the selected trade. It is fully isolated from the order book -- instruments may support orders, RFQs, or both via a `tradingMode` config flag, with no cross-contamination of liquidity.

The RFQ engine communicates with the session layer through the same `Transport<RfqCommand, RfqEvent>` interface used by the matching engine, making it topology-transparent: it can run in the same JVM as the session layer (topology A) or as a separate process (topologies B and C).

RFQ runs on **standard FIX 4.4** on the order-entry sessions, governed by each session's RFQ role. The wire contract is `api-contracts.md`, "RFQ over FIX 4.4" (ADR 047, T-0300), which replaced the dedicated RFQ port and the QuoteStatusReport-based messages this design first specified.

## Scope

**In scope:**
- RFQ on the FIX 4.4 order-entry sessions, standard FIX 4.4 RFQ messages (ADR 047)
- Multi-dealer and single-dealer RFQ workflows
- Four configurable quote window strategies: timer, min-dealer-threshold, requester-controlled, first-response
- Quote submission, update, withdrawal, and explicit dealer pass (QuoteStatus=11)
- QuoteType enforcement: Indicative vs. Tradeable; configurable requirement and default
- Per-quote ValidUntilTime (dealer-specified expiry; after the window close under quote life `PAST_CLOSE`, the default, capped at it under `END_AT_CLOSE`, T-0361) and a requester ExpireTime within a minimum and maximum window (T-0361)
- Three configurable quote selection/ranking strategies: best-price, best-price-and-size, weighted
- Three disclosure models, per instrument, group or venue: full disclosure, anonymous (with a minimum of dealers), post-trade (T-0313, "Disclosure models")
- Two execution modes: explicit requester acceptance and auto-best
- What losing dealers learn, by a dealer-feedback level per instrument, group or venue (T-0314)
- Requester PASS (QuoteRespType=6) and COVER (QuoteRespType=4) handling
- Optional single-round negotiation (counter-quote)
- Trade print publication to market data feed; quote prices remain private
- RFQ pre-trade validation rules (RF-1..RF-6) integrated into the shared `PreTradeValidator` pipeline
- `tradingMode` config flag per instrument (ORDER | RFQ | BOTH)
- Participant roles: REQUESTER, DEALER, BOTH

**Out of scope:**
- Full multi-round negotiation (more than one counter round per dealer)
- Streaming/ESP (electronic streaming prices)
- Cross-instrument package RFQs
- RFQ liquidity sharing with the order book

## Derivation Notes

| Question | Decision | Rationale |
|----------|----------|-----------|
| FIX version for RFQ | Standard FIX 4.4 on the order-entry sessions (ADR 047, superseding a dedicated RFQ port) | One session per participant, as FXall-style venues run; the FIX 4.4 RFQ messages already describe a venue between requesters and dealers |
| Separate JVM vs. in-process | Separate deployable; runs in same JVM in topology A via `InProcessTransport` | Consistent with matching engine model; topology is a deployment detail, not a code difference |
| Transport interface reuse | `Transport<RfqCommand, RfqEvent>` -- same generic interface as `Transport<MatchingCommand, MatchingEvent>` | Avoids a new cross-layer communication mechanism; all transport pluggability comes for free |
| Isolation from order book | Full isolation -- no shared liquidity | Simplest correct model; shared liquidity would require the CLOB engine to be aware of RFQ quotes, coupling two independent layers |
| QuoteType enforcement | Configurable: require specification or apply a configurable default | Different dealer communities have different discipline; making it required is too strict for some markets, but the default must be explicit to avoid ambiguity |
| QuoteType default | Configurable per `market.rfq.quote-type.default-value` (TRADEABLE or INDICATIVE) | A venue may prefer conservative default (INDICATIVE) or assume firm quotes (TRADEABLE) depending on the participant base |
| Dealer pass | Explicit PASS via `Quote` with `QuoteStatus=11` | Standard FIX mechanism; avoids the ambiguity of a dealer who simply does not respond -- PASS is recorded and the dealer is definitively excluded from the RFQ |
| ValidUntilTime cap | Dealer-supplied expiry accepted only if <= window close time. *T-0361:* only under quote life `END_AT_CLOSE`; under `PAST_CLOSE`, the default, it may outlive the window ("Timers set by the requester and the dealer") | Allows dealers to post short-lived firm quotes within a longer window. The rationale that a quote outliving the window would leave the engine inconsistent is retired: since T-0303 the engine expires a quote after the close (`onQuoteExpired`) and ends the RFQ when none is left |
| DONE_AWAY notification | Configurable; default off. *T-0314:* four dealer-feedback levels, default `TRADED_AWAY` ("What losing dealers learn") | Informing non-winners is a courtesy that not all markets offer; making it optional avoids unnecessary messages in high-volume markets |
| COVER | Supported as informational only; no state change | Cover notification is a market convention; implementing it as a trade-creating event would require multi-party settlement logic out of scope |
| Quote window strategy pluggability | `QuoteWindowStrategy` interface with four implementations; configured globally with per-instrument override | Markets differ in how they run RFQs; a pluggable strategy keeps the engine core independent of window logic |
| Quote selection pluggability | `QuoteSelectionStrategy` interface with three implementations | Ranking criterion varies by asset class; pluggable allows A/B testing without engine changes |
| Disclosure models | An enum, `RfqDisclosure`, resolved per instrument when an RFQ opens; the engine marks the counterparty on each event, the session layer names it (T-0313) | Regulatory and commercial requirements vary across market structures |
| Execution mode configurability | `EXPLICIT` and `AUTO_BEST` both supported; configured globally | Some markets require requester confirmation; others are fully automated |
| Negotiation | Single round only; optional; disabled by default. As built (T-0357, "Counters"): the dealer accepts, re-quotes or declines a counter | Full multi-round negotiation is disproportionate complexity for the common case |
| Negotiation timer | Configurable (`market.rfq.negotiation-timeout-seconds`, default `0`, which takes the selection timeout's); when it passes the counter ends and the quote stands (T-0357, "Counters"). The window timer is no backstop: a counter comes only once its quote is shown | Venues that need tight counter-response deadlines set a positive value; the selection timeout bounds the rest |
| Selection timeout in QUOTES_PRESENTED | Configurable (`market.rfq.selection-timeout-seconds`, default `0` = disabled); when positive, a per-RFQ timer is started on entering QUOTES_PRESENTED; expiry moves the RFQ to EXPIRED | Without a selection timeout an unresponsive requester holds dealer quotes locked until individual `ValidUntilTime` values expire; a venue with tight quote-validity windows may want to bound this |
| NEGOTIATING -> EXECUTED (direct HitLift) | Allowed against any non-countered dealer's ACTIVE_TRADEABLE quote | The counter targets only one dealer; other quotes remain live and are still executable by the requester |
| NEGOTIATING -> CANCELLED | QuoteRespType=Pass while NEGOTIATING cancels the RFQ (a requester's QuoteCancel is refused, ADR 047) | Consistent with cancel semantics in all other non-terminal states |
| Pre-trade validation | Shared `PreTradeValidator` pipeline; RF-1..RF-6 added as new section | Avoids duplicating participation and authorization logic |

## Implementation Approach

- **`RfqEngine`** -- top-level; owns the `RfqCommandConsumer` loop; dispatches each command to an `RfqProcessor` keyed on `rfqId`
- **`RfqProcessor`** -- per-RFQ state machine managing OPEN -> QUOTES_PRESENTED -> NEGOTIATING -> EXECUTED | EXPIRED | CANCELLED; delegates to sub-components below
- **`RfqRegistry`** -- `LongHashMap<RfqProcessor>` mapping `rfqId -> RfqProcessor`; entries removed on terminal state; constructed with an initial capacity equal to `market.rfq.max-concurrent-rfqs` to prevent rehash allocations in Topology B/C (a rehash would violate NFR N-10 allocation-free critical path)
- **`QuoteWindowManager`** -- holds the active `QuoteWindowStrategy`; fires window-close signals; timer-based strategies use `PriorityQueue<(expiryTime, rfqId)>` on a dedicated timer thread
- **`QuoteCollector`** -- maintains per-RFQ quote set including per-dealer state (ACTIVE_INDICATIVE, ACTIVE_TRADEABLE, PASSED, WITHDRAWN, QUOTE_EXPIRED); handles add, replace, withdraw, and pass; enforces Q-S-1..Q-S-6. For a directional (one-sided) RFQ, two-sided dealer quotes are accepted; only the price field matching the RFQ side is used; the opposite-side price is ignored at the engine level. This follows Tradeweb/MarketAxess convention (Rule Q-S-5).
- **`PerQuoteExpiryMonitor`** -- `PriorityQueue<(validUntilTime, quoteId, rfqId)>` on the same timer thread as `QuoteWindowManager`; fires `QUOTE_EXPIRED_EARLY` events for quotes whose `ValidUntilTime` passes, before the window closes or, under quote life `PAST_CLOSE` (T-0361), after it; a quote's timer is armed at most `max-timer-seconds` ahead and armed again until its `ValidUntilTime`. On each timer tick, the timer thread fires up to `market.rfq.expiry-batch-size` (default 50) quote expirations, and up to `market.rfq.timer-batch-size` (default 50) timers of every kind, before returning (T-0304). Entries not fired in the current tick remain at the head of the `PriorityQueue` and are processed on the next tick (50 ms later). This bounds the number of synthetic `QUOTE_EXPIRED` commands published to the RFQ `MpscArrayQueue` per timer iteration, preventing a simultaneous mass-expiry event (e.g. end of a short window with many dealers) from flooding the queue. Consistent with the approach used by Tradeweb and MarketAxess for dealer-quote expiry processing.
- **`QuoteTypeEnforcer`** -- validates `QuoteType` (tag 537) on incoming `Quote` messages per QT-1; assigns the configured default if absent and `require-dealer-specification=false`. T-0342: also gives what a `QuoteRequest` asks for (its own 537, else `request-default`); the `RfqProcessor` keeps it, puts it on the invitations and refuses an indicative quote when tradeable ones were asked for
- **`QuoteSelector`** -- applies the active `QuoteSelectionStrategy`; ranks `ACTIVE_TRADEABLE` quotes first, appends `ACTIVE_INDICATIVE` quotes. For the WEIGHTED strategy, `normalizedPrice` and `normalizedSize` are computed once at window close over the final quote set; mid-window quote updates do not trigger re-scoring of previously submitted quotes.
- **Disclosure** -- T-0313 removed `AnonymizationFilter`: `RfqProcessor` keeps the RFQ's `RfqDisclosure` from `prepare` and puts the counterparty's participant id on the events that name it ("Disclosure models")
- **`DealerRouter`** -- resolves eligible dealers when each RFQ opens (T-0304): the instrument's list, else the database's `rfq_dealer_allowlist` rows, else the instrument group's list, else by `market.rfq.no-dealer-list` every dealer logged on (`EVERYONE`, the default) or none, refusing the request (`REJECT`, T-0352); a list changed at runtime takes effect for the next RFQ. The requester's firm is never invited (T-0311). From that list the processor picks whom to invite through the `DealerPolicy` (named firms, relationships, bounds, W-4; "Dealer selection" below). Sends `DEALER_INVITED` events
- **`RfqTradeReporter`** -- on `TRADE_EXECUTED`, emits `RfqTradeEvent` to market data transport and `LastTradePriceUpdate` to session layer
- **`RfqCommandConsumer`** -- `MpscArrayQueue` consumer from the session layer transport
- **`RfqEventPublisher`** -- sends `RfqEvent` messages back to session layer via per-session `SpscArrayQueue`

**`RfqProcessorPool` (N-10 allocation-free requirement):**

In Topology B/C the RFQ consumer thread must not allocate per `RfqCommand` (NFR N-10). `RfqProcessor` and `QuoteCollector` instances are pre-allocated into a fixed-size pool at startup:

- **`RfqProcessorPool`** — holds `market.rfq.max-concurrent-rfqs` (default: 1024) pre-allocated `RfqProcessor` instances, each containing a pre-allocated `QuoteCollector`.
- **On `NEW_RFQ`:** `RfqProcessorPool.acquire()` returns a free instance. If exhausted, the engine rejects the `NEW_RFQ` with `QuoteRequestReject` (35=AG), `QuoteReqRejReason=99`, `Text="RFQ capacity exceeded"`. No heap allocation occurs.
- **On terminal state:** `RfqRegistry` removes the `rfqId` entry and calls `RfqProcessorPool.release(processor)`, which calls `processor.reset()` before returning the instance to the pool.
- **`reset()` protocol:** clears `rfqId`, resets state machine to `CLOSED`, clears the `QuoteCollector` quote map, cancels any armed timer handles, zeroes `QuoteReqID` / `requesterId` / `side` / `qty` fields. Reset is the sole path back to the pool — no instance is ever returned unreset.
- **Topology A:** pooling is retained but N-10 is relaxed per constitution §3; `acquire()` may fall back to `new RfqProcessor()` if the pool is empty, with a WARN log.

**Outbound field note:** Every outbound `QuoteStatusReport` (35=AI) carries `QuoteReqID` (tag 131) as its target knows the RFQ: the requester's own id, or the venue's `R<n>` for a dealer. FIX 4.4 makes `QuoteID` (117) and the Instrument required on it: a report about a whole RFQ carries the RFQ's id `R<n>` as its QuoteID (T-0351; api-contracts "RFQ over FIX 4.4", Identifiers). `QuoteResponse` (35=AJ) has no `QuoteReqID` in FIX 4.4 and the venue sends none.

**Pluggable interfaces (all in `market-api`):**
- `QuoteWindowStrategy` -- `boolean shouldCloseWindow(RfqSession rfq, RfqCommand incomingQuote)` + `Instant windowExpiry(RfqSession rfq)`
- `QuoteSelectionStrategy` -- `List<Quote> rank(List<Quote> quotes, RfqRequest request)` — **allocation contract:** the returned `List<Quote>` must be a pre-allocated, reusable instance owned by the strategy implementation and reset before each call; implementations must not allocate a new `ArrayList` or other collection per invocation (same contract as `MatchingEngine.submit()`; N-10 constraint); `QuoteSelector` documents this contract in its Javadoc

**Config additions** (as built, T-0304; Feature 011 requirements, "Configuration", has every key):

```yaml
market:
  features:
    quote-management: [RFQ]         # turns RFQ on (market.rfq.enabled=true is the legacy alias)
  rfq:
    quote-window:
      default-type: TIMER            # TIMER | MIN_DEALER | REQUESTER_CLOSE | FIRST_RESPONSE
      timer-seconds: 30
      max-timer-seconds: 120         # hard cap on requester-supplied ExpireTime
      min-dealers: 2                 # for MIN_DEALER strategy
    quote-type:
      require-dealer-specification: false   # true = Quote must include QuoteType tag
      default-value: TRADEABLE       # INDICATIVE | TRADEABLE (applied when absent and not required)
      request-default: TRADEABLE     # INDICATIVE | TRADEABLE: what a QuoteRequest without 537 asks for (T-0342)
    quote-selection:
      strategy: BEST_PRICE           # BEST_PRICE | BEST_PRICE_AND_SIZE | WEIGHTED
      weighted:
        price-weight: 0.7            # both required when strategy=WEIGHTED, each 0.0 to 1.0
        size-weight: 0.3
    anonymization:
      strategy: ANONYMOUS            # FULL_DISCLOSURE | ANONYMOUS | POST_TRADE (T-0313)
      min-dealers: 1                 # the fewest dealer firms an ANONYMOUS request must reach
    execution-mode: EXPLICIT         # EXPLICIT | AUTO_BEST
    quantity-matching: EXACT         # EXACT | DEALER_QUANTITY | MINIMUM
    allow-dealer-quote-update: true
    allow-negotiation: false
    negotiation-timeout-seconds: 0   # a counter's reply window; 0 takes the selection timeout's (T-0357)
    selection-timeout-seconds: 0     # 0 = disabled; no timer in QUOTES_PRESENTED. Positive value = max seconds requester may hold quotes before forced EXPIRED
    timer-batch-size: 50             # RFQ timers fired per timer tick
    expiry-batch-size: 50            # quote expiries fired per timer tick
    dealer-feedback: TRADED_AWAY     # what losing dealers learn: NONE, TRADED_AWAY, COVER or BEST (T-0314)
  instrument-groups:
    groups:
      - group-id: UST
        name: "US Treasuries"
        rfq-dealers: [DEALER_A, DEALER_B, DEALER_C]   # the group's dealers; changeable at runtime
  instruments:
    - id: 1
      symbol: AAPL
      trading-mode: BOTH             # ORDER (default: refuses every QuoteRequest) | RFQ | BOTH; RFQ needs RFQ or BOTH
      group-id: UST
      rfq:
        quote-window-type: TIMER     # per-instrument override; omit to use the group's or venue's
        dealers:                     # optional; wins over the group's. Omit both: market.rfq.no-dealer-list
          - DEALER_A
          - DEALER_B
```

The dedicated RFQ port (`fix-port`) is retired (ADR 047), and `recovery-timeout-seconds` waits for RQ-10 (#310); start-up refuses both.

## Data Flow

```mermaid
flowchart TD
    subgraph SessionLayer["Session Layer (FIX 4.4 port)"]
        QR["QuoteRequest (35=R)"]
        QS["Quote (35=S)"]
        QZ["QuoteCancel (35=Z)"]
        QAJ["QuoteResponse (35=AJ)"]
    end

    subgraph Commands["RfqCommand (inbound)"]
        NEW_RFQ["RfqCommand(NEW_RFQ)"]
        SUBMIT_QUOTE["RfqCommand(SUBMIT_QUOTE | PASS)"]
        WITHDRAW["RfqCommand(WITHDRAW_QUOTE | CANCEL_RFQ)"]
        ACCEPT["RfqCommand(ACCEPT_QUOTE | COUNTER | REQUESTER_PASS | COVER)"]
    end

    QR --> NEW_RFQ
    QS --> SUBMIT_QUOTE
    QZ --> WITHDRAW
    QAJ --> ACCEPT

    Commands -->|"Transport<RfqCommand, RfqEvent>"| RFQEngine["RFQ Engine (market-rfq)"]

    subgraph Events["RfqEvent (outbound, SBE schema version 8, T-0302)"]
        EV1["REQUEST_ACCEPTED -> QuoteStatusReport (35=AI, QuoteStatus 0) to the requester"]
        EV2["REQUEST_REJECTED -> QuoteRequestReject (35=AG) to the requester"]
        EV3["INVITATION -> QuoteRequest (35=R, venue QuoteReqID) to each invited dealer"]
        EV4["QUOTE_STATUS -> QuoteStatusReport (35=AI) with QuoteID, to a dealer or the requester"]
        EV5["QUOTE_PRESENTED -> Quote (35=S, venue QuoteID) to the requester"]
        EV6["TRADE_EXECUTED -> ExecutionReport (OrdType D) to the requester and the winner"]
        EV7["RFQ_ENDED -> QuoteStatusReport (35=AI, QuoteStatus 4, 6 or 7, QuoteID the RFQ id) to the requester, and to each invited dealer without a quote"]
        EV8["QUOTE_EXPIRED -> QuoteStatusReport (35=AI, QuoteStatus 7) with QuoteID"]
        EV9["DEALER_NOTICE -> QuoteResponse (35=AJ, QuoteRespType 2, 3, 4, 5 or 6, no QuoteReqID) to a dealer, about its quote"]
        EV10["fill -> market data layer -> trade print"]
    end

    RFQEngine --> EV1
    RFQEngine --> EV2
    RFQEngine --> EV3
    RFQEngine --> EV4
    RFQEngine --> EV5
    RFQEngine --> EV6
    RFQEngine --> EV7
    RFQEngine --> EV8
    RFQEngine --> EV9
    RFQEngine --> EV10
```

**Events and their FIX messages (T-0302).** `RfqEvent` carries an event type, the FIX code the
message needs (QuoteStatus, QuoteRespType or QuoteRequestRejectReason, in `status`), both sides
of a quote (`price`/`offerPrice`, `bidSize`/`offerSize`), an expiry, the QuoteType and a text.
The session layer's `ArtioRfqResponsePoller` maps each type to one FIX message and translates the
engine's numeric ids to the ids each party knows (`RfqIds`): the requester's own QuoteReqID and
the venue's QuoteIDs for the requester, the venue's RFQ id and the dealer's own QuoteID for a
dealer. A fill's ClOrdID is the requester's hit QuoteRespID, or the dealer's QuoteID. A dealer's
QuoteIDs are kept by dealer (its CompID), not by logon, so a quote that survives a reconnect is
still named by its QuoteID on the dealer's next logon, and the QuoteID cannot be taken again
(T-0353). The engine already knows a dealer by its dealer id, the same on every logon. *(T-0310:
by its RFQ participant number; the engine gives the ids and journals the clients' ids as context
records, from which the poller builds them: "The engine replayable from its log".)*

**The lifecycle (T-0303).** Each RFQ is a state machine that the engine runs; after each command
the engine acts on the state it is left in:
- an RFQ that has ended frees its slot;
- an RFQ awaiting the requester's choice is either executed against its best quote (AUTO_BEST)
  or has its selection timeout armed.

The session layer sends the engine more than the four FIX messages:

| Command | Sent when | What the engine does |
|---------|-----------|----------------------|
| dealer pass | a dealer's QuoteRequestReject, reason 10 | takes the dealer out of the RFQ |
| session down | any disconnect | ends the session's RFQs. For a dealer whose `rfq-cancel-on-disconnect` is on, it also withdraws the quotes and reports when that is done; until then the dealer's next logon is refused (Rule DC-3). The refusal lapses after a bounded wait, so a lost report cannot lock the dealer out. It names the participant (the same for every logon of a CompID), under which the engine keeps what the disconnect ended (T-0363). |
| session up | a dealer's logon | invites the dealer to RFQs opened from then on |
| instrument closed | the instrument leaves continuous trading | ends its open RFQs and refuses new ones |
| instrument open | the instrument enters continuous trading again | takes RFQs on it again |
| status request | a QuoteStatusRequest | answers with reports that carry a reference the session layer maps back to the QuoteStatusReqID: the session's open RFQs, as requester or invited dealer, their live quotes, and what the participant's disconnects ended; narrowed to an RFQ, a quote or an instrument (T-0363) |

**What a disconnect ended (T-0363).** A requester's session id is new at each logon, so the
engine keeps the RFQs a disconnect ended and the quotes it withdrew under the participant, not the
session. The records are made at the disconnect only, off the order path, and no longer reported once the
session layer no longer remembers their RFQ (ADR 044: the latest 100 000 RFQs). The engine counts
that from the highest RFQ id it has seen opened, so a request the session layer numbered and then
could not queue lets a record outlive its ids by one RFQ; it is then reported under the venue's ids.
Records are pruned when their participant next disconnects or asks, and stay bounded meanwhile: they
grow only at that participant's own disconnects. A Quote Not Found answer carries no RFQ, so a
session naming an RFQ it has no part in learns nothing of it. The session layer
names a report's ids as the participant knows them: the response poller recognises a requester on a
later logon by its CompID, so the report carries the requester's own QuoteReqID, and a dealer's
quote carries the dealer's own QuoteID (T-0353).

Each acceptance likewise carries a reference. The fill or the refusal that answers it echoes that
acceptance's own QuoteRespID, however many acceptances are in flight. An RFQ ExecutionReport for a
participant that is away goes to the participant's session held offline, as order reports do.

Whether an instrument's quotes are presented `LIVE` or `SEALED` is resolved when its RFQ opens,
from the instrument, its group and then the venue, as other group-able settings are (Feature 033).

## The command log, the event journal and a restart (T-0306, ADR 048)

> **Replaced in part by T-0310 (ADR 065):** the session layer's RFQ context log, the start-up's
> journal scan (`recover`) and the clock read at numbering are gone. The start replays the command
> log against the journal, and the gateway's ids come from the journal's records. See
> [The engine replayable from its log](#the-engine-replayable-from-its-log-t-0310-adr-065). What
> follows is T-0306's design, kept for its history.

As built (RQ-6, Feature 011 Rule RS):

```mermaid
flowchart LR
    T[Translator - library thread] -->|RfqCommand| Q[inbound queue]
    TM[timer thread] -->|TIMER_EXPIRY| Q
    Q --> E[RFQ engine]
    E -->|number, venue time, then apply| L[(rfq/commands)]
    E -->|every event, with its participant id| J[(rfq/events)]
    J -->|from its reported position| P[RFQ response poller]
    P -->|ExecID from the position| S[FIX sessions, live or held offline]
```

- **Numbering.** `RfqEngine.onCommand` gives each command the next number (continuing from the
  log's last), appends it with `VenueClock.millis()` to the `RfqCommandLog`, tells the publisher the
  number (for trade ids), records the sender's participant id against its session or dealer id, and
  applies it. Topology A's log is `RfqCommandLog.NONE`.
- **The journal.** `RfqEventPublisher` appends every event to the `RfqEventJournal` (no queue to
  overflow) after stamping its target's participant id. The poller reads it through an
  `RfqEventReader`; its reported position advances past each event it has handled, never past the
  oldest ExecutionReport still waiting for a session.
- **Start-up with persistence.** Before logons: (1) the session layer's RFQ context log is replayed
  into `RfqIds` (counters continue; nothing keyed by session id); (2) the engine reads its journal
  from the start (`RfqEngine.recover`): the RFQs accepted and not ended or traded, with the
  participant ids of their requester and invited dealers, and the journal-only `ENDED_RECORD`s of
  what disconnects and restarts ended; (3) under `restart.open-rfqs` END the engine applies the
  logged `VENUE_RESTARTED` command: each open RFQ ends, "Venue restarted", to its requester and every
  invited dealer by participant id; (4) the poller sends everything after its reported position to
  each participant's session held offline (`ArtioRfqResponsePoller.catchUp`); (5) the session
  layer's recovery opens logons.
- **What it did not do** (RQ-10, #310): rebuild open RFQs from the command log (`REBUILD`). That
  needed the decisions to read the logged time, timers re-armed but not fired on replay, and the
  configuration an RFQ opened under logged with it. T-0310 built it: "The engine replayable from its
  log", below, which replaces this section's start-up steps (1) to (3) and the participant ids.

## The engine replayable from its log (T-0310, ADR 065)

As built (ADR 065, which has the decision and its departures). What changes from the sections above:

```mermaid
flowchart LR
    T[Translator - library thread] -->|RfqCommand with the RFQ's facts and the client's id| O[session outbox]
    O --> Q[inbound queue]
    TM[timer thread] -->|TIMER_EXPIRY with its deadline| Q
    R[risk answers - poller thread] -->|RISK_ANSWER| Q
    Q --> E[RFQ engine]
    E -->|number, logged time, then apply| L[(rfq/commands)]
    E -->|events, PARTICIPANT, RFQ_CONTEXT, RISK_CHECK, RISK_RESOLVED| J[(rfq/events)]
    J --> P[RFQ response poller]
    P -->|RISK_CHECK| R
    P --> S[FIX sessions, live or held offline]
```

- **The logged time.** Every decision reads the command's logged time, never a clock. A timer's
  expiry carries its deadline and is applied only when the RFQ still holds that deadline.
- **The RFQ's facts in its entry.** The session layer resolves, when it sends a QuoteRequest, the
  instrument's values (disclosure, dealer feedback, size shown, minimum quote size, quote life, the
  dealer bounds, the window and presentation), its dealer list as CompIDs (sorted, so dealers are
  invited in CompID order), each named or listed firm's facts and the requester's relationships,
  and carries them in the command. The engine decides and refuses from them as before, and reads no
  resolver. A logon (`SESSION_UP`, now sent for requesters too) carries the participant's CompID,
  firm and whether it deals. The run's venue settings travel in the start command.
- **Participants and ids.** The engine numbers each CompID the first time a logon names it (the RFQ
  participant number) and gives the RFQ id, quote id and response reference from its own counters.
  The clients' ids (QuoteReqID, QuoteID, QuoteRespID, QuoteStatusReqID, at most 64 ASCII
  characters) travel in the commands; the engine refuses repeats and finds a dealer's quote by its
  own QuoteID, and journals `PARTICIPANT` and `RFQ_CONTEXT` records, from which the poller builds what
  it echoes. The dealer id and the session layer's RFQ context log are gone. The session layer keeps,
  for one run, the QuoteIDs and QuoteRespIDs each session sent (for the ClOrdID check) and the QuoteID
  each QuoteStatusRequest named.
- **The start.** Every start replays the command log from its start against the journal, byte for
  byte, writing nothing (a difference, or a journal longer than the replay, refuses the start);
  events past the journal's end are written, unprinted, which replaces the lone-leg repair. Then the
  start command (`VENUE_RESTARTED`, logged at every start) clears the run before's sessions and,
  under `END`, ends what was open; under `REBUILD` it goes on, its timers armed again. The poller
  then reads the journal from its start for the context records, delivering nothing, and delivers
  from its reported position. Logons wait for both.
- **Risk** ("Risk for both sides"). The engine holds the trade, journals a `RISK_CHECK` with both
  legs and arms a timer (`market.rfq.risk.answer-timeout`, 2 s); the poller checks both legs with
  `RfqPreTradeRisk` on its own thread and answers with a `RISK_ANSWER` command; a `RISK_RESOLVED`
  record ends every check. While a check is pending, later effects on the RFQ wait and are applied in
  order after the answer; an `EOD_CUT` waits for the selections under way.
- **Never dropped.** No command to the engine is dropped for a full queue but a client's: each sender
  keeps what the queue refuses and offers it again, in order (the poller's thread flushes the
  library thread's, the risk answers' and the venue's; the timer thread its own). While the library
  thread keeps a session command, a client's RFQ command from it is refused "Venue busy".
- **Versions.** The RFQ schema is version 19; a command-log entry starts with `0xFF` and the version,
  as a journal entry does; RFQ directories of another version are refused at start, naming the one
  to move away.

## Dealer selection (T-0311, RQ-11)

As built. A requester names the dealers it asks, or asks all of them. A minimum and a maximum apply per
instrument and group, and each requester firm may be limited to the dealers it has a relationship
with. Decided with the user on 2026-11-03 (#311):

- **The maximum limits the dealers a request names.** Asking all reaches every eligible dealer,
  bounded only by the venue's capacity, `market.rfq.max-dealers`. That's how broadcast and
  all-to-all RFQ work (MarketAxess Open Trading, CME broadcast RFQ). The minimum applies to both.
- **A dealer is a firm.** A firm counts once toward the bounds however many quoting sessions it
  has. Naming a firm invites its quoting sessions that are logged on and eligible.
- **The requester's own firm is never invited or counted.** Naming it is refused. An affiliate
  can't fill a place in an "RFQ to 3".
- **Relationships are per requester firm.** They list the dealer firms the firm's sessions may ask.
  A firm without a list, or with an empty one, may ask any dealer.
- **The bounds change at runtime,** as group-able fields (Feature 033) like the dealer list and the
  MIN_DEALER threshold.
- **Rule W-4 is enforced.** Under a FIRST_RESPONSE window exactly one dealer firm must be invited.

### Terms

- **Dealer firm:** a firm (`market.firms[*]`, id 1 and up) with an order-entry session whose RFQ
  role lets it quote (`DEALER` or `BOTH`). Since `BOTH` is the default, most firms are.
- **A session with no firm** (`market.sessions.list`, firm 0) counts as a dealer firm of its own,
  one per session. It can't be named, can't be in a relationship, and as a requester it has no
  relationships and no own firm beyond itself.
- **The requester's firm:** the requesting session's firm (0 for a session with no firm).

### On the wire

Named dealers are Parties inside the QuoteRequest's NoRelatedSym entry (ADR 047). Each one is
PartyID (448) set to the dealer's firm id, PartyIDSource (447) `D` and PartyRole (452) 35
(Liquidity Provider). Entries with another PartyRole are ignored, so a requester may send its own
Parties as before. A request with no PartyRole 35 entry asks all.

Session layer, in `translateQuoteRequest` after the QuoteType check and before the QuoteReqID is
reserved (refused with QuoteRequestReject; nothing is reserved):

| Case | 658 | Text |
|------|-----|------|
| A PartyIDSource (447) or PartyRole (452) with no PartyID (448) before it | 99 | "PartyID (448) must begin each Parties entry" |
| A PartyID with no PartyRole | 99 | "PartyRole (452) is required on each Parties entry" |
| A PartyRole 35 entry whose PartyIDSource is not `D` | 99 | "PartyIDSource (447) of a named dealer must be D (the venue's firm id)" |
| A PartyRole 35 entry whose PartyID is not a decimal number from 1 to 2147483647 (leading zeros taken) | 99 | "PartyID (448) of a named dealer must be a firm id: *x*" |
| More distinct firms named than `market.rfq.max-dealers` | 8 | "More dealers named (*n*) than the venue's maximum (*m*)" |

A firm named twice counts once. The named firms and the requesting session's firm go on the
command. On an RFQ list every line names the same firms, or none, and the list's firms count once
("Lists", "Named dealers on a list", T-0379).

### Who is invited

The engine decides when the RFQ opens, after the checks it makes today (instrument closed,
concurrent-RFQ limit, capacity). Each step's refusal is a QuoteRequestReject.

1. **The instrument's dealer list**, as today: the instrument's own, else the database's, else its
   group's, else `no-dealer-list`. `REJECT` with no list refuses the request whether or not it
   names dealers (658 = 8, "No dealer list for this instrument").
2. **A request that names dealers:**
   1. Naming more firms than the instrument's maximum is refused: 658 = 8, "More dealers named
      (*n*) than this instrument's maximum (*m*)".
   2. Each named firm must be a dealer firm, not the requester's own, with a dealer on the
      instrument's list (when the instrument has one), and allowed by the requester firm's
      relationships. The first that isn't is refused: 658 = 6 (Not Authorized to Request Quote),
      "Dealer firm *f* may not be asked". The one Text covers every reason, so a requester learns
      nothing about firms it may not ask. The order of these checks is given below.

   Since T-0379 the order is: the maximum (1); every named firm against the requester (dealer
   firm, own firm, relationships); fewer firms named than the instrument's minimum (658 = 8,
   "Fewer dealers than this instrument's minimum (*m*): *n* can be asked", *n* the firms named);
   more than one named under a FIRST_RESPONSE window (Rule W-4, 658 = 99, as in 5); then every
   named firm against the instrument's list (2.2's remaining case); then 3 to 5. The checks
   before the instrument's list follow from the named firms alone, which on a list makes them the
   list's ("Lists", "Named dealers on a list").
   3. The candidates are the listed dealer sessions of the named firms.
3. **A request that asks all:** the candidates are the listed dealer sessions, less those of the
   requester's own firm, and less those of firms the requester firm's relationships don't allow.
4. **Invited:** the candidates that are logged on, never the requesting session. Capacity is
   `market.rfq.max-dealers` sessions, filled firm by firm:
   1. One session of each firm, the firms taken in an order rotated by the RFQ id, so that when
      more firms are eligible than fit, each RFQ starts with a different one.
   2. Then the firms' further sessions, in the same order, while capacity remains.

   Every named firm with a dealer logged on is therefore invited, since a request names at most
   the maximum, which is at most the capacity.
5. **Counted:** the distinct firms invited (a session with no firm counts as one).
   - None: 658 = 8, "No eligible dealers for this instrument" (as today).
   - Fewer than the instrument's minimum: 658 = 8, "Fewer dealers than this instrument's minimum
     (*m*): *k* can be asked".
   - Under a FIRST_RESPONSE window (Rule W-4), more than one: 658 = 99, "FIRST_RESPONSE window type
     requires a single-dealer RFQ".

A named firm with no dealer logged on is not invited. The request goes ahead with the others if
they meet the minimum, the way an unnamed dealer that is logged off is left out today.

`quote-window.min-dealers`, the MIN_DEALER window's threshold (Rule W-2), still counts quoting
sessions, not firms. Two sessions of one firm can meet it.

### Where each part runs

- **The session layer** parses and checks the Parties (above). It doesn't know the instrument's
  bounds or the relationships.
- **The engine** (`RfqProcessor.open`) applies the rules above through a dealer policy injected
  at wiring. The policy answers:
  - the firm of a dealer id;
  - whether a firm is a dealer firm;
  - whether a requester firm may ask a dealer firm;
  - an instrument's minimum and maximum, from its resolved configuration.

  It is called on the RFQ engine thread and doesn't allocate per command (NFR N-10):
  *(T-0310: the policy is built from the request's entry: the firms' facts and the relationships
  travel in the QuoteRequest command, and a dealer's firm comes from its logon. The maps below and
  the dealer ids are gone.)*
  - **Dealer id → firm** is a primitive map filled on a miss. Dealer ids are given out lazily, at
    a dealer's first logon or when a list naming it is first resolved (`DealerListLoader.dealerIdFor`),
    not by the session registry. So the first time the policy meets an id, it finds the id's CompID
    in the shared CompID → dealer-id map and the CompID's firm in the session registry, and keeps
    the answer. That allocates once per dealer, not per command.
  - **The dealer firms**, the firms with a quoting session, form a set rebuilt when the session
    registry changes, which the registry signals with a version number it raises on every register
    and unregister. The dealer id → firm entries are dropped at the same time, since a session's
    firm can only change by being registered again. The admin API registers sessions at runtime
    while the engine thread reads, so the registry's maps become concurrent ones and the version
    is `volatile`, raised after the maps are updated (its comment, "immutable after startup",
    was already wrong).
  - **The relationships** are each firm's sorted array, read at start-up. A firm added at runtime
    (admin API) has none, so it may ask any dealer.
  - **Counting distinct firms** uses arrays the processor pre-allocates at `max-dealers`.
- **The command log** keeps the named firms and the requester's firm with the QuoteRequest
  command. RfqCommand schema version 10 puts `firmId` in the former padding (offset 92) and adds a
  repeating group of named firm ids after the block. Entries carry no header, so the log reads each
  one by its own length into a zeroed buffer sized for the largest (block, group header and
  `max-dealers` ids). An entry written under version 9 (112 bytes) has no group and padding of 0,
  so it reads as naming none, firm 0. `lastSeqNo()` reads the last entry at every start, so the
  first start after the upgrade reads one.

### Settings

| Setting | Values | Default | Effect |
|---------|--------|---------|--------|
| `market.rfq.dealers-per-request.min` | integer, 1 or more | 1 | The fewest dealer firms a request must reach |
| `market.rfq.dealers-per-request.max` | integer, from `min` to `max-dealers` | `market.rfq.max-dealers` | The most dealer firms a request may name |
| `market.instrument-groups.groups[*].rfq-dealers-per-request-min`, `-max` | as above | the venue's | The group's bounds |
| `market.instruments[*].rfq.dealers-per-request-min`, `-max` | as above | the group's, else the venue's | The instrument's bounds |
| `market.firms[*].rfq-dealer-firms` | list of firm ids | none: any dealer | The dealer firms the firm's sessions may ask. Under `market.config.source=JDBC`, the `market_firm_rfq_dealer_firms` table (a new migration) |

- **Resolution.** The minimum and the maximum are two group-able fields, each resolved separately
  from the instrument, then its group, then the venue (Feature 033), when each RFQ opens.
- **Runtime changes.** Both change through the Feature 033 services and apply to the next RFQ:
  - per instrument, through the instrument service, which the admin API's `POST` and
    `PATCH /admin/instruments/{id}` (`rfqDealersPerRequestMin` and `-Max`) call. An instrument's
    edit persists in `instrument_json` (V10), so it needs no new column;
  - per group, through `InstrumentGroupService` create and update (the admin API has no group
    write endpoint today, and this task doesn't add one). A group's two fields join its broadcast
    form and two new columns of the `market_instrument_groups` projection.
- **Checks on every change.** These run in the services' ingress validation (Feature 033 R-05), not
  only in a REST controller, and they cover instrument create and update, group create, update and
  delete (the default group can't be changed at runtime, so it needs no check of its own). A change is refused (an `IllegalArgumentException`, so
  HTTP 400 at the admin API, naming the instrument) if it would leave any instrument with:
  - a minimum or a maximum below 1;
  - a resolved minimum above its resolved maximum;
  - a maximum above `max-dealers`;
  - a FIRST_RESPONSE window with a resolved minimum above 1, under which no request could be taken.

  That includes a change of an instrument's trading mode, window type or group. Start-up refuses
  the same (FATAL), checking every instrument whatever its trading mode, so that a later change
  can't expose a bad combination.
- **Other start-up refusals (FATAL):** a relationship naming a firm id that no firm has, or the
  firm itself.
- **Start-up warnings (WARN):**
  - an RFQ instrument whose minimum exceeds the dealer firms it could ever reach: those on its
    list, or every dealer firm if it has none;
  - a FIRST_RESPONSE RFQ instrument whose list spans more than one dealer firm, or that has no
    list. Under Rule W-4 its ask-all requests are refused, so only a request naming one firm is
    taken.

### What else changes

- api-contracts "RFQ over FIX 4.4":
  - the request table's 453 row;
  - the Refusals rows for 658 = 6, 8 and 99;
  - the settings row, since the maximum limits named dealers only and isn't "named or not";
  - "Who is invited", which loses "the only two refusals for want of dealers";
  - "No message names a firm", which no longer holds.
- Feature 011 requirements:
  - Rules RF-WF and RF-7 (the "only refusals" sentence);
  - Rule W-4 and AC-RFQ-14;
  - the settings table, where `dealers-per-request` is no longer "not built";
  - new acceptance rows.
- This design's `DealerRouter` line ("The requester is never invited" becomes its firm).
- Feature 033's group-able field table.
- Existing configurations under FIRST_RESPONSE: a request that reaches more than one dealer firm
  was taken before and is refused now. That goes in RELEASES "Unreleased".
- `RfqAcceptanceSystemTest`'s two W-4 tests (AC-RFQ-14, AC-RFQ-83) invite two firms' dealers on
  RFQW4 and RFQSEALW4, and would now be refused. Their instruments list two sessions of one firm
  instead (ARTIOCLIENT2 and ARTIOCLIENT2B, both firm 2), so the second session's quote is still
  shown refused after the first closes quoting. `RfqVenueSupport` logs on only ARTIOCLIENT1, 2 and
  3, and `otherDealer()` is ARTIOCLIENT3, so these two tests log on ARTIOCLIENT2B and use it in its
  place.
- The REBUILD list above (#310): the configuration an RFQ opened under now includes its bounds, the
  relationships and the dealer-to-firm map.

### Tests

- **Unit:**
  - the translator's Parties parsing and each refusal;
  - `RfqProcessor` selection: named, ask-all, own firm, relationships, bounds, the firm-by-firm fill
    with a firm of several sessions, a session with no firm, W-4;
  - the policy: a dealer whose first logon comes after the policy has answered other requests,
    then named; the dealer firms rebuilt after a registry change;
  - the v10 codec, with a v9 entry read back (`ChronicleRfqStoresTest`);
  - the resolver's new fields;
  - the services' checks, for each change listed above;
  - the settings validator;
  - `PropertiesBindingTest` for the nested `dealers-per-request` record.
- **System:** `RfqDealerSelectionSystemTest` (Topology A, its own profile, several dealer firms,
  one of them with two sessions):
  - an "RFQ to 3" naming three firms invites only them;
  - ask-all invites every eligible firm but the requester's own;
  - naming more than the maximum is refused (8);
  - below the minimum by naming too few, and by named firms logged off, is refused (8);
  - naming a firm outside the relationships, the requester's own firm, or one not on the list, is
    refused (6);
  - ask-all under relationships invites only related firms;
  - a malformed Parties entry is refused (99);
  - W-4 with one firm, and with two refused (99);
  - a runtime change of the minimum through the admin API applies to the next RFQ.

## Lists (T-0355, RQ-21)

A requester sends an **RFQ list**: one QuoteRequest whose NoRelatedSym (146) group carries one
entry per line, each a security with its own side and size. Each line is an RFQ of its own, quoted,
accepted, passed on and expired on its own, so one list may trade with several dealers. Decided
with the user on 2026-11-09 (#355): the venue mimics the real venues through settings, not one
fixed contract.

What the public specifications show:

| Point | What venues do |
|-------|----------------|
| The client's request | One QuoteRequest, one NoRelatedSym entry a line (Tradeweb, Bloomberg RFQe, MarketAxess; Tradeweb takes 200 to 300 lines). FXall's batch is separate requests, counted by a custom BatchCount (31985). |
| What dealers receive | One QuoteRequest a line, each its own QuoteReqID and 146=1, grouped by a list id (Virtu RFQ-hub: the custom RFQID 20644; Kalshi: no group tag). One QuoteRequest carrying every line is the other reading of FIX 4.4. |
| An invalid line | MarketAxess lets the client refuse only the invalid lines, or the whole list (MKTXListRejectMode 5633). |
| Quoting | Each line is quoted, accepted and done on its own; a dealer quotes any subset. |

So:
- **The request** is standard FIX 4.4: one QuoteRequest, its lines in NoRelatedSym.
- **Invitations** are `PER_LINE` (the default, as the dealer-side hubs do) or `WHOLE_LIST` (one
  QuoteRequest a dealer), by `market.rfq.list.invitation`. Under `PER_LINE` the list's id is
  carried in RFQReqID (644), a standard FIX 4.4 field of QuoteRequest, or not at all, by
  `market.rfq.list.per-line-list-id`.
- **An invalid line** refuses only itself (`INVALID_LINES`, the default) or the whole list
  (`WHOLE_LIST`), by `market.rfq.list.reject-mode`.
- **Each line is an RFQ**, so everything built for a single request applies to it unchanged, but
  that a list names its dealers as a whole ("Named dealers on a list"): its dealers, quotes, presentation, acceptance, AUTO_BEST, expiry, done-away, risk, the trade and its
  reports downstream, the best-execution record, disconnects, the close and a restart. Under
  AUTO_BEST each line's fill carries the requester's QuoteReqID as ClOrdID, as a single request's
  does, so every line of a list has the same ClOrdID; OrderID (`R<n>-1`, the line's id) and Symbol
  tell them apart.

Not here, filed: a partial fill of a line (RQ-28, #322); telling dealers how many are in competition
(MarketAxess 5219); a list's name and comment (5634, 5632); FXall-style batches of separate
requests; a reject mode chosen per request (MarketAxess's is a custom tag, and FIX 4.4 has none), all #380.
Named dealers on a list are in "Named dealers on a list" below (T-0379).

### Terms

- **List:** a QuoteRequest whose NoRelatedSym is 2 or more. A QuoteRequest of one entry is a single
  request, as before, whatever its settings.
- **Line:** one NoRelatedSym entry; line *k* is the *k*th, counted from 1 in the order sent.
- **The list's id:** `L` and digits, the venue's. It comes from the counter of RFQ ids, so no RFQ
  has the number, and it never repeats across restarts where RFQ ids don't (ADR 048).
- **The line's id:** the RFQ id of the line's RFQ, `R` and digits, as a single request's.

### The request

| Tag | Field | Use on a list |
|-----|-------|---------------|
| 131 | QuoteReqID | The requester's id for the list, unique as a single request's (Rule RF-D-1). |
| 146 | NoRelatedSym | The lines, 2 to `market.rfq.list.max-lines`. |
| Inside each entry | Instrument (55 / 48, 22), Side (54), OrderQty (38), QuoteType (537), ExpireTime (126), Account (1), Parties (453), TransactTime (60) | The line's own, as a single request's. Lines may differ in any of them. Each entry begins with Symbol (55), FIX's delimiter of the group, so a line of a list is named by Symbol, with SecurityID too if the client likes (a single request may still name its instrument by SecurityID alone, Feature 041). |

An instrument appears on one line only. Every line names the same dealer firms, or none: a list
names its dealers as a whole ("Named dealers on a list" below).

### The answers

Each line is answered on its own:
- **A line taken:** QuoteStatusReport (35=AI), QuoteReqID the requester's, QuoteID the line's id,
  QuoteStatus 0, ExpireTime, and the line's Instrument. As a single request's acknowledgement.
- **A line refused:** QuoteRequestReject (35=AG), QuoteReqID the requester's, 658 and Text as for a
  single request (Refusals), and NoRelatedSym 1 holding the line's Instrument.

The client tells the lines apart by their instruments, since an instrument is on one line only.

**The order of checks and answers.** One message gets one consistent answer:
1. The session layer reads every line and makes every check first, sending nothing: the
   request-level cases below, then each line's own checks (as `translateQuoteRequest` checks a
   single request), then the throttle step (Feature 027) and the QuoteReqID.
2. A request-level refusal, or under `reject-mode: WHOLE_LIST` any line refused, is one
   QuoteRequestReject for the whole request. A throttled request gets the throttle's answer alone.
3. Otherwise, with at least one line valid, the ids are reserved and the command is sent. If the
   engine's queue is full the answer is the BusinessMessageReject "venue busy" alone, as for a single
   request. Once it is sent, the session layer sends its line refusals (`INVALID_LINES`), and the
   engine's answers, which it emits in line order, reach the client through the response poller.
   The two are sent by different threads, so the client may see them interleaved: it tells the
   lines apart by their instruments, never by the order of the answers.
4. With no line valid (`INVALID_LINES`), each line gets its own QuoteRequestReject, nothing is sent
   to the engine and nothing is reserved. Such a list never reaches the throttle step, as a single
   request that fails its checks doesn't.

**The whole request is refused** with one QuoteRequestReject naming every line (NoRelatedSym the
lines sent, each its Instrument as sent, `[N/A]` for a line with none), in these cases:

| Case | 658 | Text |
|------|-----|------|
| The session's role may not request | 6 | as a single request's |
| A duplicate QuoteReqID | 99 | as a single request's |
| More lines than `max-lines` | 3 | "List of *n* lines: the most is *m*" |
| An instrument on two lines | 99 | "Instrument *s* is on lines *j* and *k*" |
| NoRelatedSym (146) not the number of entries read (an entry not beginning with Symbol runs into the one before it) | 99 | "NoRelatedSym (146) is *n* but *m* entries were read; each begins with Symbol (55)" |
| Lines whose well-formed Parties name different dealer firms, or some firms and others none (T-0379) | 99 | "Lines *j* and *k* name different dealers" |
| More distinct firms named than `market.rfq.max-dealers` (T-0379) | 8 | "More dealers named (*n*) than the venue's maximum (*m*)" |
| `reject-mode: WHOLE_LIST` and a line that is refused | that line's | "Line *k*: " and that line's Text |
| `reject-mode: INVALID_LINES` and every line refused | — | not refused as a whole: each line gets its own QuoteRequestReject |

A list the session layer refuses, as a whole or line by line, reserves nothing: its QuoteReqID
may be sent again. A list sent to the engine has used its QuoteReqID, whatever the engine
answers, and so has one refused for a full queue, as a single request's has.

The throttle counts a list as one message. Under its QUEUE action a message is copied into a slot
of 2,048 bytes (Feature 027 Rule RL-14), so a list of more than about ten lines that would be queued
is refused as too large to queue, as any such message is.

### Dealers

**`PER_LINE` (default).** Each line's invitation is a single request's (api-contracts "RFQ over
FIX 4.4", 2): QuoteReqID the line's id, NoRelatedSym 1. With `per-line-list-id: RFQ_REQ_ID` (the
default) it carries RFQReqID (644), the list's id, so a dealer can see which lines belong
together; with `NONE` it doesn't. Every dealer message is then a single request's: the dealer
quotes, passes and withdraws by the line's id.

**`WHOLE_LIST`.** Each dealer gets one QuoteRequest for the list: QuoteReqID the list's id, and
NoRelatedSym the lines it is invited to, in line order, each entry with what a single invitation
carries (Instrument, Side, OrderQty, QuoteType, ExpireTime, the requester's Parties where
disclosed, TransactTime). A dealer invited to one line only still gets the list's id. The
invitation is always one message: start-up refuses a `max-lines` it could not hold (see "Timing and
limits"). Then:
- **Quote** (35=S): QuoteReqID the list's id; the Instrument names the line (an instrument not on
  the list, or a line the dealer wasn't invited to, refused 297=5, "Instrument *s* is not on list
  *L*" or "Not invited to quote on this RFQ"). The line's id is taken too, as for a single request.
- **Pass** (35=AG, 658=10): QuoteReqID the list's id, and NoRelatedSym the lines passed on, each by
  its Instrument. Every line named is passed; an instrument not on the list refuses the message
  (BusinessMessageReject 380=0, "Instrument *s* is not on list *L*") and passes none. The lines go
  to the engine in one command, so a full queue passes none either.
- **QuoteCancel** (35=Z): QuoteCancelType 1 names the quote by the dealer's QuoteID, as for a single
  request, QuoteReqID the list's id or the line's. QuoteCancelType 4 (Cancel All) with QuoteReqID
  the list's id withdraws the dealer's live quotes on every line of the list; with a line's id, on
  that line; with none, everywhere, as today.
- **What the dealer is told** about a line: every message carries QuoteReqID the list's id where a
  single request's would carry the RFQ's id, and the line's Instrument. A QuoteStatusReport about a
  whole line has QuoteID the line's id (as a single request's has the RFQ's id).
- **QuoteStatusRequest** (35=a): QuoteID the list's id narrows the answer to the list's lines, a
  line's id to that line, the dealer's QuoteID to that quote, and none asks for everything.

RFQReqID (644) is FIX's id of an RFQRequest (35=AH). The venue sends no RFQRequest: it uses the
field for the list's id, which is what a dealer needs to see the lines belong together.

### Each line on its own

Each line is an RFQ, decided by the engine as a single request is (its trading mode, the close, the
concurrent-RFQ cap, the pool, the dealer list, the dealers per request, Rule W-4), but that a
refusal following from a named list's firms refuses the list ("Named dealers on a list"). So:
- a dealer quotes any lines it likes, one Quote a line;
- a requester accepts a line's quote by its QuoteID (35=AJ), as for a single request. A QuoteResponse
  naming the list's QuoteReqID must carry a QuoteID: one without is refused (BusinessMessageReject
  380=5, "QuoteID (117) is required for a list"), since the QuoteReqID names several RFQs. With
  QuoteRespType 6 (Pass) the QuoteID may be the line's id, so that a requester can end a line it was
  shown no quote on, as it passes a single request by QuoteReqID (MR review); a hit or counter by
  it is refused as an unknown QuoteID (380=1);
- accepting, passing or the expiry of one line affects no other. Losing dealers on a line are told
  as for a single request;
- each line's trade is reported, printed, settled, audited and fed as a single request's;
- a requester's disconnect, the instrument's close and a restart end each open line as a single
  request.

### Named dealers on a list (T-0379)

Decided on #379, after the dealer-to-client platforms (Tradeweb, Bloomberg, MarketAxess): a client
chooses the dealers for a list as a whole, and every line goes to the same dealers.

**On the wire.** In FIX 4.4 Parties (453) sits inside each NoRelatedSym entry, so a list of *n*
lines carries *n* Parties groups. Each is read as a single request's ("Dealer selection", "On the
wire"): PartyID (448) the dealer's firm id, PartyIDSource (447) `D`, PartyRole (452) 35; entries
of another PartyRole are ignored. A line's **named firms** are the distinct PartyRole 35 firms of
its Parties, in any order, a firm named twice counting once.

- **Every line names the same firms.** The list invites those firms' dealers to every line, as
  T-0311 does for a single request. A list whose lines name no PartyRole 35 entry asks all, each
  line its own instrument's eligible dealers, as a single request does.
- **Lines that disagree** (different firms, or some lines naming firms and others none) refuse
  the list as a whole, one QuoteRequestReject naming every line: 658 = 99, "Lines *j* and *k* name
  different dealers", *j* the first line whose Parties are well formed and *k* the first such line
  whose named firms differ from *j*'s. Inviting the union, or a different set per line, were the
  alternatives; neither is what a client of those platforms asks for, and a disagreement is more
  likely a client's mistake than an intent.
- A line whose Parties are malformed (the four 99 cases of "Dealer selection") is an invalid line,
  as before (#355's rule: itself under `INVALID_LINES`, the list under `WHOLE_LIST`), and takes no
  part in the comparison. A line refused for anything else (an unknown Symbol, its ExpireTime, its
  QuoteType, the session layer's RFQ checks) does take part: its Parties were read.
- **The venue's maximum** (`market.rfq.max-dealers`) is checked once for the list, after the
  comparison, on the agreed firms: naming more refuses the list as a whole, 658 = 8, "More dealers
  named (*n*) than the venue's maximum (*m*)". It replaces, for a list, the per-line check a
  single request makes.

Both are request-level checks of the session layer, made after "An instrument on two lines" and
the duplicate QuoteReqID, in that order, before any line's own checks.

**The list counts once.** The firms a named list asks are the list's, not each line's, so a
refusal that follows from the named firms alone refuses the list, whatever `reject-mode` says. The
engine makes each line's checks as for a single request ("Who is invited"), and on a line naming
dealers it makes these first, in this order, each the list's:

| Refusal (T-0311's Text) | 658 | Follows from the named firms because |
|-------------------------|-----|--------------------------------------|
| "More dealers named (*n*) than this instrument's maximum (*m*)" | 8 | *n* is the number of named firms |
| "Dealer firm *f* may not be asked", for a firm that is no dealer firm, is the requester's own, or the requester firm's relationships don't allow | 6 | None of these depends on the line |
| "Fewer dealers than this instrument's minimum (*m*): *n* can be asked", *n* the named firms | 8 | Fewer firms are named than the line's instrument needs |
| T-0313, under `ANONYMOUS`: "Too few dealers for an anonymous request: *n* can be asked, at least *m* are needed", *n* the named firms | 8 | Fewer firms are named than the line's anonymous minimum |
| "FIRST_RESPONSE window type requires a single-dealer RFQ" (Rule W-4) | 99 | More than one firm is named on a FIRST_RESPONSE line |

Every line's bounds apply to the list, so the list must satisfy the strictest of them. The refusal
names the first line, in line order, whose bound the named firms fail, with that line's bound, so a
client that fixes it may meet a stricter line's refusal next.

The list's refusal is #355's whole-list refusal by the engine: every processor the list claimed
released unopened, and every line of the command refused as one group of REQUEST_REJECTED with the
refusal's reason and "Line *k*: " and its Text, *k* the first line refused this way (under
`reject-mode: WHOLE_LIST`, the first line refused at all, as before). *k* is the line's place in the
request as sent, which the command carries for each line (`lineNumber`), since under
`INVALID_LINES` the lines the session layer refused are not in the command. Those lines have had
their own QuoteRequestReject, so the group's QuoteRequestReject names only the lines that reached
the engine. The firm counts are those of a single request (distinct firms, a firm with several
sessions counting once); counting them once for the list means no line's count is added to
another's.

What stays the line's (#355's rule for an invalid line: itself under `INVALID_LINES`, the list
under `WHOLE_LIST`), because it depends on the line's instrument or on who is logged on, not on the
named firms alone:
- "Dealer firm *f* may not be asked" for a named firm with no dealer on that line's instrument's
  list. Since the Text is one for every reason, the requester learns from the difference only that
  the firm may be asked elsewhere, which a single request to another instrument already tells it;
- "No eligible dealers for this instrument", and "Fewer dealers than this instrument's minimum"
  when enough firms are named but too few have a listed dealer logged on. A firm's dealer that is
  logged off refuses only the lines it would have been invited to;
- every refusal that is the instrument's or the venue's, not the dealers': the instrument closed,
  the concurrent-RFQ limit, capacity, and "No dealer list for this instrument".

The order is the same for a single request naming dealers: the four checks above (five since
T-0313: under `ANONYMOUS`, fewer named than the anonymous minimum, after the instrument's minimum and
before W-4, is the list's too; "Disclosure models"), then each firm
against the instrument's list, then the dealers logged on. Before T-0379 a single request checked
each firm against the requester and the list together, and its minimum and Rule W-4 only on the
dealers invited, so a request failing two checks may now be told the other one (RELEASES).

On an ask-all list each line's eligible firms are its own instrument's, so the minimum, Rule W-4
and "No eligible dealers" stay the line's, as #355 built.

**Where it runs.** The comparison and the venue's maximum are the list translator's
(`ArtioRfqListTranslator`), on the named firms `PartiesReader` keeps for each line. A line's command
entry carries its named firms as before, and its place in the request: RfqCommand schema 12's
`lines` entry gains `lineNumber` (uint16) in its padding (offset 34). Schema 12 is unreleased (T-0355,
RELEASES "Unreleased"), so no version changes; an entry with 0 there reads as its index + 1. The
engine (`RfqEngine.onQuoteList`) asks each line's processor, after `prepare`, whether its refusal is
the list's (`RfqProcessor.refusalIsTheLists`), which `prepare` sets for the four checks above.
Nothing allocates beyond what deciding a list does today.

**Tests.**
- Unit: the translator (the same firms in another order and named twice taken; different firms,
  some lines naming none, refused as a whole; a malformed line left out of the comparison; the
  venue's maximum once; each line's number in the command); the engine (a relationship refusal,
  a line's maximum, minimum and W-4 refusing the list under `INVALID_LINES`, "Line *k*" the
  request's number; a firm not on one line's instrument's list, and a named firm's dealer logged
  off, refusing that line only; an ask-all list still deciding by line); the codec (`lineNumber`).
- System: `RfqListDealerSelectionSystemTest` (profile `topology-a-rfq-dealer-selection`, encoded
  with the standard FIX 4.4 dictionary): a list of three lines naming two of three dealer firms
  invites and is quoted by those two only; lines naming different firms refused as a whole; a firm
  outside the relationships, a line's maximum and W-4 refusing the list, numbered by the request
  after a line the session layer refused; a firm not on one line's instrument's list refusing that
  line alone.

### Timing and limits

| Setting | Values | Default | Effect |
|---------|--------|---------|--------|
| `market.rfq.list.max-lines` | 1 to 300 | 50 | The most lines a list may have; 1 refuses every list (658=3) |
| `market.rfq.list.reject-mode` | `INVALID_LINES`, `WHOLE_LIST` | `INVALID_LINES` | Whether an invalid line refuses itself or the list |
| `market.rfq.list.invitation` | `PER_LINE`, `WHOLE_LIST` | `PER_LINE` | One invitation a line, or one a dealer |
| `market.rfq.list.per-line-list-id` | `RFQ_REQ_ID`, `NONE` | `RFQ_REQ_ID` | Under `PER_LINE`, whether the invitation carries the list's id in RFQReqID (644) |
| `market.rfq.list.quote-window-seconds` | 1 to `quote-window.max-timer-seconds` | unset | A line with no ExpireTime closes as if it had one this far from the request. Unset: the line's instrument's window, as a single request |
| `market.rfq.list.selection-timeout-seconds` | 0 or more | unset | A line's selection timeout (Rule TE-8). Unset: `market.rfq.selection-timeout-seconds`; 0: none |
| `market.artio.engine.receiver-buffer-size` | 16,384 to 1,048,576 bytes, at least `session-buffer-size` | 16,384 | The largest FIX message the order-entry engine reads (Artio's receiver buffer); a list must fit |
| `market.artio.engine.session-buffer-size` | 16,384 to 1,048,576 bytes | 16,384 | The largest FIX message a session sends (Artio's session buffer, given to the order-entry engine and its library); also the bound of SecurityList fragments (T-0343) |

The list settings are the venue's. A list spans instruments, so they have no instrument or group
level. A line's window keeps its instrument's type (TIMER, MIN_DEALER, REQUESTER_CLOSE,
FIRST_RESPONSE); the list's window only stands in for an ExpireTime the line didn't give, capped by
`max-timer-seconds` as an ExpireTime is.

Start-up refuses (FATAL):
- a list setting outside its values, and a `quote-window-seconds` above `max-timer-seconds`;
- a buffer size outside its range, and a `receiver-buffer-size` below `session-buffer-size` (Artio
  refuses that too, with its own message);
- a `max-lines` whose largest message the venue writes would not fit `session-buffer-size` less
  2 KB for the header:
  - the whole-list QuoteRequestReject, under either invitation mode, at 160 bytes an entry (Symbol
    and SecurityID as sent, at their 64-character limit, and SecurityIDSource);
  - under `invitation: WHOLE_LIST` only, the invitation at 352 bytes an entry: Symbol and SecurityID
    at their 64-character limit, SecurityIDSource, the instrument's reference fields
    (`FixInstrumentFields.reference()`: SecurityType, MaturityDate, IssueDate, CouponRate), Side,
    OrderQty, QuoteType, ExpireTime, TransactTime and one Parties entry.

  The defaults (`PER_LINE`, 50 lines, 16 KB) fit. Under `WHOLE_LIST` a 16 KB buffer holds 40 lines;
  more need a larger `session-buffer-size`, which start-up names.

It warns when `max-lines` lines of 256 bytes (a requester's line of the fields the venue reads, at
their limits) would not fit `receiver-buffer-size` less 2 KB. The venue
cannot bound what a client puts in a line. A message longer than the receiver buffer is never
framed: Artio reads nothing more from the connection, and the session stalls until its heartbeat
times out. An operator taking long lists sizes the buffer for them.

The two unset settings appear in the settings metadata with their inherited defaults stated. (The
start-up warning for a selection timeout below the negotiation timeout, which covered
`list.selection-timeout-seconds` too, is retired by T-0357: the selection timer is suspended while a
counter is outstanding. A line's own selection timeout is its counters' reply window when
`negotiation-timeout-seconds` is 0.)

### Where each part runs

- **The session layer** reads the request with Artio's parser given the group's fields
  (`LongDictionary`: every field of FIX 4.4's QuoteRequest NoRelatedSym, its components and its
  nested groups, Parties' sub-ids, Stipulations, SecurityAltIDs and legs among them, so that no
  field of the dictionary ends the group early; a unit test checks the set against the venue's
  `FIX44.xml`). Each entry then arrives between `onGroupBegin` and `onGroupEnd`, Symbol beginning
  each. The dealer's QuoteRequestReject is read the same way, for a pass of several lines. It makes
  the checks in the order above, and reserves the QuoteReqID and the list's and lines' ids in
  `RfqIds` (`openList`), writing the list to the RFQ context log before the command is sent: a new
  record type carrying the list's id, the invitation mode it was opened under, and its lines.
  (T-0310: the engine gives the list's and lines' ids, and the gateway learns the list from the
  journal; the context log is gone.)
  `RfqIds` keeps a list as one unit: the requester's QuoteReqID names the list, each line's record
  names the list, a line is found by the list's id and its instrument, and the list's lines are
  forgotten together, when the oldest of them would be.
- **One command** carries the list: QUOTE_REQUEST with `rfqId` the list's id and a `lines` group,
  each line its id, instrument, side, quantity, ExpireTime, QuoteType, account and named firms. The
  engine is handed the command by reference in every topology (the RFQ transport is in-process),
  so its size costs nothing there.
- **The engine** decides the list in one step, on its thread. It views each line as a single
  request's command (one reused view, no copy of the command a line) and runs the processor's
  checks and dealer selection without publishing (`prepare`), then:
  - `INVALID_LINES`: opens each line that passed (`commit`) and refuses each that didn't, in line
    order;
  - `WHOLE_LIST` reject mode: with every line passed, opens them all; else releases every processor
    it claimed (no window, timer, record or registry entry was made for any) and refuses every line
    with the first refusal's reason, "Line *k*: …", as one group of events.
  - Under `WHOLE_LIST` invitation, `commit` publishes the line's acknowledgement but no invitation.
    When every line is committed, the engine emits each dealer's invitations as one block of
    consecutive events, dealer by dealer, each block in line order, from a scratch of dealers and
    lines it pre-allocates and grows only when a list needs more. Under `PER_LINE` each line's
    invitations follow its acknowledgement, as a single request's.
  A line's processor knows its list, for its window and selection timeout, for a Cancel All or a
  QuoteStatusRequest naming the list (the engine matches the lines of a list's id, which no RFQ
  has), and for the highest RFQ id seen (`latestRfqId` takes the highest line's id, not the list's).
  Deciding a list allocates nothing beyond what opening each line as a single request does
  (publishing an event and the concurrent-RFQ count allocate today, for a single request as for a
  line).
- **Events** gain two fields, the event's place in its group and the group's size (0 when not
  grouped). A dealer's invitations to a `WHOLE_LIST` list are one group, a list refused as a whole
  is one group of REQUEST_REJECTED, and each group's events are consecutive in the journal.
- **The response poller** sends an event of no group as today. It holds a group's events until the
  last and sends them as one message, holding the reported journal position back to the group's
  first event until it is sent, as it holds a trade's first leg. A group that does not complete,
  because an event that does not continue it arrives or catch-up reaches the journal's end (the
  engine stopped part way through writing it), is cut short there, with a warning, and the hold
  released:
  - a partial group of invitations is dropped: its lines end at the restart (Rule RS) and every
    dealer invited is told then, with the list's id as QuoteReqID, whether or not its invitation
    was sent;
  - a partial group of refusals is sent as one QuoteRequestReject naming the lines read, so the
    requester learns its list was refused (none of its lines opened, so the restart tells nobody).

  Every message to a dealer about a line of a list opened under `WHOLE_LIST` (by the mode its record
  carries) has the list's id as QuoteReqID; a `PER_LINE` invitation carries RFQReqID.
- **Dealers' messages** under `WHOLE_LIST`: the Quote and QuoteRequestReject decoders read the
  Instrument, and `RfqIds` finds the line by the list's id and the instrument. A pass of several
  lines is one DEALER_PASS command carrying the lines' ids in its `lines` group.
- **The command log** keeps the command: RfqCommand schema version 12 adds the `lines` group after
  `namedDealers`, with each line's named firms as a group inside it; the block doesn't change. A
  log entry carries no header, so the reader takes the group as present only when the entry's
  length goes beyond `namedDealers`; a version 10 or 11 entry reads as a single request.
- **The event journal**: RfqEvent schema version 12 adds the two group fields at the end of the
  block; an entry of version 11 or before reads them as 0. Every process of a venue is upgraded
  together, as for every schema change.

### What else changes

- api-contracts "RFQ over FIX 4.4": the request table's 146 row ("exactly 1"), a new "Lists"
  subsection, the Refusals rows, the settings table, "Later phases".
- Feature 011 requirements: Rule RF-LS (new), RF-D-1 (a list's QuoteReqID), the Configuration table,
  new acceptance rows; the roadmap's RQ-21 marked built.
- The settings metadata (`market-app/src/main/resources/META-INF/additional-spring-configuration-metadata.json`),
  the generated catalog (`docs/tech-design/reference/settings.md`) and RELEASES "Unreleased".

### Tests

- **Unit:**
  - the decoder: lines, Parties nested in a line, a count that disagrees with the entries;
  - the translator: each request-level refusal, a line's refusal under each reject mode, the ids
    reserved and the context log written;
  - `RfqIds`: a list's QuoteReqID, lines found by the list's id and instrument, restore from the
    context log;
  - the engine: a list under each reject mode, a line refused by the engine (closed instrument,
    capacity, no dealers), the processors released, the list window and selection timeout, no
    allocation per line;
  - the codecs: a list command round-tripped, a version 11 entry read; an event's group fields;
  - the poller: a group held and sent as one message, the reported position held, a partial group
    cut short at an event that does not continue it and at catch-up's end (invitations dropped,
    refusals sent), dealer messages of a
    `WHOLE_LIST` line carrying the list's id;
  - the settings validator, the size checks among them.
- **System:** `RfqListSystemTest` (Topology A, encoded with QuickFIX/J's standard FIX 4.4
  dictionary):
  - a list of several lines traded with two dealers, each line with its own dealer, losing dealers
    told done away line by line, each trade on market data and ExecutionReports;
  - a dealer quoting a subset of the lines, one line passed and one expiring;
  - an invalid line refused alone (`INVALID_LINES`), and the whole list refused (`WHOLE_LIST`);
  - `WHOLE_LIST` invitation: one QuoteRequest a dealer, a Quote and a pass by the list's id and the
    instrument; `PER_LINE` with RFQReqID;
  - the list's window and selection timeout;
  - an open list ending at the instrument's close;
  - a request-level refusal answered alone, whatever its lines' faults;
  - Topology B: a `WHOLE_LIST` list open at a restart ends, each dealer told with the list's id as
    QuoteReqID (`RfqRestartSystemTest`).

## Disclosure models (T-0313, RQ-13)

As built (T-0313). Each RFQ is under one of three disclosure models, which decide which
messages name the other side. The models already exist as `market.rfq.anonymization.strategy`,
but before T-0313 none of them sent an identity: `AnonymizationFilter` and the three
`AnonymizationStrategy` classes were never called on the way to the wire. T-0313 replaces them.

| Model | During quoting | On the fill |
|-------|----------------|-------------|
| `FULL_DISCLOSURE` | Each side is named to the other | Each side is named to the other |
| `POST_TRADE` | Neither side is named | Each side is named to the other |
| `ANONYMOUS` (the default) | Neither side is named | Neither side is named |

Markets range from fully disclosed (the dealer-to-client platforms: Tradeweb, Bloomberg,
MarketAxess, where the client always sees the dealer on each quote), to anonymous with a guardrail
(Deribit's block RFQ needs at least 5 makers, Paradigm at least 3), to revealed after the trade.

### Terms

- **The counterparty** of a message is the other side of the RFQ: the dealer, for a message to the
  requester; the requester, for a message to a dealer.
- **An identity** is a firm, as in dealer selection (T-0311): the firm id, `market.firms[*].id`, the
  one a request names a dealer by. A session with no firm (`market.sessions.list`) counts as a firm
  of its own there, and its identity is its CompID.
- **Eligible dealers** are the dealer firms a request reaches: the distinct firms invited, counted as
  `dealers-per-request.min` counts them ("Who is invited", step 5).

### On the wire

A counterparty is named in Parties (453), one entry: PartyID (448) the firm id (or the CompID of a
session with no firm) and PartyIDSource (447) `D`. PartyRole (452) says what the party is to the
message:

- **35 (Liquidity Provider)** for the dealer, on every message to the requester: the role a request
  names the dealers it asks by, so a requester can name a dealer it was shown in its next request.
- **13 (Order Origination Firm)** for the requester, on the invitation and its restatement: the firm
  the request comes from.
- **17 (Contra Firm)** for the requester, on the dealer's fill: FIX 4.4's usual role for the other
  side of an ExecutionReport. 13 there could be read as the dealer's own firm.

The counterparty is named on the messages that show one side the other's request, quote or trade:
the invitation and the dealer's status answer restating it, the Quote and the requester's status
answer restating it, and the fills. Nothing else names anyone, under any model.

| Message | To | Parties | `FULL_DISCLOSURE` | `POST_TRADE` | `ANONYMOUS` |
|---------|----|---------|:-:|:-:|:-:|
| QuoteRequest (35=R), the invitation | dealer | in each NoRelatedSym entry, role 13 | yes | no | no |
| QuoteStatusReport (35=AI) answering a dealer's QuoteStatusRequest about an open RFQ it was invited to (T-0363) | dealer | in the body, role 13 | yes | no | no |
| Quote (35=S), a quote shown | requester | in the body, role 35 | yes | no | no |
| QuoteStatusReport (35=AI) answering the requester's QuoteStatusRequest, naming a quote | requester | in the body, role 35 | yes | no | no |
| ExecutionReport (35=8), the fill | requester | in the body, role 35 | yes | yes | no |
| ExecutionReport (35=8), the fill | dealer | in the body, role 17 | yes | yes | no |
| TradeCaptureReport (35=AE), drop copy of the trade | each firm's drop-copy sessions | the other side's Account (1) and ClOrdID (11) in its NoSides entry | as today | as today | left out |

Every other RFQ message names no one:
- to the requester: its acknowledgement and end, the status of a quote (replaced, withdrawn,
  expired), a refusal (QuoteRequestReject, the ExecutionReport refusing an acceptance);
- to a dealer: its quote's acknowledgement or refusal, its status answer about its own quote, and
  the notices (QuoteResponse: a counter, done away, expired). A counter restates the requester's
  side of the negotiation, but under `FULL_DISCLOSURE` the dealer was told who asked by the
  invitation, and under the others it must not be. Losing dealers are never told the winner (what
  they learn is the dealer-feedback level, "What losing dealers learn", T-0314).

Every fill carries the model's answer, however it is delivered: on the live session, held for an
offline session and sent at its next logon, resent, or read back after a restart.

**Drop copy.** Each firm's drop-copy sessions get a copy of the trade with both sides (T-0307). Today
each side's entry carries its Account and its ClOrdID (the requester's QuoteRespID, the dealer's own
QuoteID), so the copy would name the other firm's account under every model. Under `ANONYMOUS` the
copy each firm gets leaves out the other side's Account and ClOrdID; its OrderID (the venue's, `R`
and digits) and Side stay. Sessions with no firm all share firm 0, so a firm-0 drop-copy session's
copy shows neither side's. Under the other two models the trade is disclosed, and the copy is as
today. Order-book trades' drop copy is not RFQ's and is unchanged by T-0313 (#382).

**A list** (T-0355) has one model. Each line is an RFQ on its own instrument, whose model resolves on
its own, but one requester stands behind every line: a dealer invited to a `WHOLE_LIST` list sees
every line in one QuoteRequest, and under `PER_LINE` every line carries the list's id (RFQReqID 644).
So a line that named the requester would name it on every line. A list whose lines resolve to
different models is refused as a whole, as the engine refuses a list naming dealers (T-0379,
`refuseList`): 658 = 99, "Line *k*: lines *j* and *k* have different disclosure models". Every
line of the command is compared, a line its own `prepare` refused (the instrument closed, capacity)
included, since a line's model doesn't depend on `prepare`. *j* is the command's first line and *k*
the first whose model differs from it, both numbered as sent (`lineNumber`, T-0379), so under
`INVALID_LINES` a line the session layer refused is not among them. The "Line *k*:" prefix is this
*k* under either reject mode: the mixed models are the list's refusal, made before any line's own. A `WHOLE_LIST` invitation then names the
requester in each line's entry, the same firm on every line.

### Anonymous requests need a minimum of dealers

Under `ANONYMOUS`, a request is refused unless it reaches at least the instrument's
`anonymization.min-dealers` dealer firms. The check joins step 5 of "Who is invited", after the
instrument's minimum and before Rule W-4:

- Fewer eligible dealers than the anonymous minimum: QuoteRequestReject 658 = 8 (No Market for
  Instrument), "Too few dealers for an anonymous request: *k* can be asked, at least *m* are needed".

On a request that names dealers it also joins the checks that follow from the named firms alone
(after the instrument's minimum, before W-4): naming fewer firms than the anonymous minimum is
refused with the same Text, *k* the firms named. On a line of a list (T-0379), that refusal is the
list's, a fifth check in "Named dealers on a list"; the one counted at step 5, which depends on who
is logged on, is the line's.

The minimum applies under `ANONYMOUS` only. `POST_TRADE` names both sides once they have traded,
so it doesn't need one; `FULL_DISCLOSURE` names them throughout. The default, 1, refuses nothing a
venue takes today.

### Resolution

- The model and the anonymous minimum are two group-able fields (Feature 033), resolved from the
  instrument, then its group, then the venue, when each RFQ opens. The RFQ keeps both for its life:
  a change applies to the next RFQ, never to one open.
- They are read through the dealer policy (`DealerPolicy`), which the engine already asks for an
  instrument's bounds when an RFQ opens: `disclosure(instrumentId)` and
  `anonymousMinDealers(instrumentId)`.
- An RFQ open at a restart is ended (ADR 048, `restart.open-rfqs`), so no model has to survive one.
  The fills already journaled carry their own answer (below). The REBUILD list (#310, "The command
  log, the event journal and a restart") gains the model and the minimum.

### Where each part runs

- **The engine** decides. `RfqProcessor` keeps the RFQ's model from `prepare`, and on each event in
  the table above it passes the counterparty's participant id (ADR 048) when the model discloses,
  else 0:
  - on the dealer's events, the requester's participant id, from the QuoteRequest command;
  - on the requester's events, the dealer's: the participant id the engine keeps for the quoting
    dealer's id (`participantByTarget`, keyed by dealer id). A dealer id is the same on every logon
    of its CompID, so the entry outlives the dealer's disconnect, which is when a fill reaches an
    absent dealer (`rfq-cancel-on-disconnect` off).
  - A dealer's fill repaired at a restart (ADR 049) is derived from the requester's lone leg, which
    is always the one journaled first. It names the requester (the lone leg's participant) when
    the lone leg named the dealer, else no one: the lone leg's counterparty says whether the RFQ
    disclosed at the trade.
  - A dealer's status answer about an open RFQ names the requester under `FULL_DISCLOSURE`.
  - The list check (above) runs in `RfqEngine.onQuoteList` after each line's `prepare`, before the
    T-0379 checks are acted on, so a list with mixed models is refused before anything opens.
- **The event** carries it. RfqEvent schema 13 adds `counterpartyId` (int32, offset 112; block length
  120). Entries carry no SBE header, so `RfqEventCodec.decode` wraps each by its own version's block
  length: 112 for versions 10 to 12 (9 has its own, as now), 120 for 13. An entry written under 12 or
  earlier reads 0 for `counterpartyId`: no one named, as before. A reader older than schema 13 can't
  read a schema 13 entry (it would take the text from the wrong offset), so a venue or event feed
  rolled back below the release that brings schema 13 must not be run over a journal holding schema
  13 entries; the event feed (its own process) is upgraded with the venue (RELEASES). From schema 13
  on, the codec refuses an entry of a version above its own with an exception naming the version,
  so a later rollback over a newer journal fails loudly instead of misreading text.
- **The session layer** names. The RFQ response poller turns a non-zero `counterpartyId` into the
  Parties entry: participant id → CompID (`RfqIds`, which already maps both ways) → firm (the
  session registry); the firm id when the CompID has a firm, else the CompID. A participant id that
  maps to no CompID gets no Parties, and a WARN once per participant. The poller keeps no decision
  of its own, so a resend, an offline fill and a fill read back after a restart name what the event
  says.
- **Drop copy.** `RfqTradeDownstream.record` marks the trade record anonymous when the requester's
  leg names no one (`counterpartyId` 0); `DropCopyConsumerThread` builds each copy for its session's
  firm, and on an anonymous record leaves out the Account and ClOrdID of the side that isn't that
  firm's. A copy is still built once per drop-copy session, as now.
- **Allocation (N-10).** The model is an enum read once per RFQ at `prepare`; the counterparty is one
  more int on the event. The poller's lookup is on the session layer's thread, off the engine's path,
  and the registry lookup is a map read.

### Replaced

`AnonymizationStrategy`, `RfqStage` (market-api), `AnonymizationFilter` and the three strategy
classes (market-rfq) are removed, with their tests. Their behaviour was never reachable: the filter's
map was never filled, and since T-0301 every fill goes to its owner whatever the strategy. The
engine's constructor loses its strategy parameter. The model becomes an enum of market-api,
`RfqDisclosure`, with the three values; `RfqProperties.Anonymization` binds to it, so a
configuration's `strategy` value reads as before.

### Settings

| Setting | Values | Default | Effect |
|---------|--------|---------|--------|
| `market.rfq.anonymization.strategy` | `FULL_DISCLOSURE`, `ANONYMOUS`, `POST_TRADE` | `ANONYMOUS` | The venue's model (existing key; now has the effect above) |
| `market.rfq.anonymization.min-dealers` | integer, 1 to `max-dealers` | 1 | The fewest dealer firms an anonymous request must reach |
| `market.instrument-groups.groups[*].rfq-anonymization-strategy`, `rfq-anonymization-min-dealers` | as above | the venue's | The group's |
| `market.instruments[*].rfq.anonymization-strategy`, `rfq.anonymization-min-dealers` | as above | the group's, else the venue's | The instrument's |

- **Runtime changes**, as for the dealer bounds (T-0311): per instrument through the instrument
  service (admin API `POST` and `PATCH /admin/instruments/{id}`, `rfqAnonymizationStrategy` and
  `rfqAnonymizationMinDealers`; kept in `instrument_json`), per group through
  `InstrumentGroupService` create and update (its broadcast form, and two new columns of the
  `market_instrument_groups` projection, migration V17).
- **Checks on every change and at start-up (FATAL)**, in the same place and on the same triggers as
  the dealer bounds (`RfqDealerBoundsCheck`: instrument create and update, including a change of its
  trading mode, window type or group; group create, update and delete). A change is refused if it
  would leave any instrument with:
  - a resolved anonymous minimum below 1 or above `max-dealers` (no request could reach it);
  - a resolved model of `ANONYMOUS`, an anonymous minimum above 1 and a FIRST_RESPONSE window (Rule
    W-4 invites exactly one firm, so no request could be taken).

  A change of the model is one of the changes checked, since it can expose a minimum. An anonymous
  minimum above the instrument's `dealers-per-request.max` is allowed: it refuses every anonymous
  request that names dealers, but an ask-all request isn't bounded by the maximum and can still
  reach it.
- **Start-up warnings (WARN)**, by each instrument's resolved model (`RfqSettingsValidator`; today it
  reads the venue's model for every instrument):
  - an `ANONYMOUS` RFQ instrument whose anonymous minimum exceeds the dealer firms it could ever
    reach (those on its list, or every dealer firm if it has none), as T-0311 warns of its minimum;
  - an `ANONYMOUS` instrument whose anonymous minimum is above its `dealers-per-request.max`;
  - `FULL_DISCLOSURE` or `POST_TRADE` with `done-away-notification=false` (T-0314: `dealer-feedback=NONE`), as today. Under
    `POST_TRADE` the requester's fill now does name the dealer, so that warning becomes accurate.

### What else changes

- api-contracts "RFQ over FIX 4.4": the table above in a new "Who is named" part; "No message names
  a firm" goes; 453 joins the Quote, QuoteRequest and QuoteStatusReport field lists; the Fills
  table's existing 453 row changes from role 17 on both reports to 35 on the requester's and 17 on
  the dealer's; the Refusals table gains the anonymous minimum and the mixed-models list refusal; the
  lists part ("Named dealers on a list") gains both; the TradeCaptureReport part gains the anonymous
  copy; the settings rows.
- Feature 011 requirements: Rule QP-2 (its strategy table, as built); TE-5's "Anonymization applied
  to DONE_AWAY", which describes the removed filter (losing dealers are told no winner under any
  model); a new Rule RF-AN for the minimum and the list rule; AC-RFQ-31 and 32 (POST_TRADE is
  built); new acceptance rows; the settings table.
- This design: the summary, derivation table, component list and config sample, which describe the
  removed classes; "Named dealers on a list" (its table and "the four checks above" gain the
  anonymous minimum); the REBUILD list.
- Feature 033's group-able field table.
- The settings catalog (`docs/tech-design/reference/settings.md`), the settings metadata
  (`additional-spring-configuration-metadata.json`, `market-settings-fields.yml`), and the
  market-rfq, market-session, market-transport and market-app module docs.
- RELEASES "Unreleased": `FULL_DISCLOSURE` and `POST_TRADE` now name the counterparty in Parties
  (453) on the messages above; `ANONYMOUS`, the default, is unchanged on those messages, and its
  drop copy no longer shows the other side's Account and ClOrdID; the new settings, the
  anonymous-minimum refusal and the mixed-models list refusal; RfqEvent schema 13 (no rollback over
  it; the event feed upgraded with the venue).

### Tests

- **Unit:**
  - `RfqProcessor`/`RfqEngine` under each model: the counterparty id on each event of the table, 0 on
    every other event; the model and minimum kept for an RFQ's life across a change;
  - the anonymous minimum: ask-all and named, at, below and above it; not applied under the other
    two models; a list naming too few refused as a whole, a line short of logged-on dealers alone;
  - a list with lines of two models refused as a whole;
  - the repaired leg names the requester when the lone leg named the dealer, and no one otherwise;
  - the RfqEvent codec at schema 13; a schema 12 byte image with text, and a schema 12
    `BEST_EXECUTION` entry, read back (naming no one);
  - the poller: Parties on each message from a non-zero `counterpartyId`, the firm id or the CompID,
    none at 0, none and a WARN for an unknown participant; an offline fill delivered at a later logon
    carrying them;
  - drop copy: an anonymous record built for each firm leaves out the other side's Account and
    ClOrdID, a disclosed one keeps them;
  - the resolver's two new fields; the bounds check's new refusals on each trigger; the settings
    validator's per-instrument warnings; the binding of the new keys; the group projection's columns
    and broadcast form; the admin PATCH.
- **System:** `RfqDisclosureSystemTest` (Topology A, its own profile with dealer firms, one instrument
  per model and one anonymous instrument with a minimum of 3; ForkGroup3Suite). Under each model it
  runs an RFQ to the trade and checks Parties on every message each side gets: the invitation, the
  requester's acknowledgement, the Quote, a QuoteStatusRequest answer from each side, the fill on each
  side, the losing dealer's notice and the RFQ's end. Then:
  - an anonymous request reaching 2 dealers is refused with the Text above, and one reaching 3 opens;
  - a `FULL_DISCLOSURE` list invited `WHOLE_LIST`, with Parties in every entry; a list mixing models
    refused as a whole;
  - a runtime change of an instrument's model through the admin API applies to the next RFQ.

  The existing `rfqQuoteAnonymization` tests stay, checking the default. The anonymous drop copy is
  checked at unit level, and an offline fill by the poller's unit test, since the profile has no
  drop-copy session and a fill reaching an offline dealer needs `rfq-cancel-on-disconnect` off.

## What losing dealers learn (T-0314, RQ-14)

As built (T-0314). When an RFQ trades, each other invited dealer is told the RFQ went elsewhere.
How much it is told is the instrument's **dealer-feedback level**, `market.rfq.dealer-feedback`.
Before T-0314 there were two choices, `done-away-notification` on (QuoteResponse 5) or off
(QuoteStatusReport 6); T-0314 replaces that boolean with four levels, set per instrument, group or
venue (api-contracts "What losing dealers learn").

| Level | The cover dealer | Every other losing dealer with a live quote | A losing dealer with no live quote |
|-------|------------------|---------------------------------------------|------------------------------------|
| `NONE` | QuoteStatusReport, QuoteStatus 6 (Removed from Market) | the same | nothing |
| `TRADED_AWAY` (the default) | QuoteResponse, QuoteRespType 5 (Done Away) | the same | QuoteStatusReport 6, Text "Done away" |
| `COVER` | QuoteResponse, QuoteRespType 4 (Cover) | QuoteResponse 5 | QuoteStatusReport 6, Text "Done away" |
| `BEST` | QuoteResponse 4, Price (44) the traded price | QuoteResponse 5, Price (44) the traded price | QuoteStatusReport 6, Text "Done away" |

Dealer-to-client venues differ here: some tell the cover dealer it was the cover and every other
dealer it was traded away, some tell every dealer the level the trade was done at, and some tell
losers nothing beyond the quote's removal. The default is `TRADED_AWAY`, what the contract has
always sent with `done-away-notification` on.

### Terms

- **The winner** is the dealer of the executed quote. **The losing dealers** are every other
  invited dealer that is not done: a dealer that passed, withdrew its quote or let it expire has had
  its answer and is told nothing more (T-0303), as now.
- **The cover quote** is the best-execution record's cover (Rule BX-3): of the quotes standing at the
  trade (firm, live, ValidUntilTime after the trade's command time) other than the executed one, the best price on the
  side the requester traded (offers for a buy, bids for a sell; on a two-way request the side it chose
  when it accepted, T-0312), ties by receipt then arrival (BX-2). **The cover dealer** is its dealer. A dealer has
  at most one live quote, so it is the cover dealer at most once.
- There is no cover when no other firm quote stands: an RFQ with one quote, or whose other quotes are
  indicative or expired. Under `COVER` and `BEST` every losing dealer with a live quote is then told
  done away (5).
- When the requester accepts a quote that is not the best (EXPLICIT, QP-3), or AUTO_BEST skips the
  best because its trade fails the dealer's risk limits and the quote stays live (`KEEP_QUOTE`, Rule
  RK-7), the cover is still the best of the others, which may be better than the traded price. The cover is a fact about the
  competition, not a ranking below the winner.
- **The traded price** is the trade's price, the one on both fills (on a two-way request the offer
  or the bid, by the side the requester took, T-0312). Under `BEST` the notice carries it with that
  side as Side (54).

### On the wire

- **QuoteResponse 4 (Cover)** to the cover dealer: QuoteRespID (the venue's), QuoteID (the dealer's
  own), QuoteRespType 4, the instrument, Text "Cover"; under `BEST` also Price (44).
- **QuoteResponse 5 (Done Away)**: as today, Text "Done away"; under `BEST` also Price (44).
- Price is a QuoteResponse field of FIX 4.4, its usual place for a price that is not one side of a
  quote. BidPx and OfferPx stay a counter's (QuoteRespType 2) only.
- **A losing dealer with no live quote** (invited, never quoted) is told by QuoteStatusReport, as
  T-0351 has it, under every level but `NONE`, where it is told nothing; a QuoteStatusReport carries
  no price, so it learns no more under `BEST`. It took no part in the competition.
- **Under `NONE`** a dealer with a live quote is told only that it was removed: QuoteStatusReport 6,
  its own QuoteID, no Text, as with `done-away-notification=false` before T-0314.
- An indicative live quote is never the cover; its dealer is told as any other losing dealer.
- No level names the winner, its firm or its price under `COVER` (T-0313: losing dealers are never
  told the winner).
- The requester's messages are unchanged.

### Resolution

- The level is a group-able field (Feature 033), `RFQ_DEALER_FEEDBACK`, resolved from the
  instrument, then its group, then the venue, when each RFQ opens, through the dealer policy
  (`DealerPolicy.dealerFeedback(instrumentId)`), as the disclosure model is (T-0313). The RFQ keeps it
  for its life: a change applies to the next RFQ.
- **A list** (T-0355): each line is its own RFQ and keeps its own instrument's level. Unlike the
  disclosure model, the level names no one, so a list may mix levels; a dealer losing two lines is
  told each line's way.
- An RFQ open at a restart is ended (ADR 048), so no level has to survive one. The REBUILD list
  (#310) gains it. The notices already journaled carry what they said (below).

### Where each part runs

- **The engine** decides. `RfqProcessor` keeps the level from `prepare`. `execute` (EXPLICIT
  acceptance and AUTO_BEST alike) records the trade in the best-execution log, which now works out
  the cover there and then and keeps it for the record: `BestExecutionLog.executed` takes the RFQ's
  quote collector and decides which quotes stand with the same test `finish` uses (one shared method:
  the collector's entry is live and still that dealer's, firm, its ValidUntilTime after the end), and
  picks the best by the same order the price ranks use (`before`: price, then receipt, then arrival).
  `finish` no longer recomputes the cover. Nothing touches the collector between the trade and
  `finish`: both run in the one command that executed, and EXECUTED is terminal. The processor reads the cover's
  quote id back and tells each losing dealer by the table above: the cover dealer's live quote is the
  cover quote. One computation serves the notice and the record, so the dealer told "Cover" is the
  record's cover dealer.
- **The event** carries it, with no schema change. A `DEALER_NOTICE` already has a price
  (`price`, which a counter uses for its bid); on QuoteRespType 4 and 5 it is the traded price under
  `BEST`, else 0. Entries written before T-0314 have 0 there: no price, as they were sent.
- **The session layer** writes it. The RFQ response poller writes Price (44) from `price` on a
  QuoteResponse 4 or 5 when it is above 0, and BidPx and OfferPx on a counter as now. A resent or
  restart-read notice says what its event says.
- **Allocation (N-10).** The level is an enum read once per RFQ at `prepare`. The cover is one pass
  over the log's slots at the trade, which `finish` made later until now; nothing new is allocated.

### Replaced

`market.rfq.done-away-notification` is retired: start-up refuses it, naming the key and its
replacement ("was replaced by market.rfq.dealer-feedback (T-0314): true is TRADED_AWAY, false is
NONE"), as T-0304 refused its retired keys. Its default was `false`, so a venue that never set it
told losing dealers with a quote only that it was removed, and those without one nothing; under
the new default, `TRADED_AWAY`, they are told done away. RELEASES says so. The engine's constructor
and the processor's acceptance and AUTO_BEST methods lose their `doneAwayNotification` parameter.
`market.rfq.dealer-feedback` leaves the "not built" list.

### Settings

| Setting | Values | Default | Effect |
|---------|--------|---------|--------|
| `market.rfq.dealer-feedback` | `NONE`, `TRADED_AWAY`, `COVER`, `BEST` | `TRADED_AWAY` | The venue's level |
| `market.instrument-groups.groups[*].rfq-dealer-feedback` | as above | the venue's | The group's |
| `market.instruments[*].rfq.dealer-feedback` | as above | the group's, else the venue's | The instrument's |

- **Runtime changes**, as for the disclosure model: per instrument through the instrument service
  (admin API `POST` and `PATCH /admin/instruments/{id}`, `rfqDealerFeedback`; `null` on a PATCH
  clears it; kept in `instrument_json`), per group through `InstrumentGroupService` create and update
  (its broadcast form, and a new column of the `market_instrument_groups` projection,
  `rfq_dealer_feedback`, migration V18).
- **No cross-checks.** Every level is valid with every other setting, so a change is never refused
  for its level. An unknown value is refused where it is read: start-up (binding), the admin API
  (400, naming the values).
- **Start-up warnings (WARN)**, by each instrument's resolved level (`RfqSettingsValidator`), replacing
  the three `done-away-notification=false` warnings: a multi-dealer RFQ instrument under `NONE`, and
  under `NONE` with `FULL_DISCLOSURE` or `POST_TRADE`, worded as before with the new key.

### What else changes

- api-contracts "RFQ over FIX 4.4": "What losing dealers learn" as built (the column for dealers
  with no live quote, the Text, Price under `BEST`), the QuoteResponse field list (Price, Text), the
  "Traded" row of "The end of an RFQ", the line on done-away notices under "Identifiers and timing",
  the settings rows (`dealer-feedback` built, `done-away-notification` retired).
- Feature 011 requirements: Rule TE-5 as built (its tables and notes describe QuoteStatus 17 and the
  boolean), TE-7's and TE-9's notes on QuoteRespType 4 and 5 sent by the venue, BX-3's "whatever
  losing dealers are told" (now one computation), the three start-up warnings, acceptance rows, the
  settings table; the roadmap's RQ-14.
- This design: the data-flow and component text naming `done-away-notification`, the settings
  sample, the REBUILD list; Feature 033's group-able field table.
- The settings catalog and metadata, the market-rfq, market-session and market-app module docs,
  the admin UI's instrument definitions.
- Other documents that describe `done-away-notification` as current: `architecture.md` (its RFQ
  settings), `deployment-view.md` (its sample), Feature 039's design (its list of RFQ settings), the
  tech-design feature doc `docs/tech-design/features/011-rfq-engine.md` (its message table, data flow,
  settings and warnings, which still say QuoteStatus 17 and 7), `market-rfq-tests.md`; and in this
  design the derivation row on done-away, the summary, the SQL settings sample and the error-handling
  WARN row.
- System-test profiles that set `done-away-notification` move to `dealer-feedback` (`true` drops the
  key, `false` becomes `NONE`), and tests that relied on its default of `false` are told done away.
  `JdbcConfigSourceSystemTest` pins the latest migration, 17, which becomes 18.
- RELEASES "Unreleased": the four levels, the new settings, the retired key and the changed default.

### Tests

- **Unit:**
  - `RfqProcessor`/`RfqEngine` under each level (`RfqEngineDealerFeedbackTest`): each losing dealer's
    message, by EXPLICIT acceptance and by AUTO_BEST; the cover chosen by BX-3: the best other price
    on the traded side for a buy, a sell and a two-way request, a tie broken by receipt, an
    indicative or expired quote passed over, none with one quote (5 to all); an acceptance of a
    non-best quote (the best becomes the cover); a dealer that passed told nothing; a dealer with no
    quote told by QuoteStatusReport except under `NONE`; the record's cover the notified cover;
    the level kept for an RFQ's life across a change; two lines of a list with different levels;
  - the best-execution log: the cover computed at `executed` and kept by `finish`, and it is the
    best-ranked standing quote on the traded side other than the executed one (its `offerRank` or
    `bidRank` the lowest of the others); the existing record tests unchanged;
  - AUTO_BEST skipping the best quote for the dealer's limits under `KEEP_QUOTE`: the skipped dealer
    is the cover, and under `BEST` it is told 4 with the traded price;
  - the poller: Price (44) on QuoteResponse 4 and 5 from a non-zero price, none at 0; a counter's
    BidPx and OfferPx unchanged;
  - the resolver's new field; the policy; the binding of the three keys; the retired key refused;
    the validator's warnings by resolved level; the group projection's column and broadcast form;
    the admin `POST` and `PATCH`.
- **System:** `RfqDealerFeedbackSystemTest` (Topology A, its own profile: one requester and three
  dealer firms; an instrument per level, set on the instrument, by its group and by the venue's
  default; ForkGroup3Suite). Under each level three dealers quote, the requester accepts the best,
  and each losing dealer's message is checked: the cover dealer's, the third dealer's, and their
  Price under `BEST`. Then:
  - an RFQ where one invited dealer never quotes: it gets QuoteStatusReport 6 "Done away", or nothing
    under `NONE` (shown by its next message being the invitation of the next RFQ, not by a wait);
  - under `COVER`, the requester accepts the second-best quote: the best dealer is told Cover;
  - a runtime change of an instrument's level through the admin API applies to the next RFQ.

  The existing done-away scenarios (`RfqSystemTest`, `RfqMessagesSystemTest`, `TopologyCRfqSystemTest`,
  the list tests) stay, under the default.

## Two-way requests and size disclosure (T-0312, RQ-12)

As built (T-0312).

A **two-way request** (a request for market) is a QuoteRequest without Side (54): the requester asks
for a bid and an offer and decides which way it trades when it accepts. Every RFQ family has it.
Before T-0312 the venue took a two-way request, held it as side 2 and asked dealers for both
prices, but every acceptance traded at the bid as a sell: the acceptance's Side was never read
(code audit Q1 #5). **Size disclosure** is whether dealers are told the request's size. Before
T-0312 the invitation always carried OrderQty, and `market.rfq.show-size-to-dealers` was refused at
start-up as not built.

### Terms

- **The request's side** is the side the requester sent, or two-way. It is fixed when the RFQ opens
  and is what dealers are told (Side on the invitation, absent for two-way).
- **The traded side** is the side the requester takes in the trade. On a one-way request it is the
  request's side. On a two-way request it is the side the requester names when it accepts: on its
  hit (QuoteResponse 694=1, Side 54), or on its counter (694=2, Side 54), which the dealer's accept
  then trades. The dealer takes the other side.
- **The traded price** follows the traded side: a buy trades at the quote's offer, a sell at its bid
  (on a counter, the counter's price). A two-way quote carries both (Rule Q-S-5, T-0302), so either
  side can be taken.
- **Size shown** is the RFQ's size-disclosure setting, resolved when it opens and kept for its life.

### On the wire

**The acceptance** (requester → venue: QuoteResponse 35=AJ, 694=1), api-contracts "5. Acceptance":

| Tag | Field | Req | Use |
|-----|-------|-----|-----|
| 54 | Side | C | Required on a two-way request: 1 (Buy) lifts the offer, 2 (Sell) hits the bid. On a one-way request optional, and if sent the request's side |

Refusals, before anything reaches the engine, by BusinessMessageReject with BusinessRejectRefID the
QuoteRespID (as a counter's price problems are, T-0357):

| Problem | 380 | Text |
|---------|-----|------|
| No Side on a two-way request | 5 (Conditionally required field missing) | `Side (54) is required on a two-way request: 1 (Buy) or 2 (Sell)` |
| Side other than 1 or 2 on a two-way request | 0 | `Side (54) must be 1 (Buy) or 2 (Sell) on a two-way request` |
| Side not the request's on a one-way request | 0 | `Side (54) must be 1 (Buy) on this request` (or `2 (Sell)`) |

The one-way check is new: until now a hit's Side was not read at all. A client that sends a hit's
Side wrong on a one-way request is refused where it used to trade.

**The counter** (694=2) on a two-way request follows the same rule for Side: required, 1 or 2, the
same refusals. The counter's price is then the chosen side's: Price (44), or OfferPx (133) for a
buy and BidPx (132) for a sell, the two agreeing when both are sent (as on a one-way request,
T-0357). The other side's price, if sent, is ignored, as on a one-way request. **A two-way counter
no longer carries both prices**: T-0357 passed a two-way counter's OfferPx on to the dealer beside
its bid because the trade could only be a sell; once the requester names the side, a counter is a
firm price on one side, and the dealer's accept trades it. The counter passed on to the dealer
(QuoteResponse 694=2) carries Price, Side (54) the side the requester trades, OrderQty as below, and
Text "Counter"; no BidPx or OfferPx. On a one-way request nothing changes. The T-0357 refusal
`Side (54) must be 2 (Sell) on this request: a two-way request trades at the bid until RQ-12` goes.

**The fills** carry the traded side: the requester's ExecutionReport Side (54) is the side it took
(until now a two-way request's fill said Sell, which it was), the dealer's the other. The same
traded side reaches the trade print's aggressor flag, the drop copy, positions, the trades in
flight (Rule RK), audit, settlement and the event feed, all of which read the fill's side: until now
the requester's fill event carried side 2, which each of them read as a sell.

**A refused acceptance** (ExecutionReport 150=8) carries the Side the requester sent (it carried 7,
Undisclosed, on a two-way request), from the processor's refusal and from the engine's refusal of a
hit on an RFQ that has already ended alike (the engine passes the command's responseSide on).

**The invitation** (QuoteRequest 35=R to each dealer) carries OrderQty (38) only when size is shown.
With size hidden the NoRelatedSym entry has no OrderQty, the rest unchanged; a list's whole-list
invitation leaves it out of each line whose RFQ hides size. Nothing else told to a dealer before the
trade carries the size:
- the counter passed on has no OrderQty when size is hidden (the size the quote trades is the
  request's under `EXACT` and bounded by it under `MINIMUM`, so it would tell the dealer); since
  T-0358 a counter for part of the quote carries its size, which the requester chose to tell
  ("Partial sizes");
- the dealer's QuoteStatusRequest answers about its own quote, and about it after the RFQ ended
  without a trade, restate the sizes the dealer stated (BidSize, OfferSize), never the size the
  venue takes the quote for; a size the dealer did not state is left out (until now the answer
  wrote the quote's quantity, and 0 where there was none);
- no refusal names or tests the size (below).

The fills, after the trade, carry the traded quantity, as now.

**A quote without a size** (no BidSize, OfferSize or OrderQty) is for the requested size, under
every quantity policy, as api-contracts has always said ("Absent: the requested quantity"). Until
now the engine took it as size 0, and refused it: under `EXACT` "Quoted quantity must match requested
quantity", under the others "Quoted quantity must be above 0". That was a bug whether size was shown
or not, and with size hidden under `EXACT` it would have left a dealer no way to quote but guessing.
The quote's stated sizes stay as the dealer sent them (presented to the requester as now: BidSize and
OfferSize as sent); the size the engine executes and ranks by is the requested size.

**Stating a size with size hidden** (Rule TE-4 under hidden size):
- under `EXACT` a quote stating any size is refused, QuoteStatusReport 297=5, `Text="The size is not
  shown on this RFQ: quote without BidSize, OfferSize or OrderQty"`. It names nothing, and it is the
  same whatever size is stated, so a dealer cannot find the size by trying sizes until one is taken
  (with size shown, the refusal of a size other than the request's stays "Quoted quantity must match
  requested quantity");
- under `DEALER_QUANTITY` and `MINIMUM` the dealer states the size it will trade, as now; a quote
  without one is for the requested size. Under `MINIMUM` the executed size, the smaller of the two,
  is told the dealer only on its fill.

The start-up validator warns on hidden size with `EXACT` (below): dealers can only quote for the
whole, unknown size.

### AUTO_BEST and two-way requests

Under `market.rfq.execution-mode=AUTO_BEST` the venue accepts for the requester, so nothing can
choose a two-way request's side. A two-way request is refused there: QuoteRequestReject 658=99,
`A two-way request needs the requester's acceptance: the venue executes against the best quote
(AUTO_BEST)`. On a list it is the line's refusal (Rule LS-2): it refuses the line under
`list.reject-mode: PER_LINE`, and the whole list under `WHOLE_LIST`, as any line's refusal does.
Until now it opened and traded as a sell at the best bid.

### Resolution

- Size shown is a group-able field (Feature 033), `RFQ_SHOW_SIZE_TO_DEALERS`, a boolean, resolved
  from the instrument, then its group, then the venue (`market.rfq.show-size-to-dealers`, default
  `true`) when each RFQ opens, through the dealer policy (`DealerPolicy.showsSize(instrumentId)`), as
  the disclosure model (T-0313) and the dealer-feedback level (T-0314) are. The RFQ keeps it for its
  life: a change applies to the next RFQ.
- **A list**: each line keeps its own instrument's setting, and lines may differ; size is not who
  is named, so Rule RF-AN's one-model rule for a list (item 4) does not extend to it.
- An RFQ open at a restart is ended (ADR 048), so neither the traded side nor size shown has to
  survive one.

### Where each part runs

- **The session layer** checks the acceptance's and the counter's Side (the table above) in
  `ArtioQuoteResponseTranslator`, with the other refusals, before the QuoteRespID is claimed, and
  passes the chosen side on the command: `RfqCommand` gains `responseSide()`, 0 none, 1 buy, 2 sell
  (FIX's Side values), on a `QUOTE_RESPONSE` from the requester. The command's `side` stays the
  engine's response code. A counter's price is read for the chosen side (`counterPrice`,
  `counterBid`, `counterOffer` take it), and so is its tick check (`validateRfqPrice` names OfferPx
  for a buy, BidPx for a sell).
- **The command log** keeps it: the RfqCommand block gains `responseSide` (uint8 at offset 116, in
  the block's padding; schema version 15). The block length stays 120. A command-log entry has no
  version of its own, so an entry written before is read through the same bytes, and reads 0 there:
  no side, as it was sent. No writer has ever written bytes 116 to 119: the log encodes into a buffer
  of its own that starts zeroed, the block's fields end at 116 and its groups start at 120. The field
  is `sinceVersion="15"`; a version 9 entry, decoded at version 9, gets SBE's null value (255), read
  as 0.
- **The engine** decides. `RfqProcessor` keeps the request's side (`side`); the traded side is no
  field of it but a parameter: `onHitLift` works it out from the hit's responseSide (the request's
  side on a one-way request) and passes it through the risk check to `execute`, as `onCounterAccepted`
  does with the counter's side, which the processor keeps with the counter while it is outstanding
  (`counterSide`, read before the counter is cleared). So a refused hit leaves nothing behind. A
  two-way hit or counter with no responseSide is refused by the engine too ("Side (54) is required on
  a two-way request: 1 (Buy) or 2 (Sell)"), though the session layer never sends one. RfqProcessor was
  at Checkstyle's 2,000-line limit, so its static dealer-choice helpers moved to a class of their own,
  `DealerChoice`. The risk check, `resolveExecPrice`
  (the quote's offer for a buy, its bid for a sell), the fills, the trade print, the trades-in-flight
  count and `BestExecutionLog.executed` take that side; the requester's fill event carries it, not
  the request's. A refused acceptance's event carries the side the hit named (`refuseAcceptance`
  takes it), and so does the engine's refusal of a hit on an RFQ already ended.
- **The quote's size** (superseded by T-0358, "Partial sizes": each side's size on its own, and the
  command's quantity the Quote's OrderQty alone). `QuoteEntry` kept the size the dealer stated (the
  command's quantity, else the larger of BidSize and OfferSize, as the translator gave it) and the
  size the engine takes it for: the stated size, or the requested size when none was stated. `resolveExecQuantity`, the ranks
  and the quantity policy's check use the latter; the status answers to the dealer restate the
  former, and the poller leaves BidSize and OfferSize out of a status answer at 0. With size hidden
  under `EXACT`, a stated size is refused (above) before the policy's check. What carries which:
  the Quote presented to the requester and every status answer (the requester's and the dealer's)
  carry the stated sizes, as sent, and leave a size out when none was stated (api-contracts: BidSize
  and OfferSize "as the dealer sent them"; the poller leaves them out at 0, where it wrote 0); the
  best-execution record's quotes carry the size the quote stands for (stated, else the requested
  size), the size it was ranked and would have traded at.
- **Size hidden** is kept by `prepare`. One helper publishes every invitation (the single request's,
  a list line's, and a dealer asked in turn later), so none is missed. The invitation event keeps the
  true quantity (the restart recovery reads the request's quantity from the first invitation, for a
  partial best-execution record) and says the size is hidden in its `status`
  (`RfqEvent.INVITATION_SIZE_HIDDEN`, 1, in `market-api` so the session layer reads it; 0 before, so an
  older entry reads as shown); the poller leaves OrderQty out when it is set. The counter passed on
  carries quantity 0 when size is hidden (since T-0358, unless it is for part of the quote); nothing
  reads a counter's quantity back.
- **The best-execution record** (T-0309) says which way a two-way request traded: the record gains
  `tradeSide` (0 none, 1 buy, 2 sell; int8 at offset 150 of RfqBestExecution, in its padding; schema
  version 15, field id 62). A journal entry carries its schema version (its prefix), so the field is read only
  from a version 15 entry: the journal's encode buffer is shared with longer events, so an older
  entry's padding may hold anything. An older entry reads 0, none, and its `side` tells a one-way
  request's. Every traded RFQ has it, one-way or two-way; one that did not trade has 0. The
  constants are named in `RfqBestExecutionView` (`TRADE_SIDE_NONE`, `_BUY`, `_SELL`), apart from the
  request side's codes (0 buy, 1 sell, 2 two-way). A partial record of a traded RFQ (the restart's crash rule) takes it
  from the requester's journaled fill. The
  cover (Rule BX-3) is worked out on the traded side, and so is the strategy rank of an RFQ that
  traded (the order AUTO_BEST would have tried the quotes in on that side); an RFQ that did not trade
  ranks by its request's side as now (bids for a two-way). The price ranks stay both sides'. The
  audit store keeps the record as Jackson JSON, codes as numbers, so `tradeSide` is a number there
  as `side` is; the admin API's RFQ record names it, `trade.side` `BUY` or `SELL`
  (`RfqBestExecutionView.tradeSideName`, a function of its own, apart from the request's `side`). So the dealer told "Cover" under `COVER` and `BEST` (T-0314) is the best other quote on the
  side the requester took.
- **The dealer's counter.** A dealer's QuoteStatusRequest answer about its countered quote gives,
  with the counter's Price (44), the side the counter trades as Side (54) (QuoteStatusReport has
  Side): on a two-way request Price alone could be against its bid or its offer. The event's `side`
  carries it (unused there, 0 before). The poller writes this Side, and the one below, only for an
  event made in this run (schema version 0, never encoded) or journaled from schema 15 on: before,
  the event's `side` there was always 0, no side at all.
- **What losing dealers learn** (T-0314): under `BEST` each QuoteResponse 4 or 5 carries, with the
  traded price, the side the requester traded as Side (54), the requester's side as on its fill, so
  the price says which of the dealer's prices it is to be read against; on a one-way request it is
  the request's side. The other levels carry no price and no Side.
- **A re-quote answering a counter** on a two-way request must carry both BidPx and OfferPx, as any
  quote on a two-way request (Rule Q-S-5): the counter named one side, but the requester may hit
  either side of the re-quote.
- **Allocation (N-10).** Two ints and a boolean per RFQ, read and set once; nothing allocated.

### Settings

| Setting | Values | Default | Effect |
|---------|--------|---------|--------|
| `market.rfq.show-size-to-dealers` | boolean | `true` | Whether the venue's RFQ invitations carry OrderQty |
| `market.instrument-groups.groups[*].rfq-show-size-to-dealers` | boolean | the venue's | The group's |
| `market.instruments[*].rfq.show-size-to-dealers` | boolean | the group's, else the venue's | The instrument's |

- The venue key leaves the "not built" list: start-up takes it.
- **Runtime changes**, as for the dealer-feedback level: per instrument through the instrument
  service (admin `POST` and `PATCH /admin/instruments`, `rfqShowSizeToDealers`, `null` on a PATCH
  clears it; kept in `instrument_json`), per group through `InstrumentGroupService` create and update
  (its broadcast form, and a new column of the `market_instrument_groups` projection,
  `rfq_show_size_to_dealers`, migration V19).
- **No cross-checks refuse it.** A start-up WARN (`RfqSettingsValidator`), by each RFQ instrument's
  resolved setting: size hidden with `quantity-matching: EXACT` ("dealers quote without the size and
  must quote for the whole of it").

### What else changes

- api-contracts "RFQ over FIX 4.4": the acceptance's Side as built and its refusals, the request's
  and invitation's RQ-12 notes, the Quote's BidSize/OfferSize (absent: the requested size, and under
  hidden size), "8. Counter" (Side on a two-way request, no BidPx or OfferPx passed on), the Fills
  table's Side, the status answers (Side with a counter's Price, sizes as stated), "What losing
  dealers learn" (Side under `BEST`), the refusals table, the best-execution record's fields
  (`coverPrice` on the side traded, the new `tradeSide`), the settings row.
- Feature 011 requirements: Rule NEG's counter (its two-way note, lines on "its bid, which it
  trades at until RQ-12"), Q-S-5's two-way note, TE-2 (two-way refused under AUTO_BEST), TE-4 (a
  quote without a size, and under hidden size), BX-3 (the side traded), the rows AC-RFQ-130 and 151,
  new acceptance rows, the settings table; the roadmap's RQ-12. This design: the counter section's two-way notes, "Risk for both
  sides" ("a two-way request trades at the bid"), "What losing dealers learn" (the cover and the
  traded price on a two-way request), the best-execution record's `side` and the new field.
- The settings catalog and metadata, the scope file, the admin UI's instrument definitions, the
  market-rfq, market-session, market-transport, market-audit and market-app module docs, the
  tech-design feature doc; Feature 033's group-able field table; `architecture.md` and
  `deployment-view.md` where they list RFQ settings.
- `JdbcConfigSourceSystemTest` pins the latest migration, 18, which becomes 19.
- RELEASES "Unreleased": two-way acceptance by side, the one-way Side check, two-way refused under
  AUTO_BEST, the two-way counter's single price, the traded side on fills and downstream, a quote
  without a size taken for the requested size (it was refused), a stated size refused under hidden
  size and `EXACT`, sizes on status answers and presented quotes as the dealer stated them (absent
  when none; they were written as 0), Side (54) with a counter's Price on the dealer's status answer
  and on QuoteResponse 4 and 5 under `BEST`, a refused acceptance's Side as sent (it was 7 on a
  two-way request), the record's `tradeSide`, the new settings, the RfqCommand and RfqBestExecution
  schema 15 (no rollback over schema 15 entries; the event feed upgrades with the venue).

### Tests

As built:

- **Unit, the engine** (`market-rfq`):
  - `RfqEngineTwoWayTest`: a two-way request asks for both prices and the requester buys at the offer
    (each fill's side, the trade print's aggressor), or sells at the bid; a hit naming no side
    refused, then one naming it trades; a refused acceptance's side as the hit named, on a live RFQ
    and on one ended; a two-way counter accepted trades the side it named, and a re-quote answering it
    needs both prices; the dealer's status answer about its countered quote gives the counter's side;
    two-way refused under AUTO_BEST, alone and as a list line; invitations flagged hidden with the true
    size, single and whole-list; an RFQ keeps the setting it opened under; under hidden size and
    `EXACT` any stated size refused alike, and a sizeless quote trades the requested size; under
    `DEALER_QUANTITY` a dealer states its size; status answers and the quote shown restate the stated
    sizes; a counter passed on with the size hidden carries none; a restart's partial record keeps the
    requested size, and the record's `tradeSide`.
  - Changed: `RfqProcessorBestExecutionTest.aTwoWayRequestsCoverAndStrategyRankAreOnTheSideTheRequesterTook`
    and `.aTwoWayRequestBoughtIsCoveredByTheBestOtherOffer` (were `aTwoWayTradesAtTheBid…`);
    `RfqEngineCounterTest.aCounterOnASellCarriesItsBidAndATwoWayCounterTheOnePriceOfItsSide` and
    `.aTwoWayCounterNamingNoSideIsRefused`; `RfqEngineDealerFeedbackTest.aTwoWayRequestsCoverIsOnTheSideTheRequesterTook`
    (the BEST notices' Side); `RfqProcessorRiskTest.aTwoWayRequestIsCheckedOnTheSideTheRequesterTakes…` and
    `.aTwoWayHitRefusedForRiskLeavesNoSideBehind`; `RfqSettingsBehaviourTest.aQuoteWithoutASizeIsForTheRequestedSizeUnderEveryPolicy`
    (was `aPolicyOtherThanExactStillRefusesASizeOfZero`); `RfqEngineBestExecutionTest`'s crash rule
    (`tradeSide` from the requester's fill, `.theCrashRulesPartialRecordOfATwoWayRequestTakesTheSideFromTheRequestersFill`);
    `BestExecutionLogTest` (the side passed to `executed`).
- **Unit, the session layer:** `ArtioFixTranslatorRfqTest` (a two-way hit's side carried on the
  command; without one 380=5, another value 380=0, its QuoteRespID not used up; a one-way hit's other
  side 380=0, none taken; a two-way counter's one price by its side; NEG-0 before the side);
  `ArtioRfqResponsePollerTwoWayTest` (OrderQty left out of a hidden invitation, single and
  whole-list; sizes only as stated on status answers and quotes shown; Side with a counter's Price;
  Side on a notice with the traded price; neither Side on a schema 14 entry; a two-way counter as one
  price, and one journaled before T-0312 as it was, `ArtioRfqResponsePollerCounterTest` too).
- **Unit, the codecs** (`RfqCodecsTest`): RfqCommand's `responseSide` round trip, a zeroed or
  invalid byte and a version 9 entry reading none; a version 12 best-execution entry reading
  `tradeSide` none though its padding holds SELL; `RfqBestExecutionCodecTest`'s round trip (the
  fixture trades SELL).
- **Unit, the settings:** the new field's records and constructors (`market-api`), its resolution
  instrument → group → venue (`market-refdata`), the admin `POST` and `PATCH`
  (`rfqShowSizeToDealers`, `market-admin`), and in `market-app` the binding of the three keys, the
  policy, the validator's WARN and the venue key no longer refused, the group projection's column
  (V19, `InstrumentGroupJdbcDualWriterTest`, `JdbcSchemaContract`), the broadcast form.
- **System:** `RfqTwoWaySystemTest` (Topology A, profile `topology-a-rfq-two-way`, ForkGroup3Suite):
  a two-way request quoted on both sides, bought at the best offer and sold at the best bid, each
  fill's Side on both sides; a two-way hit without Side refused (380=5); a hit naming the other side
  of a one-way request refused (380=0); a two-way counter on each side passed on as one price and
  traded that side; the size shown or hidden by the instrument, its group and the venue's setting
  through the production resolver; with the size hidden a dealer quotes without one, a stated size is
  refused and the trade is at the requested size; a runtime change of an instrument's setting.
  `RfqAutoBestSystemTest.aTwoWayRequestIsRefusedUnderAutoBest` (658=99). Changed:
  `RfqCounterSystemTest.aTwoWayCounterNamesItsSideAndIsPassedOnAsThatSidesPriceAlone` (was
  `aTwoWayCounterCarriesBothPricesAndTradesAtItsBid`).

## Counters (T-0357, RQ-18)

A requester shown a quote may **counter** it: propose its own price to that dealer, who then
**accepts** (the trade is done at the counter's price), **re-quotes** (a new quote, which the
requester may accept or pass on as any other), or **declines** (its quote stands as it was). This is
how dealer-to-client platforms negotiate, mostly in credit and off-the-run bonds. T-0357 builds it to
FIX 4.4 and folds in #318 (RQ-18, Rule NEG): before it, a counter reached the dealer, but the
dealer had no way to answer it, the negotiation timer was never armed, and its timeout would have
expired the RFQ instead of reverting it.

Negotiation stays off by default (`market.rfq.allow-negotiation`, T-0304). With it off, a counter
is refused by BusinessMessageReject (Rule NEG-0).

### Terms

- **The counter** is the requester's QuoteResponse 694=2 naming one quote it was shown. The
  **countered quote** is that quote; its dealer is the **countered dealer**. The counter is firm: the
  requester is bound by it until the dealer answers or it ends.
- **The counter's price** is the price it would trade at: for a buy request its offer, for a sell
  request its bid. On a two-way request the counter names the side it trades in Side (54) (T-0312,
  RQ-12): its offer for a buy, its bid for a sell. As built by T-0357 a two-way counter traded at its
  bid and passed its offer on as well (#318); since T-0312 a counter is one price on one side, and
  the other side's price, if sent, is not passed on.
- **Outstanding**: from the counter until the dealer answers, withdraws or passes, the quote expires,
  the reply window passes, or the RFQ ends. While it is, the RFQ is `NEGOTIATING`.
- **One round** (Rule NEG items 2 and 5): one counter may be outstanding on an RFQ at a time, and a
  dealer is countered at most once per RFQ. A re-quote cannot be countered again.
- **The reply window** is how long the dealer has to answer: `market.rfq.negotiation-timeout-seconds`
  when above 0, else the selection timeout (`selection-timeout-seconds`, or a line's own, Rule LS-4).
  With both 0 there is none, as an RFQ in `QUOTES_PRESENTED` has no bound then either. The fallback
  keeps the venue's bound on how long a requester holds quotes. The selection timer is suspended
  while negotiating, so without it an unanswered counter would hold the other dealers' quotes for the
  rest of the session. Rule NEG item 6 gave the quote window timer as the "absolute backstop", but a
  counter comes only after quotes are shown, and under `SEALED` only after quoting has closed, so that
  timer is no bound on it.

### On the wire

**The counter** (requester → venue: QuoteResponse 35=AJ):

| Tag | Field | Req | Use |
|-----|-------|-----|-----|
| 693 | QuoteRespID | Y | The requester's id; one id space with its ClOrdIDs and QuoteIDs, as on a hit. The fill, if the dealer accepts, echoes it as ClOrdID and QuoteRespID, and a re-quote shown to the requester carries it in QuoteRespID. |
| 117 | QuoteID | Y | The venue's QuoteID of a quote the requester was shown |
| 694 | QuoteRespType | Y | 2 (Counter) |
| 44 | Price | C | The counter's price. Or, instead: |
| 132 / 133 | BidPx / OfferPx | C | The price on the side the counter trades at: OfferPx for a buy, BidPx for a sell (on a two-way request, the side Side names). The other side's field, if sent, is ignored. Where both Price and the side's own field are sent they must agree, else the counter is refused (BusinessMessageReject 380=0, "Price (44) and BidPx (132) disagree", or OfferPx). |
| 54 | Side | C | Required on a two-way request (T-0312): 1 (Buy) or 2 (Sell), the side the counter trades; without it 380=5, another value 380=0. On a one-way request optional and, if sent, the request's side (380=0 otherwise) |
| 38 | OrderQty | N | If sent: the size the counter trades, at most the quote's and at least the minimum (T-0358, "Partial sizes"; until then the size the quote trades) |
| 55 / 48, 22 | Instrument | Y | As FIX 4.4 requires |

Every price must be above 0 and on the instrument's tick (T-0288), or the counter is refused as a
QuoteResponse with a bad price is today. A counter is not checked against the quote's own price: a
counter at a worse price than the quote is pointless but harmless, and is passed on.

**The counter passed on** (venue → the countered dealer: QuoteResponse 35=AJ): QuoteRespID (the
venue's, `R<rfq>-N<n>` as on every notice), QuoteID (the dealer's own), QuoteRespType 2, the
instrument, Price (44) the counter's price, Side (54) the side the requester trades, OrderQty (38) the
size (none when the RFQ hides it, T-0312), Text "Counter"; no BidPx or OfferPx (a two-way counter
journaled before T-0312 is resent with both, as it was sent). It names no
one under any disclosure model (T-0313: notices name no one).

**The dealer's answer** (dealer → venue):

| Answer | Message | Effect |
|--------|---------|--------|
| Accept | QuoteResponse 35=AJ, QuoteRespType 1 (Hit/Lift), QuoteID its own QuoteID, QuoteRespID its own; Price (44) optional and, if sent, the counter's price | The trade is done at the counter's price: both fills, the losers told by the dealer-feedback level (RQ-14), the trade print |
| Re-quote | Quote 35=S on the RFQ (QuoteReqID the venue's), a new QuoteID, QuoteType 1 (Tradeable) or 3 (Counter), QuoteRespID (693) optional | The new quote replaces the countered one, whatever `allow-dealer-quote-update` says: the requester is told the old one was removed (QuoteStatusReport 6, "Quote revised by the dealer") and shown the new one |
| Decline | QuoteResponse 35=AJ, QuoteRespType 6 (Pass), QuoteID its own | The counter ends; the dealer's quote stands at its own price |
| Withdraw | QuoteCancel 35=Z, as any withdrawal | The quote is withdrawn and the counter ends with it |
| No answer | — | When the reply window passes the counter ends and the quote stands |

FIX 4.4 has no QuoteRespType for a respondent ending a negotiation (FIX 5.0 adds 7, End). Pass is the
4.4 value that declines what was offered. QuoteType 3 (Counter) is FIX 4.4's type for a quote that
answers a counter, and the venue takes it only as one: a Quote with QuoteType 3 that does not answer
an outstanding counter is refused (QuoteStatusReport 5, "QuoteType 3 (Counter) answers a counter").
A re-quote is firm, whether sent as 1, 2 (Restricted Tradeable, taken as tradeable as today) or 3; an
indicative one (0) is refused, since the counter needs a firm answer. The requester is shown it with
the QuoteType the dealer sent. The dealer's QuoteRespID (693) on a re-quote is taken and not checked:
the venue knows which counter a quote from the countered dealer answers. A re-quote refused for any
reason (its side unpriced, its size, its type) leaves the counter outstanding.

A dealer's accept or decline may carry QuoteReqID (131), as a requester's QuoteResponse may (T-0351);
if sent it must be the venue's QuoteReqID of the RFQ the quote is on, else the answer is refused as
unknown (380=1).

**What the requester is told:**

| Outcome | Message |
|---------|---------|
| Accepted | ExecutionReport, the fill at the counter's price; ClOrdID and QuoteRespID its counter's QuoteRespID |
| Re-quoted | QuoteStatusReport 6 on the countered quote, Text "Quote revised by the dealer"; then the new Quote (35=S), QuoteRespID (693) its counter's QuoteRespID |
| Declined | QuoteStatusReport, QuoteID the venue's QuoteID of the countered quote, QuoteStatus 0, Text "Counter declined: the quote stands" |
| Reply window passed | The same, Text "Counter expired: the quote stands"; the dealer is sent the same about its quote (its own QuoteID) |
| Accept refused by the risk check | The same, Text "Counter ended: " and the requester's own refusal, or "Counter ended: the counter could not be traded" when the dealer's side refused |
| Withdrawn, expired, passed | As today for that quote (QuoteStatusReport 6 or 7) |

QuoteStatus 0 is the venue's "live" in every status answer (api-contracts 9). Here it says the quote
named is still live and the counter on it has ended. So that a client need not read Text to tell
these from a status answer (ADR 047 §1), every QuoteStatusReport to the requester about its counter,
these and the engine's refusals of a counter below, carries QuoteRespID (693), the counter's own,
which FIX 4.4's QuoteStatusReport has. A status answer carries none.

**Refusals.** The session layer refuses what it can see in the message, by BusinessMessageReject
echoing the QuoteRespID: negotiation off (380=0, "Negotiation is not enabled for this venue", Rule
NEG-0; replacing T-0304's QuoteStatusReport), a missing price (380=5), a Side or Price that does not
agree (380=0), a QuoteRespType a dealer may not send (380=0, "QuoteRespType n is not supported from a
dealer (1 or 6)"), an unknown QuoteID (380=1), and a QuoteID that both readings resolve (380=0,
"QuoteID names both a quote shown to this session and one of its own: send QuoteReqID (131)"; see
"Where each part runs"). A dealer killed or suspended (Rule RK-2) is refused, its accept being a
trade, by QuoteStatusReport 5 naming its quote, the way every refusal of a dealer's answer is sent. The
engine refuses what depends on the RFQ by QuoteStatusReport 5 (Rejected), the reason in Text. To the
requester it is about the RFQ, as T-0304's counter refusals are (with QuoteRespID, above), and to a
dealer about its own quote (its QuoteID):

| Refused | To | Text |
|---------|----|------|
| A counter while one is outstanding | requester | "Counter already outstanding" |
| A second counter to the same dealer | requester | "A dealer is countered once per RFQ" |
| A counter on a quote not live, indicative, or past its ValidUntilTime | requester | "Quote no longer active", "Cannot counter an indicative quote" (the expired quote is then expired, as on a hit) |
| A counter before the quote was shown (`SEALED` while quoting is open) | requester | "Quotes are shown when quoting closes" |
| A counter whose OrderQty is above the quote's size, or below the minimum (T-0358) | requester | "OrderQty (38) is above the quote's size, t", "OrderQty (38) is below the minimum, f" |
| A counter on an RFQ that has ended, or under AUTO_BEST | requester | "The RFQ has ended", "Negotiation not enabled" (as today) |
| A dealer's accept or decline with no counter outstanding on its quote | dealer | "No counter outstanding on this quote" |
| A dealer's accept whose Price is not the counter's | dealer | "Price (44) is not the counter's price" |
| A dealer's accept or decline on an RFQ that has ended | dealer | "The RFQ has ended" |
| An accept after the countered quote's ValidUntilTime | dealer | "Quote no longer active: its ValidUntilTime has passed"; the quote is expired and the counter ends with it, as on a hit (`RfqProcessor.onHitLift`'s check) |
| An accept whose trade the dealer's side of the risk check refuses (Rule RK) | dealer | the check's refusal, its own |
| An accept whose trade the requester's side refuses | dealer | "The counter could not be traded" (after Rule RK-4: the other side's reason is not told) |

**The risk check on an accept** is the hit's (Rule RK): both sides at the counter's price and the
quote's size, just before the trade. Whichever side refuses, nothing trades and the counter ends.
The requester is told as in the table above. Then, as on a hit:

- **RK-5:** a dealer the check finds unable to trade (a kill switch, a suspension) has its quote
  withdrawn by the venue (RK-6) and is added to the engine's blocked list.
- **RK-4:** under `WITHDRAW_QUOTE` a refusal for the dealer's own limits withdraws its quote by the
  venue (RK-6).
- In every other case the quote stands, and the RFQ returns as for a decline.

A hit on the countered quote while its counter is outstanding is refused as today (ExecutionReport
150=8, Text "The quote is countered: await the dealer's answer").

### The state machine

```mermaid
stateDiagram-v2
    OPEN --> NEGOTIATING : "counter (LIVE, a quote shown)"
    QUOTES_PRESENTED --> NEGOTIATING : counter
    NEGOTIATING --> OPEN : "counter ends, quoting still open"
    NEGOTIATING --> QUOTES_PRESENTED : "counter ends, quoting closed"
    NEGOTIATING --> EXECUTED : "dealer accepts, or the requester hits another quote"
    NEGOTIATING --> CANCELLED : "requester passes or disconnects, venue ends it"
    NEGOTIATING --> EXPIRED : "no tradeable quote left"
```

- **A counter while quoting is open.** Under `LIVE` presentation (the default) a requester may hit a
  quote it was shown while quoting is open (T-0303), so it may counter one then too. The processor
  keeps whether quoting is still open (`quotingOpen`) apart from the state. When the window closes
  during a counter (its timer, or Rule W-2's threshold reached by another dealer's quote), the
  quoting-closed steps run (the best-execution record's time, the RFQ ends if no tradeable quote is
  left), the presentation under `SEALED` does not arise (a counter needs a quote shown), and the RFQ
  stays `NEGOTIATING`. (Under W-4 the first quote closes quoting, so no counter comes before it.)
  When the counter ends, the RFQ returns to `OPEN` while quoting is open, else to
  `QUOTES_PRESENTED`. Under `SEALED` a counter is taken only once quoting has closed, as a hit is.
  As built (T-0303), a `REQUESTER_CLOSE` window (Rule W-3) runs to its cap unless the RFQ ends; a
  counter does not close it.
- **Where "quoting open" replaces the state.** Each place that asks `state == OPEN` to mean quoting
  is open asks `quotingOpen` instead: `onWindowExpired` (it closes quoting while negotiating too),
  `endIfNoDealerLeft` and `afterQuoteGone` (eager expiry while quoting is open, the tradeable count
  after), `reportStatus`'s ExpireTime, and the W-2 check in `onQuote`. `quotesVisibleToRequester`
  keeps its meaning (`SEALED` shows nothing while quoting is open). The four places that end a counter
  today by setting `QUOTES_PRESENTED` (`withdraw`, `withdrawByVenue`, `onDealerPass`,
  `onQuoteExpired`) call `endCounter`, which returns to `OPEN` while quoting is open.
- **Nothing but the countered quote left.** When every other quote is gone the countered one is still
  tradeable, so the RFQ stays `NEGOTIATING` until the dealer answers or the reply window passes.
  Rule Q-S-1's "expires if nothing but the countered quote remains" (requirements line 327) is not
  built: the dealer may still accept.
- **Quotes while negotiating.** While quoting is open the other dealers quote, revise and withdraw as
  in `OPEN`. Once it has closed only the countered dealer may quote, and only to answer the counter.
  Rule Q-S-1's "a dealer whose quote is not countered may update it during NEGOTIATING", which would
  reopen quoting to every dealer when one is countered, is not built. Withdrawals and passes are taken in every state, as today.
- **The other dealers' quotes** stay acceptable throughout (Rule NEG item 7): the requester may hit
  any other live quote, which ends the counter. The countered dealer is then a losing dealer and is
  told by the dealer-feedback level (TE-5 as built) like the others.
- **The selection timer** (TE-8) is suspended while negotiating and re-armed for its full duration
  when the RFQ returns to `QUOTES_PRESENTED` (Rule NEG item 4, "On re-entry"). The processor keeps a
  selection generation, raised on each arming and on entering `NEGOTIATING`; the timer command carries
  it (in its quote id), and a timer of an older generation is ignored. Since the selection timer
  cannot fire while negotiating, the rule's simultaneous-fire order has nothing to order.
- **The reply window** is armed when the counter is taken, its timer command carrying the countered
  quote's id. A timer for a quote whose counter has already ended is ignored, so a stale timer cannot
  end a later counter to another dealer.
- **The countered quote expiring** (its ValidUntilTime) ends the counter, as today; the RFQ returns or
  ends by the quotes left. A dealer's disconnect with `rfq-cancel-on-disconnect` withdraws its quote and
  so ends the counter. Without it the counter stays outstanding until it ends some other way.
- **Status.** A QuoteStatusRequest answer about the countered quote, to the requester or to the
  dealer, carries Text "Counter outstanding". To the dealer it also carries the counter's price in
  Price (44), which FIX 4.4's QuoteStatusReport has, so that a dealer that reconnects learns what it
  is asked to accept (the requirement's COUNTERED note), and since T-0312 the side the counter trades
  in Side (54). BidPx and OfferPx stay the quote's own.

### Where each part runs

- **The session layer** (`ArtioFixTranslator.translateQuoteResponse`) finds who is answering. A
  QuoteID naming a quote the session was shown on its own RFQ is a requester's response, as today. A
  QuoteID naming one of the session's own quotes as a dealer (`RfqIds.dealerQuote`) is a dealer's
  answer, taken from a session whose RFQ role may quote and sent to the engine under its dealer id. A
  session that is both requester and dealer (`rfq-role` BOTH, the default) could have a QuoteID of its
  own equal to a venue QuoteID it was shown (`Q` and digits). When both readings resolve and no
  QuoteReqID (131) settles it, the answer is refused (380=0, above), not guessed, since one reading
  trades or ends a different RFQ. A QuoteReqID settles it: the requester's own QuoteReqID is the
  requester's reading, the venue's RFQ id the dealer's. The decoder gains Price (44) and Side (54). The translator gains the negotiation
  setting (NEG-0), checks a counter's prices and Side and puts its price on the command
  (`bidPrice` for a sell, `askPrice` for a buy; T-0312: on a two-way request by the side named, which
  the command carries in `responseSide`), and
  registers the QuoteRespID of a counter, as of a hit (`RfqIds.registerResponse`, durable), and of a
  dealer's accept. A dealer's accept is a trade, so a dealer killed or suspended is refused as a hit
  is (Rule RK-2). `translateQuote` reads QuoteRespID (693) and passes nothing on: it is not checked.
- **The command** is the existing QUOTE_RESPONSE (4), no schema change. Its `side` carries the
  engine's code. Today's are 0 hit, 1 counter and 6 pass, and the new ones are 2, the dealer accepts,
  and 3, the dealer declines. A dealer's accept carries its Price in `bidPrice` and its QuoteRespID's
  reference in `requestRef`.
- **The engine** (`RfqEngine.onQuoteResponse`) routes codes 2 and 3 to the processor as the dealer's
  (`onCounterAccepted`, `onCounterDeclined`), which checks the dealer is the countered quote's.
  `RfqProcessor` keeps the counter: the quote, its price, its offer (T-0312: its side instead), the requester's response
  reference and `quotingOpen`, and clears them in `reset`. `onCounter` refuses by the table and
  enters `NEGOTIATING`. The counter's end (`endCounter`) returns the state and re-arms the selection
  timer. `onQuote` takes the countered dealer's quote as its answer, and `execute` takes the price
  (the counter's on an accept) and the requester's reference. A trade by counter is recorded in the
  best-execution record as any trade (RQ-9): the executed quote is the countered one, and the
  executed price the counter's. The record lists that quote at its own price, so the record shows the
  difference. No field is added.
- **Timers.** `NegotiationTimeoutMonitor` arms the reply window through `RfqTimerCommandPublisher`
  with the quote id, for the reply window's length (its own setting, else the RFQ's selection
  timeout, else none). `onNegotiationTimeout(quoteId)` ends the counter and leaves the RFQ open; it no
  longer expires the RFQ. The selection timer carries its generation.
- **The RFQ response poller** writes the counter's notice (Price, Side, OrderQty, BidPx and OfferPx on a
  two-way request, Text; since T-0312 BidPx and OfferPx only on a two-way counter journaled before it), a presented quote's QuoteRespID (from the event's `requestRef`) and a
  dealer fill's QuoteRespID (its accept's). A `DEALER_NOTICE` already has `price`, `offerPrice`,
  `side` and `quantity`, and a `QUOTE_PRESENTED`, a `QUOTE_STATUS` and a fill have `requestRef`. One
  event field is new: `counterPrice`, the counter's price on the dealer's status answer about its
  countered quote (Price, 44), since a status answer's `price` and `offerPrice` are the quote's own.
  It takes RfqEvent's schema to version 14 (offset 120, block 128), read by each entry's version as
  T-0313 did: entries of versions 10 to 13 read it as 0, and a reader of version 13 or before cannot
  read a version 14 entry (no rollback over them; the event feed upgrades with the venue).
- **Allocation (N-10).** The counter is a few fields of the pooled processor; the refusal texts are
  constants, except the one naming the size; nothing is allocated for a counter beyond the events every RFQ command
  publishes today (#369).

### Settings

| Setting | Values | Default | Effect |
|---------|--------|---------|--------|
| `market.rfq.allow-negotiation` | boolean | `false` | Whether a requester may counter (as T-0304) |
| `market.rfq.negotiation-timeout-seconds` | 0 or more | `0` | The dealer's reply window; 0 takes the selection timeout's. Start-up refused any other value until now; it is now taken |

- `allow-negotiation` with `execution-mode` AUTO_BEST is still refused at start-up (Rule NEG-0).
- The warning "selection timeout shorter than the negotiation timeout" is retired: the selection
  timer is suspended while negotiating, so the hazard it named cannot arise. In its place, with
  `allow-negotiation` on, `negotiation-timeout-seconds` and `selection-timeout-seconds` 0, start-up
  warns (and, when a list's own `list.selection-timeout-seconds` is not 0, says lines use it) that a counter the dealer never answers
  holds the RFQ until the requester acts.
- Both are venue-wide, not group-able. The settings metadata
  (`additional-spring-configuration-metadata.json`, which #357's acceptance list calls
  `META-INF/market-settings.json`; both keys already have entries there, to be updated) and the
  catalog list both with their defaults.

### Lists

Each line of a list is its own RFQ with its own quotes (T-0355), so a requester counters a quote on
a line, and the dealer answers it, as on a single request. The counter names the quote by its QuoteID
(a line's id names no quote, so a counter by it is refused as today). Only that line negotiates; the
others are unaffected.

### What else changes

- api-contracts "RFQ over FIX 4.4": "8. Counter" as built (above); the dealer's QuoteResponse in the
  message tables; the Quote's QuoteRespID and QuoteType 3; the presented quote's QuoteRespID; the status
  answer's Text and Price; §6 Fills (the requester's ClOrdID and QuoteRespID the counter's on a counter
  trade, the dealer's QuoteRespID its accept's); the line on dealer notices (a counter's notice now
  carries Price, Side and OrderQty, BidPx and OfferPx only on a two-way request); the refusal rows
  (the "Negotiation not enabled" and ended-RFQ rows, the new ones); the settings rows.
- Feature 011 requirements, as built:
  - Rule NEG-0 and NEG: the dealer's answers, the counter's messages, the reply window, its fallback,
    and that it reverts; item 6's window-timer backstop; a withdrawal allowed while countered.
  - The COUNTERED status note (line 49).
  - Q-S-1's notes (lines 317 and 327).
  - TE-10 under `LIVE`, and W-3's note (a counter does not close the window).
  - Rule TC items 1, 4 and 6, and DC-2 item 4: what the countered dealer is told is the table above,
    and a late answer gets QuoteStatusReport 5.
  - The acceptance rows 29a, 29b, 43 to 45, 51 to 56 (54a, 55a, 55b), with new rows for the dealer's
    answers.
  - The roadmap's RQ-18.
- This design: the key-decision rows on negotiation, the negotiation timer and selection timeout
  (lines 56 to 59); the settings sample (line 122); the error-handling rows on TE-10 and the second
  counter; the state table and the rules summary where they say negotiation is not wired.
- The settings catalog, the market-rfq and market-session module docs, the tech-design feature doc.
- RELEASES "Unreleased":
  - counters and the dealer's answers;
  - the negotiation timeout taken, and its fallback;
  - NEG-0's BusinessMessageReject replacing the QuoteStatusReport;
  - the counter notice's new fields;
  - QuoteType 3 refused outside a counter;
  - the retired warning.
- **The best-execution record** (RQ-9) is unchanged: it records the quotes and the trade. A counter
  that ends without a trade leaves no trace there; a counter's history is the event journal's (each
  notice is journaled). A field for it would be a record schema change, beyond this task.

### Tests

- **Unit:**
  - `RfqEngineCounterTest` (market-rfq): a counter passed on with its price, side and size for a
    buy, a sell and a two-way request (both prices); each refusal of the table; the dealer's accept
    trading at the counter's price (both fills, the losers told by the feedback level, the
    best-execution record's executed price), re-quote (the requester told and shown, QuoteRespID
    referenced, the quote countable no more), decline and the reply window (the quote stands, the
    selection timer re-armed for its full duration, a stale selection or reply timer ignored); a
    withdrawal, a pass and an expiry of the countered quote; a hit on another quote while negotiating
    (the countered dealer told as a loser); a counter while quoting is open under `LIVE` and the
    window closing during it; the risk check refusing an accept; a line of a list countered.
  - `ArtioFixTranslator`: a counter by Price and by BidPx/OfferPx, Side and Price checks, NEG-0's
    BusinessMessageReject, a dealer's accept and decline routed by its own QuoteID, a dealer
    QuoteRespType refused, a requester-only session's answer refused, a QuoteID both readings resolve
    refused and settled by QuoteReqID, a dealer's QuoteReqID checked.
  - The engine: the reply window falling back to the selection timeout; an accept past the quote's
    ValidUntilTime; the risk refusals' texts (the requester's reason never told the dealer) and RK-5/6;
    QuoteRespID on the counter's reports to the requester; the dealer's status answer's Price.
  - `ArtioRfqResponsePoller`: the counter's notice fields, a presented re-quote's QuoteRespID, a dealer
    fill's QuoteRespID.
  - The validator: a reply window taken; the existing T-0304 refusal test changed.
- **System:** `RfqCounterSystemTest` (Topology A, its own profile `topology-a-rfq-counter`:
  `allow-negotiation` on, a short reply window, one requester and three dealer firms; ForkGroup3Suite),
  each message checked against the standard FIX 4.4 dictionary (`StandardFix44`): a counter accepted
  (the fills at the counter's price, the other dealers told done away), one re-quoted and the
  re-quote accepted, one declined and another quote then accepted, one left to the reply window, a
  second counter to the same dealer refused, a counter on a quote no longer live refused, a two-way
  counter with both prices, a line of a list countered. Negotiation off (the default) refusing a
  counter by BusinessMessageReject is checked in the existing RFQ system tests' profile.

## Partial sizes (T-0358)

As built (T-0358, from the simulator's T-0126).

On dealer-to-client platforms a dealer may show less than the size asked, and the requester may
trade that part and ask again for the rest. In FIX 4.4 the Quote's BidSize (134) or OfferSize (135)
is below the request's OrderQty (38), and the acceptance's OrderQty is at most the size quoted.
Part of this is built (T-0304, Rule TE-4): under `quantity-matching` `DEALER_QUANTITY` or `MINIMUM`
a quote for less than asked is taken and trades at its size; under `EXACT`, the default, it is
refused. What is missing:

- **No minimum.** A quote of any size above 0 is taken.
- **The acceptance's OrderQty is not read.** A hit (QuoteResponse 694=1) trades the size the quote
  trades, whatever OrderQty it carries; api-contracts says it "must equal the requested quantity
  under `EXACT`", which nothing checks.
- **One size per quote.** The engine keeps one size, OrderQty else the larger of BidSize and
  OfferSize (T-0312), executes and ranks by it, and shows it to the requester at both sides. A
  two-way quote of BidSize 10 and OfferSize 5 is shown as 10 a side and, lifted, trades 10 at the
  offer, twice what the dealer offered.
- **A counter's OrderQty** must be the size the quote trades (T-0357; api-contracts: "partial
  sizes are #358").

### Terms

- **A side's size** is the size the dealer quoted on that side: BidSize for its bid, OfferSize for
  its offer, else OrderQty, else none stated. A size is **stated** when it is above 0. A side with
  none stated is for the requested size (T-0312, unchanged), and is always taken: the floor below
  applies to stated sizes only.
- **The sides the requester may take** are the request's side on a one-way request (its offer for a
  buy, its bid for a sell), both on a two-way request. Only these sides' sizes are checked; a size
  on the other side of a one-way request is ignored, as its price is.
- **The tradeable size**, *T*, of a quote on a side, follows the quantity policy as now, per side:
  under `EXACT` the requested size, under `DEALER_QUANTITY` the side's size, under `MINIMUM` the
  smaller of the two.
- **The minimum**, *M*, is the instrument's `min-quote-size` (below), resolved when the RFQ opens
  and kept for its life; 0 (the default) is no minimum.
- **The quote's floor**, *F*: with the size shown, the smaller of *M* and the requested size, so a
  quote for the whole size asked is always taken; with the size hidden (`show-size-to-dealers`
  false), *M* alone, so the floor tells a dealer nothing of the size (below).
- **The acceptance's floor**: the smaller of *M* and *T*, so the whole of a quote can always be
  taken.

### On the wire

**The Quote** (dealer → venue, 35=S). Each side the requester may take is checked on its own size:

| Policy | Each side's size | Refusal (QuoteStatusReport 297=5) |
|--------|------------------|-----------------------------------|
| `EXACT` | the requested size (as now; per side, where it was OrderQty else the larger size) | `Quoted quantity must match requested quantity` (as now) |
| `DEALER_QUANTITY`, `MINIMUM` | above 0, and, when stated, at least the floor *F* | `Quoted quantity must be above 0` (as now, for a size of 0 or less sent), else `Quoted BidSize n is below the minimum, f` (or `OfferSize`; `OrderQty` where the side's size is the quote's OrderQty) |

- Under `EXACT` with the size hidden, a stated size is refused as now (T-0312), before this check.
- A size sent that is 0 or less, in OrderQty or on a side the requester may take, is refused before
  the floor, `Quoted quantity must be above 0`, under every policy (the session layer passes a 0 sent
  as -1, apart from a size not sent; until T-0358 a 0 sent was taken as none). A size on a side the
  requester cannot take is not checked.
- **OrderQty and a side's own size that disagree** (OrderQty 10, OfferSize 5): the side's own size
  is that side's, so the offer is for 5; it was taken for 10.
- A quote under the minimum is refused whole, a two-way quote with either side under it too.
- Every quote is checked, indicative or firm, a re-quote answering a counter too.
- **The size oracle.** With the size hidden, the floor is the minimum alone, and the refusal names
  it, which is the instrument's setting, the same on every RFQ, and the dealer's own stated size.
  Were the floor the smaller of the minimum and the requested size, a dealer could find a hidden
  size below the minimum by trying sizes until one was taken. Nor is a quote stating no size checked
  against the floor: it is for the requested size, so its refusal would name that size, or tell by
  being taken whether the request is below the minimum. So, with the size hidden, a quote either
  states a size of at least the minimum or states none and is for the whole of the hidden size, as
  T-0312 has it (AC-RFQ-166). A request below the minimum can then be quoted whole without a size,
  or at the minimum or more with one (under `MINIMUM` that trades the requested size, under
  `DEALER_QUANTITY` its own).

**The quote shown to the requester** (Quote 35=S) and **every status answer** carry each side's
size as the dealer stated it: BidSize the bid's (BidSize, else OrderQty), OfferSize the offer's
(OfferSize, else OrderQty), none where neither was stated (T-0312's rule, per side; they wrote one
size at both sides). So the requester sees what it can take on each side.

**The acceptance** (requester → venue: QuoteResponse 35=AJ, 694=1), api-contracts "5. Acceptance":

| Tag | Field | Req | Use |
|-----|-------|-----|-----|
| 38 | OrderQty | N | The size to trade, at least the smaller of the instrument's minimum and the quote's tradeable size on the side taken, and at most that size. Absent: the tradeable size, as now |

- Refusals, by the engine, as a refused acceptance is (ExecutionReport 150=8, 39=8, OrdType `D`,
  OrdRejReason 0, ClOrdID the QuoteRespID; api-contracts already lists "the quantity or side does not
  fit" there):
  - above the tradeable size: `OrderQty (38) is above the quote's size, t`;
  - below the acceptance's floor: `OrderQty (38) is below the minimum, f`.
- Nothing trades; the quote stays live and the requester may accept again.
- **OrderQty of 0 or less** on a hit or a counter is refused by the session layer, not taken as
  absent (a new refusal; the order path has none to follow, an order's OrderQty being required):
  BusinessMessageReject 380=0 (Other), BusinessRejectRefID the QuoteRespID, Text `OrderQty (38) must
  be above 0`, as a hit's or counter's Side problems are (T-0312); the QuoteRespID is not used up. A
  size that is not whole is refused as now (T-0288).
- Every quantity policy, `EXACT` included (the user, 2026-11-11): under `EXACT` the dealers quote the
  whole size, and the requester may take less of it.

**The trade** is the size accepted, and every report of it carries that size: both fills' OrderQty,
LastQty and CumQty (LeavesQty 0, OrdStatus 2: the acceptance is filled), the trade print and the
last price's volume, drop copy, positions and daily volume, the trades in flight (Rule RK), audit,
settlement, the event feed and the best-execution record's traded quantity. Both sides' risk
check (Rule RK) is on the size accepted. The RFQ ends with the trade, as now: nothing of the quote
stays live, and a requester that wanted more sends a new request ("One trade per RFQ").

**The counter** (694=2). Its OrderQty is optional and, when sent, bounded as an acceptance's is
(refused by QuoteStatusReport 5 with the counter's QuoteRespID, as the engine's counter refusals
are, with the two texts above; it was "OrderQty (38) must be the size the quote trades, n"). Absent,
the counter is for the tradeable size, as now. The dealer's accept trades the counter's size.

- **The counter passed on** (QuoteResponse 694=2 to the dealer) carries OrderQty the counter's size,
  as now. With the size hidden it is left out (T-0312) when the counter is for the tradeable size,
  and carried when it is for less: the dealer must know the size it is asked to trade, and the
  requester chose it. It tells the dealer only that the request is at least that size, which a fill
  would tell it anyway.
- The dealer's accept (694=1 on its own QuoteID) trades the counter's size; its own OrderQty is not
  read, as now.
- The dealer's QuoteStatusRequest answer about its countered quote restates the counter's price and
  side (T-0357, T-0312), not its size: the counter passed on carried it. Adding it would need the
  status event's quantity read under a schema-version gate, for little.
- A re-quote answering a counter is a quote like any other (above); it replaces the countered quote
  and is not bound by the counter's size.

**AUTO_BEST** trades the best quote's tradeable size, as now; the minimum applies to its quotes.

**Feature 004 Rule RF-5** (Quote Size Validation, not built) specified an RFQ minimum of its own,
`market.instruments[*].rfq.min-qty`, falling back to the order book's `min-qty`, with
`OrdRejReason=3 "Quote quantity below minimum"`. `min-quote-size` supersedes that row (the user,
2026-11-11): one minimum, resolved instrument → group → venue, no fallback to the order book's.
RF-5's minimum row, its `rfq.min-qty` setting and AC-PT-93, 93a, 93b and 94 (a two-sided quote's
side below the minimum: T-0358 checks each side) are retired unbuilt; its
maximum (`rfq.max-qty`) and lot size (`rfq.lot-size`) stay as specified there, not built, and are
not this task's. Until they are, the RFQ path checks no lot size, MinQty or MaxQty on a request, a
quote or an acceptance (it never has), and a partial size inherits that.

**Not changed.** A quote's MinBidSize (647) and MinOfferSize (648), a dealer's own minimum, are not
read. Several quotes filling one request is RQ-28. **Acceptance by NewOrderSingle** (35=D, RQ-15,
#315) is not built; when it is, its OrderQty takes the same bounds as a QuoteResponse's.

### Resolution

- The minimum is a group-able field (Feature 033), `RFQ_MIN_QUOTE_SIZE`, a long, resolved from the
  instrument, then its group, then the venue (`market.rfq.min-quote-size`, default 0), when each RFQ
  opens, through the dealer policy (`DealerPolicy.minQuoteSize(instrumentId)`), as size disclosure
  is (T-0312). The RFQ keeps it for its life; a change applies to the next RFQ.
- **A list**: each line keeps its own instrument's minimum.
- An RFQ open at a restart is ended (ADR 048), so nothing has to survive one. The quote's sizes
  come from its Quote command, which the command log already keeps (BidSize, OfferSize and OrderQty
  are fields of RfqCommand), and a hit's OrderQty is the command's quantity, journaled as now: no
  schema change.

### Where each part runs

- **The session layer** (`ArtioQuoteResponseTranslator`) refuses a hit's or counter's OrderQty of 0 or
  less, with the other refusals before the QuoteRespID is claimed, and passes OrderQty on as the
  command's quantity, as now (0 when absent). The Quote's translation passes BidSize and OfferSize as
  now, and OrderQty alone as the command's quantity (0 when absent): it passed OrderQty else the larger
  of BidSize and OfferSize, which the engine could not tell from a stated OrderQty, so a side with no
  size of its own would take the other side's. An RFQ open at a restart ends, so no older Quote
  command is applied to a quote again; a standby replaying an older command across an upgrade reads
  that larger size as OrderQty, which differs only where one side had no size of its own.
- **The engine** decides. `QuoteEntry` keeps each side's size (stated: the side's own, else OrderQty,
  else 0) and the size each side is taken for (stated, else the requested size); its `quantity()`
  stays, the larger of the two, for what does not rank by side (`quantity(side)`, below, does). The per-side tradeable size and the floors move into a class of their own,
  `QuoteSizes` (RfqProcessor is at Checkstyle's 2,000-line limit): `tradeable(quote, side)`,
  `quoteRefusal(...)`, `acceptanceRefusal(...)`. `onQuote` checks each side the requester may take;
  `onHitLift` and `onCounter` take the command's quantity and check it; `execute` takes the size to
  trade as a parameter (it worked it out from the quote), and the risk check, the fills, the trade
  print, the trades in flight and `BestExecutionLog.executed` take it from there. The counter keeps
  its size while it is outstanding (`counterQuantity`), for the dealer's accept.
- **Ranking by size is per side** (Rule TE-4: "size ranking uses the effective execution quantity").
  `Quote` (market-api) gains `quantity(side)`, the size on the side ranked (a buy's offer, a sell's
  bid; a two-way request not traded is ranked by its bids, T-0312, so the bid's), by default
  `quantity()`; `QuoteEntry` and the best-execution record's quotes give each side's. The strategies
  (`BestPriceAndSizeStrategy`, `WeightedStrategy`) already take the side and rank on
  `quantity(side)`, capped as now under `MINIMUM`; so AUTO_BEST and the record's strategy rank of a two-way RFQ (on the side traded) rank on the side's size.
- **The best-execution record's quotes** carry each side's size as the quote stands for it (stated,
  else the requested size), where they carried one size at both sides.
- **A quote remembered after its dealer disconnected** (T-0363, `RfqEngine.onSessionDown`, the
  `Ended` record and the journaled `ENDED_RECORD`) keeps both stated sizes, in the event's existing
  BidSize and OfferSize fields (written 0 until now), so a QuoteStatusRequest answer about it after
  the dealer logs on again gives each side's, as a live answer does. Restart recovery reads them;
  an entry with both 0 (before T-0358) is read as now, its one size at both sides.
- **The publisher** takes a bid size and an offer size for a presented quote and a status answer,
  where it took one size it wrote at both; the event's BidSize and OfferSize fields exist.
- **Allocation (N-10).** Two longs per quote entry, two per RFQ (the minimum and the counter's
  size) and two per remembered quote, set in place; nothing allocated.

### Settings

| Setting | Values | Default | Effect |
|---------|--------|---------|--------|
| `market.rfq.min-quote-size` | 0 or more, a whole number | `0` | The smallest size a quote may be for (none at 0), and an acceptance for, below the size asked |
| `market.instrument-groups.groups[*].rfq-min-quote-size` | the same | the venue's | The group's |
| `market.instruments[*].rfq.min-quote-size` | the same | the group's, else the venue's | The instrument's |

- **Runtime changes**, as for size disclosure: per instrument through the instrument service (admin
  `POST` and `PATCH /admin/instruments`, `rfqMinQuoteSize`, a whole number 0 or more, `null` on a
  PATCH clears it, any other value 400; kept in `instrument_json`), per group through
  `InstrumentGroupService` create and update (its broadcast form, and a new column of the
  `market_instrument_groups` projection, `rfq_min_quote_size`, migration V20).
- **Start-up** refuses a negative value at any tier (`RfqSettingsValidator`, naming the key), and the
  group and instrument services refuse one on every create and update, as they do the dealer bounds. No
  warning: the minimum means something under every policy (it bounds the acceptance under `EXACT`).
- The settings metadata (`additional-spring-configuration-metadata.json`) and the fields and scope
  files list the three keys with their defaults; `META-INF/market-settings.json`, which #358 names,
  is generated from them by `SettingsCatalogGenerator`.

### What else changes

- api-contracts "RFQ over FIX 4.4": the Quote's BidSize and OfferSize (per side, the minimum), the
  presented quote and the status answers (each side's size), "5. Acceptance" (OrderQty as above),
  "6. Fills" and "One trade per RFQ" (the size accepted), "8. Counter" (OrderQty, the counter passed
  on), the refusals table (the Quote's, the acceptance's and the counter's texts, OrderQty 0), the
  settings row.
- Feature 011 requirements: Rule TE-4 (per side, the minimum, the acceptance's size), NEG's counter
  size, new acceptance rows from AC-RFQ-170, the settings table; this design's counter section.
- Feature 004: Rule RF-5's minimum row retired (above), its requirements and tech-design settings
  tables (`rfq.min-qty`), AC-PT-93, 93a, 93b and 94 and their rows in
  `docs/tech-design/features/004-pre-trade-checks-tests.md` marked retired by T-0358.
- Feature 033's group-able field table, Feature 039, `architecture.md` and `deployment-view.md`
  where they list RFQ settings; the settings catalog, the admin UI's instrument definitions, the
  market-rfq, market-session and market-app module docs, the tech-design feature doc.
- `JdbcConfigSourceSystemTest` pins the latest migration, 19, which becomes 20.
- RELEASES "Unreleased": the minimum and its settings; the acceptance's OrderQty read and bounded
  (until now ignored: a client that sent one above the quote's size traded the whole quote, and is
  now refused); OrderQty 0 refused; a counter for part of the size; each side's size checked,
  shown, ranked and traded on its own (a two-way quote's smaller side traded at the larger size, and
  was shown at it; a side's own size now wins over a disagreeing OrderQty); a remembered quote's
  sizes per side.

### Tests

- **Unit, the engine** (`market-rfq`), `RfqEnginePartialSizeTest`: under `DEALER_QUANTITY` and
  `MINIMUM` a quote below the size asked and at least the minimum taken and shown, one below the
  minimum refused (the text naming the side), one for the whole size asked below the minimum taken
  with the size shown, refused with it hidden when stated; with the size hidden and a request below
  the minimum, a quote stating no size taken and trading the requested size; a size of 0 or less
  sent refused before the floor; a side's own size winning over OrderQty; under `EXACT` each side
  checked on its own; ranking by the side's size under `BEST_PRICE_AND_SIZE` (a two-way record's
  strategy rank on the side traded); a remembered quote's status answer with each side's size; a two-way quote with one
  side under the minimum refused; a hit for less trades that size (both fills, the trade print, the
  trades in flight, the best-execution record's traded quantity), for more refused and the quote
  still live, below the minimum refused, without OrderQty the tradeable size; under `EXACT` a hit for
  less; a two-way quote of unequal sides traded at each side's size and shown so; a counter for part
  traded at its size by the dealer's accept, passed on with OrderQty under hidden size, refused above
  the size; a list's lines with different minimums; an RFQ keeps the minimum it opened under;
  AUTO_BEST with a minimum. Changed: `RfqEngineCounterTest`'s OrderQty refusal text.
- **Unit, the session layer:** `ArtioFixTranslatorRfqTest` (OrderQty on a hit and a counter carried;
  0 or less refused by BusinessMessageReject on a hit and on a counter, its QuoteRespID not used
  up); a Quote's command carrying OrderQty alone and each side's size. The poller writes the event's
  BidSize, OfferSize and a counter's OrderQty as before (T-0312's tests); the engine's tests check the
  events carry each side's size and the counter's.
- **Unit, the ranking:** `BestPriceAndSizeStrategyTest.sizeRanksOnTheSideRanked`.
- **Unit, the settings:** the field's records and constructors (`market-api`), its resolution
  (`market-refdata`), the admin `POST` and `PATCH` (`market-admin`), and in `market-app` the binding,
  the policy, the validator's refusal, the group projection (V20, `InstrumentGroupJdbcDualWriterTest`,
  `JdbcSchemaContract`) and the broadcast form.
- **System:** `RfqPartialSizeSystemTest` (Topology A, profile `topology-a-rfq-partial-size`:
  `quantity-matching: DEALER_QUANTITY`, a venue minimum, an instrument and a group with their own;
  ForkGroup3Suite), every message encoded and checked against the standard FIX 4.4 dictionary
  (`StandardFix44`): a quote for less than asked taken and shown, one below the minimum refused; a
  hit for less trading that size, with the fills' OrderQty, LastQty and CumQty and the trade print
  on market data at the size traded; a hit for more refused and the quote still accepted after; a
  two-way quote of unequal sides; a counter for part of the size; the minimum by instrument, group
  and venue through the production resolver; a runtime change of an instrument's minimum.

## Timers set by the requester and the dealer (T-0361)

On dealer-to-client venues the requester sets how long dealers have to answer, shorter for a liquid
security and longer for a list, and a dealer may limit how long its quote is good. FIX 4.4 carries
them as ExpireTime (126), in the QuoteRequest's NoRelatedSym group, and ValidUntilTime (62) on the
Quote. T-0303 built most of it (Rules W-1 and Q-S-6 "As implemented"). This section adds what was
missing: a **minimum** for the requester's window, and a dealer's quote that may **outlive quoting's
close**. Both were the user's decisions (2026-11-11, on #361).

### Already built (T-0303), unchanged

- A request's ExpireTime sets when quoting closes, for every window type, capped at
  `market.rfq.quote-window.max-timer-seconds` (default 120) from the request; the acknowledgement
  (QuoteStatusReport 297=0) and the invitations carry the close as ExpireTime. One already past is
  refused 658=4 (Too Late to Enter), one that is not a UTCTimestamp 658=99. A list's line has its own
  ExpireTime (Rule LS-4); a line without one closes `market.rfq.list.quote-window-seconds` after the
  request where that is set.
- A request without ExpireTime keeps the instrument's window (`quote-window.timer-seconds`, or the
  window type's own rule).
- A quote's ValidUntilTime already past, or not a UTCTimestamp, is refused (QuoteStatusReport 297=5).
  When it passes, the quote ends: the dealer is told QuoteStatusReport 297=7 (Expired), and so is the
  requester when it was shown the quote. An acceptance at or after it is refused even before the timer
  fires. Once quoting has closed, the RFQ ends ("All quotes expired", 297=7) when no tradeable quote is
  left. Expiry timers are not cancelled when quoting closes.
- Times are compared with the venue's clock.

### The window's minimum

`market.rfq.quote-window.min-timer-seconds` (default 0, none) is the shortest window an ExpireTime
may give dealers. An ExpireTime closer to the request than that is **raised to it**, as one beyond the
maximum is lowered to the maximum; it is not refused. The acknowledgement's ExpireTime, the
invitations' and the status answers' all carry the close the venue set, so the requester and the
dealers both learn it. A request without ExpireTime is not affected: the venue's own window is the
venue's choice.

- **Where.** `QuoteWindowManager.openWindow`, beside the maximum: with a requested expiry (above 0)
  the expiry becomes `max(requested, now + min)` before the window strategy sees it; the maximum then
  caps the strategy's deadline as now. `now` is the engine's clock, as the maximum's is (the RFQ
  engine is not replayed, ADR 048; reading the logged time instead is #310's). A list's own window is
  set from the command's logged time, a few milliseconds earlier, so a `list.quote-window-seconds`
  equal to the minimum may be raised by those milliseconds.
- **Every window type**, as the ExpireTime itself (PerInstrumentWindowStrategy: an ExpireTime sets
  the close whatever the type). The minimum bounds the time the ExpireTime sets, not quoting itself:
  a FIRST_RESPONSE or MIN_DEALER window still closes early on its quotes, a requester under
  REQUESTER_CLOSE still closes by acting, and the requester's pass, every dealer's pass and the
  instrument leaving continuous trading still end the RFQ.
- **An ExpireTime already past** is still refused 658=4, before the minimum: the venue does not stretch
  a request the client sent too late.
- **A list's line** with ExpireTime is raised alike, in the same place (each line opens its own window).
  A line without one closes at `list.quote-window-seconds`, an ExpireTime the venue supplies (LS-4),
  which passes through the same floor; start-up therefore refuses a `list.quote-window-seconds` below
  `min-timer-seconds`, so the setting does what it says.
- **Start-up** refuses a negative minimum and one above the maximum in effect (`max-timer-seconds`, or
  120 when 0 or less), naming both keys (`RfqSettingsValidator`). A venue setting only, like the
  maximum, read at start-up; no runtime change.

### A quote's life past quoting's close

Rule Q-S-6 refused a ValidUntilTime after the RFQ's close while quoting was open. Under `SEALED`
presentation that made a quote with a ValidUntilTime unacceptable: it is shown at the close, and an
acceptance at or after its ValidUntilTime is refused. Under `LIVE`, no quote could stay good into the
selection period. The **quote-life** setting now chooses:

| `market.rfq.quote-life` | A ValidUntilTime after quoting's close |
|-------------------------|-----------------------------------------|
| `PAST_CLOSE` (the default) | Taken. The quote ends at its ValidUntilTime, or with the RFQ if that comes first. |
| `END_AT_CLOSE` | Refused, QuoteStatusReport 297=5 "ValidUntilTime (62) is after the RFQ's ExpireTime", as before T-0361. |

- **What `PAST_CLOSE` changes.** Only the refusal goes. The quote is taken and shown as any other,
  carrying its ValidUntilTime; it may be accepted until then, under LIVE while quoting is open and
  under either presentation after the close (QUOTES_PRESENTED, or during a counter on another quote).
  When it passes, the expiry above runs unchanged: 297=7 to the dealer, and to the requester when it
  was shown the quote; the RFQ ends when no tradeable quote is left once quoting has closed. If the
  RFQ ends first (a trade, the selection timeout, the requester's pass), the quote ends with it, told
  as today; its timer then finds no RFQ and is stale.
- **No upper bound** on a ValidUntilTime: a quote never outlives its RFQ, which the selection timeout,
  the requester, or the instrument leaving continuous trading ends. With `selection-timeout-seconds`
  0, an RFQ whose quotes outlive the close waits for the requester, as one whose quotes have no
  ValidUntilTime already does (TE-8).
- **AUTO_BEST** executes when quoting closes, so a life past it changes nothing there except that the
  quote is not refused.
- **A tie** (ValidUntilTime equal to the close) is unchanged under both: the close runs first and the
  quote is shown, then it expires (Q-S-6's tie rule).
- **Re-quotes** answering a counter are checked as any quote: under `END_AT_CLOSE` one sent while
  quoting is open (a counter under LIVE, T-0357) is bounded by the close, one sent after it is not
  (the check is "while quoting is open", as now). A revision while quoting is open is checked as a new
  quote.
- **Expiry timers are bounded** (the stand-in's review). They are never cancelled: a timer queued for
  an RFQ that has ended fires and finds no RFQ. Before T-0361 every ValidUntilTime was at most the
  close, itself at most `max-timer-seconds` away, so the queue drained within it. With no upper bound,
  a dealer quoting ValidUntilTime at the end of the day would leave a timer queued per quote for hours.
  So a quote's expiry timer is armed at its ValidUntilTime or `max-timer-seconds` from now, whichever
  comes first, and when it fires before the ValidUntilTime the engine arms it again instead of
  expiring the quote. A live quote has at most one timer queued; an ended RFQ's drain within
  `max-timer-seconds`. Under `END_AT_CLOSE` nothing changes: the ValidUntilTime is always within it.
- **The tie, made sure** (the stand-in's review). The timer queue is a heap ordered by deadline,
  which keeps no order between equal deadlines, so a quote's expiry at the close could fire before
  the close and expire a quote the tie rule keeps. Timers at the same deadline now fire by type: the
  window close (1) before a quote expiry (2), before the selection timeout (3) and a counter's reply
  window (4). Rule Q-S-6's "Implementation invariant" (the close cancels quote timers) was never
  built; requirements say so.
- **The requester under `SEALED`** is not told of a quote that expired before the close: it was never
  shown it. That stands under both modes, and is what "both sides are told" means here: each side that
  knew of the quote.

### Resolution

- The quote life is a group-able field (Feature 033), `RFQ_QUOTE_LIFE`, an enum `RfqQuoteLife`
  (`market-api`), resolved from the instrument, then its group, then the venue, when each RFQ opens,
  through the dealer policy (`DealerPolicy.quoteLife(instrumentId)`, default `PAST_CLOSE`), as the
  dealer-feedback level is (T-0314). The RFQ keeps it for its life: a change applies to the next RFQ.
- **A list**: each line is its own RFQ and keeps its own instrument's life.
- An RFQ open at a restart is ended (ADR 048); nothing to survive one.

### Where each part runs

- **The engine.** `RfqProcessor.prepare` keeps the life from the policy. `RfqEngine.onQuote`'s Q-S-6
  check (`validUntil > windowCloseTimeEpochMs` while quoting is open) applies only when the RFQ's life
  is `END_AT_CLOSE`. `QuoteWindowManager` gains the minimum, set through
  `RfqEngine.setMinWindowSeconds` from `RfqConfiguration`, as the engine's other settings are.
- **The timers.** `RfqEngine` arms a quote's expiry at the horizon and, when the timer fires, expires
  the quote only once its ValidUntilTime has passed (`RfqProcessor.liveQuoteValidUntil`), else arms
  it again; `RfqTimerCommandPublisher`'s timer entries order equal deadlines by type.
- **The session layer** is unchanged: it reads both fields and passes them on as now.
- **Allocation (N-10).** One enum reference per RFQ, set in place; one comparison per window. A
  re-armed expiry timer is one timer entry, as every timer is: about one per long-lived quote every
  `max-timer-seconds`, on the timer path, not the order path.
- **No schema change.** Neither the command nor the event carries anything new.

### Settings

| Setting | Values | Default | Effect |
|---------|--------|---------|--------|
| `market.rfq.quote-window.min-timer-seconds` | 0 or more | `0` | The shortest window an ExpireTime (126) may give; a closer one is raised to it (none at 0). Not above `max-timer-seconds`. |
| `market.rfq.quote-life` | `PAST_CLOSE`, `END_AT_CLOSE` | `PAST_CLOSE` | Whether a quote's ValidUntilTime (62) may fall after quoting's close |
| `market.instrument-groups.groups[*].rfq-quote-life` | the same | the venue's | The group's |
| `market.instruments[*].rfq.quote-life` | the same | the group's, else the venue's | The instrument's |

- **Runtime changes** of the quote life, as for the dealer-feedback level: per instrument through the
  instrument service (admin `POST` and `PATCH /admin/instruments`, `rfqQuoteLife`, `PAST_CLOSE` or
  `END_AT_CLOSE`, `null` on a PATCH clears it, any other value 400; kept in `instrument_json`), per
  group through `InstrumentGroupService` create and update (its broadcast form, and a new column of the
  `market_instrument_groups` projection, `rfq_quote_life`, migration V21).
- **Start-up** refuses an unknown quote life at any tier (binding), and the minimum as above.
- The settings metadata (`additional-spring-configuration-metadata.json`) and the fields and scope
  files list the keys with their defaults; `META-INF/market-settings.json` is generated from them by
  `SettingsCatalogGenerator`.

### What else changes

- **Behaviour for a venue that sets nothing:** a ValidUntilTime after quoting's close, refused until
  now, is taken (RELEASES "Unreleased", with `END_AT_CLOSE` to keep the old refusal). The minimum is 0,
  so windows are unchanged.
- api-contracts "RFQ over FIX 4.4": the QuoteRequest's ExpireTime row (the minimum and the maximum,
  raised or lowered, the acknowledgement giving the close), the list line's ExpireTime row, the
  Quote's ValidUntilTime row (no longer "no later than the RFQ's ExpireTime" under `PAST_CLOSE`), the
  presented quote's ValidUntilTime row (its own, where it has one: the venue never wrote the RFQ's
  close there, so "or the RFQ's" is corrected), the "stops being live" bullet (both sides that knew of
  it, also after the close), the refusals table's Quote row, the settings.
- Feature 011 requirements: Rule W-1 (the minimum), Q-S-6 (the quote life; the "As implemented" note),
  LS-4 (the list window and the minimum), AC-RFQ-27 (refused only under `END_AT_CLOSE`), new
  acceptance rows from AC-RFQ-176, the settings table. Q-S-6's main rule, its tie paragraph and its
  "Implementation invariant" (never built: the close cancels no timer; ties now fire the close
  first), and the `QUOTE_EXPIRED` row of the dealer-state table.
- This design's earlier text that the quote life makes false: the Summary's "capped at window
  close", the derivation note that a ValidUntilTime is "accepted only if <= window close" because one
  outliving the window "would leave the engine in an inconsistent state" (retired: the engine
  handles a quote expiring after the close, T-0303's `onQuoteExpired`), the note that
  `PerQuoteExpiryMonitor` fires "before the window closes", and the edge case "ValidUntilTime > window
  close time → rejection". `domain-model.md` and `components/rfq/overview.md`, whose `QUOTE_EXPIRED`
  is "ValidUntilTime passed before the window closed".
- Feature 033's group-able field table, Feature 039, `architecture.md` and `deployment-view.md` where
  they list RFQ settings; the settings catalog, the admin UI's instrument definitions, the market-rfq
  and market-app module docs, the tech-design feature doc.
- `JdbcConfigSourceSystemTest` pins the latest migration, 20, which becomes 21.

### Tests

- **Unit, the engine** (`market-rfq`), `RfqEngineClientTimersTest`: an ExpireTime closer than the
  minimum raised to it (the acknowledgement's and the invitation's ExpireTime the raised close), one
  between minimum and maximum kept, one beyond the maximum capped, one already past refused 658=4 even
  with a minimum; no ExpireTime unaffected by the minimum; a list line raised alike, one without
  ExpireTime at `list.quote-window-seconds`; under `PAST_CLOSE` a quote whose ValidUntilTime is after the
  close taken, shown, accepted after the close, and expiring after it with 297=7 to the dealer and the
  requester and the RFQ ending when none is left; under `SEALED` and `PAST_CLOSE` such a quote shown at
  the close and accepted; under `END_AT_CLOSE` refused as before; an RFQ keeps the life it opened under;
  a list's lines with different lives; a quote whose ValidUntilTime is beyond `max-timer-seconds`
  re-armed at the horizon and expired at its ValidUntilTime. `QuoteWindowManagerTest` for the floor
  and its order with the cap. `RfqTimerCommandPublisherTest`: equal deadlines fire window close first
  with an earlier entry queued (the heap case the review found); a quote timer never queued beyond the
  horizon.
- **Existing tests of the old refusal**, which assert it under the default: they move to
  `END_AT_CLOSE`, and each gains a `PAST_CLOSE` twin where it has none:
  `RfqLifecycleTest.aValidUntilTimeInThePastOrAfterTheRfqsExpireTimeIsRefused`,
  `RfqEngineCounterTest.whileQuotingIsOpenDuringACounterAQuoteValidPastTheRfqsExpireTimeIsRefused`,
  and the system test `RfqAcceptanceSystemTest.aValidUntilTimePastTheCloseIsRefused` (AC-RFQ-27's,
  on an `END_AT_CLOSE` instrument of its profile).
- **Unit, the settings:** the field's records and constructors (`market-api`), its resolution
  (`market-refdata`), the admin `POST` and `PATCH` (`market-admin`), and in `market-app` the binding,
  the policy, the validator (a negative minimum, one above the maximum, a list window below it), the
  group projection (V21, `InstrumentGroupJdbcDualWriterTest`, `JdbcSchemaContract`) and the broadcast
  form.
- **System:** `RfqClientTimersSystemTest` (Topology A, profile `topology-a-rfq-client-timers`, a
  minimum of 2 s and a maximum of 4 s, an instrument with `END_AT_CLOSE`; ForkGroup3Suite), every
  message encoded and checked against the standard FIX 4.4 dictionary (`StandardFix44`): a request's
  ExpireTime within the bounds closing quoting at it, one below the minimum raised (the
  acknowledgement's ExpireTime, bounded by the venue's clock read just before the request and at the
  acknowledgement), one above the maximum capped; a dealer's ValidUntilTime after the close
  taken, the quote accepted after the close; one expiring after the close, both sides told 297=7 and
  the RFQ ended; on the `END_AT_CLOSE` instrument the same quote refused 297=5; a runtime change of an
  instrument's quote life. It waits on messages, never sleeps.

## RFQ trades downstream (T-0307, RQ-7, ADR 049)

An RFQ trade reaches audit, settlement, drop copy, the trade print and last price, the event feed
and daily volume. Decided with the user on 2026-11-03 (#307): audit trade records are built for
every trade, order-book fills included (none was written before); drop copy marks the mechanism in
TrdSubType; RFQ trades join the event feed's `trades` stream; the trade print's RFQ mark is a
setting.

*As built (T-0307).* What follows describes the code. Where the build differs from the design as
reviewed, the paragraph says so ("as built").

```mermaid
flowchart LR
    E[RFQ engine] -->|TRADE_EXECUTED x2, EOD_CUT| J[(rfq/events)]
    E -->|one print per trade| C[RFQ print channel]
    C --> MP[md-event-pump]
    MP --> MD[depth cache, FIX 35=X, SBE, relay]
    J --> P[RFQ response poller]
    P --> ER[ExecutionReports]
    P --> DC[drop copy TCR]
    P --> DV[daily volume, positions]
    P --> LP[last trade price RFQ slot]
    P -->|no persistence| SC[settlement capture]
    J -->|with persistence| ST[settlement run]
    J --> AU[audit recorder]
    MJ[(matching journal)] --> AU
    J --> EF[event feed]
```

### The trade event

`RfqEvent.TRADE_EXECUTED`, one per leg, written one after the other by the command that executed
(requester leg first, then the dealer's; one trade id), gains two fields at the end of its block
(SBE schema version 10, which T-0311 opened and no release has shipped):

| Field | Type | What |
|-------|------|------|
| `accountId` | int32 | The leg's own account: the venue's id for the Account (1) the requester sent on its QuoteRequest (inside NoRelatedSym), or the dealer on its Quote. Resolved by `MembershipService.resolveAccountId`, as an order's is: absent or unknown, 0 |
| `transactTimeMs` | int64 | The venue time `RfqEngine.onCommand` logs with the command that executed |

- **Where the account comes from.** `RfqCommand` gains `accountId` (end of block), set by the
  translator on QUOTE_REQUEST and QUOTE, 0 on the others. The processor keeps the requester's on the
  RFQ and each dealer's on its quote entry (a requoted quote takes the new one), and hands both to
  `publishTradeExecuted`.
- **Where the time comes from.** `RfqEngine.onCommand` already reads `clock.millis()` to log the
  command; it tells the publisher, as it tells it the command's number, and the publisher stamps
  every event of that command. Only `TRADE_EXECUTED` carries it on the wire for now.
- **Old entries.** A journal entry has no message header, and an `RfqEvent`'s `text` follows its
  block, so a longer block alone would read a 0.1.28 entry's text as the new fields. Every entry
  written from now on therefore starts with two bytes, `0xFF` (no event type has that value) and the
  schema version (10), then the block and the text. `RfqEventCodec.decode` reads the first byte: `0xFF`,
  the block at version 10 after the two bytes; anything else, a 0.1.28 entry, wrapped with its
  acting block length 96 and acting version 9, so the new fields (`sinceVersion="10"`) read as their
  null value, taken as account 0 and time 0, and the text from offset 96. The poller then takes the
  clock for the report, as before. The in-memory journal holds objects, not bytes, and needs neither.
  `RfqCommand` (no var-data; read by length into a fresh zeroed buffer) needs no marker; its version-9
  test compares the entry's length with the old 112, not with the new block length.
- **A lone leg.** The two legs are two appends; a crash between them leaves the requester's leg
  without the dealer's. `RfqEngine.recover` (persistence only; it reads the whole journal before
  anything else does) finds the journal's last entry a `TRADE_EXECUTED` whose trade id has one leg,
  and journals the dealer's leg before the restart's own commands: the dealer is the sender of the
  last QUOTE command with the leg's quote id logged before the command that executed (the trade id
  carries that command's number, which bounds the search): the leg's target its `sessionId`, as
  `RfqProcessor.onQuote` takes the dealer, its participant id and account; the price and quantity the
  leg's, the side the other, the time the leg's. The dealer then gets its report, and every consumer
  reads both legs. Logged at WARN. No such command (a log lost below the journal): a WARN, and the
  leg is left alone. The recovered tail handed to `RfqStores` (for a first poller start) is the
  position before the repaired leg, so the poller reads it.

### ExecutionReports

- **TransactTime (60) and TradeDate (75)** from `transactTimeMs` (`tradingDates.tradingDateAt(
  instrument, time)`), not from the clock when the report is built: a resend, and the copy held
  for an offline session, state the time it executed.
- **Account (1)** on each leg whose account is not 0: the account's name (`MembershipService`).

### The end-of-day cut

- `RfqCommandType.EOD_CUT` (13), the business date as `yyyymmdd` in `quantity` (`RfqCommand` has no
  price field). `EndOfDayRun.doRun` sends it to the RFQ transport after matching's `EOD_CUT` when the
  RFQ transport exists (`market.rfq.enabled`, not the profile alone); a full queue fails the run as
  matching's does ("the RFQ end-of-day marker was not taken; try again").
- *As implemented (T-0523, ADR 061 section 3):* matching's `EOD_CUT` is replaced by `CLOSE_DAY`. The run
  sends each date's RFQ cut with that date's close, at once and without waiting for the shards' replies;
  before it, the RFQ cut of every trading date after the latest marker date in the RFQ source and before
  the run's date, oldest first. One that the RFQ engine does not take stops the rest, and the new date's
  cut is not sent; the next trigger or operator's run retries it. So the RFQ markers are always in date
  order. *As implemented (T-0599, ADR 062):* an RFQ marker ends the dates after the highest date of any
  marker before it, up to its own (the source's first marker, its own date alone; one not above every
  earlier marker ends nothing); nothing is saved (Feature 029 Rule EOD-1a).
- The engine logs it, as every command, and writes `RfqEvent.EOD_CUT` (14), journal-only: no target
  session (participant 0), the date in `price`. The poller skips it, in `dispatch` and in `catchUp`'s
  list of journal-only events (with `ENDED_RECORD`), except to give it to the settlement capture
  (below). It changes no RFQ: RFQs follow the order book (Rule RF-TS), and an instrument still
  trading keeps its RFQs.
- The cut after which an RFQ trade falls belongs to the next business date, as for a fill.

### Settlement

*Since T-0617 (ADR 067) RFQ's settlement source on RFQ's cluster is RFQ's output (`RfqSettlementRecords`), and `RfqSettlementJournal` is gone: "RFQ's consumers on RFQ's output", below.*

One settlement file per date, from two sources:

| | Matching | RFQ |
|---|---|---|
| Records, with persistence | `SettlementEventLog` (matching's Chronicle journal) | `RfqSettlementJournal` (market-app): a reader of the RFQ event journal opened for each read; since T-0617 `RfqSettlementRecords`, over RFQ's output |
| Records, without | `InProcessSettlementCapture` (the outbound poller) | a second `InProcessSettlementCapture`, filled through `acceptRfq` by the RFQ response poller's trade listener (`onJournaled`) with each `TRADE_EXECUTED` leg and `EOD_CUT`, released as matching's (T-0271) |
| Day ends (T-0599: nothing saved; until then committed cuts, `FileEodWatermark(outputDir, 0)` and `(outputDir, 15)`) | each shard's `DAY_CLOSED` records that closed (`RecordDayEnds`; on a matching cluster one source for each shard) | its `EOD_CUT` markers, each a range from the marker before it (`RecordDayEnds`) |

- **Each leg is a `FillEvent`**: seqNo the RFQ trade id (shard 15, so never a matching fill id),
  orderId the RFQ id, the leg's account, instrument and side (RFQ's 0 buy, 1 sell, as settlement
  counts them), price and quantity. Busts and corrections do not apply to RFQ trades (an admin bust
  names a matching fill).
- **`EodProcessor` takes a list of sources**, each an `EodEventSource`, its day ends and its
  release listener. `run(date, firstSettled)` reads each source from the end of the trading day before the
  date to the record that ends it into the one accumulator (the continuous pass likewise, per source), then
  writes the file once. Nothing is committed (T-0599): a rerun finds the same records. A venue without RFQ has
  one source on each shard.
- **`EodController`** waits for every source's record that ends the date, then runs the processor.
- **`TradeDates`** for a continuous instrument's RFQ trade come from the RFQ source's own day ends.
- **The settlement-reset of system tests** leaves out the records held in both sources and forgets their day
  ends; the RFQ journal's reader starts after its position at the reset.
- **0.1.28's RFQ trades** have no account (they were journaled before the trade event carried one). Until
  T-0599 a floor file (`floor_15.txt`) kept them out; since T-0599 a leg read at a schema version below 10 is
  left out, with a warning (ADR 062, section 4).

### Audit trade records

`AuditEventConsumer` (never started, its source `() -> null`) is replaced by `AuditTradeRecorder`
on the `audit-consumer` thread, started and stopped by `market-app` (`SmartLifecycle`). It depends
on `market-api` only. Decided with the user on 2026-11-04: every topology records every trade;
Topology B durably; Topology C through the session process until #367 records matching's output
there.

**Where it runs and what it reads.** A recorder has, per mechanism, one of two kinds of source:

- **A tailed queue on disk**: a reader with a durable position, which nothing waits for. Matching's
  is an `EventLogTailer` over a Chronicle queue of `MatchingEvent`s; RFQ's an `RfqEventReader` on the
  RFQ journal.
- **A feed from the pollers**: where nothing durable can be tailed, the session process's pollers
  hand each execution to the recorder (the outbound poller's execution listener, which becomes a
  list: settlement's in-memory capture and audit both take it, in Topology A at once; the late-context
  branch calls it as the normal one does) through a bounded queue (`AuditFeed`: a ring of
  pre-allocated primitive slots, many producers and one consumer; `market.audit.feed-capacity`,
  default 65,536 records: no allocation per fill). One feed takes both mechanisms. A full queue
  drops the record, counts it (`AuditFeed.dropped()`; as built not registered as a metric) and logs
  at ERROR, once a second at most: the outbound poller is on the order path and never waits for audit, and the in-memory
  journals' writers never wait for it either (constitution §4 law 4, N-04).

| Shape | Process | Matching source | RFQ source |
|-------|---------|-----------------|------------|
| A | the venue's one process | poller feed (outbound poller's execution listener) | poller feed (the RFQ poller, per leg) |
| B, matching's event log on disk (`market.persistence.enabled`, `event-log-path`) | the process with the `audit` profile | the event log (`ChronicleEventLogTailer`), durable | the RFQ journal (`<event-log-path>-rfq/events`), durable; since T-0617 RFQ's output (`RfqAuditSource`), by identity |
| B orchestrated (`ROLE_DRIVEN`, matching channel `CHRONICLE`) | the `audit` role's process | the matching transport's events queue (`<transport-root>/matching/events`, read-only, decoded by the transport's codec: `ChronicleTransportEventReader`, new in market-transport), durable. `ManifestHostResolver` passes the audit role the channel's type and root | none: RFQ does not run in an orchestrated deployment yet |
| C (`ROLE_DRIVEN` over Aeron, or the matching cluster) | the `session-active` process | poller feed | poller feed (the RFQ poller, where RFQ runs; on the cluster it is #310) |

- **One recorder per venue.** `market.audit.record` (default `true`) says whether a process with the
  `audit` or `session-active` profile records; the process then takes a durable source when it can
  tail one, else the poller feed when it runs the session layer.
  - Not orchestrated: the process with the `audit` profile records (A's one process; B's primary).
  - Orchestrated (`ROLE_DRIVEN`), `ManifestHostResolver` sets it on every process so that exactly one
    records: the `audit` role when the manifest has one on matching's host and the matching channel
    is `CHRONICLE` (Chronicle queues are host-local), with `false` on the session processes; else the
    `session-active` process (poller feed), with `false` on the `audit` role, which then logs a WARN
    that it records nothing ("audit trade records come from the session process until #367"), and on
    a cold spare.
- **Each queue is read through its own reader, opened before matching takes orders**, so no
  execution precedes it; a durable reader opens after its kept position.

**Records, one per side.**

- Matching: each execution of `MatchingEvent` with ExecType 1 or 2 (fills), 7 (bust) or 8
  (correction): its instrument, side and account (T-0271), the fill id (a correction's own,
  `fillId ^ Long.MIN_VALUE`, as settlement and the feed name it), order id, price, quantity, cum and
  leaves, execution time. A bust or correction record names the fill it applies to.
- RFQ: each `TRADE_EXECUTED` leg, with the RFQ trade id, the RFQ id as order id, the leg's account,
  instrument, side, price and quantity (cum the quantity, leaves 0) and `transactTimeMs`.
- Every record carries its mechanism (`ORDER_BOOK`, `RFQ`), its ExecType and its trading date
  (`TradingDates`, injected as a function by `market-app`).

**`TradeRecord`** becomes: `mechanism, execType, tradeId, refTradeId, orderId, accountId,
instrumentId, side, price, quantity, cumulativeQuantity, leavesQuantity, transactTimeMs, tradeDate,
source, position`. The file line (`{market.eod.output-dir}/audit/trades-<yyyy-mm-dd>.log`, CSV with
no header in the record's field order; the formatter also writes JSON lines, which `market-app`
does not select) and the JDBC table gain the new columns (a migration: `mechanism`, `exec_type`, `trade_id`,
`ref_trade_id`, `account_id`, `transact_time_ms`, `trade_date`; `timestamp_nanos` kept, set from the
time; `shard_id` and `seq_no` as before, the source and position).

**Positions** (durable sources only):

- **With a `DataSource`** (`JdbcAuditStore`, chosen where persistence is on and a `DataSource`
  exists): the record and its source's position go in one transaction, keyed by (source, position):
  source 0 for matching's queue, 15 for RFQ's. A record from the pollers' feed (position 0) is not
  keyed: its `shard_id` and `seq_no` are null. A restart
  resumes after the kept position and a replay writes nothing twice.
- **Without one** (`FileAuditStore`): the position is written to `<output-dir>/audit/position-<source>`
  after each flushed batch. A crash between the flush and the position repeats that batch's lines at
  the restart; each line names its source and position, so a reader can drop the repeat.
- **A failed write.** The old file writer caught an `IOException` and returned; a store now
  throws `AuditWriteException`, and the recorder writes a batch's position only after the batch is written and flushed
  (or its transaction committed). A failure logs an ERROR, counts it, and retries the same batch
  after a back-off; the position stays, so nothing is skipped. The feed from the pollers keeps
  dropping and counting if the recorder stays stuck.
- **The first start** (no position recorded for the source) records the queue's end as the source's
  position before it reads, and starts there: nothing journaled before this release is recorded (it
  would lack the account, and RFQ's the time). A restart finds that position, even before a first
  batch, so nothing after it is lost.
- **Poller feeds keep no position**: the journals they come from are in memory (A), or not durable
  here (C, #367). A crash loses the records still queued; the record count and the drop count are
  metrics.

### Drop copy

- **In the RFQ response poller**, before it routes an event: the first `TRADE_EXECUTED` leg of a
  trade id is kept (one slot), the second completes the trade. The two legs are consecutive in the
  journal (one engine thread writes both), so the slot never holds more than one. While it holds a
  leg, the poller's reported position stays before that leg, as it does for a report still pending:
  a restart between the two legs reads the first again, so the pair is never split. A leg whose
  partner does not follow (the next event read is not a `TRADE_EXECUTED`, or has another trade id)
  is not copied downstream, with a WARN; audit's feed and settlement's in-memory capture, told of
  each leg as it is read (`RfqTradeListener.onJournaled`), still take it (only a 0.1.28 journal can end so, since the
  start-up repair completes a lone leg).
- **A drop-copy session not logged on yet** (user, 2026-11-04; Feature 017 Rule DC-7, for both
  mechanisms). Before, a subscription existed only from a session's first logon of the run, so a
  session that had not logged on since the venue started got nothing, order book or RFQ, and the
  poller's start-up catch-up runs before any logon. Now `DropCopyConfiguration` registers a held,
  disconnected subscription (`DropCopySessionState`, `connected` false, no Artio session) for every
  configured `DROP_COPY` session at start, before the pollers start, under the key the logon builds
  (the same function that makes `ArtioMarketAcceptor`'s composite key), so the logon binds it
  (`register` already rebinds an existing subscription and keeps its queue), and the reports queued
  meanwhile flush, as after a reconnect. Bounded by `market.drop-copy.queue-size` per session, a full
  queue dropping and counting as today. *As built:* a session added at runtime is held from its
  first logon, not from when it is added (`DropCopyDispatcher.hold` is called at start-up only), and
  a session the membership removes keeps its held subscription (`unhold` has no caller yet).
  - **A clean logout keeps it too.** `onDisconnect` called `remove` on any disconnect not transient,
    discarding the queue; for a configured session it now unbinds the subscription and keeps its
    queue, as `markDisconnected` does, so a session that logs out and back on gets the trades in
    between. *As built*, `remove` unbinds any configured session (one held at start-up or logged on
    since), so the queue is discarded only for a session never configured; a firm change replaces
    the subscription (`hold`).
  - **The test reset** (`DropCopyDispatcher.reset`) registers the held subscriptions again.
- **One `DropCopyTradeRecord`**, the requester's leg as the aggressor: each side's firm (the
  participant's CompID, then its session's firm in the session registry, 0 if none), Side, OrderID
  and ClOrdID as their ExecutionReports state them, Account, LastPx, LastQty, TransactTime
  (`transactTimeMs`), Symbol and the instrument's reference fields; `matchId` the trade id;
  `mechanism` RFQ. `DropCopyDispatcher.fanOut` (MPSC queues) sends it to both firms' drop-copy
  sessions, as for a fill.
- **Every TradeCaptureReport** now carries TrdType (828) 0 and TrdSubType (829) for its mechanism,
  from `market.drop-copy.trd-sub-type.order-book` and `.rfq`, and TrdMatchID (880), the id both sides
  of the trade share: the RFQ trade id, or the order-book trade's fill id (`DropCopyTradeRecord`
  gains `matchId`). An auction fill has fill id 0, and its report leaves 880 off. An RFQ report also carries SecondaryExecID (527), the same trade id, as both of
  the trade's ExecutionReports do. TradeReportID (571) stays the one counter for every report,
  unique and increasing (Feature 017 Rule DC-13; user, 2026-11-04, revising the earlier "571 = the
  trade id", which would have made it fall after each RFQ report).
- Nothing is copied when drop copy is off (`market.drop-copy.enabled=false`).

### Daily volume, positions and the last price

- **Per leg, once the trade is paired** (`RfqTradeDownstream.onTrade`, the poller's trade
  listener), `PositionFillHandler.onRfqTrade(accountId, instrumentId, side, qty, price)` for each
  of the two legs, so a lone leg (above) counts in neither: the same notional (`NotionalBasis`, T-0289), `positionStore.onFill` and
  `dailyVolumeStore.onFill`. The daily limits (MAX_DAILY_QTY, MAX_DAILY_NOTIONAL) then count RFQ
  trades for later orders, and RFQ trades are checked against the limits ("Risk for both sides", T-0308).
- **Once per trade** (the requester's leg), `LastTradePriceCache.updateRfq(instrument, price)`
  (Rule MD-3): the RFQ slot, which stop triggers never read.
- **Two writers, no store-wide lock.** These stores are read on every order by `PreTradeValidator`
  (the Artio library thread) and written by both pollers, so no store-wide lock goes on the read path
  (a record's own `synchronized` `checkLimits` and `addFill` stay, per record as before):
  - `DailyVolumeStore` and `PositionStore` keep their records in a copy-on-write map: readers read a
    `volatile` reference to an immutable map without a lock; a miss in `getOrCreate` (an account's
    first fill in an instrument) takes the store's lock, copies the map with the new record and
    publishes it. A record keeps its own lock. `resetAll` and the admin reset iterate the published
    map. That allocates once per new (account, instrument), not per order.
  - `LastTradePriceCache` likewise: entries in a copy-on-write map, the miss under a lock; an entry's
    two prices and its last source are `volatile`, each price written by one poller (the CLOB slot by
    the outbound poller, the RFQ slot by the RFQ poller), the source by whichever wrote last.
  - Their price comments say ×10⁹ (ADR 046), not ×10,000.
- **Not at start-up.** Events the poller sends during its start-up catch-up are counted as they
  are sent; nothing is rebuilt from before (as for order-book fills).

### The trade print

- **`RfqTradeReporter`** (built today with a null queue) is given a `RfqTradePrintSink`
  (market-api): `onRfqTrade(instrumentId, tradeId, price, qty, requesterSide, timeNanos)`, called
  on the engine thread once per trade, after the two legs are journaled, and only while the engine
  holds its lease (as `RfqEventPublisher.publish` is gated), so a standby prints nothing it did not
  journal. One engine thread runs every RFQ (`RfqEngine`'s loop), so the channel has one producer.
  `market-app` wires it to an `RfqTradePrintChannel` (market-marketdata), a pre-allocated
  single-producer ring of primitive slots (`market.market-data.rfq-fill-queue-capacity`, rounded up
  to a power of two, 1,024 when unset), which the MD event pump of the engine's process drains
  (Topologies A, B and C primaries). Full: the print is dropped, counted (`dropped()`; the log line
  names it `md.rfq_print.dropped`, as built not a registered metric) and logged at WARN once a
  second at most. The unused `MutableFillEvent` pool goes.
  The start-up repair's leg (above) is not printed: market data is told live only.
- **`MdEventPump`** drains it each iteration after the channel, calling
  `MatchingEventBroker.onRfqTrade`, which fans it to the listeners that implement the new
  `MatchingEventListener.onRfqTrade` (default no-op). `DepthCacheUpdater` handles no trades, for
  either mechanism, and is not one of them:
  - `MdFixAcceptorBridge`: keeps it as the instrument's last trade for snapshots (T-0216), its
    `LastState` with the mechanism, and dispatches it through `MdFixEventDispatcher.dispatchTradePrint`
    and the FIX MD plugin SPI (Feature 038): `TradePrintEvent` gains `rfq` (boolean) and the mark,
    which the `fix44standard` and `fix50sp2standard` plugins write as 35=X with 269=2, 278 the trade
    id, 270, 271, and the mark's field; a snapshot's trade entry carries it too;
  - `MdSbeEventDispatcher`: `TradeReport` with `mechanism` RFQ (`MdSbeTrade` gains it);
  - `RelayMatchingEventPublisher`: an RFQ trade frame of its own type (`MatchingEventCodec`, a new
    event type beside the trade's), decoded on the relay side into the same call. A relay of the
    previous release does not know the type and skips it (logged), so during a rolling upgrade an old
    relay omits RFQ prints rather than publish them as unmarked order-book trades; order-book trade
    frames are unchanged. It skips it by catching the decoder's `IllegalArgumentException` for an
    unknown type, which `RelayMatchingEventConsumer` logs at WARN with its stack, once per RFQ print,
    until the relay is upgraded.
- **The aggressor side** of an RFQ print is the requester's side: the requester takes the dealer's
  quote, as an aggressor takes resting liquidity. That publishes the requester's direction, not its
  identity; MD-2 keeps quotes and identities private, not the trade's direction (an order-book
  print shows its aggressor too).
- **The mark** (setting `market.market-data.rfq-trade-mark.field` and `.value`): MDMkt (275),
  TradingSessionSubID (625) or TradeCondition (277) set to the value on RFQ prints, in incremental
  refreshes and snapshots alike; `NONE` sends none. Order-book prints are as before.
- **Session stats** (MDEntryType B, 4, 7, 8) are not published on the live path today, for any
  trade; they stay so.
- **MD-2.** The print has no quote, quote id, dealer or requester: the channel carries none.

### The event feed

*Since T-0617 (ADR 067) the feed's RFQ source is RFQ's output, `shard-15`; `rfq-events`, `VenueSources.rfqEvents` and `market.event-feed.rfq-event-log-path` are gone: "RFQ's consumers on RFQ's output", below.*

- **A fifth source**, `rfq-events`: `VenueSources.rfqEvents(dir)`, a read-only Chronicle queue with
  the RFQ journal's daily roll, decoded by `RfqEventCodec`. Its path is
  `market.event-feed.rfq-event-log-path`, default `<event-log-path>-rfq/events`. It is optional: a
  directory that never appears stays `NOT_PRESENT`, so a venue without RFQ runs the feed as before.
  It joins the checkpoint (position by source name) and the checkpoint's excluded directories.
- **`TradeStatsProjection`** also reads it. Each `TRADE_EXECUTED` leg is a `trades` row:
  `mechanism` RFQ, `rfqEventSeqNo` (the RFQ journal index, the leg's dedup key), `instrumentId`,
  `side`, `execType` FILL, `tradeId`, `rfqId`, `quoteId`, `px`, `qty`, `leavesQty` 0. Matching's rows
  gain `mechanism` ORDER_BOOK. Record version 3. `trade-stats` counts each RFQ trade once: the first
  leg of a trade id it reads (the requester's; the last trade id counted is kept with the
  projection's checkpointed state, so a resumed feed does not count the second leg as a new trade):
  count, volume, VWAP, last.
- **State per source.** `FeedRuntime` resets and replays one source at a time (a cold start or a
  gap on that source alone). So `trade-stats` keeps each instrument's figures per mechanism (count,
  volume, notional, last price and quantity with the trade's time), checkpointed apart, and a reset
  of `rfq-events` clears only the RFQ part (an order-book source's reset only the order-book part).
  The row it emits combines them: the counts and volumes summed, VWAP from the summed notional,
  last the later of the two by trade time. *As built:* an order-book fill read from the event log
  carries no execution time, so its time is the feed's clock when it was read; "last" across the
  two mechanisms is then by read time. A replay of one source therefore neither erases the
  other's totals nor counts its own twice. A checkpointed state written before this change (one
  part) is restored as the order-book part, since only order-book trades were counted then.
- **`srcSeq` is per source.** Every row's `srcSeq` is its source's queue index, and RFQ's indexes
  overlap matching's, so ADR 037 rule 4 is amended: a consumer orders and deduplicates on `srcSeq`
  within one source, named by a row's `mechanism` on `trades` (and by the stream for the others).
- Topology A has no feed (no queues on disk), as before.

### Settings

| Setting | Values | Default | Effect |
|---------|--------|---------|--------|
| `market.market-data.rfq-trade-mark.field` | `MD_MKT`, `TRADING_SESSION_SUB_ID`, `TRADE_CONDITION`, `NONE` | `MD_MKT` | The field of an RFQ trade print that marks it |
| `market.market-data.rfq-trade-mark.value` | printable ASCII without spaces, not empty (as built, no length limit) | `RFQ` | The value it carries |
| `market.drop-copy.trd-sub-type.order-book` | integer from -1 | 1 | TrdSubType (829) of an order-book trade's TradeCaptureReport; -1 leaves it off |
| `market.drop-copy.trd-sub-type.rfq` | integer from -1 | 2 | The same for an RFQ trade |
| `market.event-feed.rfq-event-log-path` | directory | `<event-log-path>-rfq/events` | The RFQ journal the event feed reads. Gone since T-0617, refused at start-up: `market.rfq.output.*` |
| `market.audit.record` | `true`, `false` | `true` | Whether this process records audit trade records; set per process by the orchestrator so that one records |
| `market.audit.feed-capacity` | power of two, 1,024 or more | 65,536 | Records the pollers' feed to audit holds (where audit is fed by the pollers) |

Start-up refuses (FATAL) an unknown field name, a blank value or one with a character outside
printable ASCII (a space included), a TrdSubType below -1, and a feed capacity that is not a power
of two of at least 1,024. `market.market-data.rfq-fill-queue-capacity`, in the catalog before, is
now read.

### What else changes

- api-contracts: the TradeCaptureReport table (TrdType 0 on every report, TrdSubType, TradeReportID,
  what an RFQ report carries); the incremental refresh's and the snapshot's trade entry (the mark);
  "RFQ over FIX 4.4" (the ExecutionReport's TransactTime, TradeDate and Account; "RFQ trades also go
  to …"); the SBE feed's `TradeReport`.
- Feature 011 requirements: MD-1 (the engine's channel into the pump, not the depth cache directly),
  MD-2 (the aggressor side), MD-3 as built, DC-1's TradeCaptureReport, new acceptance rows.
- Feature 006 design ("RFQ Trade Print Delivery"), Feature 017 (RFQ trades no longer out of scope),
  Feature 028 and the audit module's tech design (the recorder, the record), Feature 029 (two
  sources, one file), Feature 037 (`TradeReport.mechanism`, schema version 3), Feature 038
  (`TradePrintEvent`'s new members), ADR 037 (the fifth source, the rows, rule 4) with its amendment
  row, ADR 049 in `decisions/_index.md`.
- The settings: `META-INF/market-settings-scope.yml` and the published settings catalog
  (`market-settings.json`, `settings.md`) for each new key.
- RELEASES "Unreleased": audit records exist; RFQ trades downstream; the TCR's new tags; the print's
  mark; the TransactTime of an RFQ report; the settings.

### Tests

- **Unit:**
  - the codecs: the two new fields; a version-9 `RfqEvent` entry with text, written through the
    Chronicle journal and read back through the journal and the feed's source (account 0, time 0,
    its text whole); a version-9 `RfqCommand` entry;
  - the processor: the accounts kept and published, the time stamped;
  - the engine's recovery: a journal ending in a lone leg gets the dealer's leg, once;
  - the poller: TransactTime and Account on the reports; the drop-copy record from two legs, and a
    restart between them; the volume and the last price; the settlement capture; `EOD_CUT` skipped
    live and in `catchUp`;
  - `EodProcessor` with two sources (a rerun after one commit; continuous instruments; the first
    start after the upgrade, a missed date after it, and a start, a trade and a restart before the
    first end of day: the trade still settled);
  - `AuditTradeRecorder`: every source shape, positions (a first start, a trade and a restart before
    the first batch: the trade recorded), a replay writing once, a full queue counted,
    the file and JDBC rows, busts and corrections;
  - the stores' copy-on-write maps (a reader during a writer's miss);
  - the TCR builder's 828, 829, 880 and 527, and 571 increasing across mechanisms; held
    subscriptions for every configured drop-copy session, flushed at its first logon; a clean
    logout, a trade and a logon again, the report arriving; the test reset re-registering them; the FIX print's mark for each setting in both plugins and in
    a snapshot; the SBE `TradeReport`;
  - `TradeStatsProjection` with RFQ rows, a resumed checkpoint between two legs, and a reset of one
    source alone; the audit writer's failed flush retried, the position unmoved; the relay codec's
    RFQ frame skipped by a decoder of the previous release; the settings validator.
- **System** (*as built:* `RfqDownstreamSystemTest.anRfqTradeReachesTheReportsDropCopyMarketDataVolumeAuditAndSettlement`
  checks one RFQ trade: both ExecutionReports' Account, TransactTime and 527; the TCR to the
  requester's firm's drop-copy session (828, 829=2, 880, 527, 552); the print's 275=RFQ and no 282
  or 117; the daily volume, position and RFQ last-price slot read from the stores; the audit file's
  two RFQ lines; the settlement file after an end of day. The order-book TCR's 829 and 880 and the
  late-logon session are checked by unit tests; a later order refused by the price band or the
  daily quantity is not tested end to end.
  `TopologyBRfqDownstreamSystemTest.anRfqTradeIsSettledAuditedOnceAndFedFromTheJournalAcrossARestart`
  (the `restart-test` venue with persistence, no DataSource, so the file store): an RFQ trade, a
  restart, then the end of day settles both legs from the RFQ journal, the audit file holds each leg
  once, and the event feed over the venue's queues emits both legs as `trades` rows, `mechanism`
  RFQ, version 3.)
  - `RfqDownstreamSystemTest` (Topology A, drop copy and audit on): an RFQ trade's TCR to both firms'
    drop-copy sessions (828=0, 829=2, 880 and 527 the SecondaryExecID, 571 above the previous
    report's; an order-book trade's 829=1 and 880 its fill id), and to a drop-copy session that
    logs on only after the trade; the
    trade print with 275=RFQ on a subscriber, and nothing of the quotes; the last price (MD-3): a
    later order outside the LAST_TRADE price band around the RFQ price refused; daily volume through
    a later order refused at its MAX_DAILY_QTY; the audit file's two RFQ records and an order-book
    fill's two; the settlement file after an end of day, with both sides' accounts and the trading
    date;
  - `TopologyBRfqDownstreamSystemTest` (Topology B with persistence): settlement read from the RFQ
    journal across a restart; the audit table's rows written once after a restart; the event feed's
    `trades` rows for an RFQ trade (`InMemoryFeedSink`, as `TopologyBMarketFeedSystemTest`).

## Risk for both sides (T-0308, RQ-8)

Before T-0308 an RFQ was checked once, when it was requested: trading mode, the requester firm's
suspension, the kill switch, the instrument's state and the market (`validateRfqQuoteRequest`).
Quotes and acceptances had no risk check, and the dealer side none at all. T-0308 checks both
sides of every RFQ trade against the limits orders meet (Feature 018), on the instrument's notional
(T-0289), just before it trades. The kill switch and suspension also apply to quotes and
acceptances. Decided with the user on 2026-11-05 (#308):

- **AUTO_BEST takes the next best quote that passes.** The quotes are tried in rank order, and the
  first that both sides' checks allow is executed. If none passes, the RFQ ends with no trade and
  the requester is told why.
- **A dealer-side refusal depends on its cause.**
  - A limit breach (notional, position, daily volume) refuses the trade. The breach is specific to
    this requester and this size, so by default the quote stays live and the requester may accept
    another. `market.rfq.risk.dealer-limit-refusal: WITHDRAW_QUOTE` withdraws the quote instead.
  - A killed or suspended dealer refuses the trade, and every live quote it can't trade is
    withdrawn: the dealer's on every open RFQ, as a kill switch cancels a firm's orders.
- **The requester's refusal is the order's.** ExecutionReport 150=8, OrdType D, with the order's
  OrdRejReason: 3 for a limit, 2 for a kill switch or suspension (as `FixSpecRejectCodeMapper`
  gives an order). api-contracts already listed OrdRejReason 3 for this [RQ-8].

**Feature 004's RFQ rules.** Feature 004 wrote RFQ risk rules that were never built (RF-N-1, a
notional cap at the QuoteRequest; RF-N-1D, a dealer's quote notional at submission; RF-N-3 and
RF-N-4, both sides' position and daily volume at execution; RF-WT-1, wash trades). Rule RK of
Feature 011 supersedes RF-N-1, RF-N-1D, RF-N-3 and RF-N-4: every limit is checked once, on the trade
itself, at execution, with the order's texts. A quote is not checked on its own notional (the
trade is). RF-WT-1 stays as written and unbuilt.

**Not in RQ-8.** Feature 020 Rule KS-6, ending a killed requester's RFQs and withdrawing a killed
dealer's quotes the moment the kill switch fires, stays unbuilt. Under RK a killed requester can't
accept, and a killed dealer's quotes are withdrawn when an acceptance or AUTO_BEST reaches one. A
counter (negotiation, off by default) trades nothing by itself, and is not checked at the session
layer; the dealer's accept of one is a trade, checked as a hit is (T-0357, "Counters").

**Accounts.** Positions and daily volume are kept per account and instrument (Feature 018 Rule
PS-1). A side with no account counts in account 0, as an order without one does.

### What is checked, and where

| When | Who | Checked | Where | Refusal |
|------|-----|---------|-------|---------|
| QuoteRequest | requester | as before, and now the kill switch on its account (the Account inside NoRelatedSym) | session layer, `validateRfqQuoteRequest` | QuoteRequestReject 658=6, unchanged |
| Quote | dealer | kill switch (session, firm, account), firm suspended | session layer, `validateRfqParty` | QuoteStatusReport 297=5, Text `Kill switch active` / `Firm suspended` |
| QuoteResponse hit/lift | requester | kill switch (session, firm), firm suspended; the account its QuoteRequest named is checked by the engine | session layer, `validateRfqParty` | ExecutionReport 150=8, the mapper's code for `KILL_SWITCH_ACTIVE` (2 by default) |
| The trade, at acceptance or AUTO_BEST | both | kill switch, suspension, and the limits below | RFQ engine, through `RfqRiskCheck` | below |

The session-layer checks refuse early and cheaply. The engine's check is the one that guards the
trade: it runs on the engine thread, immediately before `execute`, with the quote's own price and
quantity, so a quote revised or a firm killed after the acceptance was sent is still caught.

**The limits**, each resolved for the side's account, firm and instrument by `LimitResolver` (Rule CFG-2; as built, an account's own limit, else the venue's), and applied only when the venue has risk limits wired, as
for orders:

- `MAX_ORDER_NOTIONAL`: the trade's notional (`NotionalBasis.notional(qty, price)`, T-0289).
- `MAX_NET_LONG_POSITION`, `MAX_NET_SHORT_POSITION`, `MAX_GROSS_POSITION`: the side's position after
  the trade (`PositionStore`), with the side the account takes (the dealer the opposite of the
  requester's).
- `MAX_DAILY_QTY`, `MAX_DAILY_NOTIONAL`: the side's day after the trade (`DailyVolumeStore`).

The open-exposure limits (`MAX_OPEN_EXPOSURE`, `MAX_FIRM_OPEN_EXPOSURE`) and the resting-order
counts don't apply: an RFQ trade leaves nothing open. A live quote is not exposure (RQ-8 checks at
acceptance).

### `RfqRiskCheck`

A port in `market-api` (`com.soliscode.market.api.RfqRiskCheck`), so the engine (`market-rfq`) and
its implementation (`market-session`) each depend only on `market-api`:

```java
int check(int instrumentId, int requesterId, int requesterFirmId, int requesterAccountId,
          int requesterSide, int dealerId, int dealerAccountId, long price, long quantity);
          // PASS or a refusal kind; requesterSide 0 buy or 1 sell
String refusal();                     // the text of the last refusal, for the requester
boolean dealerBlocked(int dealerId, int dealerAccountId);
void executing(long tradeId, int instrumentId, int requesterAccountId, int requesterSide,
               int dealerAccountId, long price, long quantity);
```

The kinds are `PASS`, `REQUESTER_BLOCKED`, `REQUESTER_LIMIT`, `DEALER_BLOCKED` and `DEALER_LIMIT`.
The requester side is checked first, in full: whether it can trade, then its limits, then the
dealer's side the same way. A blocked requester can trade nothing, and its limits are its own to be
told, before anything of the dealer's (Codex, MR review). The side passed is the one the requester
trades: on a two-way request (Side absent, held as 2) the side its hit or counter named (T-0312),
and the dealer the other. `RfqRiskCheck.NONE` passes everything (the engine's default, and Topology A tests
that wire none).

`RfqPreTradeRisk` (`market-session`) implements it with the venue's `LimitResolver`,
`PositionStore`, `DailyVolumeStore`, `KillSwitchRegistry`, `MembershipService` and notional basis
lookup, the same objects `PreTradeValidator` holds. Its texts are `PreTradeValidator`'s, so the
session layer gives them the order's OrdRejReason:

| Kind | Text to the requester | OrdRejReason |
|------|-----------------------|--------------|
| `REQUESTER_BLOCKED` | `Kill switch active`, `Firm suspended` | `KILL_SWITCH_ACTIVE`: 2 |
| `REQUESTER_LIMIT` | `Order notional exceeds maximum`, `Position limit exceeded`, `Daily volume limit exceeded` | `EXCEEDS_LIMIT`: 3 |
| `DEALER_LIMIT` | `Refused by the dealer's risk limits` | `EXCEEDS_LIMIT`: 3 |
| `DEALER_BLOCKED` | `Quote no longer active: the dealer cannot trade` | 0, as the other engine refusals |

The code is the venue's `RejectCodeMapper`'s for the cause `ValidationCauses.infer` gives the
text (ADR 021), so a reject-code preset applies to it as to the same refusal made by the session
layer; the defaults are the ones shown. `ValidationCauses.infer` learns the dealer's text.

The requester is not told which of the dealer's limits refused, or that the dealer was killed:
those are the dealer's affairs. The dealer is told nothing of a limit refusal, and of a withdrawal
only that its quote was removed.

**Firms and sessions.** The engine knows a requester by its session id and a dealer by its dealer
id. The requester's firm comes with the check, from its QuoteRequest (`RfqCommand.firmId`, held on
the RFQ). *(T-0310: the check is asked of the requester's gateway through the log, both legs in the
`RISK_CHECK` record with each party's participant, firm and account; the poller finds the sessions
from the CompIDs. `RfqRiskCheck` leaves the engine, and the in-flight tally is keyed by check id,
released on the check's `RISK_RESOLVED`. "The engine replayable from its log".)*
`market-app` gives `RfqPreTradeRisk` a dealer's firm and session id from its dealer id:
the firm as `RfqDealerPolicy.firmOf` finds it, the session through the shared dealer-id map and
`SessionRegistry.sessionIdForCompId`, whose index is concurrent since T-0308. Nothing is read from
the registry's session-id indexes, which only the acceptor's thread may read. A dealer with no
session found is checked on its firm and account only.

**Trades in flight.** The engine executes a trade before the session layer counts it: positions
and daily volume move when the RFQ response poller reads the trade from the journal
(`RfqTradeDownstream`). Two acceptances in quick succession would both see the stores without the
first. So the tally (`RfqTradesInFlight`) holds each trade executed and not yet counted, per
account and instrument, under its trade id, and `check` adds it to what the stores hold. The
protocol, which makes a trade count once or twice, never not at all:

1. **Recorded before it is published.** `RfqProcessor.execute` calls `executing(tradeId, ...)`
   between `publisher.nextTradeId()` and the first `publishTradeExecuted`: the journal append is
   synchronous, and the poller could otherwise count and settle the trade before it is recorded,
   leaving a record nothing removes. Not called while the engine does not hold the lease (its
   events are suppressed, so nothing would settle it); #310's standby revisits this.
2. **Settled after it is counted.** `RfqTradeDownstream.onTrade` calls `settled(tradeId)` after it
   has updated both legs' positions and daily volume. A trade id the tally doesn't hold (journaled
   by an earlier run, sent at start-up) is ignored.
3. **The tally read before the stores.** `check` reads the in-flight sums for the account and
   instrument first (under the tally's lock), then the stores. A trade settled between the two
   reads is then counted twice; read the other way round it could be counted nowhere.

Counting twice only errs toward refusal, for the moment between a store update and its
`settled`. The tally is a small map on two threads (the engine's and the poller's) under one lock;
it allocates per RFQ trade, not per order.

### The engine

- **Withdrawals by the venue go in two steps.** The processor withdraws a refused quote of its own
  RFQ without ending the RFQ (`withdrawByVenue`, which unlike `withdraw` does not call
  `afterQuoteGone`), and adds each blocked dealer and account it met to a list the engine owns
  (`BlockedDealers`, given to the processor with each call, not kept on it: an RFQ that ends in
  the command is reset and pooled before the sweep runs). At the end of the command, from `apply`,
  the engine sweeps: every live RFQ's quotes whose dealer and account `dealerBlocked` names are
  withdrawn the same way, each RFQ then settled by `afterQuoteGone` (it ends when nothing tradeable
  is left) and passed to `afterCommand`, which releases it when it has ended. The sweep runs over a
  scratch list of its own, outside any iteration of the registry, and never from inside
  `afterCommand` or `forEachLive`; it clears the list when done.
- **An explicit acceptance** (`RfqProcessor.onHitLift`): after the existing checks, `check` with
  the quote's execution price and quantity.
  - `PASS`: `execute`.
  - `REQUESTER_BLOCKED`, `REQUESTER_LIMIT`, `DEALER_LIMIT`: the acceptance is refused with the text
    (`publishResponseRejected`), and the RFQ stays as it was. Under `WITHDRAW_QUOTE` a
    `DEALER_LIMIT` quote is then withdrawn by the venue.
  - `DEALER_BLOCKED`: refused, and the quote withdrawn by the venue; the dealer is recorded for the
    sweep.
  - After a withdrawal, `afterQuoteGone`: the RFQ ends ("No tradeable quotes remaining", as today)
    when it has nothing tradeable left. The refusal is published first.
- **AUTO_BEST** (`autoExecuteBest`): the ranked quotes, after the expiries as today.
  - Each candidate is checked in turn. `PASS`: the venue's withdrawals so far are published, then
    `execute` (the winner keeps the RFQ alive, so no withdrawal ends it).
  - `DEALER_BLOCKED`, or `DEALER_LIMIT` under `WITHDRAW_QUOTE`: withdrawn by the venue, recorded
    for the sweep where blocked, and the next is tried. `DEALER_LIMIT` under `KEEP_QUOTE` and
    `REQUESTER_LIMIT`: the next is tried (a smaller or cheaper quote may fit).
  - `REQUESTER_BLOCKED`: the search stops.
  - None passing: the RFQ ends once, `EXPIRED` as when no tradeable quote is left. The requester is
    told `No quote within the risk limits: <text>`, the text its own first refusal (blocked before
    limits) or, with none of its own, the dealer's text. Every dealer not done is told
    `No quote within the risk limits`, with no reason: the requester's limits are not the dealers'
    affairs.
- **A withdrawal by the venue**: the dealer is told QuoteStatusReport 297=6 (Removed from Market)
  for its quote, Text `Withdrawn by the venue`, and the requester, when it was shown the quote, as
  for any withdrawn quote, with the same text.

The engine's check reads live state (the stores, the kill switch) on the engine thread. ADR 048 §8
already lists what a replayable engine must log; the check's answer joins that list, logged with
the command that executed or refused (#310).

*(T-0310, ADR 065 section 6: built as "the engine asks, the gateway answers". The engine holds the
trade it would make (`RISK_PENDING`), journals a `RISK_CHECK`, and applies the `RISK_ANSWER` in log
order: a pass executes the held trade, a refusal takes the refusal path above, and the blocked
dealer's quotes (its session, firm or account, as the answer names) are withdrawn on every RFQ, by
the logon's firm and each quote's account; `BlockedDealers` and the end-of-command sweep are gone.
A timeout refuses the trade, "Risk check unavailable", as a requester's limit, so AUTO_BEST tries the
next quote. A new acceptance or counter on the pending RFQ is refused, "Selection in progress".)*

### Settings

| Key | Values | Default | Effect |
|-----|--------|---------|--------|
| `market.rfq.risk.dealer-limit-refusal` | `KEEP_QUOTE`, `WITHDRAW_QUOTE` | `KEEP_QUOTE` | What a trade refused for the dealer's limits does to its quote |

No other setting: the limits are Feature 018's, the kill switch Feature 020's.

### What else changes

- `PreTradeValidator.validateRfqParty(sessionId, firmId, accountId)`, the kill switch and
  suspension, called by `ArtioFixTranslator.translateQuote` and `translateQuoteResponse` (hit/lift
  only), which now take the session's firm.
- `ArtioRfqResponsePoller.buildResponseRejected`: OrdRejReason from the text through
  `ValidationCauses.infer` and the venue's `RejectCodeMapper` for the risk texts, else 0 as before.
- `validateRfqQuoteRequest` takes the request's account, for the kill switch on it.
- The new checks in `translateQuote` and `translateQuoteResponse` are a few lines each, in
  `PreTradeValidator.validateRfqParty` (`ArtioFixTranslator` stays under its 2,000-line limit).
- Feature 004: RF-N-1, RF-N-1D, RF-N-3, RF-N-4 marked superseded by Feature 011 Rule RK, their
  criteria (AC-PT-128 to AC-PT-137) pointed to AC-RFQ-121 to 127 or retired, and the OrdRejReason
  reference's RFQ note updated. Feature 020: KS-6 noted unbuilt beside RK. Feature 011: TE-1 and
  TE-2 point to RK.
- api-contracts "RFQ over FIX 4.4": the Quote 297=5 row gains the kill switch and suspension; a row
  for an acceptance refused for a kill switch or suspension; the OrdRejReason 3 row loses [RQ-8]
  and names the texts; 297=6 `Withdrawn by the venue`; the AUTO_BEST ending; the setting under
  "Settings that change what is on the wire".
- `PositionRecord.checkLimits` (and `PositionStore`) take the long and short quantities in flight;
  `DailyVolumeStore` gets them added to the trade's. `RfqTradeDownstream.setSettled` takes the
  settle callback; `ArtioRfqResponsePoller.setRejectCodeMapper` the venue's codes.
- ADR 048 §8 names the risk answer among what #310 logs.

### Tests

- Unit: `RfqPreTradeRiskTest` (each limit, each side, in flight and settled, the basis and
  multiplier, account over firm over venue, the kill switch at each level, suspension),
  `RfqProcessorRiskTest` (acceptance refused on each kind with the RFQ left open, `WITHDRAW_QUOTE`,
  the blocked dealer's quotes withdrawn on two RFQs, AUTO_BEST passing over to the next, none
  passing), `ArtioFixTranslatorRfqTest` (a killed dealer's Quote, a suspended requester's
  acceptance), `ArtioRfqResponsePollerTest` (the OrdRejReasons).
- Unit: `RfqTradesInFlightTest` (recorded, settled, unknown settled, added twice, both sides on
  one account, a sum too large to hold) and `RfqPreTradeRiskTest.aTradeInFlightCountsBeforeItIsInTheStoresAndOnceAfter`
  (each moment of the protocol: in flight only, counted twice between the store update and the
  settle, once after), and `.aTradeSettledBetweenTheTwoReadsStillCountsBecauseTheTallyIsReadFirst`
  (a settle between the tally read and the store reads, through a test hook).
- System: `RfqRiskSystemTest`:
  - a requester over its MAX_ORDER_NOTIONAL refused (3) and nothing trades, then a cheaper quote
    accepted (its position and daily-volume limits are `RfqPreTradeRiskTest`'s: the same check on
    other stores);
  - a dealer over its position limit refused (3, the dealer's text), then another quote accepted;
    under `WITHDRAW_QUOTE` the quote withdrawn;
  - notional on a basis with a multiplier, passing below and refused above;
  - a firm killed (firm level) and a firm suspended: each can't request (658=6), quote (297=5) or
    accept (2);
  - a dealer firm killed after quoting on two RFQs: an acceptance refused (0), its quotes on both
    withdrawn (297=6);
  - AUTO_BEST passing the best quote for the next; none passing, the RFQ ended.

## The best-execution record (T-0309, RQ-9)

For every RFQ the venue keeps, in audit, a record of its competition: every quote with its times
and ranks, the cover price, the dealers asked and answering, and the time in competition. The admin
API exports it for one RFQ or for a date. Decided with the user on 2026-11-08 (#309):

1. **Two ranks.** Each quote standing when competition ends gets a *price rank* on each side it
   quotes (best for the requester first, ties by arrival) and its *strategy rank* (the order the
   venue's `market.rfq.quote-selection.strategy` puts it in, as AUTO_BEST would try it).
2. **The cover is by price**: the best price, on the side the requester traded, of a standing quote
   other than the one executed. It is captured whatever losing dealers are told
   (`market.rfq.dealer-feedback`): the record is the venue's, not the dealers'. T-0314: it is worked
   out once, at the trade (`BestExecutionLog.executed`), and under `COVER` and `BEST` its dealer is
   the one told it was the cover ("What losing dealers learn").
3. **The quote history is capped** (`market.rfq.best-execution.max-quotes`); once it is full, a new
   quote takes the place of the oldest one no longer standing, so a quote that could trade or be the
   cover is always listed, and the record says how many were left out.
4. **Export as JSON**, a record or `{date, records}` (a page of them, see below).
5. **An RFQ a restart ends** gets a partial record, marked incomplete, until RQ-10 (#310) rebuilds
   open RFQs. *(T-0310: every start replays the command log, so the record of an RFQ a restart
   ends is complete, and a record a crash lost is written by the replay; the engine writes no partial
   record, and the crash rule below is gone.)*

*As built (T-0309).* Where the build settles what the design left open:

- The executed quote is ranked like any standing quote (its end is `EXECUTED`); it is left out only
  as the cover, so a record shows when the requester took, say, the second-best price.
- A partial record knows only what the journal holds: requester firm and account 0, `firmsAsked` 0,
  dealers by participant id with firm 0, the execution mode and presentation the engine has now; the
  crash rule takes an RFQ's first end after its acceptance as the requester's (the requester is told
  first), and its executed quote from the requester's leg.
- Texts are written as ASCII (anything else as `?`), the strategy name capped at 64 bytes.
- Chronicle allocates about 700 bytes when its queue maps a new chunk of file, whatever was appended;
  not per record. Encoding a record allocates nothing (`RfqBestExecutionAllocationTest`).

```mermaid
flowchart LR
    P[RFQ processor] -->|quotes, responses, end| L[best-ex log - per processor]
    E[RFQ engine - release] -->|one BEST_EXECUTION entry| J[(rfq/events)]
    J -->|durable - Topology B| A[audit recorder]
    J --> RP[RFQ response poller]
    RP -->|bounded feed - A and C| A
    A -->|client ids from RfqIds| S[(best-execution file or table)]
    S --> R[BestExecutionReader]
    R --> AD[GET /admin/rfq/...]
```

### Terms

- **Competition** runs from the request's acceptance (the QUOTE_REQUEST command's logged time) to
  its **end**: the trade, for an RFQ that trades; otherwise the command that ends it (window or
  selection timeout, the requester's pass, the venue's end, eager expiry, a restart).
- **A quote** is each Quote the engine accepted: a revision is a quote of its own, which replaces the
  dealer's previous one. Quotes the engine refused (QuoteStatus 5) are not listed: they never
  competed. The dealer's acceptance ack (`QUOTE_STATUS` 0) is the quote's arrival.
- **Standing** at the end: tradeable (firm) and live then, not withdrawn, expired, passed or
  replaced. Quote expiries are timer commands and can still be queued when the RFQ ends, so a quote
  whose ValidUntilTime is at or before the end's time is not standing, whatever the collector still
  says: the record ends it `EXPIRED` at its ValidUntilTime, ranks it 0, and never takes it as the
  cover (Rule Q-S-6; an acceptance of such a quote is already refused, `onHitLift`). The ranks are
  numbered over standing quotes only: the price ranks filter such quotes out before sorting, and the
  strategy rank counts only the standing entries of the selector's ranked list, so the best standing
  quote is always rank 1. An `EXPIRED` quote's `endedTimeMs` is always its ValidUntilTime, however
  its expiry was found (a timer, or the engine's own clock read in `onHitLift` or AUTO_BEST, which can
  be later than the command's logged time). Only standing quotes are ranked; every other quote carries rank 0. An indicative quote
  is never ranked: it cannot trade.
- **Times** are the venue time of the command that caused them (`RfqEventPublisher.commandTimeMs()`,
  the time the command log keeps), never a second clock read, so that a replay (#310) gives the same
  record.

### What the record holds

`RfqBestExecution`, a record in `market-api` (immutable, built once when the RFQ ends):

| Field | Meaning |
|-------|---------|
| `rfqId`, `instrumentId`, `side`, `quantity`, `quoteType` | the request: side 0 buy, 1 sell, 2 two-way (the request's, not the trade's); the quantity asked; 1 firm only, 0 indicative allowed |
| `requesterParticipantId`, `requesterFirmId`, `requesterAccountId` | who asked (ADR 048 participant id; firm and account 0 when none) |
| `executionMode`, `presentation`, `selectionStrategy` | `EXPLICIT` or `AUTO_BEST`; `SEALED` or `LIVE`; the strategy's name (`BEST_PRICE`, `BEST_PRICE_AND_SIZE`, `WEIGHTED`) |
| `venueStartTimeMs` | when this run of the RFQ engine started: without persistence RFQ ids start again at 1 in each run, so (`venueStartTimeMs`, `rfqId`) names an RFQ in every topology |
| `openTimeMs`, `quotingClosedTimeMs`, `endTimeMs`, `timeInCompetitionMs` | acceptance; when quoting closed (0 when it never did: an acceptance or end while open); the end; end − open, or 0 when the open time is not known (an incomplete record) |
| `outcome`, `endText` | `TRADED`, `EXPIRED`, `CANCELLED` (the requester passed or cancelled), `ENDED_BY_VENUE` (disconnect, instrument closed), `VENUE_RESTARTED`; the Text the requester was told, empty for a trade |
| `tradeId`, `executedQuoteId`, `tradePrice`, `tradeQuantity` | the trade, or 0 |
| `tradeSide` | T-0312: the side the requester took, `TRADE_SIDE_BUY` (1) or `TRADE_SIDE_SELL` (2), on a one-way request its own and on a two-way request the one it chose; `TRADE_SIDE_NONE` (0) without a trade, and in a record journaled before schema 15 |
| `coverPrice`, `coverQuoteId` | the cover (decision 2), or 0 when there is none (no trade, or no other standing quote on that side) |
| `dealersAsked`, `firmsAsked` | the dealer sessions invited, and their distinct firms (a session with no firm counts as one) |
| `dealersAnswering`, `dealersQuoting`, `dealersPassing` | invited dealers that quoted or passed; that quoted at least once; that passed (a dealer that quoted then passed counts in both) |
| `quotesNotListed`, `incomplete` | quotes left out by the cap; whether the record lacks what the engine lost (decision 5) |
| `dealers` | one per invited dealer, in invitation order: participant id, firm id, `quoted`, `passed`, `firstResponseTimeMs` (0 when none) |
| `quotes` | one per listed quote, in arrival order (each slot carries its arrival number, by which the record sorts them, since a dropped quote's slot is reused): `quoteId`, the dealer's participant and firm ids, `quoteType`, `bidPrice`, `offerPrice`, `bidSize`, `offerSize`, `validUntilTimeMs`, `receivedTimeMs`, `endedTimeMs` (0 when standing), `end`, `bidRank`, `offerRank`, `strategyRank` |

A quote's `end`: `STANDING`, `EXECUTED` (the quote traded), `REPLACED` (by the dealer's next),
`WITHDRAWN_BY_DEALER` (QuoteCancel), `WITHDRAWN_BY_VENUE` (risk, T-0308), `DEALER_DISCONNECTED`,
`EXPIRED` (its ValidUntilTime), `PASSED` (the dealer passed after quoting).

**Client ids** are fields of the same record, null as the engine builds it and filled by audit (see
"Kept in audit"): `venueRfqId` (`R<n>`), `requesterCompId`, `quoteReqId`; on each dealer `compId`;
on each quote `venueQuoteId` (`Q<n>`), `dealerCompId`, `dealerQuoteId`. Audit stores the record with
them, and the admin API returns that stored record, so one type, `RfqBestExecution`, carries the
record from the engine to the export (`withClientIds(...)` returns the filled copy).

**Ranks.** At the end, the standing quotes are ranked:

- `offerRank`: by offer ascending, among those with an offer; `bidRank`: by bid descending, among
  those with a bid. Ties by `receivedTimeMs`, then by arrival order. Both sides are ranked whatever
  the request's side, so a two-way RFQ that does not trade has both.
- `strategyRank`: the order `QuoteSelector.selectAndRank(collector, side, sizeCap)` gives (the size
  cap as AUTO_BEST passes it under `MINIMUM`), the same call and order AUTO_BEST tries quotes in. It
  ranks on the side traded: offers for a buy, bids for a sell (T-0312: for an RFQ that traded, the
  side the requester took, so a two-way request bought ranks on offers; one that did not trade ranks
  a two-way request on bids, as built by T-0308).
- **Cover**: the requester bought → the best offer of a standing quote other than the executed one;
  sold → the best bid (T-0312: on a two-way request by the side it took). `coverQuoteId` names it. With no trade,
  there is no cover (0); the ranks still show the best.

For a traded RFQ the quotes standing are those live when the trade executed: execution changes no
quote's state, and nothing runs between it and the record.

### Where it is captured: the engine

`BestExecutionLog`, in `market-rfq`, one per `RfqProcessor`, pre-allocated. Capturing, ranking and
journaling a record allocate nothing on the RFQ consumer (constitution N-10; an allocation test pins
it, below), but for one gap this task inherits: the engine maps each dealer's session id to its
participant id through `participantByTarget`, a `HashMap<Integer, Integer>` whose lookup boxes ids
above 127, as every event's participant stamping already does (a known N-10 gap, with the
publisher's `new Event(...)` per event). The log is itself the record's
view (`RfqBestExecutionView`, `market-api`: the summary's getters and indexed getters for dealers
and quotes; the immutable `RfqBestExecution` implements it too, so the engine's object and a decoded
or copied record share one type), handed to the journal, which encodes it at once (Chronicle); only
a journal that keeps the object (Topology A's in-memory ring, where N-10's relaxation applies) copies
the whole event, a new immutable event holding an `RfqBestExecution` copy, never the reused object. Audit builds its immutable record from the decoded entry, off the RFQ
consumer.

- Arrays of `max-quotes` quote slots (the fields above, primitives) and of `max-dealers` dealer
  slots; the open, close and end times; outcome, text, trade.
- **Hooks in `RfqProcessor`**, each with the command's time:
  - `open` (accepted): the open time; each invited dealer and its firm (`DealerPolicy.firmOf`); the
    firm count `invite` already returns; the requester's participant id from the QUOTE_REQUEST
    command. The log is marked open only here: a refused request (REQUEST_REJECTED) is released too
    (`refuse` sets CANCELLED), but its log was never opened, so it gets no record.
  - `onQuote` accepted: a quote slot (`receivedTimeMs`); the dealer's previous quote, if any, ends
    `REPLACED`; the dealer's `quoted` and `firstResponseTimeMs`.
  - `onDealerCancel` → `WITHDRAWN_BY_DEALER`; `withdrawByVenue` → `WITHDRAWN_BY_VENUE`;
    `onDealerDown` → `DEALER_DISCONNECTED`; `onQuoteExpired` → `EXPIRED`; `onDealerPass` → the
    dealer's `passed` and first response, its live quote `PASSED`.
  - `closeWindow` → `quotingClosedTimeMs`.
  - `execute` → the trade, `EXECUTED` on its quote.
  - Every place that tells the requester the RFQ ended (`publishRfqEnded`) goes through one private
    `endRfq(state, quoteStatus, text, publisher)`, which also records the outcome and text. The
    outcome comes from the end: `QS_EXPIRED` → `EXPIRED`, `QS_CANCELED_ALL` → `CANCELLED`,
    `QS_REMOVED_FROM_MARKET` → `ENDED_BY_VENUE`.
- **The cap.** When every slot is taken, a new quote takes the slot of the oldest quote no longer
  standing, and `quotesNotListed` counts the one dropped. Standing quotes are never dropped, so the
  executed quote, the cover and every ranked quote stay listed: at most `max-dealers` quotes stand at
  once, so `max-quotes` is never below `market.rfq.max-dealers` (Settings).
- **Memory.** Each pooled processor holds its log: about 100 bytes a quote slot, so the default pool
  with 64 slots costs a few megabytes; 1,024 processors at the 1,024-slot maximum about 100 MB.
- `RfqProcessor.finishBestExecution(selector, participantOf, timeMs)` completes the log in place:
  ranks over the collector's live tradeable quotes (still intact: [RfqEngine#releaseProcessor] calls
  it before `reset`; the price ranks by an insertion sort over pre-allocated index arrays, at most
  1,024 entries; the strategy rank from `QuoteSelector.selectAndRank`. That call allocated: each
  strategy sorted the collector's reused list with a comparator made per call (capturing the side,
  the size cap, the weights' bounds), and `List.sort` takes TimSort's scratch array from 32 quotes.
  Since the record ranks at the end of every RFQ, not only under AUTO_BEST, the strategies now hold
  one comparator each, with the side, size cap and bounds in mutable fields set before the sort, and
  each strategy's `rank` sorts the list itself with an insertion sort (`get`/`set` on the reused list,
  at most 1,024 quotes; every pass over the list an indexed loop, never for-each): no allocation, for
  AUTO_BEST too, and `QuoteSelectionStrategy`'s interface is unchanged. The order is the same, ties kept in list order as
  the stable sort kept them), cover, counts, each dealer session id mapped to its participant id through the engine's
  `participantByTarget` (0 when unknown, as without persistence before a dealer's first command;
  dealers' entries outlive their RFQs, and the requester's id was taken at open).
- `reset` clears the log.

### Journaled once, when the RFQ is released

- **`RfqEngine.releaseProcessor`** is the one place every RFQ that opened passes when it ends
  (trade, timeout, pass, venue end, eager expiry, the risk sweep). Before `reset` it publishes the
  record: `RfqEventPublisher.publishBestExecution(view)`, a new journal-only event
  `RfqEvent.BEST_EXECUTION = 15` (like `ENDED_RECORD` and `EOD_CUT`: no FIX message, never sent),
  through one event object the publisher keeps for it (reused, so nothing is allocated). It does not
  go through `publish`: that stamps a participant id on an event that has none by copying it into a
  plain `Event`, which would allocate and lose the record. `publishBestExecution` checks the lease
  and calls `journal.append` itself, with no participant stamping and no away-dealer test. Its `rfqId`,
  `instrumentId` and `transactTimeMs` (the end) are the record's; its target and participant id are
  0, so that no poller, of this release or the last, routes it anywhere. The record is
  `RfqEvent.bestExecution()`, typed `RfqBestExecutionView` (a new default method, `null` for every
  other event). As every event, it is not journaled without the lease (a
  standby). In Topology A an RFQ still open when the process stops gets no record: nothing of it is
  kept.
- **`REQUEST_ACCEPTED` carries the open time** from this release (`transactTimeMs`, the command's
  time; 0 in an older entry), so that a partial record has it.
- **The RFQs a restart ends** (`onVenueRestarted`): one partial record each, from what `recover`
  found (`OpenAtRestart`, which now also keeps the open time from `REQUEST_ACCEPTED`: the requester's
  participant id, the instrument, the dealers invited by participant id): `dealersAsked` that count,
  no quotes, `outcome` `VENUE_RESTARTED`, the open time (0 for an RFQ opened before this release,
  and then `timeInCompetitionMs` 0), end the restart command's time, `incomplete` true.
- **A crash between an RFQ's end and its record.** All of a command's events, the record included,
  are journaled before the next command's. `recover` keeps the RFQs whose end (`RFQ_ENDED` to the
  requester, or `TRADE_EXECUTED`) it read with no `BEST_EXECUTION` after it, counting only an end
  whose entry was written under schema version 11 or later (a new default `RfqEvent.schemaVersion()`,
  0 unless set: the codec's `Journaled` sets the entry's version, the in-memory journal leaves 0):
  every RFQ that ended under this release has its record in the same command, so what is left at the
  tail can only be the last command's RFQs, and none from before the upgrade is counted. For each,
  the engine journals a partial record before it takes any command, as it repairs a lone leg:
  `incomplete`; the instrument, requester and open time from its `REQUEST_ACCEPTED` (which `recover`
  already reads); outcome `TRADED` with the trade id, price and quantity from the leg, else from the
  `RFQ_ENDED`'s status and text; the end the last logged command's time (`RfqCommandLog` gains
  `lastTimestampMs()`, read from its tail with `lastSeqNo()`).
- **SBE, and readers a release behind.** A new message `RfqBestExecution` (template 11, schema
  version 11): the summary block, then two groups, `dealers` and `quotes`, then `endText` and
  `selectionStrategy` as var-data, both written from bytes, never through SBE's `String` setters
  (which call `getBytes`): the strategy's name encoded once at start-up, `endText` encoded into a
  reused scratch buffer and put with the `put…(DirectBuffer, …)` setter. It travels *after* an ordinary `RfqEvent` entry: `0xFF`, the
  schema version, the `RfqEvent` block (unchanged in version 11) with event type 15, an empty text,
  then the `RfqBestExecution` body. A reader of release 0.1.29 (version 10) decodes the `RfqEvent`
  part as it does any entry (its block length is the same), finds type 15, which none of its readers
  acts on (target 0, no trade, not an EOD cut), and never reads the bytes after the text; so in a
  rolling upgrade (Topology B/C: the event feed and a standby may run the older release for a while)
  an old reader skips the record without misreading it, and its position moves past it as past any
  event it ignores. A 0.1.29 poller's start-up catch-up does log one WARN a record ("not sent at
  start-up: no session for participant 0"): noise during the upgrade only.
- **Readers that keep a position on the RFQ journal are upgraded with the engine.** An old reader
  that saved its position past a record would lose it for good. Today every such reader runs in the
  engine's process: the response poller, and the audit recorder of Topology B (the process with the
  `audit` profile, which runs RFQ); the event feed keeps a position but records no best execution.
  So nothing writes a record that an old position owner reads. When RQ-10 (#310) adds an RFQ standby
  and its rolling handoff, the rule it must keep: a process that keeps a position on the RFQ journal
  is upgraded before, or with, the engine that writes it. This release's `RfqEventCodec.decode` reads the trailing body when the type is
  15. Every older entry reads as before. The groups have fixed caps, 1,024 quotes and 1,024
  dealers (`RfqBestExecutionCodec.MAX_QUOTES`, `MAX_DEALERS`), so `MAX_LENGTH` is a constant every
  process (the event feed's reader too) sizes its buffer from, not a setting; start-up refuses a
  `max-quotes` or `market.rfq.max-dealers` above them (Settings).
- **Readers of the journal that must skip it:** the RFQ response poller (with `ENDED_RECORD` and
  `EOD_CUT`), `recover` (beyond the crash rule above), settlement (`RfqSettlementJournal`,
  `InProcessSettlementCapture`), the event feed's projections (they ignore unknown types; a test
  pins it). The poller's catch-up and routing lists of journal-only types gain it.

### Kept in audit

*Since T-0617 (ADR 067) audit reads RFQ's best-execution records from RFQ's output, keyed by identity (`RfqAuditSource`, Flyway `V25`); `RfqJournalSource` and `RfqStores` are gone: "RFQ's consumers on RFQ's output", below.*

As T-0307's trade records, with the same sources, positions and failure handling:

- **Not in `ROLE_DRIVEN` deployments yet.** RFQ is not supported in an orchestrated deployment
  (T-0307's table above): the `RFQ_ACTIVE` and `RFQ_STANDBY` roles exist and nothing refuses a
  manifest that places them, but no configured deployment does, by convention rather than by a check
  (#310 may add one until this is built). When
  it does (#283, #310), the `audit` role must open the RFQ journal itself, as it opens matching's
  transport queue.
- **A durable RFQ journal** (Topology B, and C with persistence): `RfqJournalSource` turns a `BEST_EXECUTION` event into a
  `BestExecutionRecord` beside the trade records of the same batch; the position covers both.
- **Where the RFQ journal is not durable** (Topology A, and C without persistence: the pollers'
  feed): the RFQ response poller hands each `BEST_EXECUTION` event to its new best-execution
  listeners; audit's `BestExecutionFeed` takes it, a bounded queue of references
  (`market.audit.best-execution-feed-capacity`, default 4,096; the event is the in-memory journal's
  immutable copy). Where it is durable (B, and C with persistence), audit reads the journal itself,
  as the row above. Full: dropped, counted, ERROR at
  most once a second, as `AuditFeed`. The poller never waits.
- **Client ids.** The recorder adds what a client knows each RFQ and quote by, through a new port
  `RfqClientIds` (`market-api`) that `market-app` implements over the session layer's `RfqIds`
  (concurrent maps: `rfq(rfqId)`, `quote(quoteId)`, the participant's CompID): the requester's
  CompID and QuoteReqID, the venue's RFQ id (`R<n>`), each quote's venue QuoteID (`Q<n>`), dealer
  CompID and the dealer's own QuoteID, each dealer's CompID. The record is written within seconds of
  its RFQ's end, well inside the `REMEMBERED_RFQS` the session layer keeps; one it no longer knows
  (or a process without the session layer) gets null, and the export says so. The stored record is
  that filled copy, which the reader returns.
- **The trade date** is the end's (`TradingDates`, as trade records).
- **Files** (`FileAuditStore`): `{output-dir}/audit/best-execution-<yyyy-mm-dd>.log`, one JSON object
  per line (Jackson, now a dependency of `market-audit`; no Spring), written and flushed with the
  batch's trade lines before the position. Each line names its source and position. A durable
  source's position is its journal index. A feed record's is 0: audit takes the pollers' feed only
  where the RFQ journal is not durable (`AuditConfiguration`: the journal source when
  `RfqStores.isDurable()`, else the feed), so its positions are in memory, start again in each run
  and name nothing; and the poller's start-up catch-up, which runs only on a durable journal, never
  feeds audit. Only lines with a position other than 0 are ever dropped as repeats, by the reader and
  by the JDBC check; RFQ ids are not used to drop lines: without
  persistence they start again in each run.
- **JDBC** (`JdbcAuditStore`, migration V16): table `market_rfq_best_execution`, one row per record,
  keyed by `shard_id`/`seq_no` (source and position), unique where the position is not 0, null
  where it is (a Topology A feed record); before each insert the store checks that the key is not there yet (as
  `EXISTS_SQL` does for trade records), so a replay writes nothing twice and no duplicate ever rolls
  back a batch. Columns: `venue_start_ms`, `rfq_id` (indexed, not unique), `trade_date` (indexed),
  `instrument_id`, `outcome`, `open_time_ms`, `end_time_ms`, `trade_id`, `cover_price`,
  `dealers_asked`, `dealers_answering`, `incomplete`, and `record_json` (the whole record). Written
  in the batch's transaction. *As built:* a record whose JSON is longer than `record_json`'s
  1,000,000 characters (reachable only with both caps near 1,024 and very long dealer QuoteIDs) is
  kept without its quotes, added to `quotesNotListed`, with an ERROR logged (`JdbcAuditStore.fitted`),
  rather than failing its batch for ever; the file store keeps it whole.
- **A record and a partial one for the same RFQ.** The crash rule writes a partial record only where
  none was journaled, but a machine crash can lose the record's journal entry after audit had it: the
  restart then journals a partial record (crash rule or `VENUE_RESTARTED`) at another position.
  Partial records exist only with persistence, where RFQ ids are unique across runs, so an
  incomplete record and a complete one with the same `rfqId` are the same RFQ (an assumption that
  fails only if a venue switches from no persistence to persistence keeping the same audit directory
  or database: an old run's R<n> could then hide a new partial record; such a switch should start a
  new audit store), and every export path
  shows only the complete one:
  - JDBC: an incomplete record whose `rfq_id` already has a complete row is not written (checked
    with the key); a complete one arriving after an incomplete one replaces it in the same
    transaction.
  - Files: the reader of a day first collects the ids of the day's complete records (a set of
    longs), then drops each incomplete line with one of them; `find` takes a complete record over an
    incomplete one wherever it finds both. A partial record dated on a later day than its complete one
    (an RFQ open over midnight when the machine crashed) stays in that day's export, marked
    incomplete; `find` still returns the complete one, since it reads back across days to the first
    complete match before settling for an incomplete one.

### Exported through the admin API

A new port `RfqBestExecutionRecords` (`market-api`), returning the stored records (client ids
filled): `Optional<RfqBestExecution> find(long rfqId)` (the latest complete record with that id, else
the latest incomplete one) and `List<RfqBestExecution> forDate(LocalDate date, int offset, int limit)`;
implemented in `market-audit` over each store (file: read `best-execution-<date>.log`; by id, the
files from the newest back, stopping at the first file with a complete match and taking its last;
JDBC: by
`rfq_id` ordered by `incomplete` ascending (complete rows first), then `venue_start_ms` and
`end_time_ms` descending; by `trade_date`
ordered by `end_time_ms` and the row's own id, a total order, so pages neither repeat nor skip). An id
never recorded reads every day's file back to the oldest kept: the cost of a 404, bounded by the audit
files' retention. `market-app` wires it where audit records
(`AuditConfiguration`), and `AdminConfiguration` hands it to a new
`AdminRfqRestController` (`market-admin`). The reader is wired with the admin API, not with the
recorder (`AdminConfiguration`), choosing its store under exactly the recorder's condition through
one factory both use (`AuditStores` in `market-app`: JDBC when persistence is on and a `DataSource`
exists, else `{market.eod.output-dir}/audit`), so the admin process
reads the store whichever process writes it. It only reads; on a host other than the recorder's, only
the JDBC store is shared, as for any file the venue writes.

- `GET /admin/rfq/{rfqId}/best-execution`: `200` the latest record with that id; `404 NOT_FOUND` when
  none is kept; `400 INVALID` for an id that is not a number. `rfqId` is the venue's id, with or
  without its `R`. Without persistence an id is reused after a restart: the record's
  `venueStartTimeMs` says which run it is from, and the date export lists every run's.
- `GET /admin/rfq/best-execution?date=YYYY-MM-DD[&offset=n][&limit=m]`: `200 {"date", "offset",
  "records": [...], "next"}` in end order, at most `limit` records (default 500, at most 5,000);
  `next` is the offset of the next page, or null after the last; empty when none; `400 INVALID` for
  a missing or malformed date, or an offset or limit out of range. A page is read from the file or
  the table, not the whole day held in memory: the file reader streams the day's lines, skipping
  a line whose (source, position) it has seen (a set of two longs a line, kept while it reads) and
  an incomplete line its first pass found complete, and counts the offset over the lines it keeps.
- `500 READ_FAILED` when the store cannot be read (an I/O or SQL error), with the reason logged;
  a venue that records nothing simply has none: `404`, or an empty page.
- Prices in the JSON are decimals (`PriceScale`), times ISO-8601 UTC with the epoch ms beside them,
  ids as above. Sits behind `AdminApiKeyFilter` like every `/admin` path.

### Settings

| Key | Default | Meaning |
|-----|---------|---------|
| `market.rfq.best-execution.max-quotes` | the larger of 64 and `market.rfq.max-dealers` | quotes listed per RFQ (decision 3); refused at start-up when set below `market.rfq.max-dealers` or above 1,024 |
| `market.rfq.max-dealers` (existing) | 64 | now refused at start-up above 1,024, the record's cap on dealers (no deployment is known to set more) |
| `market.audit.best-execution-feed-capacity` | 4096 | the records the pollers' feed holds (A and C); a power of two, 256 or more |

### What else changes

- `market-api`: `RfqBestExecution` (with `Dealer`, `Quote`, the enums), `RfqEvent.BEST_EXECUTION`,
  `bestExecution()` and `schemaVersion()`, `RfqCommandLog.lastTimestampMs()`, `RfqClientIds`,
  `RfqBestExecutionRecords`.
- `market-transport`: the schema (v11), `RfqBestExecutionCodec`, `RfqEventCodec` dispatching on the
  first byte, `ChronicleRfqEventJournal`'s buffer.
- `market-session`: the poller skips the event and calls its best-execution listeners.
- `market-audit`: `BestExecutionRecord`, the stores, `BestExecutionFeed`, the reader, and Jackson
  (`jackson-databind`) as a new compile dependency, noted in `build-and-test.md` §2 and the tech
  design.
- Docs: Feature 011 requirements (Rule BX, the ACs, the settings), api-contracts (the admin
  endpoints and the record), tech design, the settings catalog, RELEASES "Unreleased".

### Tests

- Unit (`market-rfq`): `QuoteSelectorTest` (each strategy's order unchanged, ties in list order) and
  an allocation test (`ThreadMXBean` allocated bytes, after warm-up: zero for `finishBestExecution`,
  the ranking and `publishBestExecution` to a journal that only counts); in `market-transport`, the
  same for `RfqEventCodec` encoding a record and the Chronicle journal appending it; `BestExecutionLogTest` (every hook, the cap keeping standing quotes,
  revisions); `RfqProcessorBestExecutionTest` (ranks both sides with ties, the strategy rank under
  each strategy, cover for a buy, a sell and a two-way, no cover without a trade, counts, each
  outcome, LIVE acceptance while open, AUTO_BEST); `RfqEngineBestExecutionTest` (one record per
  released RFQ, none for a refused request, none without the lease, restart partial records, the
  crash rule).
- Unit (`market-transport`): the codec round trip at the longest, the two markers, a version-10
  entry still read.
- Unit (`market-audit`): the record from the journal source and the feed, file and JDBC stores
  (replay writes once), the reader (by id across dates, by date, the repeated line).
- Unit (`market-admin`): the controller's 200, 404, 400, 500.
- Unit (`market-session`): `ArtioRfqResponsePollerTest` (a record is never sent, live or at start-up,
  and reaches the best-execution listeners).
- System (as built): `RfqBestExecutionSystemTest` (ForkGroup3): four dealer sessions of three firms
  asked, one revises, one passes, one says nothing, the requester takes the second best; the export
  for the RFQ and the date holds every quote with its times and ranks, the cover, the counts and the
  client ids; an RFQ that expires; 404 and 400. `RfqAutoBestSystemTest`: the AUTO_BEST RFQ's record
  (the best executed, the other the cover, though the requester was shown neither).
  `TopologyBRfqDownstreamSystemTest`: the record from the durable journal, kept once across a
  restart. `RfqRestartSystemTest`: the partial record of an RFQ the restart ends. The admin API is
  called as its controller (these venues run without a web server); the Topology B ones read through
  `FileBestExecutionRecords`, as the admin API does (their profile turns the admin API off).

## RFQ's consumers on RFQ's output (T-0617, ADR 067)

Wherever RFQ runs on its cluster (Topologies B and C with persistence, every orchestrated deployment), RFQ keeps
no Chronicle command log or journal: its log is the cluster's, and its events are the records of the cluster's
recorded output. Every consumer reads that output; Topology A keeps the engine in memory, its in-memory journal
and the pollers' feeds, as the sections above say.

```mermaid
flowchart LR
    R[(RFQ output recording - shard 15)] --> O[RfqOutput]
    O --> P[gateway response poller]
    O --> A[audit - RfqAuditSource]
    O --> S[settlement - RfqSettlementRecords]
    O --> F[event feed - shard-15]
    O --> D[drop-copy role]
    O --> M[market-data-primary prints]
    O --> G[aggregation replicas - producer 0]
```

- **One reader.** `RfqOutput` (market-aggregation) follows RFQ's cluster as one source and hands on each event
  decoded, with its record number, log incarnation and place under shard 15. Every consumer reads from the first
  record kept (the recording is never pruned), so the context records (`PARTICIPANT`, `RFQ_CONTEXT`) are at hand;
  a consumer with a saved place reads them first up to its place (`contextUpTo`), then reads on from its place by
  ADR 063's rules.
- **The gateway.** The response poller reads the output itself (`RfqOutputEvents`): one pass at its start, the
  records up to its reported position taken in for the context and the totals, the rest delivered. A position is
  a record number, kept in `session-position` in the gateway's RFQ directory (`<event-log-path>-rfq`, or
  `market.rfq.cluster.gateway-dir`) with the log's first incarnation; a fresh file, or a position of another log,
  delivers from the first record. The venue's QuoteRespIDs to dealers are `R<n>-N<record number>`. The gateway's
  copy (`RfqOutputCopier`, the journal at `<event-log-path>-rfq/events`) is gone; a directory holding `events` or
  `commands` refuses the start, and so does `market.rfq.cluster.journal-path`.
- **Market data.** Each RFQ trade is printed once, from its requester's `TRADE_EXECUTED` leg, never while a reader
  catches up: by the poller's reader where market data runs in the gateway's process (Topology B's relays receive
  it from the primary pump), and by `market-data-primary`'s own reader in an orchestrated deployment (FIX market
  data; the SBE line carries no RFQ print there).
- **Audit** (`RfqAuditSource`): trade legs and best-execution records, keyed by the record's identity (Flyway
  `V25` keys `market_rfq_best_execution` as `market_trade_records`), its place under `(15, first incarnation)`.
  It runs on gateway 1, or in a one-host `audit` role (`market.audit.rfq.record`), which is now allowed beside
  `rfq-member`.
- **Settlement** (`RfqSettlementRecords`): legs as fills and `EOD_CUT` markers as day ends, by record number, on
  gateway 1.
- **The event feed:** source `shard-15`, its place in `output-places`, its cold start resetting RFQ's part of
  `trade-stats` only; RFQ's `trades` rows are keyed `<incarnation hex>:15:<command number>:<n>`. A Topology B
  feed reads RFQ only when given `market.rfq.output.*` and the venue's `market.rfq.cluster.base-port`.
- **Drop copy:** the `drop-copy` role reads RFQ's output with a reader of its own and reports each trade to each
  side's firm (now allowed beside `rfq-member`); off a matching cluster the session process's drop copy is fed by
  the poller.
- **The aggregation replicas** count each leg under RFQ's producer slot (producer 0), with the notional basis the
  legs carry (RFQ schema 21), and leave that slot out of their publications and read-back answers; the gateways
  count RFQ legs themselves, as before.
- **`EOD_CUT`** carries a venue command id of the sending gateway, admitted once by RFQ's service and reported by
  the journal-only record `VENUE_COMMAND_TAKEN` (20); the end-of-day run sends no RFQ cut until RFQ's settlement
  source has read the output to its end.
- **Settings:** `market.rfq.output.hosts`, `.base-port`, `.host`, `.replay-endpoint`, `.aeron-dir` (a process
  that reads RFQ's output and is not a gateway; the orchestrator sets them), `market.rfq.cluster.gateway-dir`,
  `market.audit.rfq.record`. `market.rfq.cluster.journal-path` and `market.event-feed.rfq-event-log-path` are
  refused.

## High Availability (Topology B/C)

The RFQ engine uses the same warm-standby pattern as the matching layer to achieve zero-downtime redeployment.

### RFQ Sequencer

*As built (T-0306, ADR 048): there is no separate RFQ sequencer; the engine numbers and logs its
commands itself (above). What follows is the HA design RQ-10 (#310) builds on.*

A dedicated **RFQ Sequencer** instance (a separate deployment of `market-sequencer`) sits between the session layer and the RFQ engine. It is completely separate from the matching-layer sequencer -- different process, different Chronicle Queue log, different shard namespace. Both primary and standby `RfqEngine` processes tail the same RFQ sequencer log via `SequencerLogTransport`.

The RFQ sequencer is schema-agnostic: it treats `RfqCommand` payloads as opaque byte blobs, prepends a sequence number, and appends the frame to the log. Changes to the `RfqCommand` schema require no change to the RFQ sequencer.

### Timer Synthetic Commands

The RFQ engine has several timer-driven events (quote window close W-1..W-4, per-quote `ValidUntilTime` expiry). These are handled with the same pattern used for stop order triggers in the matching layer. Exception: W-4 (`FIRST_RESPONSE`) with `execution-mode=AUTO_BEST` produces no timer event — receipt of the dealer's `Quote` triggers window close and AUTO_BEST execution in a single atomic processing step on the RFQ engine thread; no synthetic `WINDOW_EXPIRED` command is submitted to the sequencer for this path.

- **Primary role**: arms timers using absolute epoch timestamps. When a timer fires, the primary submits a synthetic `RfqCommand` (e.g. `WINDOW_EXPIRED`, `QUOTE_EXPIRED`) to the RFQ sequencer, then advances the RFQ or quote state.
- **Standby role**: arms the same timers (from absolute epoch timestamps recorded in the log when the timer was set). When a timer fires on the standby, the standby **does not submit** a synthetic command -- it records the timer as `FIRED_PENDING` and waits for the primary's synthetic command to arrive in the log.
- **On lease acquisition**: any timers in `FIRED_PENDING` state are submitted to the sequencer immediately before processing further log entries. The `RfqProcessor` state machine provides idempotency: if the previous primary had already submitted the synthetic command before crashing, the duplicate is rejected because the RFQ session is already in the terminal or later state.

### Timer Re-arm on Standby

Every timer deadline (window close time, `ValidUntilTime`) is recorded in the RFQ sequencer log as an absolute epoch timestamp at the moment the timer is set (i.e. when the `NEW_RFQ` command or `SUBMIT_QUOTE` command is processed). The standby re-arms its local timer scheduler from these absolute timestamps. This eliminates any dependency on the wall-clock at the time the standby started tailing.

### Lease and Outbound Connections

- The same `LeaseManager` interface is used: `InMemoryLeaseManager` in Topology A, `EtcdLeaseManager` in Topology B/C. The lease key is namespaced separately from the matching-layer lease (e.g. `market/rfq/lease/shard-0`).
- The standby RFQ engine pre-establishes outbound `Transport<RfqEvent>` connections to all session layer endpoints at standby startup. On lease acquisition, event routing begins immediately with no setup delay.
- Standby lag (distance behind primary in the RFQ sequencer log) is monitored as a metric.

### Rolling Update Sequence

See [../../system/architecture.md](../../system/architecture.md) S3.10 for the full three-phase sequence diagram. Summary:

**Phase 0 (Standby warmup):** Deploy the RFQ standby. It tails the RFQ sequencer log from the beginning, reconstructs `RfqRegistry` state, re-arms all timers from absolute epoch timestamps in the log, and pre-establishes outbound connections. Once lag is within the configured bound, the standby is ready for promotion.

**Phase 1 (Planned handoff):** Operator initiates handoff. The primary flushes any `FIRED_PENDING` timers by submitting their synthetic commands to the RFQ sequencer. Primary releases the lease. Standby acquires the lease, submits any remaining `FIRED_PENDING` timers (idempotent), and begins producing events. FIX 4.4 client connections are uninterrupted. The old primary is updated and restarted as the new standby.

**Phase 2 (Unplanned failover):** Primary crashes. After the etcd lease TTL, the standby acquires the lease, submits `FIRED_PENDING` timers, and resumes from the current log tail. FIX 4.4 clients reconnect and resynchronise via standard FIX sequence number exchange. All in-flight RFQ sessions that the standby had already replicated are preserved.

**JDBC seed data:**

```sql
INSERT INTO market_config_properties VALUES ('market.features.quote-management[0]', 'RFQ');
INSERT INTO market_config_properties VALUES ('market.rfq.quote-window.default-type', 'TIMER');
INSERT INTO market_config_properties VALUES ('market.rfq.quote-window.timer-seconds', '30');
INSERT INTO market_config_properties VALUES ('market.rfq.quote-window.max-timer-seconds', '120');
INSERT INTO market_config_properties VALUES ('market.rfq.quote-window.min-dealers', '2');
INSERT INTO market_config_properties VALUES ('market.rfq.quote-type.require-dealer-specification', 'false');
INSERT INTO market_config_properties VALUES ('market.rfq.quote-type.default-value', 'TRADEABLE');
INSERT INTO market_config_properties VALUES ('market.rfq.quote-selection.strategy', 'BEST_PRICE');
-- Weight keys required only when strategy=WEIGHTED (shown as example values; omit for BEST_PRICE/BEST_PRICE_AND_SIZE):
-- INSERT INTO market_config_properties VALUES ('market.rfq.quote-selection.weighted.price-weight', '0.7');
-- INSERT INTO market_config_properties VALUES ('market.rfq.quote-selection.weighted.size-weight', '0.3');
INSERT INTO market_config_properties VALUES ('market.rfq.max-concurrent-rfqs', '1024');
INSERT INTO market_config_properties VALUES ('market.rfq.anonymization.strategy', 'ANONYMOUS');
INSERT INTO market_config_properties VALUES ('market.rfq.execution-mode', 'EXPLICIT');
INSERT INTO market_config_properties VALUES ('market.rfq.quantity-matching', 'EXACT');
INSERT INTO market_config_properties VALUES ('market.rfq.allow-dealer-quote-update', 'true');
INSERT INTO market_config_properties VALUES ('market.rfq.allow-negotiation', 'false');
INSERT INTO market_config_properties VALUES ('market.rfq.negotiation-timeout-seconds', '0');
INSERT INTO market_config_properties VALUES ('market.rfq.selection-timeout-seconds', '0');
INSERT INTO market_config_properties VALUES ('market.rfq.dealer-feedback', 'TRADED_AWAY');
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| QuoteRequest for ORDER-mode instrument | Rejected (RF-1) before reaching engine | Trading mode mismatch; clear separation of order and RFQ instruments |
| Quote submitted after window closes | `QuoteStatusReport` (35=AI, `QuoteStatus=5 (Rejected)`, `QuoteRejectReason=0 (Other)`, `Text="Quote window has closed"`) | `QuoteRequestReject (35=AG)` is a response to `QuoteRequest (35=R)`, not to `Quote (35=S)`; `QuoteStatusReport` with `QuoteStatus=5` is the correct FIX 4.4 rejection for a dealer's Quote message; FIX 4.4 tag 300 value `4`=InsufficientCredit — not TooLateToEnter |
| Quote submitted or updated while QUOTES_PRESENTED | `QuoteStatusReport` (35=AI, `QuoteStatus=5 (Rejected)`, `QuoteRejectReason=0 (Other)`, `Text="Quote window has closed"`) | Quotes are frozen at window-close values; no updates permitted until next RFQ (Q-S-1) |
| HIT_LIFT or COUNTER received while OPEN (W-1, W-2, W-4 strategies) | As built (T-0303, T-0357): taken under `LIVE` on a quote shown; under `SEALED` refused, an ExecutionReport reject for a hit and `QuoteStatusReport` 297=5 "Quotes are shown when quoting closes" for a counter | Under `SEALED` no QuoteID has been delivered to the requester (TE-10) |
| HIT_LIFT on withdrawn/passed/expired quote | `QuoteStatusReport` rejection; `Text="Quote no longer active"` | Quote is no longer executable |
| HIT_LIFT on indicative quote | `QuoteStatusReport` rejection; `Text="Quote is indicative only"` | Indicative quotes are non-binding |
| Unsupported QuoteRespType (3, 7, 5 inbound) | `BusinessMessageReject` (35=j) | Server-managed expiry; client cannot unilaterally end quoting |
| Second COUNTER while NEGOTIATING | As built (T-0357): `QuoteStatusReport` 297=5, `Text="Counter already outstanding"`, the counter's QuoteRespID | Only one counter outstanding at a time |
| Dealer resubmit after PASS | `QuoteStatusReport` rejection | PASS is irrevocable for this RFQ |
| ValidUntilTime > window close time | Under quote life `END_AT_CLOSE`: `QuoteStatusReport` rejection; under `PAST_CLOSE` (the default, T-0361): taken, expiring at it | Under `END_AT_CLOSE` a quote cannot outlive its containing window |
| Requester disconnect | RFQ moves to CANCELLED; all active-quote dealers notified | No requester to execute with |
| Dealer disconnect (CoD=true) | Quotes withdrawn; state transitions per DC-2 | Prevents execution against absent dealer |
| `execution-mode=AUTO_BEST` + any `quote-window-type=REQUESTER_CLOSE` (global or per-instrument) | `MarketConfigValidator` rejects startup: `"execution-mode=AUTO_BEST is incompatible with quote-window-type=REQUESTER_CLOSE (W-3). W-3 requires EXPLICIT execution mode."` The validator scans both the global `quote-window-type` default and all per-instrument `quote-window-type` overrides; if any instrument resolves to AUTO_BEST + W-3, startup is rejected. | W-3's requester QuoteResponse carries execution intent (HIT_LIFT, COUNTER, PASS); AUTO_BEST discards that intent and auto-executes, producing silent mis-execution or undefined state |
| `execution-mode=AUTO_BEST` + `quote-type.default-value=INDICATIVE`, or + `allow-negotiation=true` | `MarketConfigValidator` rejects startup (QT-1, NEG-0) | AUTO_BEST would never execute, or no quote could be countered |
| A retired key, or one whose feature is not built (requirements, "Configuration") | `MarketConfigValidator` rejects startup, naming the key and what to do instead | A key the venue would ignore must not look as if it worked |
| `quote-selection.strategy=WEIGHTED` with `price-weight` or `size-weight` absent | `MarketConfigValidator` rejects startup: `"market.rfq.quote-selection.weighted.price-weight and size-weight are required when strategy=WEIGHTED"` | WEIGHTED score has no defined behaviour without weights |
| `dealer-feedback=NONE` (T-0314; was `done-away-notification=false`) for a multi-dealer instrument, by its resolved level (allowlist > 1 entry, or `min-dealers > 1`) | `MarketConfigValidator` logs a startup WARN: `'dealer-feedback=NONE for multi-dealer RFQ instrument {instrumentId} — losing dealers are told only that their quote was removed, not that the RFQ traded elsewhere. …'` Does not block startup. | Operators running multi-dealer RFQs may not notice they are running a non-standard configuration; the WARN surfaces the divergence from industry convention (Bloomberg TSOX, Tradeweb default to done-away notifications enabled) without forcing a config change |
| `execution-mode=AUTO_BEST` with `quantity-matching=DEALER_QUANTITY` | `MarketConfigValidator` logs a startup WARN: `'execution-mode=AUTO_BEST with quantity-matching=DEALER_QUANTITY for instrument {instrumentId} — auto-execution will occur at the dealer''s quoted quantity even if less than the requested quantity, producing partial fills without requester confirmation. Consider quantity-matching=EXACT if partial auto-execution is not intended.'` Does not block startup. | Rule TE-4 documents that AUTO_BEST executes at the quoted quantity under DEALER_QUANTITY; for large institutional orders this can produce unexpected partial fills without requester confirmation; the WARN prompts operators to reconsider the combination |
| `RfqProcessorPool` exhausted on `NEW_RFQ` | `QuoteRequestReject` (35=AG), `QuoteReqRejReason=99`, `Text="RFQ capacity exceeded"` | Pool is sized by `market.rfq.max-concurrent-rfqs`; exhaustion indicates capacity misconfiguration |

## Open Questions

None
