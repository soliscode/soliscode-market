# Component: Session Layer (market-session)

> Owns the FIX session lifecycle, pre-trade validation, order context management, and the translation between FIX messages and domain commands/events. In Topology B/C, provides crash recovery with event-log catch-up and quiescence-gated planned updates.

## Responsibilities

- Accept FIX 4.4 connections (logon, logout, heartbeat, sequence management) via QuickFIX/J; gate new Logon requests until recovery is complete on restart
- Translate inbound FIX messages → `MatchingCommand` (outbound to matching layer)
- Apply all pre-trade business-rule checks before encoding a command; invalid orders never reach the matching layer
- Translate inbound `MatchingEvent`s → FIX `ExecutionReport` (outbound to FIX clients)
- Maintain the `OrderContext` store: the mapping from internal order identity to all session-level fields needed to build FIX responses; persisted to Chronicle Queue append log in Topology B/C
- Handle cancel-on-disconnect: send a `CancelAll` command to the matching layer on session logout
- Enforce symbol-to-session allowlists
- On restart (Topology B/C): rebuild `OrderContextStore` from Chronicle Queue log, then read the matching layer's event log from the last-known watermark position to catch up on fills that arrived during the outage; store results in QFJ message store for `ResendRequest` delivery
- For planned updates: monitor quiescence conditions and coordinate graceful shutdown via `QuiescenceMonitor`

## Component Breakdown

| Component | Responsibility |
|-----------|---------------|
| `MarketAcceptor` | QuickFIX/J `Application`; owns QFJ session factory and acceptor socket; accepts Logons only after recovery is signalled complete |
| `SessionHandler` | Per-session QFJ callback handler; invoked on each inbound FIX message |
| `FIXTranslator` | Translates `Message` → `MatchingCommand`; assigns `orderId`; invokes `PreTradeValidator` |
| `PreTradeValidator` | Business-rule pre-trade checks (tick size, price bounds, price band, quantity bounds, lot size, staleness, trading hours, GTD expiry) |
| `LastTradePriceCache` | Updated from `ExecType=Trade` events; read by `PreTradeValidator` for `LAST_TRADE` price band checks; optionally seeded at startup by `ReferencePriceStore` |
| `ReferencePriceStore` | Persists and loads per-instrument last-trade reference prices across restarts; seeds `LastTradePriceCache` at startup before event-log catch-up; writes at market close and graceful shutdown; backend selected by config (`FILE` or `JDBC`); see [ADR 012](../../system/decisions/012-reference-price-persistence.md) |
| `BestPriceCache` | Updated from `PriceReference` events (templateId=3); read by `PreTradeValidator` for `BEST_OPPOSITE` price band checks |
| `MarketStateManager` | Shared open/closed flag; set by `TradingScheduler`; read by `PreTradeValidator` |
| `GtdExpiryMonitor` | Priority-queue of pending GTD expiries; dedicated low-priority thread; sends `Cancel` commands for expired orders |
| `OrderContextStore` | Thread-safe map of `orderId → OrderContext`; secondary index `clOrdId → orderId`; in Topology B/C appended to Chronicle Queue log |
| `ExecutionReportBuilder` | Translates `MatchingEvent` → FIX `ExecutionReport`; maps SBE ExecType to FIX 4.4 wire values; assigns `OrderID` (tag 37) and `ExecID` (tag 17); looks up `OrderContext` for session-level fields; feeds caches; used both live and during event log catch-up on restart. See [api-contracts.md §7](../../system/api-contracts.md) for the full SBE-to-FIX translation steps |
| `SessionDispatcher` | Routes encoded commands to the correct `Transport` endpoint by `instrumentId` |
| `SessionEventLogWatermark` | Durable record of the last matching-layer event log position successfully processed; updated after each event batch; used to bound catch-up on restart |
| `EventLogCatchUpReader` | On startup: reads matching-layer event log from watermark to current tail; processes fills into QFJ message store; advances watermark when complete |
| `QuiescenceMonitor` | Tracks command rate, active RFQ session count, and outbound queue depths for planned-update quiescence gating; reports blocking conditions as metrics; handles `max-wait-seconds` timeout and `timeout-action` |

## Key Classes

See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) §2 (market-session).

## Pre-Trade Validation

See [../../features/004-pre-trade-checks/requirements.md](../../features/004-pre-trade-checks/requirements.md) for the complete validation rules and acceptance criteria.
