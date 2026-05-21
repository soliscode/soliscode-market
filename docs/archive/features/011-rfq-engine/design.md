# Feature 011 — RFQ Engine: Design

## Summary

The RFQ engine is a separate deployable component (`market-rfq`) that manages the full lifecycle of Request-for-Quote sessions: collecting quotes from dealers, ranking and presenting them to the requester, and executing the selected trade. It is fully isolated from the order book — instruments may support orders, RFQs, or both via a `tradingMode` config flag, with no cross-contamination of liquidity.

The RFQ engine communicates with the session layer through the same `Transport<RfqCommand, RfqEvent>` interface used by the matching engine, making it topology-transparent: it can run in the same JVM as the session layer (topology A) or as a separate process (topologies B and C).

The RFQ session layer runs on **FIX 4.4** on a dedicated port, separate from the order entry port. Both ports use FIX 4.4; they are kept separate to maintain distinct acceptor configurations, independent sequence number spaces, and a clean separation between order entry clients and RFQ participants.

## Scope

**In scope:**
- FIX 4.4 acceptor on a dedicated RFQ port; FIX 4.4 order entry port unchanged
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
| FIX version for RFQ | FIX 4.4 on a dedicated port; order entry also uses FIX 4.4 | Ports are kept separate for distinct acceptor configurations and independent sequence number spaces; running multiple QuickFIX/J acceptors simultaneously is standard practice |
| Separate JVM vs. in-process | Separate deployable; runs in same JVM in topology A via `InProcessTransport` | Consistent with matching engine model; topology is a deployment detail, not a code difference |
| Transport interface reuse | `Transport<RfqCommand, RfqEvent>` — same generic interface as `Transport<MatchingCommand, MatchingEvent>` | Avoids a new cross-layer communication mechanism; all transport pluggability comes for free |
| Isolation from order book | Full isolation — no shared liquidity | Simplest correct model; shared liquidity would require the CLOB engine to be aware of RFQ quotes, coupling two independent layers |
| QuoteType enforcement | Configurable: require specification or apply a configurable default | Different dealer communities have different discipline; making it required is too strict for some markets, but the default must be explicit to avoid ambiguity |
| QuoteType default | Configurable per `market.rfq.quote-type.default` (TRADEABLE or INDICATIVE) | A venue may prefer conservative default (INDICATIVE) or assume firm quotes (TRADEABLE) depending on the participant base |
| Dealer pass | Explicit PASS via `Quote` with `QuoteStatus=11` | Standard FIX mechanism; avoids the ambiguity of a dealer who simply does not respond — PASS is recorded and the dealer is definitively excluded from the RFQ |
| ValidUntilTime cap | Dealer-supplied expiry accepted only if ≤ window close time | Allows dealers to post short-lived firm quotes within a longer window; but a quote that outlives the window would leave the engine in an inconsistent state |
| DONE_AWAY notification | Configurable; default off | Informing non-winners is a courtesy that not all markets offer; making it optional avoids unnecessary messages in high-volume markets |
| COVER | Supported as informational only; no state change | Cover notification is a market convention; implementing it as a trade-creating event would require multi-party settlement logic out of scope |
| Quote window strategy pluggability | `QuoteWindowStrategy` interface with four implementations; configured globally with per-instrument override | Markets differ in how they run RFQs; a pluggable strategy keeps the engine core independent of window logic |
| Quote selection pluggability | `QuoteSelectionStrategy` interface with three implementations | Ranking criterion varies by asset class; pluggable allows A/B testing without engine changes |
| Anonymization pluggability | `AnonymizationStrategy` interface with three implementations | Regulatory and commercial requirements vary across market structures |
| Execution mode configurability | `EXPLICIT` and `AUTO_BEST` both supported; configured globally | Some markets require requester confirmation; others are fully automated |
| Negotiation | Single round only; optional; disabled by default | Full multi-round negotiation is disproportionate complexity for the common case |
| Negotiation timer | Configurable (`market.rfq.negotiation-timeout-seconds`, default `0` = disabled); original window timer is always the absolute backstop | Venues that need tight counter-response deadlines set a positive value; venues that prefer simplicity leave it at 0 and let the window timer govern |
| Selection timeout in QUOTES_PRESENTED | Configurable (`market.rfq.selection-timeout-seconds`, default `0` = disabled); when positive, a per-RFQ timer is started on entering QUOTES_PRESENTED; expiry moves the RFQ to EXPIRED | Without a selection timeout an unresponsive requester holds dealer quotes locked until individual `ValidUntilTime` values expire; a venue with tight quote-validity windows may want to bound this |
| NEGOTIATING → EXECUTED (direct HitLift) | Allowed against any non-countered dealer's ACTIVE_TRADEABLE quote | The counter targets only one dealer; other quotes remain live and are still executable by the requester |
| NEGOTIATING → CANCELLED | QuoteCancel (35=Z) or QuoteRespType=Pass while NEGOTIATING cancels the RFQ | Consistent with cancel semantics in all other non-terminal states |
| Pre-trade validation | Shared `PreTradeValidator` pipeline; RF-1..RF-6 added as new section | Avoids duplicating participation and authorization logic |

