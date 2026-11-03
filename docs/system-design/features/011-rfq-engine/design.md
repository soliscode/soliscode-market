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
- Per-quote ValidUntilTime (dealer-specified expiry, capped at window close)
- Three configurable quote selection/ranking strategies: best-price, best-price-and-size, weighted
- Three configurable anonymization strategies: full-disclosure, anonymous, post-trade
- Two execution modes: explicit requester acceptance and auto-best
- Configurable DONE_AWAY notification to non-selected dealers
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
| ValidUntilTime cap | Dealer-supplied expiry accepted only if <= window close time | Allows dealers to post short-lived firm quotes within a longer window; but a quote that outlives the window would leave the engine in an inconsistent state |
| DONE_AWAY notification | Configurable; default off | Informing non-winners is a courtesy that not all markets offer; making it optional avoids unnecessary messages in high-volume markets |
| COVER | Supported as informational only; no state change | Cover notification is a market convention; implementing it as a trade-creating event would require multi-party settlement logic out of scope |
| Quote window strategy pluggability | `QuoteWindowStrategy` interface with four implementations; configured globally with per-instrument override | Markets differ in how they run RFQs; a pluggable strategy keeps the engine core independent of window logic |
| Quote selection pluggability | `QuoteSelectionStrategy` interface with three implementations | Ranking criterion varies by asset class; pluggable allows A/B testing without engine changes |
| Anonymization pluggability | `AnonymizationStrategy` interface with three implementations | Regulatory and commercial requirements vary across market structures |
| Execution mode configurability | `EXPLICIT` and `AUTO_BEST` both supported; configured globally | Some markets require requester confirmation; others are fully automated |
| Negotiation | Single round only; optional; disabled by default | Full multi-round negotiation is disproportionate complexity for the common case |
| Negotiation timer | Configurable (`market.rfq.negotiation-timeout-seconds`, default `0` = disabled); original window timer is always the absolute backstop | Venues that need tight counter-response deadlines set a positive value; venues that prefer simplicity leave it at 0 and let the window timer govern |
| Selection timeout in QUOTES_PRESENTED | Configurable (`market.rfq.selection-timeout-seconds`, default `0` = disabled); when positive, a per-RFQ timer is started on entering QUOTES_PRESENTED; expiry moves the RFQ to EXPIRED | Without a selection timeout an unresponsive requester holds dealer quotes locked until individual `ValidUntilTime` values expire; a venue with tight quote-validity windows may want to bound this |
| NEGOTIATING -> EXECUTED (direct HitLift) | Allowed against any non-countered dealer's ACTIVE_TRADEABLE quote | The counter targets only one dealer; other quotes remain live and are still executable by the requester |
| NEGOTIATING -> CANCELLED | QuoteCancel (35=Z) or QuoteRespType=Pass while NEGOTIATING cancels the RFQ | Consistent with cancel semantics in all other non-terminal states |
| Pre-trade validation | Shared `PreTradeValidator` pipeline; RF-1..RF-6 added as new section | Avoids duplicating participation and authorization logic |

## Implementation Approach

