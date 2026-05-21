# Electronic Market — Context and Scope

> System boundary, actors, and external integrations.

---

## 1. System Context

The Electronic Market is a production-grade order matching system that accepts order flow and quote requests from participants over the FIX 4.4 protocol, matches orders using a pluggable matching engine (CLOB as the first implementation), supports RFQ workflows via a pluggable RFQ engine, and publishes execution reports and market data back to participants over FIX. The system supports multiple configurable instruments from the start, each with its own independent order book. It is designed for low latency, high throughput, and horizontal scalability, with three deployment topologies selectable by configuration.

## 2. Actors

| Actor | Type | Description |
|-------|------|-------------|
| Trader / Participant | Human / System | Submits orders and quote requests via FIX order-entry sessions; receives execution reports |
| Dealer | Human / System | Responds to RFQ quote requests from participants; submits quotes via FIX |
| Market Data Subscriber | System | Connects to the market data port (separate from order entry) to receive depth-of-book snapshots and incremental updates |
| Drop Copy Consumer | System | Read-only FIX session(s) receiving copies of all execution reports for a firm; used by compliance, risk, and back-office systems |
| Operator | Human | Manages the system via the admin API — halt, resume, kill switch, circuit breaker override, instrument state transitions, trade bust/correction, end-of-day processing |

## 3. External Integrations

| System | Direction | Protocol / Interface | Description |
|--------|-----------|---------------------|-------------|
| FIX Order Entry Clients | Bidirectional | FIX 4.4 (Port A) | Participants submit orders and receive execution reports |
| FIX Market Data Subscribers | Outbound | FIX 4.4 (Port B) | Market depth snapshots and incremental book updates broadcast to subscribers |
| FIX Drop Copy Sessions | Outbound | FIX 4.4 | Read-only copy of execution reports for compliance, risk, and back-office |
| FIX RFQ Dealer Sessions | Bidirectional | FIX 4.4 | Dealers receive quote requests and submit quotes |
| Operator Admin Interface | Inbound | FIX admin session, REST, or CLI | Operator commands for system management |
| Prometheus / StatsD | Outbound | Prometheus pull / StatsD push | Metrics export — latency, throughput, queue health, JVM/GC, business/book state, error rates |
| Clearing / Settlement | Outbound | File-based | End-of-day position calculation, settlement file generation, and clearing submission |

## 4. Context Diagram

```mermaid
graph TD
    trader["Trader / Participant"] -->|"FIX 4.4 orders, cancels, RFQs"| system["Electronic Market"]
    dealer["Dealer"] -->|"FIX 4.4 quotes"| system
    system -->|"FIX 4.4 execution reports"| trader
    system -->|"FIX 4.4 execution reports"| dealer
    system -->|"FIX 4.4 market data"| mdsub["Market Data Subscriber"]
    system -->|"FIX 4.4 drop copy"| dropcopy["Drop Copy Consumer"]
    operator["Operator"] -->|"Admin API"| system
    system -->|"Metrics"| monitoring["Prometheus / StatsD"]
    system -->|"Settlement files"| clearing["Clearing / Settlement"]
```

## 5. Boundaries

### In Scope

See [goals-and-constraints.md §Scope](goals-and-constraints.md#2-scope) for the authoritative In Scope list.

Summary of system responsibilities:
- FIX 4.4 session management and order entry
- Order matching via pluggable matching engine (CLOB first)
- RFQ workflows via pluggable RFQ engine
- Execution report generation for all order lifecycle events
- Market data broadcast (snapshot and incremental)
- Drop copy for compliance and risk
- Pre-trade risk checks and rate limiting
- Persistence, crash recovery, and snapshots (multi-process topologies)
- Operator admin controls (halt, kill switch, trade bust/correction)
- End-of-day processing and settlement
- Order audit trail with nanosecond-precision timestamps

### Out of Scope

See [goals-and-constraints.md §Scope](goals-and-constraints.md#2-scope) for the authoritative Out of Scope list.

Summary of exclusions:
- Authentication beyond FIX CompID validation
- Multi-venue routing
- GUI or REST API (operator admin API is the exception)
- Per-subscriber market depth
- Cross-instrument (package) RFQ trades
- Multi-round RFQ negotiation
- Streaming / ESP
- RFQ liquidity sharing with CLOB
- Trade capture batch files