## RFQ Command and Event Flow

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

    Commands -->|"Transport&lt;RfqCommand, RfqEvent&gt;"| RFQEngine["RFQ Engine (market-rfq)"]

    subgraph Events["RfqEvent (outbound)"]
        EV1["DEALER_INVITED → QuoteStatusReport (dealer)"]
        EV2["QUOTE_ACK → QuoteStatusReport (35=AI) to dealer"]
        EV3["QUOTE_REJECTED → QuoteRequestReject (35=AG) to dealer"]
        EV4["QUOTE_EXPIRED_EARLY → QuoteStatusReport to dealer"]
        EV5["QUOTES_PRESENTED → QuoteStatusReport x N to requester"]
        EV6["TRADE_EXECUTED → ExecutionReport to requester + winner"]
        EV7["NON_WINNER_NOTIFY → QuoteResponse DONE_AWAY or QuoteStatusReport"]
        EV8["RFQ_EXPIRED → QuoteStatusReport to requester"]
        EV9["RFQ_CANCELLED → QuoteStatusReport to all active-quote dealers"]
        EV10["TRADE_EXECUTED → market data layer → trade print"]
        EV11["COUNTER_RECEIVED → QuoteResponse (35=AJ, RespType=2) to targeted dealer"]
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
    RFQEngine --> EV11
