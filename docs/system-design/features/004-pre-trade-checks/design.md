# Feature 004 — Pre-Trade Checks: Design

## Summary

Pre-trade checks are applied in the session layer to every inbound `NewOrderSingle`, `OrderCancelReplaceRequest`, and (where applicable) `OrderCancelRequest` before a `MatchingCommand` is encoded and forwarded to the matching layer. All validation failures produce an `ExecutionReport` with `ExecType=Rejected, OrdStatus=Rejected` (or `OrderCancelReject` for cancel/replace) and are resolved entirely within the session layer — nothing reaches the matching layer.

This spec also covers the supported `TimeInForce` values (Day, GTC, GTD, IOC, FOK) and the lifecycle of time-limited orders.

QuickFIX/J is responsible for FIX protocol-level validation (message format, required tags, field type conformance, valid FIX enum values). This spec covers only business-rule validation that QuickFIX/J does not perform.

## Scope

**In scope:**
- Tick-size conformance for limit and stop prices
- Absolute price bounds (lowest-price / highest-price) — optional, per-instrument
- Price band check relative to a configurable market reference — optional, per-instrument
- Minimum and maximum order quantity
- Lot-size conformance
- `TransactTime` staleness and future-skew check — optional, global
- Trading hours enforcement — global open/close times; market close triggers cancel-all
- GTD (`ExpireDate` / `ExpireTime`) expiry validation
- Supported `TimeInForce` values and their lifecycle rules
- Cancel/replace re-validation of modified fields
- Instrument trading state — full 10-state model: CLOSED, PRE_OPEN, OPENING_AUCTION, CONTINUOUS, INTRADAY_AUCTION, PRE_CLOSE, CLOSING_AUCTION, POST_CLOSE, HALTED, SUSPENDED (see [domain-model.md §TradingState](../../system/domain-model.md) and [Feature 016](../016-market-phases-auctions/requirements.md))
- Market phase / order type compatibility — optional, e.g. market orders blocked during pre-open
- Participant suspended / restricted flag
- Participant symbol authorization lists — optional
- Duplicate `ClOrdID` detection within a session
- Per-session message rate limit — optional, token bucket
- Maximum concurrent resting orders — optional, per session and per symbol
- Notional value cap (`price × qty`) — optional
- Open order exposure (cumulative resting notional) — optional
- Position limits — net long, net short, and gross — optional
- Daily traded volume / notional limits — optional, reset at market open
- Stop price sanity (stop-buy above market, stop-sell below market) — optional
- Short sell locate enforcement — optional
- Short sale price test (SSR / uptick rule) — optional, per instrument
- Firm-level wash trade prevention — optional, cross-session same-firm SMP
- RFQ validation: instrument trading mode check (RF-1), participant role checks (RF-2, RF-3), dealer authorization (RF-4), quote size (RF-5 reuses Q-1..Q-3), open RFQ reference (RF-6)

**Out of scope:**
- FIX protocol-level validation (handled by QuickFIX/J)
- Unknown-symbol and allowed-instrument validation (already in `FIXTranslator`)

## Derivation Notes

<!-- Key decisions made during design, captured as a table. -->