- **`RfqEngine`** -- top-level; owns the `RfqCommandConsumer` loop; dispatches each command to an `RfqProcessor` keyed on `rfqId`
- **`RfqProcessor`** -- per-RFQ state machine managing OPEN -> QUOTES_PRESENTED -> NEGOTIATING -> EXECUTED | EXPIRED | CANCELLED; delegates to sub-components below
- **`RfqRegistry`** -- `LongHashMap<RfqProcessor>` mapping `rfqId -> RfqProcessor`; entries removed on terminal state; constructed with an initial capacity equal to `market.rfq.max-concurrent-rfqs` to prevent rehash allocations in Topology B/C (a rehash would violate NFR N-10 allocation-free critical path)
- **`QuoteWindowManager`** -- holds the active `QuoteWindowStrategy`; fires window-close signals; timer-based strategies use `PriorityQueue<(expiryTime, rfqId)>` on a dedicated timer thread
- **`QuoteCollector`** -- maintains per-RFQ quote set including per-dealer state (ACTIVE_INDICATIVE, ACTIVE_TRADEABLE, PASSED, WITHDRAWN, QUOTE_EXPIRED); handles add, replace, withdraw, and pass; enforces Q-S-1..Q-S-6. For a directional (one-sided) RFQ, two-sided dealer quotes are accepted; only the price field matching the RFQ side is used; the opposite-side price is ignored at the engine level. This follows Tradeweb/MarketAxess convention (Rule Q-S-5).
- **`PerQuoteExpiryMonitor`** -- `PriorityQueue<(validUntilTime, quoteId, rfqId)>` on the same timer thread as `QuoteWindowManager`; fires `QUOTE_EXPIRED_EARLY` events for quotes whose `ValidUntilTime` expires before the window closes. On each timer tick, the timer thread fires up to `market.rfq.expiry-batch-size` (default 50) quote expirations, and up to `market.rfq.timer-batch-size` (default 50) timers of every kind, before returning (T-0304). Entries not fired in the current tick remain at the head of the `PriorityQueue` and are processed on the next tick (50 ms later). This bounds the number of synthetic `QUOTE_EXPIRED` commands published to the RFQ `MpscArrayQueue` per timer iteration, preventing a simultaneous mass-expiry event (e.g. end of a short window with many dealers) from flooding the queue. Consistent with the approach used by Tradeweb and MarketAxess for dealer-quote expiry processing.
- **`QuoteTypeEnforcer`** -- validates `QuoteType` (tag 537) on incoming `Quote` messages per QT-1; assigns the configured default if absent and `require-dealer-specification=false`. T-0342: also gives what a `QuoteRequest` asks for (its own 537, else `request-default`); the `RfqProcessor` keeps it, puts it on the invitations and refuses an indicative quote when tradeable ones were asked for
- **`QuoteSelector`** -- applies the active `QuoteSelectionStrategy`; ranks `ACTIVE_TRADEABLE` quotes first, appends `ACTIVE_INDICATIVE` quotes. For the WEIGHTED strategy, `normalizedPrice` and `normalizedSize` are computed once at window close over the final quote set; mid-window quote updates do not trigger re-scoring of previously submitted quotes.
- **`AnonymizationFilter`** -- applies the active `AnonymizationStrategy`; maintains a `quoteId -> dealerSessionId` map for post-trade disclosure using Agrona `Long2IntHashMap` (primitive long-to-int; zero boxing; satisfies N-10 allocation-free constraint on the RFQ consumer thread)
- **`DealerRouter`** -- resolves eligible dealers when each RFQ opens (T-0304): the instrument's list, else the database's `rfq_dealer_allowlist` rows, else the instrument group's list, else by `market.rfq.no-dealer-list` every dealer logged on (`EVERYONE`, the default) or none, refusing the request (`REJECT`, T-0352); a list changed at runtime takes effect for the next RFQ. The requester is never invited. Sends `DEALER_INVITED` events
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
- `AnonymizationStrategy` -- `Quote anonymize(Quote quote)` and `String revealDealer(long quoteId)`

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
      strategy: ANONYMOUS            # FULL_DISCLOSURE | ANONYMOUS | POST_TRADE
    execution-mode: EXPLICIT         # EXPLICIT | AUTO_BEST
    quantity-matching: EXACT         # EXACT | DEALER_QUANTITY | MINIMUM
    allow-dealer-quote-update: true
    allow-negotiation: false
    negotiation-timeout-seconds: 0   # only 0 is accepted until RQ-18 (#318) arms the negotiation timer
    selection-timeout-seconds: 0     # 0 = disabled; no timer in QUOTES_PRESENTED. Positive value = max seconds requester may hold quotes before forced EXPIRED
    timer-batch-size: 50             # RFQ timers fired per timer tick
    expiry-batch-size: 50            # quote expiries fired per timer tick
    done-away-notification: false    # true = QuoteResponse 5 (Done Away) to the losing dealers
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
(T-0353). The engine already knows a dealer by its dealer id, the same on every logon.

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

As built (RQ-6, Feature 011 Rule RS):

