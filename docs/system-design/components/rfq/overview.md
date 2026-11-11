# RFQ (market-rfq) — Overview

> Responsibilities, boundaries, and interfaces for the RFQ component.

---

## 1. Responsibility

Receive `RfqCommand` messages from the session layer, manage the RFQ lifecycle state machine, collect and rank dealer quotes via pluggable strategies, anonymize dealer identities, execute selected trades, and publish trade prints to the market data layer.

## 2. Interfaces

### Provided

| Interface | Description |
|-----------|-------------|
| `RfqEngine` | Top-level entry point; owns the `RfqCommandConsumer` loop; dispatches each `RfqCommand` to the appropriate `RfqProcessor` |
| `RfqEvent` producer | Sends `RfqEvent` messages back to the session layer via per-session `SpscArrayQueue` |
| `RfqTradeEvent` producer | On `TRADE_EXECUTED`, emits trade events to the market data transport |
| `LastTradePriceUpdate` producer | Updates the RFQ venue slot in `LastTradePriceCache` with the RFQ executed price (segmented from the CLOB slot to prevent RFQ fills from triggering CLOB stop orders) |

### Consumed

| Interface | Provider | Description |
|-----------|----------|-------------|
| `Transport<RfqCommand, RfqEvent>` | Transport layer | Receives `RfqCommand` messages from the session layer via `MpscArrayQueue` |
| `QuoteWindowStrategy` | Configured at startup | Determines when the quote window closes |
| `QuoteSelectionStrategy` | Configured at startup | Determines how quotes are ranked |
| `AnonymizationStrategy` | Configured at startup | Determines how dealer identities are anonymized |

## 3. Boundaries

- **Owns:** RFQ lifecycle state machine, quote collection and validation, quote window management, quote selection and ranking, dealer identity anonymization, RFQ trade execution, RFQ trade reporting
- **Does not own:** FIX session management, CLOB matching logic, order book state, stop list triggering (RFQ executed prices are segmented from CLOB prices)

## 4. Internal Structure

| Component | Responsibility |
|-----------|---------------|
| `RfqEngine` | Top-level entry point; owns the `RfqCommandConsumer` loop; dispatches each `RfqCommand` to the appropriate `RfqProcessor` |
| `RfqProcessor` | Per-RFQ state machine; orchestrates window management, quote collection, selection, anonymization, and execution for a single RFQ session |
| `RfqRegistry` | Active RFQ index: `rfqId` to `RfqProcessor`; entries removed on terminal state |
| `DealerRouter` | Resolves the set of eligible dealers for an incoming `QuoteRequest` from the per-instrument dealer list or global DEALER participant set; emits dealer invitation events |
| `QuoteWindowManager` | Holds the active `QuoteWindowStrategy`; fires window-close signals; timer-based strategies use a `PriorityQueue<(expiryTime, rfqId)>` on a dedicated timer thread |
| `PerQuoteExpiryMonitor` | Monitors per-quote `ValidUntilTime` expiry for active quotes; fires a `QuoteExpired` timer command when a quote's validity window elapses, before window close or, under quote life `PAST_CLOSE` (T-0361), after it, its timer armed at most `max-timer-seconds` ahead and again until then; runs on the same timer thread as `QuoteWindowManager`. |
| `QuoteCollector` | Maintains per-RFQ quote set; handles add, replace (if configured), withdraw, pass, and per-quote expiry; enforces Q-S-1..Q-S-6 |
| `QuoteTypeEnforcer` | Validates `QuoteType` (tag 537) on incoming `Quote` messages per QT-1; assigns the configured default when absent and `require-dealer-specification=false` |
| `QuoteSelector` | Applies the active `QuoteSelectionStrategy` to produce a ranked `List<Quote>` when the window closes |
| `AnonymizationFilter` | Applies the active `AnonymizationStrategy` before forwarding quotes to the requester; maintains a `quoteId` to `dealerSessionId` mapping for post-trade disclosure |
| `RfqCommandConsumer` | `MpscArrayQueue` consumer reading `RfqCommand` messages from the session layer transport |
| `RfqEventPublisher` | Sends `RfqEvent` messages back to the session layer; uses per-session `SpscArrayQueue` for session-targeted events (same pattern as `MatchingEvent` dispatch) |
| `RfqTradeReporter` | On `TRADE_EXECUTED`, emits `RfqTradeEvent` to the market data transport and sends a `LastTradePriceUpdate` event to the session layer |
| `RfqProcessorPool` | Fixed-capacity `ArrayDeque<RfqProcessor>` pool; sized by `market.rfq.max-concurrent-rfqs`; claimed on `NEW_RFQ` arrival, returned on terminal state; rejects with `QuoteRequestReject` on exhaustion |

### Pluggable Strategy Interfaces (defined in market-api)

| Interface | Implementations |
|-----------|----------------|
| `QuoteWindowStrategy` | `TimerWindowStrategy`, `MinDealerWindowStrategy`, `RequesterControlledStrategy`, `FirstResponseStrategy` |
| `QuoteSelectionStrategy` | `BestPriceStrategy`, `BestPriceAndSizeStrategy`, `WeightedStrategy` |
| `AnonymizationStrategy` | `FullDisclosureStrategy`, `AnonymousStrategy`, `PostTradeDisclosureStrategy` |

## 5. Key Invariants

- One consumer thread processes all `RfqCommand` messages sequentially (single-threaded access to all `RfqProcessor` instances)
- `QuoteWindowManager` timer thread signals window-close events via a dedicated queue; the consumer thread reads and processes them in-order
- `RfqEventPublisher` writes events to per-session queues asynchronously; session threads read from these queues independently
- The RFQ consumer thread must not allocate heap objects per `RfqCommand` in Topology B/C (same principle as N-03 for the matching engine, though RFQ latency requirements are less strict). Specific measures:
  - **`RfqProcessor` pooling:** A fixed-size pool of `RfqProcessor` instances is pre-allocated at startup. When a `QuoteRequest` arrives, an `RfqProcessor` is claimed from the pool; when the RFQ reaches a terminal state (`EXECUTED`, `EXPIRED`, `CANCELLED`), the processor is reset and returned. Pool size is bounded by `market.rfq.max-concurrent-rfqs` (default: 1024). If the pool is exhausted, the `QuoteRequest` is rejected with `QuoteRequestReject` (35=AG), `Text="RFQ capacity exceeded"`.
  - **`QuoteCollector` pooling:** Each `RfqProcessor` owns a `QuoteCollector` that is reset (not re-created) between sessions. Internal quote storage uses pre-allocated arrays sized to `market.rfq.max-dealers`.
  - **`AnonymizationFilter`'s `quoteId` to `dealerSessionId` map** uses `LongHashMap` (Agrona) to avoid boxed `Long` keys.
  - **`RfqEvent` flyweight reuse:** Outbound events are written to pre-allocated `DirectBuffer`s (same pattern as `MatchingEvent`); no per-event heap allocation.
  - **Timer signals** are delivered as pre-allocated `RfqCommand` objects from a per-thread pool; no allocation on the timer thread.

## 6. Dependencies

| Dependency | Type | Notes |
|-----------|------|-------|
| `market-api` | Compile | Domain types, interfaces, pluggable strategy interfaces (`QuoteWindowStrategy`, `QuoteSelectionStrategy`, `AnonymizationStrategy`) |
| JCTools | Runtime | `MpscArrayQueue` (inbound), `SpscArrayQueue` (outbound per-session) |
| Agrona | Runtime | `LongHashMap` for allocation-free anonymization mapping |