```

## Implementation Approach

- **`RfqEngine`** — top-level; owns the `RfqCommandConsumer` loop; dispatches each command to an `RfqProcessor` keyed on `rfqId`
- **`RfqProcessor`** — per-RFQ state machine managing OPEN → QUOTES_PRESENTED → NEGOTIATING → EXECUTED | EXPIRED | CANCELLED; delegates to sub-components below
- **`RfqRegistry`** — `LongHashMap<RfqProcessor>` mapping `rfqId → RfqProcessor`; entries removed on terminal state
- **`QuoteWindowManager`** — holds the active `QuoteWindowStrategy`; fires window-close signals; timer-based strategies use `PriorityQueue<(expiryTime, rfqId)>` on a dedicated timer thread
- **`QuoteCollector`** — maintains per-RFQ quote set including per-dealer state (ACTIVE_INDICATIVE, ACTIVE_TRADEABLE, PASSED, WITHDRAWN, QUOTE_EXPIRED); handles add, replace, withdraw, and pass; enforces Q-S-1..Q-S-6
- **`PerQuoteExpiryMonitor`** — `PriorityQueue<(validUntilTime, quoteId, rfqId)>` on the same timer thread as `QuoteWindowManager`; fires `QUOTE_EXPIRED_EARLY` events for quotes whose `ValidUntilTime` expires before the window closes
- **`QuoteTypeEnforcer`** — validates `QuoteType` (tag 537) on incoming `Quote` messages per QT-1; assigns the configured default if absent and `require-dealer-specification=false`
- **`QuoteSelector`** — applies the active `QuoteSelectionStrategy`; ranks `ACTIVE_TRADEABLE` quotes first, appends `ACTIVE_INDICATIVE` quotes
- **`AnonymizationFilter`** — applies the active `AnonymizationStrategy`; maintains a `quoteId → dealerSessionId` map for post-trade disclosure
- **`DealerRouter`** — resolves eligible dealers from per-instrument allowlist or global DEALER set; sends `DEALER_INVITED` events
- **`RfqTradeReporter`** — on `TRADE_EXECUTED`, emits `RfqTradeEvent` to market data transport and `LastTradePriceUpdate` to session layer
- **`RfqCommandConsumer`** — `MpscArrayQueue` consumer from the session layer transport
- **`RfqEventPublisher`** — sends `RfqEvent` messages back to session layer via per-session `SpscArrayQueue`

**Outbound field note:** All outbound `QuoteStatusReport` (35=AI) messages include `QuoteReqID` (tag 131), echoing the value from the original `QuoteRequest`. This is a required field per FIX 4.4 for correlating quote lifecycle messages back to the originating request. The `RfqProcessor` stores the `QuoteReqID` from the `NEW_RFQ` command and propagates it on every outbound event that maps to a `QuoteStatusReport`.

**Pluggable interfaces (all in `market-api`):**
- `QuoteWindowStrategy` — `boolean shouldCloseWindow(RfqSession rfq, RfqCommand incomingQuote)` + `Instant windowExpiry(RfqSession rfq)`
- `QuoteSelectionStrategy` — `List<Quote> rank(List<Quote> quotes, RfqRequest request)`
- `AnonymizationStrategy` — `Quote anonymize(Quote quote)` and `String revealDealer(long quoteId)`

**Config additions:**

```yaml
market:
  rfq:
    enabled: true
    fix-port: 9879                   # FIX 4.4 RFQ acceptor port (separate from order entry)
    quote-window:
      default-type: TIMER            # TIMER | MIN_DEALER | REQUESTER_CLOSE | FIRST_RESPONSE
      timer-seconds: 30
      max-timer-seconds: 120         # hard cap on requester-supplied ExpireTime
      min-dealer-count: 2            # for MIN_DEALER strategy
    quote-type:
      require-dealer-specification: false   # true = Quote must include QuoteType tag
      default: TRADEABLE             # INDICATIVE | TRADEABLE (applied when absent and not required)
    quote-selection:
      strategy: BEST_PRICE           # BEST_PRICE | BEST_PRICE_AND_SIZE | WEIGHTED
    anonymization:
      strategy: ANONYMOUS            # FULL_DISCLOSURE | ANONYMOUS | POST_TRADE
    execution-mode: EXPLICIT         # EXPLICIT | AUTO_BEST
    allow-dealer-quote-update: true
    allow-negotiation: false
    negotiation-timeout-seconds: 0   # 0 = disabled; window timer is sole backstop. Positive value = separate per-counter timeout
    selection-timeout-seconds: 0     # 0 = disabled; no timer in QUOTES_PRESENTED. Positive value = max seconds requester may hold quotes before forced EXPIRED
    done-away-notification: false    # true = QuoteResponse DONE_AWAY; false = QuoteStatusReport Expired

market:
  instruments:
    - id: 1
      symbol: AAPL
      trading-mode: BOTH             # ORDER | RFQ | BOTH
      rfq:
        quote-window-type: TIMER     # per-instrument override; omit to use global
        dealers:                     # optional allowlist; omit for all DEALER participants
          - DEALER_A
          - DEALER_B
