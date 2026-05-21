# Component: market-rfq

## Responsibilities

- Receive `RfqCommand` messages from the session layer via `Transport<RfqCommand, RfqEvent>`
- Manage the RFQ lifecycle state machine (OPEN → QUOTES_PRESENTED → NEGOTIATING → EXECUTED | EXPIRED | CANCELLED)
- Route `QuoteRequest` invitations to eligible dealers
- Collect, validate, and store dealer quote submissions, updates, and withdrawals
- Close the quote window according to the active `QuoteWindowStrategy`
- Rank quotes using the active `QuoteSelectionStrategy`
- Anonymize dealer identities using the active `AnonymizationStrategy` before forwarding to requesters
- Execute the selected trade and emit `RfqEvent(TRADE_EXECUTED)` to both parties
- Publish trade prints to the market data layer
- Update the RFQ venue slot in `LastTradePriceCache` with the RFQ executed price (segmented from the CLOB slot to prevent RFQ fills from triggering CLOB stop orders)

## Component Breakdown

| Component | Responsibility |
|-----------|---------------|
| `RfqEngine` | Top-level entry point; owns the `RfqCommandConsumer` loop; dispatches each `RfqCommand` to the appropriate `RfqProcessor` |
| `RfqProcessor` | Per-RFQ state machine; orchestrates window management, quote collection, selection, anonymization, and execution for a single RFQ session |
| `RfqRegistry` | Active RFQ index: `rfqId → RfqProcessor`; entries removed on terminal state |
| `DealerRouter` | Resolves the set of eligible dealers for an incoming `QuoteRequest` from the per-instrument dealer list or global DEALER participant set; emits dealer invitation events |
| `QuoteWindowManager` | Holds the active `QuoteWindowStrategy`; fires window-close signals; timer-based strategies use a `PriorityQueue<(expiryTime, rfqId)>` on a dedicated timer thread |
| `QuoteCollector` | Maintains per-RFQ quote set; handles add, replace (if configured), and withdraw; enforces Q-S-1..Q-S-4 |
| `QuoteSelector` | Applies the active `QuoteSelectionStrategy` to produce a ranked `List<Quote>` when the window closes |
| `AnonymizationFilter` | Applies the active `AnonymizationStrategy` before forwarding quotes to the requester; maintains a `quoteId → dealerSessionId` mapping for post-trade disclosure |
| `RfqCommandConsumer` | `MpscArrayQueue` consumer reading `RfqCommand` messages from the session layer transport |
| `RfqEventPublisher` | Sends `RfqEvent` messages back to the session layer; uses per-session `SpscArrayQueue` for session-targeted events (same pattern as `MatchingEvent` dispatch) |
| `RfqTradeReporter` | On `TRADE_EXECUTED`, emits `RfqTradeEvent` to the market data transport and sends a `LastTradePriceUpdate` event to the session layer |

## Pluggable Strategy Interfaces (defined in market-api)

| Interface | Implementations |
|-----------|----------------|
| `QuoteWindowStrategy` | `TimerWindowStrategy`, `MinDealerWindowStrategy`, `RequesterControlledStrategy`, `FirstResponseStrategy` |
| `QuoteSelectionStrategy` | `BestPriceStrategy`, `BestPriceAndSizeStrategy`, `WeightedStrategy` |
| `AnonymizationStrategy` | `FullDisclosureStrategy`, `AnonymousStrategy`, `PostTradeDisclosureStrategy` |

## Threading Model

`market-rfq` follows the same threading model as `market-matching`:
- One consumer thread processes all `RfqCommand` messages sequentially (single-threaded access to all `RfqProcessor` instances)
- `QuoteWindowManager` timer thread signals window-close events via a dedicated queue; the consumer thread reads and processes them in-order
- `RfqEventPublisher` writes events to per-session queues asynchronously; session threads read from these queues independently

## Allocation-Free Constraints (N-10)

The RFQ consumer thread must not allocate heap objects per `RfqCommand` in Topology B/C (same principle as N-03 for the matching engine, though RFQ latency requirements are less strict). Specific measures:

- **`RfqProcessor` pooling:** A fixed-size pool of `RfqProcessor` instances is pre-allocated at startup. When a `QuoteRequest` arrives, an `RfqProcessor` is claimed from the pool; when the RFQ reaches a terminal state (`EXECUTED`, `EXPIRED`, `CANCELLED`), the processor is reset and returned. Pool size is bounded by `market.rfq.max-concurrent-rfqs` (default: 1024). If the pool is exhausted, the `QuoteRequest` is rejected with `QuoteRequestReject` (35=AG), `Text="RFQ capacity exceeded"`.
- **`QuoteCollector` pooling:** Each `RfqProcessor` owns a `QuoteCollector` that is reset (not re-created) between sessions. Internal quote storage uses pre-allocated arrays sized to `market.rfq.max-dealers`.
- **`AnonymizationFilter`'s `quoteId → dealerSessionId` map** uses `LongHashMap` (Agrona) to avoid boxed `Long` keys.
- **`RfqEvent` flyweight reuse:** Outbound events are written to pre-allocated `DirectBuffer`s (same pattern as `MatchingEvent`); no per-event heap allocation.
- **Timer signals** are delivered as pre-allocated `RfqCommand` objects from a per-thread pool; no allocation on the timer thread.