| Question | Answer | Rationale |
|----------|--------|-----------|
| Price band reference | Configurable: `LAST_TRADE` or `BEST_OPPOSITE`; skip on cold start | Mirrors the execution-time price-collar reference config; consistent mental model; cold-start skip avoids false rejections at market open |
| All checks optional | Yes — all bounds checks are optional; only tick-size and TIF validation are always enforced | Different instrument classes have different sensible ranges; mandatory bounds would require meaningful values for every instrument |
| GTC at market close | Cancelled identically to Day | Single daily session; no overnight resting orders |
| Market close mechanism | Reuse `CancelAll` per session | Consistent with cancel-on-disconnect; no new command type required |
| GTD expiry mechanism | Dedicated `GtdExpiryMonitor` thread in session layer | GTD orders are relatively rare; a simple priority-queue approach avoids adding timer complexity to the matching thread or `@Scheduled` tasks (which have minute-level granularity) |
| Price band for stop price | Yes — stop price also validated | A fat-finger on a stop trigger price is just as dangerous as on a limit price |
| TimeInForce Day/GTC/GTD | All three added alongside existing IOC/FOK | User requirement; enables full standard order management workflow |
| Instrument state model | Ten states in `InstrumentStateStore`: CLOSED, PRE_OPEN, OPENING_AUCTION, CONTINUOUS, INTRADAY_AUCTION, PRE_CLOSE, CLOSING_AUCTION, POST_CLOSE, HALTED, SUSPENDED — as defined in [domain-model.md §TradingState](../../system/domain-model.md) and [Feature 016](../016-market-phases-auctions/requirements.md) | All 10 states must be handled by `PreTradeValidator`. The per-state order acceptance rules (Rule I-1, Rule I-2, and the phase/order-type compatibility table) are specified in requirements.md; the check structure is unchanged relative to the 6-state baseline, with the 4 added states (OPENING_AUCTION, INTRADAY_AUCTION, PRE_CLOSE, POST_CLOSE) treated as auction or restricted phases. |
| Cancel exempt from instrument state | Yes | Participants must be able to cancel resting orders during halts and post-close |
| Cancel exempt from participant suspension | Yes | Suspension blocks new risk; but stranding resting orders would create worse risk |
| Duplicate ClOrdID scope | Session-scoped; reset only on `Logon` with `ResetSeqNumFlag=Y` | Cross-session uniqueness is the client's responsibility; within a session, duplicates indicate client bugs or replay attacks |
| Position limit tracks fills, not resting qty | Yes — only executed quantity counts toward position | Resting qty is tracked separately by open-exposure (N-2); combining both in N-3 would double-count and create complex cancel/update interactions |
| Stop price sanity reference | `LastTradePriceCache`; skip on cold start | Consistent with price-band check reference; last trade is the most recent objective reference for stop trigger direction |
| Firm-level SMP vs. matching-layer SMP | Firm-level (WT-1) is a pre-trade check in the session layer; matching-layer SMP is a post-match check in the matching layer. When `self-match-prevention-key = FIRM`, matching-layer SMP uses `firmId` as its detection key, aligning with WT-1 granularity | Both are needed: WT-1 prevents the trade from reaching the matching thread; matching-layer SMP handles races where WT-1 cannot see in-flight orders. Strict firm-level wash trade prevention requires `self-match-prevention-key = FIRM` with SMP mode `CANCEL_AGGRESSIVE` or `CANCEL_BOTH` |
| SSR enforcement | Optional, per instrument | SSR rules are jurisdiction-specific and instrument-specific; a generic market may not need this. **Derivation Note (SS-2 single-venue NBBO proxy):** Rule SS-2 uses the venue's own best bid as the reference price for the uptick rule (a single-venue proxy for NBBO). This is a deliberate design decision — the system does not consume external NBBO feeds in v1. The limitation is that a price improvement available at another venue may not be reflected, potentially causing an uptick-eligible order to be rejected. Operators deploying this system in a multi-venue environment should document this limitation to compliance teams. |
| PositionStore / DailyVolumeStore concurrency | Per-record `synchronized` (lock on the record object) | The session layer is not the hot path; brief lock contention on rare cross-session same-firm fills has no meaningful latency impact |
| Quote window close race | Accepted; late quotes rejected by RFQ engine with `QuoteStatus=5 (Rejected)`, `QuoteRejectReason=0 (Other)`, `Text="Quote window has closed"` | **Derivation Note:** The session layer's notification that a quote window has closed may arrive at the dealer's FIX connection slightly after the window has closed in the RFQ engine. A dealer's `Quote` that arrives at the session layer in this window will be forwarded to the RFQ engine and rejected there with `QuoteStatus=5 (Rejected)`, `QuoteRejectReason=0 (Other)`. No state leak occurs — the RFQ engine processes the quote and the rejection is returned. This race is accepted behaviour; it produces a rejection report rather than a silent drop. |
| Price-rule applicability (P-1, P-2, P-3) | Each price rule consults `OrderType.requiresParticipantPrice()` rather than an enumerated list of order types | A unified flag scales correctly as new order types are added. The previous design hardcoded the set `{LIMIT, IOC, FOK, STOP_LIMIT}`, which silently excluded LOO/LOC (limit-on-open / limit-on-close) when those types were introduced in F-035. Centralising the gate on the type's own metadata removes the maintenance burden and the latent under-validation risk. The flag is defined in F-035; F-004 consumes it. |

## Supported TimeInForce Values

| TimeInForce (tag 59) | Value | Meaning | Lifetime |
|----------------------|-------|---------|----------|
| `Day` | 0 | Active for the current trading session | Cancelled at market close if not filled |
| `GTC` | 1 | Good Till Cancelled | Cancelled at market close (same as Day in this market) |
| `IOC` | 3 | Immediate-or-Cancel | Resolved within the matching call |
| `FOK` | 4 | Fill-or-Kill | Resolved within the matching call |
| `GTD` | 6 | Good Till Date | Expires (`ExecType=C`) at its `ExpireDate`/`ExpireTime`, or at the market close of its last trading day if that comes first; stays in the book overnight while its expiry is at or after the next open (F-004 Rule TIF-2) |