```

## High Availability (Topology B/C)

The RFQ engine uses the same warm-standby pattern as the matching layer to achieve zero-downtime redeployment.

### RFQ Sequencer

A dedicated **RFQ Sequencer** instance (a separate deployment of `market-sequencer`) sits between the session layer and the RFQ engine. It is completely separate from the matching-layer sequencer — different process, different Chronicle Queue log, different shard namespace. Both primary and standby `RfqEngine` processes tail the same RFQ sequencer log via `SequencerLogTransport`.

The RFQ sequencer is schema-agnostic: it treats `RfqCommand` payloads as opaque byte blobs, prepends a sequence number, and appends the frame to the log. Changes to the `RfqCommand` schema require no change to the RFQ sequencer.

### Timer Synthetic Commands

The RFQ engine has several timer-driven events (quote window close W-1..W-4, per-quote `ValidUntilTime` expiry). These are handled with the same pattern used for stop order triggers in the matching layer:

- **Primary role**: arms timers using absolute epoch timestamps. When a timer fires, the primary submits a synthetic `RfqCommand` (e.g. `WINDOW_EXPIRED`, `QUOTE_EXPIRED`) to the RFQ sequencer, then advances the RFQ or quote state.
- **Standby role**: arms the same timers (from absolute epoch timestamps recorded in the log when the timer was set). When a timer fires on the standby, the standby **does not submit** a synthetic command — it records the timer as `FIRED_PENDING` and waits for the primary's synthetic command to arrive in the log.
- **On lease acquisition**: any timers in `FIRED_PENDING` state are submitted to the sequencer immediately before processing further log entries. The `RfqProcessor` state machine provides idempotency: if the previous primary had already submitted the synthetic command before crashing, the duplicate is rejected because the RFQ session is already in the terminal or later state.

### Timer Re-arm on Standby

Every timer deadline (window close time, `ValidUntilTime`) is recorded in the RFQ sequencer log as an absolute epoch timestamp at the moment the timer is set (i.e. when the `NEW_RFQ` command or `SUBMIT_QUOTE` command is processed). The standby re-arms its local timer scheduler from these absolute timestamps. This eliminates any dependency on the wall-clock at the time the standby started tailing.

### Lease and Outbound Connections

- The same `LeaseManager` interface is used: `InMemoryLeaseManager` in Topology A, `EtcdLeaseManager` in Topology B/C. The lease key is namespaced separately from the matching-layer lease (e.g. `market/rfq/lease/shard-0`).
- The standby RFQ engine pre-establishes outbound `Transport<RfqEvent>` connections to all session layer endpoints at standby startup. On lease acquisition, event routing begins immediately with no setup delay.
- Standby lag (distance behind primary in the RFQ sequencer log) is monitored as a metric.

### Rolling Update Sequence

See [../../system/architecture.md](../../system/architecture.md) §3.10 for the full three-phase sequence diagram. Summary:

**Phase 0 (Standby warmup):** Deploy the RFQ standby. It tails the RFQ sequencer log from the beginning, reconstructs `RfqRegistry` state, re-arms all timers from absolute epoch timestamps in the log, and pre-establishes outbound connections. Once lag is within the configured bound, the standby is ready for promotion.

**Phase 1 (Planned handoff):** Operator initiates handoff. The primary flushes any `FIRED_PENDING` timers by submitting their synthetic commands to the RFQ sequencer. Primary releases the lease. Standby acquires the lease, submits any remaining `FIRED_PENDING` timers (idempotent), and begins producing events. FIX 4.4 client connections are uninterrupted. The old primary is updated and restarted as the new standby.

**Phase 2 (Unplanned failover):** Primary crashes. After the etcd lease TTL, the standby acquires the lease, submits `FIRED_PENDING` timers, and resumes from the current log tail. FIX 4.4 clients reconnect and resynchronise via standard FIX sequence number exchange. All in-flight RFQ sessions that the standby had already replicated are preserved.

**JDBC seed data:**

```sql
INSERT INTO market_config_properties VALUES ('market.rfq.enabled', 'true');
INSERT INTO market_config_properties VALUES ('market.rfq.fix-port', '9879');
INSERT INTO market_config_properties VALUES ('market.rfq.quote-window.default-type', 'TIMER');
INSERT INTO market_config_properties VALUES ('market.rfq.quote-window.timer-seconds', '30');
INSERT INTO market_config_properties VALUES ('market.rfq.quote-window.max-timer-seconds', '120');
INSERT INTO market_config_properties VALUES ('market.rfq.quote-type.require-dealer-specification', 'false');
INSERT INTO market_config_properties VALUES ('market.rfq.quote-type.default', 'TRADEABLE');
INSERT INTO market_config_properties VALUES ('market.rfq.quote-selection.strategy', 'BEST_PRICE');
INSERT INTO market_config_properties VALUES ('market.rfq.anonymization.strategy', 'ANONYMOUS');
INSERT INTO market_config_properties VALUES ('market.rfq.execution-mode', 'EXPLICIT');
INSERT INTO market_config_properties VALUES ('market.rfq.allow-dealer-quote-update', 'true');
INSERT INTO market_config_properties VALUES ('market.rfq.allow-negotiation', 'false');
INSERT INTO market_config_properties VALUES ('market.rfq.negotiation-timeout-seconds', '0');
INSERT INTO market_config_properties VALUES ('market.rfq.selection-timeout-seconds', '0');
INSERT INTO market_config_properties VALUES ('market.rfq.done-away-notification', 'false');
```
