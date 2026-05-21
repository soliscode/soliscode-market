# Electronic Market — Error Model

> Error categories, hierarchy, propagation rules, and protocol mapping. For FIX error codes and protocol contracts, see [../../design/system/api-contracts.md](../../design/system/api-contracts.md). For class locations, see [../reference/java-conventions.md](../reference/java-conventions.md).

---

## 1. Error Categories

| Category | Description | Example |
|----------|-------------|---------|
| Programming error | Bug in the code -- should never happen in production; triggers fail-fast assertion | Queue sizing bug (`SpscArrayQueue.offer()` returns false on outbound queue), null argument to internal method, crossed book invariant violation |
| Business error | Valid request that violates a domain rule; expected operational outcome | Order rejected for price outside band, unknown instrument, insufficient liquidity, self-match prevention triggered, duplicate ClOrdID |
| Infrastructure error | External dependency failure | Chronicle Queue I/O error, database unreachable, transport connection lost, etcd lease expired |
| Validation error | Malformed or out-of-bounds input at trust boundary | Missing required FIX field, invalid enum value, negative price, invalid TimeInForce for order type |

## 2. Error Hierarchy

The system uses a hybrid error model: exceptions for cold-path errors and return codes for hot-path errors.

### Cold-Path Exception Hierarchy

| Type | Parent | Category | Description |
|------|--------|----------|-------------|
| `MarketException` | `RuntimeException` | Base | Root of the project exception hierarchy; unchecked |
| `ValidationException` | `MarketException` | Validation | Invalid input at the FIX trust boundary; carries `OrdRejReason` |
| `BusinessRejectException` | `MarketException` | Business | Domain rule violation caught at the session layer (pre-trade); carries `OrdRejReason` and human-readable `Text` |
| `ConfigurationException` | `MarketException` | Infrastructure | Invalid or missing configuration; thrown by `MarketConfigValidator` at startup |
| `PersistenceException` | `MarketException` | Infrastructure | Chronicle Queue or database I/O failure; wraps the underlying cause |
| `TransportException` | `MarketException` | Infrastructure | Transport connection failure; triggers Spring Retry reconnection |
| `RecoveryException` | `MarketException` | Infrastructure | Snapshot load or log replay failure; prevents startup |

### Hot-Path Return Codes

On the matching thread's critical path, errors are never thrown. The matching engine returns result codes via pre-allocated result objects.

| Type | Values | Used By |
|------|--------|---------|
| `MatchingEvent.execType` | `REJECTED` (4) | Returned when matching engine rejects an order (no liquidity for market order, pool exhausted, self-match) |
| `MatchingEvent` fields | `leavesQty`, `cumQty` set to reflect rejection state | Caller checks `execType` to determine outcome |

The matching engine never throws exceptions during order processing. All rejection outcomes are communicated through the same `MatchingEvent` mechanism used for successful operations.

## 3. Error Codes

### Order Rejection Reasons (OrdRejReason, FIX tag 103)

| Code | Name | Category | When This Occurs | Protocol Mapping |
|------|------|----------|-----------------|-----------------|
| 0 | Broker option | Business | General rejection; catch-all for business-rule violations not covered by specific codes | `ExecutionReport(ExecType=Rejected, OrdRejReason=0)` |
| 1 | Unknown symbol | Validation | Instrument symbol not found in config or not in session's instrument allowlist | `ExecutionReport(ExecType=Rejected, OrdRejReason=1)` |
| 2 | Exchange closed | Business | Market state is CLOSED; trading hours not active | `ExecutionReport(ExecType=Rejected, OrdRejReason=2)` |
| 3 | Order exceeds limit | Business | Pre-trade validation failure: price outside band, quantity exceeds limit, min quantity invalid | `ExecutionReport(ExecType=Rejected, OrdRejReason=3)` |
| 4 | Too late to enter | Business | Order arrived after market close or cutoff | `ExecutionReport(ExecType=Rejected, OrdRejReason=4)` |
| 5 | Unknown order | Business | Referenced order not found (for Cancel or CancelReplace) | `ExecutionReport(ExecType=Rejected, OrdRejReason=5)` |
| 99 | Other | Business/Infra | Unclassified rejection; `Text` field (tag 58) provides details (e.g., "Throttled -- internal queue full", "Order pool exhausted") | `ExecutionReport(ExecType=Rejected, OrdRejReason=99)` |