```mermaid
flowchart LR
    T[Translator - library thread] -->|context record first| C[(rfq/context)]
    T -->|RfqCommand| Q[inbound queue]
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
- **What it does not do yet** (RQ-10, #310): rebuild open RFQs from the command log (`REBUILD`,
  refused at start-up). That needs the decisions to read the logged time, timers re-armed but not
  fired on replay, and the configuration an RFQ opened under logged with it.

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
INSERT INTO market_config_properties VALUES ('market.rfq.done-away-notification', 'false');
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| QuoteRequest for ORDER-mode instrument | Rejected (RF-1) before reaching engine | Trading mode mismatch; clear separation of order and RFQ instruments |
| Quote submitted after window closes | `QuoteStatusReport` (35=AI, `QuoteStatus=5 (Rejected)`, `QuoteRejectReason=0 (Other)`, `Text="Quote window has closed"`) | `QuoteRequestReject (35=AG)` is a response to `QuoteRequest (35=R)`, not to `Quote (35=S)`; `QuoteStatusReport` with `QuoteStatus=5` is the correct FIX 4.4 rejection for a dealer's Quote message; FIX 4.4 tag 300 value `4`=InsufficientCredit — not TooLateToEnter |
| Quote submitted or updated while QUOTES_PRESENTED | `QuoteStatusReport` (35=AI, `QuoteStatus=5 (Rejected)`, `QuoteRejectReason=0 (Other)`, `Text="Quote window has closed"`) | Quotes are frozen at window-close values; no updates permitted until next RFQ (Q-S-1) |
| HIT_LIFT or COUNTER received while OPEN (W-1, W-2, W-4 strategies) | `BusinessMessageReject` (35=j), `BusinessRejectReason=0 (Other)`, `Text="Quotes have not been presented — HIT_LIFT/COUNTER not permitted while OPEN"` | Quotes have not been ranked or presented; no valid QuoteID has been delivered to the requester (TE-10) |
| HIT_LIFT on withdrawn/passed/expired quote | `QuoteStatusReport` rejection; `Text="Quote no longer active"` | Quote is no longer executable |
| HIT_LIFT on indicative quote | `QuoteStatusReport` rejection; `Text="Quote is indicative only"` | Indicative quotes are non-binding |
| Unsupported QuoteRespType (3, 7, 5 inbound) | `BusinessMessageReject` (35=j) | Server-managed expiry; client cannot unilaterally end quoting |
| Second COUNTER while NEGOTIATING | `BusinessMessageReject`; `Text="Counter already outstanding"` | Only one counter outstanding at a time |
| Dealer resubmit after PASS | `QuoteStatusReport` rejection | PASS is irrevocable for this RFQ |
| ValidUntilTime > window close time | `QuoteStatusReport` rejection | Quote cannot outlive its containing window |
| Requester disconnect | RFQ moves to CANCELLED; all active-quote dealers notified | No requester to execute with |
| Dealer disconnect (CoD=true) | Quotes withdrawn; state transitions per DC-2 | Prevents execution against absent dealer |
| `execution-mode=AUTO_BEST` + any `quote-window-type=REQUESTER_CLOSE` (global or per-instrument) | `MarketConfigValidator` rejects startup: `"execution-mode=AUTO_BEST is incompatible with quote-window-type=REQUESTER_CLOSE (W-3). W-3 requires EXPLICIT execution mode."` The validator scans both the global `quote-window-type` default and all per-instrument `quote-window-type` overrides; if any instrument resolves to AUTO_BEST + W-3, startup is rejected. | W-3's requester QuoteResponse carries execution intent (HIT_LIFT, COUNTER, PASS); AUTO_BEST discards that intent and auto-executes, producing silent mis-execution or undefined state |
| `execution-mode=AUTO_BEST` + `quote-type.default-value=INDICATIVE`, or + `allow-negotiation=true` | `MarketConfigValidator` rejects startup (QT-1, NEG-0) | AUTO_BEST would never execute, or no quote could be countered |
| A retired key, or one whose feature is not built (requirements, "Configuration") | `MarketConfigValidator` rejects startup, naming the key and what to do instead | A key the venue would ignore must not look as if it worked |
| `quote-selection.strategy=WEIGHTED` with `price-weight` or `size-weight` absent | `MarketConfigValidator` rejects startup: `"market.rfq.quote-selection.weighted.price-weight and size-weight are required when strategy=WEIGHTED"` | WEIGHTED score has no defined behaviour without weights |
| `done-away-notification=false` (default) with a multi-dealer instrument (allowlist > 1 entry, or `min-dealers > 1`) | `MarketConfigValidator` logs a startup WARN: `'done-away-notification=false for multi-dealer RFQ instrument {instrumentId} — non-winning dealers will not be notified; this diverges from Bloomberg TSOX/Tradeweb convention and may cause reconciliation issues for dealer risk systems.'` Does not block startup. | Operators running multi-dealer RFQs may not notice they are running a non-standard configuration; the WARN surfaces the divergence from industry convention (Bloomberg TSOX, Tradeweb default to done-away notifications enabled) without forcing a config change |
| `execution-mode=AUTO_BEST` with `quantity-matching=DEALER_QUANTITY` | `MarketConfigValidator` logs a startup WARN: `'execution-mode=AUTO_BEST with quantity-matching=DEALER_QUANTITY for instrument {instrumentId} — auto-execution will occur at the dealer''s quoted quantity even if less than the requested quantity, producing partial fills without requester confirmation. Consider quantity-matching=EXACT if partial auto-execution is not intended.'` Does not block startup. | Rule TE-4 documents that AUTO_BEST executes at the quoted quantity under DEALER_QUANTITY; for large institutional orders this can produce unexpected partial fills without requester confirmation; the WARN prompts operators to reconsider the combination |
| `RfqProcessorPool` exhausted on `NEW_RFQ` | `QuoteRequestReject` (35=AG), `QuoteReqRejReason=99`, `Text="RFQ capacity exceeded"` | Pool is sized by `market.rfq.max-concurrent-rfqs`; exhaustion indicates capacity misconfiguration |

## Open Questions

None