Any other `TimeInForce` value is rejected with `OrdRejReason=0` and `Text` indicating unsupported TIF.

**GTC in this market:** GTC orders are cancelled at market close along with all other resting orders. The distinction from Day is client-intent signalling only.

## Implementation Approach

- `PreTradeValidator` is a component in `market-session`, called from `FIXTranslator` after field mapping but before `MatchingCommand` encoding
- `PreTradeValidator` reads validation limits from `MarketProperties` (DI-injected). Per-instrument limits are looked up by `instrumentId`
- **Price-rule applicability gate (P-1, P-2, P-3):** Before invoking each of the price-validation rules (P-1 tick-size, P-2 absolute bounds, P-3 price band), `PreTradeValidator` checks `order.orderType().requiresParticipantPrice()`. If the flag is `false` (MARKET, STOP, MOO, MOC), the participant supplied no limit price and the price rules are skipped. If `true` (LIMIT, IOC, FOK, STOP_LIMIT, LOO, LOC), the participant-supplied price is validated. Stop-price validation for STOP and STOP_LIMIT is gated separately on the presence of `StopPx` rather than on `requiresParticipantPrice()`. The flag is defined and owned by [Feature 035](../035-auction-tifs-and-order-types/) — F-004 only consumes it.
- **`ReferencePriceStore`:** interface in `market-session`; implementations `FileReferencePriceStore` and `JdbcReferencePriceStore` selected by `market.session.reference-price.store-type`. Called at startup (`loadInto`) to seed `LastTradePriceCache` with persisted reference prices before event-log catch-up. Called at market close and graceful shutdown (`persist`) to write current cache state to durable storage. `PreTradeValidator` reads reference prices from `LastTradePriceCache` as before — persisted values are transparent because they are loaded into the same cache. See [ADR 012](../../system/decisions/012-reference-price-persistence.md).
- **`LastTradePriceCache`:** `LongHashMap<LastTradeEntry>` keyed on `instrumentId`; each entry holds `clobLastPx`, `rfqLastPx`, `lastUpdateSource`; updated whenever `ExecutionReportBuilder` processes a `MatchingEvent` with `execType=Trade` and `lastPx > 0`; optionally seeded at startup by `ReferencePriceStore.loadInto()` (event-log catch-up fills override persisted values)
- **`BestPriceCache`:** populated from `PriceReference` events (templateId=3): `instrumentId`, `bestBidPx`, `bestAskPx` — emitted by `InstrumentProcessor` on each session's SPSC queue whenever the top of book changes
- **`InstrumentStateStore`:** `LongHashMap<TradingState>` keyed on `instrumentId`; loaded from config at startup; updated by `TradingScheduler` and external halt/suspend commands
- **`ParticipantRegistry`:** `HashMap<String, ParticipantRecord>` keyed on `SenderCompID`; `ParticipantRecord` holds `suspended` flag, `authorizedSymbols` set, and `firmId`; loaded from config/JDBC at startup
- **ClOrdID deduplication (Rule D-1):** served by the `clOrdId → orderId` secondary index already present in `OrderContextStore` — there is no separate `ClOrdIdRegistry` class; the index of used `ClOrdId` values grows monotonically within a session and is cleared on `Logon` with `ResetSeqNumFlag=Y` (see Feature 005, Requirement S-05)
- **`RateLimiter`:** per-session token bucket (`tokensPerSecond`, `burst`); checked inline; tokens refill at the start of each wall-clock second
- **`OpenOrderTracker`:** `LongHashMap<Long>` mapping `orderId → restingNotional`; supports per-session sum query for open exposure (N-2); also provides per-session count for R-2; updated on accept (add), fill, cancel, expiry (remove)
- **`PositionStore`:** `HashMap<(participantId, instrumentId), PositionRecord>` tracking `longQty` and `shortQty`; updated from `MatchingEvent` fill notifications; reset candidates broadcast by `TradingScheduler` at market open. **Concurrency model:** the session layer is multi-threaded (one QuickFIX/J session thread per connection); two sessions belonging to the same firm share a `PositionRecord`. Both the pre-trade check (read `longQty`/`shortQty`, evaluate N-3) and the fill-notification update (`longQty += fillQty` or `shortQty += fillQty`) `synchronized` on the `PositionRecord` instance. This gives atomic compound reads/writes with no separate lock objects and negligible contention in practice (cross-session same-firm simultaneous fills on the same instrument are rare, and the session layer is not the hot path).
- **`DailyVolumeStore`:** `HashMap<(participantId, instrumentId), DailyVolumeRecord>` tracking `cumQty` and `cumNotional`; reset at market open broadcast. **Concurrency model:** same per-record `synchronized` approach as `PositionStore` — both the N-4 pre-trade check (read `cumQty`/`cumNotional`) and the fill-notification update (`cumQty += fillQty`, `cumNotional += fillNotional`) `synchronized` on the `DailyVolumeRecord` instance to ensure compound-field atomicity across session threads sharing the same firm's record.
- **`ShortSaleStateCache`:** `LongHashMap<Boolean>` keyed on `instrumentId`; `true` = SSR active; updated by `MarketStateManager` or an external price feed integration
- **`FirmRegistry`:** extracted from `ParticipantRegistry.firmId`; `OpenOrderTracker` is queried per firm for potential crossing orders in WT-1
- **`GtdExpiryMonitor`:** `PriorityQueue<(expireAt, orderId, sessionId)>` sorted by `expireAt`; dedicated low-priority thread; sleeps until next expiry time; encodes and enqueues a `Cancel` command for each expired order
- **`TradingScheduler`:** `@Component` in `market-app`; `@Scheduled` cron tasks: open time → sets `MarketStateManager` OPEN, broadcasts `ResetDailyCounters`, sets instrument states CONTINUOUS; close time → sends `CancelAll` per session, sets CLOSED; not created when `trading-hours` not configured
- **`MarketStateManager`:** extended from `AtomicBoolean` to hold a `TradingPhase` enum (OPEN, CLOSED, PRE_OPEN, CLOSING_AUCTION); shared between `TradingScheduler` and `PreTradeValidator`
- GTD: `ExpireDate` + optional `ExpireTime` maps to a `java.time.Instant` in UTC. If `ExpireTime` is absent, expiry is end-of-day (`ExpireDate 23:59:59 UTC`)
- Cancel/replace validation: re-validates all rules that apply per the Cancel/Replace Re-validation table in requirements.md; modified-field-only rules skip unchanged fields
- **`ActiveRfqSet`:** per-session `LongHashSet` of `rfqId` values for RFQs currently in `OPEN` state; populated when a `QuoteRequest` is forwarded to the RFQ engine; entries removed on `RfqEvent(WINDOW_CLOSED | EXPIRED | CANCELLED | EXECUTED)`; used by RF-6