### Cancel Rejection Reasons (CxlRejReason, FIX tag 102)

| Code | Name | Category | When This Occurs | Protocol Mapping |
|------|------|----------|-----------------|-----------------|
| 0 | Too late to cancel | Business | Order already filled or in terminal state | `OrderCancelReject(CxlRejReason=0)` |
| 1 | Unknown order | Business | Cancel target not found in `OrderContextStore` | `OrderCancelReject(CxlRejReason=1)` |
| 3 | Order already in pending status | Business | A CancelReplaceRequest is already pending for this order (`pendingReplace=true`) | `OrderCancelReject(CxlRejReason=3)` |

### Admin API Error Codes (AdminResponse.status)

| Code | Name | Category | When This Occurs | Protocol Mapping |
|------|------|----------|-----------------|-----------------|
| 0 | `OK` | Success | Command succeeded | REST: `HTTP 200`; FIX: `UserResponse` with result payload |
| 1 | `ERROR` | Infrastructure | Unexpected internal failure (bug or infrastructure). Never used for expected business conditions | REST: `HTTP 500`; FIX: `UserResponse` with error payload |
| 2 | `INVALID_STATE` | Business | Operation semantically invalid for target's current state (e.g., halt already-halted instrument) | REST: `HTTP 409`; FIX: `UserResponse` with descriptive payload |
| 3 | `NOT_FOUND` | Business | Target instrument, session, firm, or account does not exist | REST: `HTTP 404`; FIX: `UserResponse` with descriptive payload |
| 4 | `TIMEOUT` | Infrastructure | Target process did not respond within `market.admin.transport.timeout-ms` | REST: `HTTP 504`; FIX: `UserResponse` with timeout payload |
| 5 | `NOT_LEADER` | Infrastructure | Command sent to a passive standby process (Topology B/C). Operator must route to primary | REST: `HTTP 503`; FIX: `UserResponse` with redirect payload |
| 6 | `UNAUTHORIZED` | Validation | Caller lacks required credentials or CompID not in authorized list | REST: `HTTP 401`; FIX: `BusinessMessageReject` (35=j, BusinessRejectReason=6) |
| 7 | `BAD_REQUEST` | Validation | Malformed request: missing required field, invalid enum value, or unparseable input | REST: `HTTP 400`; FIX: `Reject` (35=3) |
| 8 | `RATE_LIMITED` | Validation | Admin command rate limit exceeded (`market.admin.command-rate-limit` per second per connection). Kill switch and read-only queries exempt | REST: `HTTP 429`; FIX: `BusinessMessageReject` (35=j, Text="Admin command rate limit exceeded") |

### RFQ-Specific Error Codes

| Code | Name | Category | When This Occurs | Protocol Mapping |
|------|------|----------|-----------------|-----------------|
| QuoteStatus=5 | Quote rejected | Business | Dealer's quote fails RFQ engine validation (invalid price, wrong instrument, RFQ not in OPEN state) | `QuoteStatusReport(35=AI, QuoteStatus=5)` |
| BusinessRejectReason=4 | Application not available | Infrastructure | RFQ command queue full | `BusinessMessageReject(35=j, BusinessRejectReason=4, Text="RFQ queue full")` |

### IOC/FOK Cancel/Replace Rejection

When a `CancelReplaceRequest` or `CancelRequest` arrives for an IOC or FOK order, the session layer checks the order status. Since IOC/FOK orders resolve immediately (fill or cancel), they are always in a terminal state by the time a modify/cancel arrives:

- Response: `OrderCancelReject(CxlRejReason=0, Text="Too late")` without forwarding to the matching queue

## 4. Propagation Rules

