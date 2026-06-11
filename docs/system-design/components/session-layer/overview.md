# Session Layer (market-session) — Overview

> Responsibilities, boundaries, and interfaces for the Session Layer.

---

## 1. Responsibility

Owns the FIX session lifecycle, pre-trade validation, order context management, and the translation between FIX messages and domain commands/events. In Topology B/C, provides crash recovery with event-log catch-up and quiescence-gated planned updates.

**Design goal — reference implementation.** Beyond being high-performance and configurable, the FIX session layer has a stated goal to be a *reference implementation* of the protocol: correct and spec-conformant (FIX 4.4, FIXT.1.1) rather than a minimal, just-works dialect. Pragmatic shortcuts are acceptable as interim steps, but spec deviations are tracked as conformance tasks, not left as silent quirks (see [constitution.md §1](../../system/constitution.md)).

## 2. Interfaces

### Provided

| Interface | Description |
|-----------|-------------|
| FIX 4.4 acceptor | Accepts FIX connections (logon, logout, heartbeat, sequence management) via QuickFIX/J; gates new Logon requests until recovery is complete on restart |
| FIX `ExecutionReport` | Translates inbound `MatchingEvent`s to FIX `ExecutionReport` (outbound to FIX clients) |
| Cancel-on-disconnect | Sends a `CancelAll` command to the matching layer on session logout |
| Symbol-to-session allowlists | Enforces which symbols each session may trade |

### Consumed

| Interface | Provider | Description |
|-----------|----------|-------------|
| `Transport<MatchingCommand, MatchingEvent>` | Transport layer | Routes encoded commands to the correct endpoint by `instrumentId` |
| `MatchingEvent` | Matching layer | Inbound events translated to FIX execution reports |
| Chronicle Queue event log | Matching layer | On restart (Topology B/C): read from last-known watermark to catch up on fills |

## 3. Boundaries

- **Owns:** FIX session lifecycle, pre-trade validation, `OrderContext` store (mapping internal order identity to session-level fields), `clOrdId` management, fill tracking (`cumQty`, `cumNotional`, `leavesQty`, `avgPx`), GTD expiry monitoring, event-log watermark, quiescence monitoring for planned updates
- **Does not own:** Order book state, matching logic, transport encoding/decoding, durable command log

## 4. Internal Structure

| Component | Responsibility |
|-----------|---------------|
| `MarketAcceptor` | QuickFIX/J `Application`; owns QFJ session factory and acceptor socket; accepts Logons only after recovery is signalled complete |
| `SessionHandler` | Per-session QFJ callback handler; invoked on each inbound FIX message |
| `FIXTranslator` | Translates `Message` to `MatchingCommand`; assigns `orderId`; invokes `PreTradeValidator` |
| `PreTradeValidator` | Business-rule pre-trade checks (tick size, price bounds, price band, quantity bounds, lot size, staleness, trading hours, GTD expiry) |
| `LastTradePriceCache` | Updated from `ExecType=Trade` events; read by `PreTradeValidator` for `LAST_TRADE` price band checks; optionally seeded at startup by `ReferencePriceStore` |
| `ReferencePriceStore` | Persists and loads per-instrument last-trade reference prices across restarts; seeds `LastTradePriceCache` at startup before event-log catch-up; writes at market close and graceful shutdown; backend selected by config (`FILE` or `JDBC`); see [ADR 012](../../system/decisions/012-reference-price-persistence.md) |
| `BestPriceCache` | Updated from `PriceReference` events (templateId=3); read by `PreTradeValidator` for `BEST_OPPOSITE` price band checks |
| `MarketStateManager` | Shared open/closed flag; set by `TradingScheduler`; read by `PreTradeValidator` |
| `GtdExpiryMonitor` | Priority-queue of pending GTD expiries; dedicated low-priority thread; sends `Cancel` commands for expired orders |
| `OrderContextStore` | Thread-safe map of `orderId` to `OrderContext`; secondary index `clOrdId` to `orderId`; in Topology B/C appended to Chronicle Queue log |
| `ExecutionReportBuilder` | Translates `MatchingEvent` to FIX `ExecutionReport`; maps SBE ExecType to FIX 4.4 wire values; assigns `OrderID` (tag 37) and `ExecID` (tag 17); looks up `OrderContext` for session-level fields; feeds caches; used both live and during event log catch-up on restart. See [api-contracts.md §7](../../system/api-contracts.md) for the full SBE-to-FIX translation steps |
| `SessionDispatcher` | Routes encoded commands to the correct `Transport` endpoint by `instrumentId` |
| `SessionEventLogWatermark` | Durable record of the last matching-layer event log position successfully processed; updated after each event batch; used to bound catch-up on restart |
| `EventLogCatchUpReader` | On startup: reads matching-layer event log from watermark to current tail; processes fills into QFJ message store; advances watermark when complete |
| `QuiescenceMonitor` | Tracks command rate, active RFQ session count, and outbound queue depths for planned-update quiescence gating; reports blocking conditions as metrics; handles `max-wait-seconds` timeout and `timeout-action` |

## 5. Key Invariants

- Invalid orders never reach the matching layer (all pre-trade business-rule checks applied before encoding a command)
- `OrderContext` is the sole source of session-level fields; the matching layer never sees these fields
- On restart (Topology B/C): `OrderContextStore` is rebuilt from Chronicle Queue log, then event log is read from last-known watermark to catch up on fills during outage; results stored in QFJ message store for `ResendRequest` delivery
- For planned updates: quiescence conditions are monitored and graceful shutdown is coordinated via `QuiescenceMonitor`

## 6. Dependencies

| Dependency | Type | Notes |
|-----------|------|-------|
| `market-api` | Compile | Domain types and interfaces |
| QuickFIX/J | Runtime | FIX protocol session management |
| Chronicle Queue | Runtime | Topology B/C: `OrderContextStore` persistence and event log catch-up |

---

**Key Classes:** See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) §2 (market-session).

**Pre-Trade Validation:** See [../../features/004-pre-trade-checks/requirements.md](../../features/004-pre-trade-checks/requirements.md) for the complete validation rules and acceptance criteria.