## Data Flow

```mermaid
sequenceDiagram
    participant C as FIX Client
    participant FT as FIXTranslator
    participant PTV as PreTradeValidator
    participant ML as Matching Layer

    C->>FT: NewOrderSingle
    FT->>PTV: validate(order)
    alt validation fails
        PTV-->>FT: rejection reason
        FT-->>C: ExecutionReport (Rejected)
    else validation passes
        FT->>ML: MatchingCommand
    end
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| First validation failure | ExecType=Rejected with appropriate OrdRejReason and Text | Fail-fast: first failure stops processing; remaining checks are skipped |
| Cancel/replace validation failure | OrderCancelReject with CxlRejResponseTo=2 | Standard FIX cancel/replace rejection response |
| Price band with width-bps=0 at startup | Process fails to start | Zero width would accept only exact reference price, effectively disabling the instrument |
| `wash-trade-prevention=ENABLED` with `self-match-prevention=NONE` | Process fails to start with `ConfigurationException: wash-trade-prevention requires self-match-prevention != NONE` | WT-1 without SMP creates an unenforceable rule — the wash trade is detected but the incoming order is not cancelled |
| No reference price available for price band | Check skipped; order accepted | Cold-start tolerance; avoids false rejections at market open |
| Rate limit token exhaustion | ExecType=Rejected (not BusinessMessageReject) | Message is structurally valid; rejection is for business policy |

## Feature Interactions

### Feature 027 — Capacity Management / Rate Limiting

Feature 004 Rule R-1 implements a per-session token-bucket message rate limiter applied inline in `PreTradeValidator`. Feature 027 extends this with explicit session-level and firm-level rate limits, order-to-trade ratio monitoring, and configurable burst capacity. The two features share the `RateLimiter` class and configuration key space (`market.pre-trade.rate-limit.*`). Feature 027 adds firm-level aggregated rate tracking (summing across sessions sharing a `firm-id`) and OTR monitoring, which are not present in Feature 004. When Feature 027 is deployed, its rate limits supersede the simple R-1 token bucket; R-1 remains as a base-level guard for the pre-Feature-027 code path. Operators should configure both consistently to avoid unexpected rejections.

## Open Questions

None

## Change Log

| Date | Change | Driver |
|------|--------|--------|
| 2026-05-04 | Replaced enumerated order-type lists in P-1, P-2, P-3 applicability with a unified gate on `OrderType.requiresParticipantPrice()`; added implementation guidance and derivation note. | T-0025 (F-035 design review T1-3b) |