| Layer / Module | Behavior | Rationale |
|---------------|----------|-----------|
| **Session layer** (`market-session`) | Catches `ValidationException` and `BusinessRejectException` from `FIXTranslator` and `PreTradeValidator`; translates to FIX `ExecutionReport(ExecType=Rejected)` or `OrderCancelReject`; never propagates exceptions to the matching layer | Trust boundary; all client-facing error reporting happens here |
| **Matching engine** (`market-matching`) | Returns rejection via `MatchingEvent` with `execType=REJECTED` -- never throws on the hot path; programming errors (crossed book, pool sizing bug) trigger fail-fast assertion (`IllegalStateException`) that terminates the process | Hot path must not allocate; fail-fast for programming errors ensures bugs are caught immediately |
| **RFQ engine** (`market-rfq`) | Returns rejection via `RfqEvent` with appropriate status code -- same pattern as matching engine | Single-threaded; allocation-free on hot path |
| **Transport layer** (`market-transport`) | Throws `TransportException` on connection failures; Spring Retry handles reconnection with exponential backoff | Transport failures are infrastructure errors handled by the application layer |
| **Application layer** (`market-app`) | Catches `ConfigurationException` at startup and fails the process; catches infrastructure errors at runtime, logs, and triggers graceful shutdown if unrecoverable | Fail-fast on config; graceful degradation on infrastructure errors |
| **Audit layer** (`market-audit`) | Logs errors internally; never propagates to other layers; drops events on queue overflow with counter increment | Off-critical-path; audit failures must not affect order processing |

### Error Propagation Flow

```
FIX Client → SessionHandler → FIXTranslator → PreTradeValidator
                                  ↓ (validation/business error)
                              catch → build FIX Reject response → send to client
                                  ↓ (valid command)
                              enqueue to MPSC → Matching Engine
                                                    ↓ (rejection)
                                              MatchingEvent(execType=REJECTED) via SPSC
                                                    ↓
                              ExecutionReportBuilder → FIX ExecutionReport(Rejected) → client
```

## 5. Hot-Path Error Handling

| Mechanism | Description |
|-----------|-------------|
| `MatchingEvent.execType` field | Matching methods set `execType=REJECTED` in the pre-allocated `MatchingEvent` -- no exception thrown, no object allocated. The event is enqueued to the per-session SPSC queue like any other event. |
| Queue `offer()` return value | If MPSC `offer()` returns `false`, the session thread immediately sends a rejection to the client without forwarding to matching. No retry, no allocation. |
| Fail-fast assertions | Programming errors (outbound SPSC overflow, crossed book) trigger `IllegalStateException` which terminates the matching thread and the process. These represent bugs that must be fixed -- not handled gracefully. |
| `OrderManager` pool exhaustion | When `order-state-pool-size` is exhausted, the matching engine rejects the order with `execType=REJECTED`. No allocation for the rejection. Policy configurable: `REJECT` (return rejection event) or `THROW` (fail-fast, terminate process). |

### Self-Match Prevention on Hot Path

When SMP is configured and a self-match is detected, the matching engine does not throw. Instead:

- `CANCEL_AGGRESSIVE`: The aggressing order is rejected (`execType=REJECTED`); the resting order is untouched
- `CANCEL_RESTING`: The resting order is cancelled (`execType=CANCELLED`); the aggressing order continues matching
- `CANCEL_BOTH`: Both orders are cancelled/rejected

All outcomes are communicated via pre-allocated `MatchingEvent` objects with no heap allocation.

## 6. Error Reporting

| Channel | What is Reported | Detail Level |
|---------|-----------------|-------------|
| FIX protocol response | Business rejects (`ExecutionReport`, `OrderCancelReject`, `BusinessMessageReject`, `Reject`) | Error code + human-readable `Text` field (tag 58) |
| Structured log | All errors; stack traces for programming and infrastructure errors | Full context (thread, timestamp, topology, instrumentId, sessionId) |
| Agrona off-heap counters | Error counts by category: `matching.orders.rejected`, `queue.inbound.overflow`, `queue.outbound.overflow`, `queue.audit.overflow`, `queue.rfq.overflow` | Count only; exported to Micrometer by `MetricsReporter` |

### FIX Reject Message (MsgType=3)

Sent for malformed or unrecognised messages that fail QuickFIX/J protocol validation. These are not business errors -- they indicate a client implementation bug or network corruption.

### BusinessMessageReject (MsgType=j)

Sent when a valid FIX message is received on a session type that does not support it (e.g., `NewOrderSingle` on a market-data session, or `MarketDataRequest` on an order-entry session). Also sent when the RFQ command queue is full.

### Error Metrics

All error counts are collected via Agrona off-heap counters (allocation-free) and bridged to Micrometer by the `MetricsReporter`. Prometheus/StatsD dashboards can alert on rejection rates, queue overflow rates, and infrastructure error counts.
