# Test Design: Feature 004 — Pre-Trade Checks

> Source: docs/system-design/features/004-pre-trade-checks/requirements.md,
> docs/system-design/features/004-pre-trade-checks/design.md,
> docs/tech-design/features/004-pre-trade-checks.md,
> docs/tech-design/reference/java-conventions.md,
> docs/tech-design/reference/build-and-test.md,
> docs/tech-design/reference/framework-patterns.md,
> docs/system-design/system/constitution.md
>
> Test framework: JUnit 5 + AssertJ + Mockito + JMH
>
> Module under test: `market-session`

---

## Test Class Inventory

All test classes live in `com.soliscode.market.session` (mirroring the production package) under `market-session/src/test/java/`.

| Class | Category | Purpose |
|-------|----------|---------|
| `PreTradeValidatorTifTest` | Unit | TimeInForce validation (step 1): supported values, peg TIF restriction |
| `PreTradeValidatorTradingModeTest` | Unit | Instrument trading mode (step 2, Rule TM-1): ORDER, RFQ, BOTH |
| `PreTradeValidatorInstrumentStateTest` | Unit | Instrument trading state (step 3, Rule I-1): HALTED, SUSPENDED, CLOSED, all other states |
| `PreTradeValidatorParticipantTest` | Unit | Participant suspension and kill switch (step 4, Rule A-1); symbol authorization (step 5, Rule A-2) |
| `PreTradeValidatorTransactTimeTest` | Unit | TransactTime staleness (step 6, Rule T-1) and future skew (Rule T-2) |
| `PreTradeValidatorTradingHoursTest` | Unit | Trading hours enforcement (step 7, Rule T-3) |
| `PreTradeValidatorGtdExpiryTest` | Unit | GTD expiry validation (step 8, Rule T-4) |
| `PreTradeValidatorMarketPhaseTest` | Unit | Market phase / order-type compatibility matrix (step 9, Rule I-2) |
| `PreTradeValidatorPegOrderTest` | Unit | Peg-specific checks (steps 9a/9b/14a/1a, Rules P-PEG-1 through P-PEG-4) |
| `PreTradeValidatorDuplicateClOrdIdTest` | Unit | Duplicate ClOrdID detection (step 10, Rule D-1) |
| `PreTradeValidatorRateLimitTest` | Unit | Per-session token bucket (step 11, Rule R-1) |
| `PreTradeValidatorFirmRateLimitTest` | Unit | Per-firm aggregate rate limit (step 11a, Rule R-1F) |
| `PreTradeValidatorRestingOrdersTest` | Unit | Maximum concurrent resting orders (step 12, Rule R-2) |
| `PreTradeValidatorPriceTest` | Unit | Positive price guard (step 13, Rule P-4), tick-size conformance (step 14, Rule P-1), absolute price bounds (step 15, Rule P-2), price band (step 16, Rule P-3), aggressiveness (step 16a, Rule P-AGG-1) |
| `PreTradeValidatorStopPriceTest` | Unit | Stop price sanity (step 17, Rule C-1): direction, stop-limit relationship |
| `PreTradeValidatorQuantityTest` | Unit | Min/max quantity (steps 18/19, Rules Q-1/Q-2), lot-size (step 20, Rule Q-3), MinQty (step 21, Rule Q-4), iceberg DisplayQty (step 22, Rule Q-5) |
| `PreTradeValidatorNotionalTest` | Unit | Per-order notional cap (step 23, Rule N-1): limit and market orders |
| `PreTradeValidatorOpenExposureTest` | Unit | Per-session open exposure (step 24, Rule N-2) and firm-level aggregate exposure (step 24a, Rule N-2F) |
| `PreTradeValidatorPositionTest` | Unit | Position limits (step 25, Rule N-3): net long, net short, gross |
| `PreTradeValidatorDailyVolumeTest` | Unit | Daily traded volume/notional (step 26, Rule N-4) |
| `PreTradeValidatorShortSellTest` | Unit | Short sell marking (step 27, Rule SS-1) and short sale price test (step 28, Rule SS-2) |
| `PreTradeValidatorWashTradeTest` | Unit | Firm-level wash trade prevention (step 29, Rule WT-1) |
| `PreTradeValidatorCancelReplaceTest` | Unit | Cancel/replace re-validation: modified-field-only rules, always-apply rules, rules skipped for C/R |
| `PreTradeValidatorCancelExemptionTest` | Unit | OrderCancelRequest exemptions from trading state, participant suspension, trading hours |
| `PreTradeValidatorRfqTest` | Unit | RFQ message validation rules RF-1 through RF-6, RF-N-1D, RF-N-1, RF-N-3, RF-N-4, RF-WT-1 |
| `PreTradeValidatorOrderingTest` | Unit | Validation order: earlier steps preempt later steps; correct step for each rejection |
| `PreTradeValidatorUnconfiguredTest` | Unit | No pre-trade limits configured: all optional rules pass |
| `RateLimiterTest` | Unit | `RateLimiter` token bucket: refill at second boundary, burst, exhaustion |
| `FirmRateLimiterTest` | Unit | `FirmRateLimiter` token bucket: per-firm isolation, override resolution |
| `PreTradeCheckSystemTest` | System (`market-system-tests`) | End-to-end FIX wire coverage of validator rejections. Existing methods cover tick-size, price band, duplicate ClOrdID, min/max qty. Phase 1.5 added: `unknownSymbolRejected`, `handlInstNonAutomatedRejected`, `unsupportedTimeInForceRejected`, `rejectionTextPresentInTag58` (verifies tag 58 carries human-readable reason for AC-PT-141). Covers AC-PT-138..141. |
| `OpenOrderTrackerTest` | Unit | `OpenOrderTracker`: add, remove, replace, count, exposure sum |
| `FirmOpenOrderTrackerTest` | Unit | `FirmOpenOrderTracker`: cross-session aggregation, override resolution |
| `PositionStoreTest` | Unit | `PositionStore`: fill accumulation, net/gross checks, `resetAll()` |
| `DailyVolumeStoreTest` | Unit | `DailyVolumeStore`: qty and notional accumulation, `resetAll()` |
| `TokenBucketTest` | Unit | `TokenBucket`: refill semantics, burst cap, concurrent correctness |
| `SessionTradingStateCacheTest` | Unit | `SessionTradingStateCache`: get/set, cross-thread visibility |
| `GtdExpiryMonitorTest` | Unit | `GtdExpiryMonitor`: scheduling, cancel synthesis, `OpenOrderTracker` pre-removal |
| `MarketConfigValidatorPreTradeTest` | Unit | Startup validation: price-band width-bps=0 fails, WT-1 + SMP=NONE fails |
| `PreTradeChecksIntegrationTest` | Integration | Full order lifecycle: acceptance, fill decrement, exposure freed, next order accepted |
| `GtdLifecycleIntegrationTest` | Integration | GTD order created, GTD expiry fires, `ExecType=Expired` delivered |
| `TradingSchedulerIntegrationTest` | Integration | Day/GTC cancel at market close, daily volume reset at market open |
| `FirmExposureIntegrationTest` | Integration | Two sessions same firm; fill on one session frees exposure for second |
| `PreTradeValidatorBenchmark` | Performance (JMH) | Hot-path throughput for full 29-step validation on NOS |

---

## Fixtures and Builders

All fixture classes live in `com.soliscode.market.session.testfixtures`.

### `OrderContextBuilder`

Fluent builder for `OrderContext`. Sensible defaults: NOS, LIMIT order, BUY side, `ClOrdID="ORD-001"`, `sessionId=1`, `firmId=0` (no firm), `instrumentId=1`, `price=100_0000` (fixed-point = 10.00), `quantity=100`, `timeInForce=Day`.

```java
OrderContextBuilder.defaults()
    .side(Side.SELL)
    .price(105_0000)
    .timeInForce(TimeInForce.GTC)
    .build();
```

### `InstrumentConfigBuilder`

Builds an `InstrumentConfig` stub with all optional fields null by default. Provides `withTickSize(long)`, `withMinPrice(long)`, `withMaxPrice(long)`, `withPriceBand(int widthBps, PriceBandReference ref)`, `withMinQty(long)`, `withMaxQty(long)`, `withLotSize(long)`, `withTradingMode(TradingMode)`, `withPegOrdersEnabled(boolean)`.

### `ParticipantRecordBuilder`

Builds a `ParticipantRecord` with `suspended=false`, `killSwitchActive=false`, empty `authorizedSymbols`, `firmId=0`, `role=BOTH`. Individual setters for each field.

### `PreTradeValidatorFactory`

Static factory methods to construct a `PreTradeValidator` with minimal wired dependencies, supplying no-op/permissive stubs for all optional components:

```java
// All optional features disabled (tests for baseline behaviour)
PreTradeValidatorFactory.withDefaults(instrumentRegistry, participantRegistry)

// Convenience overloads for targeted tests
PreTradeValidatorFactory.withRateLimit(int ordersPerSecond)
PreTradeValidatorFactory.withOpenExposure(long maxExposure)
PreTradeValidatorFactory.withPriceBand(int widthBps, PriceBandReference ref)
```

### `StubInstrumentRegistry`

In-memory `InstrumentRegistry` backed by a `HashMap<Integer, InstrumentConfig>`. All optional fields return `0`/`null`/`false` unless overridden. Supports `put(int instrumentId, InstrumentConfig config)`.

### `StubOrderContextStore`

In-memory `OrderContextStore` stub; `clOrdIdExists(String)` returns `false` by default. Tests register previously seen `ClOrdID` values via `recordSeen(String clOrdId)`.

### `FixedClock`

Implements a `java.time.Clock` that returns a caller-controlled `Instant`. Used for deterministic `TransactTime` and GTD expiry testing. Exposed via `FixedClock.setNow(Instant)`.

---

## Unit Tests

### `PreTradeValidatorTifTest`

Tests Rule TIF validation (step 1) and peg TIF restriction (step 1a).

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_when_timeInForce_isSessions` | Unsupported TIF value → `OrdRejReason=0` | AC-PT-25 |
| `should_accept_when_timeInForce_isDay` | TIF=Day → passes step 1 | — |
| `should_accept_when_timeInForce_isGtc` | TIF=GTC → passes step 1 | — |
| `should_accept_when_timeInForce_isGtd` | TIF=GTD → passes step 1 | — |
| `should_accept_when_timeInForce_isIoc` | TIF=IOC → passes step 1 | — |
| `should_accept_when_timeInForce_isFok` | TIF=FOK → passes step 1 | — |
| `should_reject_when_pegOrder_hasIocTif` | Peg + TIF=IOC → `OrdRejReason=0`, Text contains "TimeInForce not compatible with peg orders" | AC-PT-120 |
| `should_reject_when_pegOrder_hasFokTif` | Peg + TIF=FOK → same rejection | AC-PT-121 |
| `should_accept_when_pegOrder_hasDayTif` | Peg + TIF=Day → passes step 1a | AC-PT-123 |

### `PreTradeValidatorTradingModeTest`

Tests Rule TM-1 (step 2).

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_newOrder_when_instrumentTradingModeIsRfq` | `TradingMode=RFQ` → `OrdRejReason=2`, Text="Instrument is RFQ-only" | AC-PT-99 |
| `should_reject_cancelReplace_when_instrumentTradingModeIsRfq` | C/R + `TradingMode=RFQ` → `OrderCancelReject`, `OrdRejReason=2` | AC-PT-100 |
| `should_accept_cancel_when_instrumentTradingModeIsRfq` | `OrderCancelRequest` + `TradingMode=RFQ` → exempt | AC-PT-101 |
| `should_accept_newOrder_when_instrumentTradingModeIsOrder` | `TradingMode=ORDER` → passes TM-1 | AC-PT-102 |
| `should_accept_newOrder_when_instrumentTradingModeIsBoth` | `TradingMode=BOTH` → passes TM-1 | AC-PT-103 |
| `should_reject_newOrder_when_tradingModeUnconfigured_defaultsToOrder_forRfqCheck` | No `tradingMode` configured; QuoteRequest → rejected (defaults to ORDER) | AC-PT-84 |

### `PreTradeValidatorInstrumentStateTest`

Tests Rule I-1 (step 3).

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_newOrder_when_instrumentIsHalted` | HALTED → `OrdRejReason=2` | AC-PT-29 |
| `should_reject_newOrder_when_instrumentIsSuspended` | SUSPENDED → `OrdRejReason=2` | AC-PT-30 |
| `should_reject_newOrder_when_instrumentIsClosed` | CLOSED → `OrdRejReason=2` | — |
| `should_accept_newOrder_when_instrumentIsContinuous` | CONTINUOUS → not rejected by I-1 | AC-PT-31 |
| `should_accept_cancel_when_instrumentIsHalted` | `OrderCancelRequest` + HALTED → exempt from I-1 | AC-PT-32 |
| `should_reject_allMessages_when_instrumentInOpeningAuctionUncrossing` | `OPENING_AUCTION` (uncrossing) → all messages rejected including cancel | — |
| `should_reject_allMessages_when_instrumentInClosingAuctionUncrossing` | `CLOSING_AUCTION` → all messages rejected | — |
| `should_accept_cancel_when_instrumentInPreOpen` | PRE_OPEN → cancel accepted | — |
| `should_accept_cancel_when_instrumentInHalted` | HALTED → cancel accepted | AC-PT-32 |

### `PreTradeValidatorParticipantTest`

Tests Rule A-1 (step 4) and Rule A-2 (step 5).

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_newOrder_when_participantIsSuspended` | `suspended=true` → `OrdRejReason=0`, Text="Participant suspended" | AC-PT-36 |
| `should_accept_cancel_when_participantIsSuspended` | Suspend + `OrderCancelRequest` → exempt | AC-PT-37 |
| `should_accept_newOrder_when_participantIsNotSuspended` | `suspended=false` → passes A-1 | AC-PT-38 |
| `should_reject_newOrder_when_killSwitchActive` | `killSwitchActive=true` → `OrdRejReason=0`, Text="Kill switch active" | — |
| `should_accept_cancel_when_killSwitchActive` | Kill switch + cancel → exempt | — |
| `should_reject_newOrder_when_symbolNotInAuthorizationList` | Symbol not in `authorizedSymbols` → `OrdRejReason=1` | AC-PT-39 |
| `should_accept_newOrder_when_symbolInAuthorizationList` | Symbol in `authorizedSymbols` → passes A-2 | AC-PT-40 |
| `should_accept_allSymbols_when_noAuthorizationListConfigured` | Empty `authorizedSymbols` → all symbols permitted | AC-PT-41 |

### `PreTradeValidatorTransactTimeTest`

Tests Rule T-1 (staleness) and T-2 (future skew). Uses `FixedClock`.

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_when_transactTimeIsTooStale` | `serverClock - transactTime > maxAgeSeconds` → `OrdRejReason=4` | AC-PT-15 |
| `should_accept_when_transactTimeIsWithinStalenessThreshold` | Within threshold → passes | AC-PT-16 |
| `should_reject_when_transactTimeIsTooFarInFuture` | Future skew > maxAgeSeconds → `OrdRejReason=4` | AC-PT-46 |
| `should_accept_when_transactTimeIsSlightlyInFuture_withinTolerance` | Small positive future offset → passes | AC-PT-47 |
| `should_skip_transactTimeCheck_when_notConfigured` | `transactTimeMaxAgeSeconds` absent → check skipped | — |

### `PreTradeValidatorTradingHoursTest`

Tests Rule T-3. Uses `FixedClock`.

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_newOrder_when_outsideTradingHours` | Outside [open, close) → `OrdRejReason=2`, Text="Market not open" | AC-PT-17 |
| `should_accept_newOrder_when_withinTradingHours` | Inside window → passes | — |
| `should_accept_cancel_when_outsideTradingHours` | Cancel + outside hours → exempt | AC-PT-18 |
| `should_accept_when_tradingHoursNotConfigured` | No hours config → check skipped | — |
| `should_reject_at_closeTime_exclusive` | `now == close` exactly → rejected (close is exclusive) | — |
| `should_accept_at_openTime_inclusive` | `now == open` exactly → accepted (open is inclusive) | — |

### `PreTradeValidatorGtdExpiryTest`

Tests Rule T-4. Uses `FixedClock`.

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_gtdOrder_when_expireDateIsInPast` | Past `ExpireDate` → `OrdRejReason=4`, Text contains "GTD expiry" | AC-PT-19 |
| `should_accept_gtdOrder_when_expireDateIsInFuture` | Future `ExpireDate` → passes | AC-PT-20 |
| `should_reject_gtdOrder_when_expireTimeIsInPast_onSameDay` | `ExpireDate` today + past `ExpireTime` → rejected | — |
| `should_reject_gtdOrder_when_expireDateExceedsMaxGtdDays` | `ExpireDate` more than `max-gtd-days` forward → `OrdRejReason=11` (implemented in T-0236 as `PreTradeValidatorTimeTest.should_reject_gtdOrder_when_expiryIsPastTheLastAllowedDay`) | — |
| `should_accept_gtdOrder_when_expireDateWithinMaxGtdDays` | Within max-gtd-days → accepted | — |
| `should_skip_maxGtdDays_when_notConfigured` | `max-gtd-days` absent → no maximum enforced | — |

### `PreTradeValidatorMarketPhaseTest`

Tests Rule I-2 (step 9). All tests have `market-phase-enforcement=true`.

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_marketOrder_when_phaseIsPreOpen` | Market order + PRE_OPEN → `OrdRejReason=2` | AC-PT-33 |
| `should_accept_limitOrder_when_phaseIsPreOpen` | Limit + PRE_OPEN → accepted | AC-PT-34 |
| `should_reject_iocOrder_when_phaseIsClosingAuction` | IOC + CLOSING_AUCTION → `OrdRejReason=2` | AC-PT-35 |
| `should_reject_marketOrder_when_phaseIsIntradayAuctionCollection` | Market + INTRADAY_AUCTION collection → rejected | — |
| `should_accept_limitOrder_when_phaseIsIntradayAuctionCollection` | Limit + INTRADAY_AUCTION collection → accepted | — |
| `should_reject_stopOrder_when_phaseIsPreOpen` | Stop + PRE_OPEN → rejected | — |
| `should_accept_pegOrder_when_phaseIsPreClose` | Peg + PRE_CLOSE → accepted per phase table | — |
| `should_reject_pegOrder_when_phaseIsPreOpen` | Peg + PRE_OPEN → rejected | AC-PT-122 |
| `should_skip_phaseCheck_when_enforcementDisabled` | `market-phase-enforcement=false` → I-2 not evaluated | — |

### `PreTradeValidatorPegOrderTest`

Tests Rules P-PEG-1 through P-PEG-4 (steps 9a, 9b, 14a, 1a).

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_pegOrder_when_instrumentDoesNotSupportPegOrders` | `peg-orders.enabled=false` → `OrdRejReason=2` | AC-PT-117 |
| `should_reject_pegOrder_when_pegTypeIsInvalid` | Invalid peg type → `OrdRejReason=0` | AC-PT-118 |
| `should_reject_pegOrder_when_pegTypeIsAbsent` | Absent peg type → `OrdRejReason=0` | AC-PT-118 |
| `should_reject_pegOrder_when_offsetNotMultipleOfTickSize` | Non-zero offset not a tick multiple → `OrdRejReason=0` | AC-PT-119 |
| `should_accept_pegOrder_when_offsetIsZero` | Zero offset → valid regardless of tick size | — |
| `should_accept_pegOrder_when_allPegChecksPass` | MIDPOINT, zero offset, Day TIF, enabled instrument, CONTINUOUS → all P-PEG checks pass | AC-PT-123 |

### `PreTradeValidatorDuplicateClOrdIdTest`

Tests Rule D-1 (step 10).

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_newOrder_when_clOrdIdAlreadyUsedInSameSession` | Duplicate `ClOrdID` → `OrdRejReason=6`, Text="Duplicate ClOrdID" | AC-PT-42 |
| `should_accept_sameClOrdId_inDifferentSession` | Same `ClOrdID` in different session → not rejected | AC-PT-43 |
| `should_reject_when_clOrdIdOfCancelledOrderReused` | Previously cancelled order's `ClOrdID` → rejected | AC-PT-44 |
| `should_reject_cancelReplace_when_newClOrdIdPreviouslyUsed` | C/R with already-used `ClOrdID` → `OrderCancelReject` | AC-PT-45 |

### `PreTradeValidatorRateLimitTest`

Tests Rule R-1 (step 11). Uses `FixedClock` to control second boundaries.

| Method | Validates | AC |
|--------|-----------|----|
| `should_accept_orders_within_rateLimit` | Orders below per-second cap → accepted | AC-PT-48 |
| `should_reject_when_rateLimitExceeded` | Token exhaustion → `OrdRejReason=0`, Text contains "rate limit" | AC-PT-49 |
| `should_not_consume_rateLimit_token_for_cancelRequest` | `OrderCancelRequest` → does not decrement token | AC-PT-50 |
| `should_refill_tokens_at_secondBoundary` | Clock advances to next second → tokens refill | — |
| `should_allow_burst_above_perSecondLimit` | Burst tokens consumed first, then per-second cap applies | — |
| `should_skip_rateLimitCheck_when_notConfigured` | `orders-per-second` absent → check skipped | — |

### `PreTradeValidatorFirmRateLimitTest`

Tests Rule R-1F (step 11a).

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_when_firmRateLimitExceeded_acrossTwoSessions` | Two sessions same firm; second order exceeds firm cap → rejected | AC-PT-124 |
| `should_apply_perFirmOverride_not_globalDefault` | Per-firm override above global; within per-firm limit → not rejected | AC-PT-125 |
| `should_skip_firmRateLimit_when_perFirmOverrideIsZero` | Per-firm value=0; global configured → R-1F skipped | AC-PT-126 |
| `should_skip_firmRateLimit_when_sessionHasNoFirmId` | No `firm-id` on session → R-1F skipped | AC-PT-127 |
| `should_apply_sessionRateLimit_before_firmRateLimit` | Session limit hit → rejected before R-1F evaluated | — |

### `PreTradeValidatorRestingOrdersTest`

Tests Rule R-2 (step 12).

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_when_maxRestingOrdersReached` | Resting count == limit → `OrdRejReason=3`, Text contains "Maximum resting orders" | AC-PT-51 |
| `should_accept_when_belowMaxRestingOrders` | Count < limit → not rejected | AC-PT-52 |
| `should_notApplyR2_toCancelReplace` | C/R → R-2 check skipped (order already counted) | — |
| `should_skip_restingOrderCheck_when_notConfigured` | `max-resting-orders` absent → check skipped | — |

### `PreTradeValidatorPriceTest`

Tests Rules P-4 (step 13), P-1 (step 14), P-2 (step 15), P-3 (step 16), P-AGG-1 (step 16a).

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_when_limitOrderPriceIsZero` | price=0 → P-4: `OrdRejReason=0`, Text="Price must be positive" | — |
| `should_reject_when_limitOrderPriceIsNegative` | price < 0 → P-4 rejected | — |
| `should_not_apply_positiveGuard_to_marketOrder` | Market order → P-4 skipped | — |
| `should_reject_when_priceNotMultipleOfTickSize` | price % tickSize != 0 → `OrdRejReason=0`, Text="Price not a multiple of tick size" | AC-PT-01 |
| `should_accept_when_priceIsMultipleOfTickSize` | price % tickSize == 0 → accepted | AC-PT-02 |
| `should_reject_stopLimit_when_stopPriceNotMultipleOfTickSize` | Stop-limit: stop price fails P-1 | AC-PT-03 |
| `should_reject_stopLimit_when_limitPriceNotMultipleOfTickSize` | Stop-limit: limit price fails P-1 | AC-PT-03 |
| `should_reject_when_priceBelowMinPrice` | price < lowest-price → `OrdRejReason=3`, Text="Price below minimum" | AC-PT-04 |
| `should_reject_when_priceAboveMaxPrice` | price > highest-price → `OrdRejReason=3`, Text="Price above maximum" | AC-PT-05 |
| `should_accept_when_priceWithinPriceBand_lastTradeReference` | Price within band, LAST_TRADE ref → accepted | AC-PT-06 |
| `should_reject_when_priceOutsidePriceBand_lastTradeReference` | Price outside band → `OrdRejReason=3`, Text="Price outside permitted band" | AC-PT-07 |
| `should_skip_priceBandCheck_when_noLastTradeAvailable` | No last trade (cold start) → check skipped, order accepted | AC-PT-08 |
| `should_skip_priceBandCheck_for_marketOrder` | Market order → P-3 not applied | AC-PT-09 |
| `should_use_bestAsk_asPriceBandReference_for_buyOrder_when_configuredBestOpposite` | Buy + BEST_OPPOSITE → uses best ask | AC-PT-10 |
| `should_use_bestBid_asPriceBandReference_for_sellOrder_when_configuredBestOpposite` | Sell + BEST_OPPOSITE → uses best bid | AC-PT-10 |
| `should_use_persistedReference_when_noLiveReferenceAvailable` | Persisted reference loaded at startup → used for P-3 | AC-PT-104 |
| `should_skip_priceBand_when_noPersistedOrLiveReference` | No reference at all → check skipped | AC-PT-105 |
| `should_reject_when_aggressiveBuyPricedTooFarAboveBestAsk` | Buy limit > bestAsk + threshold → `OrdRejReason=3`, Text="Order price too aggressive" | — |
| `should_accept_when_aggressiveBuyPricedWithinThreshold` | Buy limit within max-ticks → accepted | — |
| `should_skip_aggressivenessCheck_when_oppositeSideIsEmpty` | No resting asks → P-AGG-1 skipped | — |
| `should_apply_tighter_of_ticksAndBps_threshold_for_aggressiveness` | Both max-ticks and max-bps configured → tighter applies | — |

### `PreTradeValidatorStopPriceTest`

Tests Rule C-1 (step 17).

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_stopBuy_when_stopPriceBelowLastTrade` | Stop-buy, stopPrice < lastTrade → `OrdRejReason=0`, Text contains "stop price" | AC-PT-68 |
| `should_reject_stopSell_when_stopPriceAboveLastTrade` | Stop-sell, stopPrice > lastTrade → rejected | AC-PT-69 |
| `should_accept_stopBuy_when_stopPriceAboveLastTrade` | Stop-buy, stopPrice > lastTrade → passes C-1 | AC-PT-70 |
| `should_skip_stopSanityCheck_when_noReferenceAvailable` | No last trade → C-1 skipped, order accepted | AC-PT-71 |
| `should_use_persistedReference_for_stopSanity` | Persisted reference used → C-1 evaluated against it | AC-PT-108 |
| `should_skip_stopSanity_when_noPersistedOrLiveReference` | No reference → accepted | AC-PT-109 |
| `should_reject_buyStopLimit_when_limitPriceLessThanStopPrice` | Buy stop-limit: limitPrice < stopPrice → `OrdRejReason=0`, Text contains "Stop-limit price relationship" | AC-PT-71a |
| `should_reject_sellStopLimit_when_limitPriceGreaterThanStopPrice` | Sell stop-limit: limitPrice > stopPrice → rejected | AC-PT-71b |
| `should_accept_buyStopLimit_when_limitPriceAtLeastStopPrice` | Buy stop-limit: limitPrice >= stopPrice → valid | AC-PT-71c |
| `should_accept_sellStopLimit_when_limitPriceAtMostStopPrice` | Sell stop-limit: limitPrice <= stopPrice → valid | AC-PT-71d |

### `PreTradeValidatorQuantityTest`

Tests Rules Q-1 through Q-5 (steps 18–22).

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_when_quantityBelowMinQty` | qty < min-qty → `OrdRejReason=3` | AC-PT-11 |
| `should_reject_when_quantityAboveMaxQty` | qty > max-qty → `OrdRejReason=3` | AC-PT-12 |
| `should_reject_when_quantityNotMultipleOfLotSize` | qty % lotSize != 0 → `OrdRejReason=0` | AC-PT-13 |
| `should_accept_when_quantityEqualsMinQty` | qty == min-qty → at boundary, accepted | AC-PT-14 |
| `should_reject_when_minQtyIsNotPositive` | MinQty <= 0 → `OrdRejReason=0`, Text="MinQty must be positive" | — |
| `should_reject_when_minQtyExceedsOrderQty` | MinQty > OrderQty → `OrdRejReason=0` | — |
| `should_reject_when_minQtyNotMultipleOfLotSize` | MinQty % lotSize != 0 → `OrdRejReason=0` | — |
| `should_skip_minQtyValidation_when_minQtyAbsentOrZero` | MinQty=0 → Q-4 skipped | — |
| `should_reject_when_displayQtyIsNotPositive` | DisplayQty <= 0 → `OrdRejReason=0` | — |
| `should_reject_when_displayQtyExceedsOrderQty` | DisplayQty > OrderQty → `OrdRejReason=0` | — |
| `should_reject_when_displayQtyBelowInstrumentMinimum` | DisplayQty < instrument.minDisplayQty → `OrdRejReason=0` | — |
| `should_skip_displayQtyValidation_when_displayQtyAbsentOrZero` | DisplayQty=0 → Q-5 skipped (non-iceberg order) | — |

### `PreTradeValidatorNotionalTest`

Tests Rule N-1 (step 23). Uses `LastTradePriceCache` stub.

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_when_limitOrderNotionalExceedsCap` | price × qty > max-order-notional → `OrdRejReason=3` | AC-PT-54 |
| `should_accept_when_limitOrderNotionalWithinCap` | price × qty <= max-order-notional → accepted | AC-PT-55 |
| `should_reject_marketOrder_when_collarLimitNotionalExceedsCap` | Market order, collar configured, collar-limit price × qty > cap → rejected | AC-PT-56 |
| `should_skip_n1_for_marketOrder_when_noCollarConfigured` | Market order, no collar → N-1 skipped | AC-PT-57 |
| `should_skip_n1_for_marketOrder_when_collarConfigured_but_noReferencePrice` | Market order, collar configured, no reference → N-1 skipped | AC-PT-57a |
| `should_use_persistedReference_for_marketOrderNotional` | Market order, collar configured, persisted reference → notional computed from persisted | AC-PT-107 |

### `PreTradeValidatorOpenExposureTest`

Tests Rule N-2 (step 24) and Rule N-2F (step 24a).

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_when_newOrderExceedsOpenExposureLimit` | runningExposure + newNotional > max-open-exposure → `OrdRejReason=3` | AC-PT-58 |
| `should_accept_when_newOrderWithinOpenExposureLimit` | Within limit → not rejected | AC-PT-59 |
| `should_apply_deltaOnly_for_cancelReplace_openExposure` | C/R decreasing qty: delta is negative; check passes; running sum decreases | AC-PT-NR-1 |
| `should_reject_when_firmAggregateExposureExceedsLimit` | Two sessions same firm; combined exposure > max-firm-open-exposure → `OrdRejReason=3`, Text contains "Firm open order exposure" | AC-PT-111 |
| `should_accept_when_firmAggregateExposureWithinLimit` | Combined within limit → accepted | AC-PT-112 |
| `should_apply_perFirmOverride_forFirmExposure` | Per-firm override below global; firm exceeds per-firm limit → rejected; global not applied | AC-PT-113 |
| `should_skip_firmExposure_when_perFirmOverrideIsZero` | Per-firm=0; global positive → N-2F skipped | AC-PT-114 |
| `should_skip_firmExposure_when_sessionHasNoFirmId` | No firm-id → N-2F skipped | AC-PT-115 |

### `PreTradeValidatorPositionTest`

Tests Rule N-3 (step 25).

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_buyOrder_when_wouldExceedNetLongPosition` | netQty + orderQty > max-net-long → `OrdRejReason=3` | AC-PT-61 |
| `should_reject_sellOrder_when_wouldExceedNetShortPosition` | netQty - orderQty < -max-net-short → `OrdRejReason=3` | AC-PT-62 |
| `should_reject_when_wouldExceedGrossPosition` | longQty + shortQty + orderQty > max-gross → `OrdRejReason=3` | AC-PT-63 |
| `should_skip_positionCheck_when_notConfigured` | No position limits configured → N-3 skipped | — |

### `PreTradeValidatorDailyVolumeTest`

Tests Rule N-4 (step 26).

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_when_dailyCumQtyPlusOrderQtyExceedsDailyLimit` | cumQty + orderQty > max-daily-qty → `OrdRejReason=3` | AC-PT-65 |
| `should_accept_when_dailyVolumeWithinLimit` | Within limit → accepted | AC-PT-66 |
| `should_not_apply_n4_to_cancelReplace` | C/R → N-4 skipped | — |
| `should_skip_dailyVolumeCheck_when_notConfigured` | No daily limits → N-4 skipped | — |

### `PreTradeValidatorShortSellTest`

Tests Rule SS-1 (step 27) and Rule SS-2 (step 28).

| Method | Validates | AC |
|--------|-----------|----|
| `should_accept_shortSell_when_locateObtained` | Side=5, tag 114=N → passes SS-1 | AC-PT-72 |
| `should_reject_shortSell_when_locateAbsent_and_enforcementEnabled` | Side=5, no locate, enforcement=true → `OrdRejReason=0`, Text contains "locate" | AC-PT-73 |
| `should_skip_ss1_when_enforcementNotConfigured` | `short-sell-enforcement=false` → SS-1 skipped | AC-PT-74 |
| `should_accept_shortSell_when_ssrActive_and_pricedAboveBestBid` | SSR active, price > bestBidPx → accepted | AC-PT-75 |
| `should_reject_shortSell_when_ssrActive_and_pricedAtBestBid` | SSR active, price == bestBidPx → `OrdRejReason=3` | AC-PT-76 |
| `should_reject_shortSell_when_ssrActive_and_pricedBelowBestBid` | SSR active, price < bestBidPx → rejected | AC-PT-76 |
| `should_skip_ss2_when_ssrNotTriggeredForInstrument` | SSR not active → SS-2 skipped | AC-PT-77 |
| `should_accept_sellShortExempt_without_ssrRestriction` | Side=6 → SS-2 skipped | — |

### `PreTradeValidatorWashTradeTest`

Tests Rule WT-1 (step 29).

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_when_aggressorWouldMatchRestingOrder_fromSameFirm` | Same-firm crossing → `OrdRejReason=0`, Text contains "Wash trade" | AC-PT-78 |
| `should_accept_when_aggressorWouldMatchRestingOrder_fromDifferentFirm` | Different firm → not rejected | AC-PT-79 |
| `should_skip_wt1_when_firmLevelSmpNotConfigured` | `firm-level-smp=false` → WT-1 skipped | AC-PT-80 |

### `PreTradeValidatorCancelReplaceTest`

Tests Rule CR-1 cancel/replace re-validation semantics.

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_cancelReplace_when_newPriceNotMultipleOfTickSize` | Price changed to non-tick-multiple → `OrderCancelReject` | AC-PT-26 |
| `should_reject_cancelReplace_when_newQtyBelowMinQty` | Qty changed below min-qty → `OrderCancelReject` | AC-PT-27 |
| `should_skip_priceChecks_when_priceUnchanged_on_cancelReplace` | Price not changed → P-1, P-2, P-3 not re-run | — |
| `should_always_apply_tradingState_check_on_cancelReplace` | HALTED instrument → C/R rejected even if price unchanged | — |
| `should_always_apply_participantSuspension_on_cancelReplace` | Suspended participant → C/R rejected | — |
| `should_not_apply_r2_on_cancelReplace` | R-2 skipped for C/R | — |
| `should_not_apply_n4_on_cancelReplace` | N-4 skipped for C/R | — |
| `should_apply_n2_deltaOnly_on_cancelReplace` | N-2 delta check on C/R | AC-PT-NR-1 |
| `should_check_both_stopPrice_and_limitPrice_independently_for_stopLimit_cancelReplace` | Both prices re-validated if both change | — |

### `PreTradeValidatorRfqTest`

Tests RFQ validation rules RF-1 through RF-6 and risk rules.

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_quoteRequest_when_instrumentIsOrderModeOnly` | `tradingMode=ORDER` → `OrdRejReason=2` | AC-PT-81 |
| `should_accept_quoteRequest_when_instrumentIsRfqMode` | `tradingMode=RFQ` → passes RF-1 | AC-PT-82 |
| `should_accept_quoteRequest_when_instrumentIsBothMode` | `tradingMode=BOTH` → passes RF-1 | AC-PT-83 |
| `should_reject_quoteRequest_from_dealerRole` | Role=DEALER → `OrdRejReason=0` | AC-PT-85 |
| `should_accept_quoteRequest_from_requesterRole` | Role=REQUESTER → passes RF-2 | AC-PT-86 |
| `should_accept_quoteRequest_from_bothRole` | Role=BOTH → passes RF-2 | AC-PT-87 |
| `should_reject_quote_from_requesterRole` | Role=REQUESTER → `OrdRejReason=0` | AC-PT-88 |
| `should_accept_quote_from_dealerRole` | Role=DEALER → passes RF-3 | AC-PT-89 |
| `should_reject_quote_when_dealerNotInAllowlist` | Dealer not in per-instrument allowlist → `OrdRejReason=1` | AC-PT-90 |
| `should_accept_quote_when_dealerInAllowlist` | Dealer in allowlist → passes RF-4 | AC-PT-91 |
| `should_accept_quote_when_noAllowlistConfigured` | No allowlist → all dealers eligible | AC-PT-92 |
| `should_reject_quote_when_qtyBelowMinQty` | Quote qty < min-qty → `OrdRejReason=3` | AC-PT-93 |
| `should_reject_twoSidedQuote_when_askQtyBelowMinQty` | Bid valid, ask qty < min-qty → rejected | AC-PT-94 |
| `should_reject_quote_referencing_unknownRfqId` | Unknown `RfqId` → `OrdRejReason=0` | AC-PT-95 |
| `should_reject_quote_referencing_closedRfq` | Closed RFQ in `ActiveRfqSet` removed → rejected | AC-PT-96 |
| `should_accept_quote_referencing_openRfq` | `RfqId` in `ActiveRfqSet` → passes RF-6 | AC-PT-97 |
| `should_reject_quoteResponse_when_instrumentIsOrderModeOnly` | QuoteResponse + ORDER mode → rejected | AC-PT-98 |
| `should_reject_dealerQuote_when_notionalExceedsCap` | quote price × qty > max-order-notional → `OrdRejReason=3` | AC-PT-128 |
| `should_accept_dealerQuote_when_notionalWithinCap` | Within cap → passes RF-N-1D | AC-PT-129 |
| `should_reject_twoSidedDealerQuote_when_askSideExceedsNotionalCap` | Bid valid, ask notional > cap → rejected | AC-PT-130 |
| `should_apply_perFirmNotionalOverride_for_dealerQuote` | Per-firm override; within per-firm limit → not rejected | AC-PT-131 |

### `PreTradeValidatorOrderingTest`

Tests that validation steps fire in the correct order (earlier step rejects before later step).

| Method | Validates | AC |
|--------|-----------|----|
| `should_reject_at_tifStep_before_instrumentStateStep` | Invalid TIF + HALTED instrument → TIF rejection (step 1 before step 3) | — |
| `should_reject_at_instrumentStateStep_before_participantStep` | HALTED + suspended participant → state rejection (step 3 before step 4) | — |
| `should_reject_at_participantStep_before_priceStep` | Suspended + bad price → participant rejection (step 4 before step 13) | — |
| `should_reject_at_rateLimitStep_before_priceStep` | Rate limit exhausted + bad price → rate limit rejection (step 11 before step 13) | — |

### `PreTradeValidatorUnconfiguredTest`

| Method | Validates | AC |
|--------|-----------|----|
| `should_accept_all_orders_when_noPreTradeLimitsConfigured` | All optional checks absent → all orders pass | AC-PT-28 |

### `RateLimiterTest`

| Method | Validates |
|--------|-----------|
| `should_allow_consumption_up_to_capacity` | Fill up to tokensPerSecond |
| `should_reject_when_capacity_exceeded` | Token exhaustion returns false |
| `should_refill_tokens_when_second_advances` | New second → full refill |
| `should_not_exceed_burst_on_refill` | Burst cap respected |
| `should_be_deterministic_with_fixedClock` | FixedClock controls second boundary |

### `FirmRateLimiterTest`

| Method | Validates |
|--------|-----------|
| `should_track_each_firm_independently` | Firm A exhausted, Firm B not affected |
| `should_apply_perFirmOverride_above_global` | Per-firm config overrides global |
| `should_return_false_for_unknownFirmId_when_globalApplies` | Unknown firm gets global limit |
| `should_be_thread_safe_on_sameTokenBucket` | Multiple threads calling `tryConsume()` on shared bucket; total consumptions == capacity |

### `OpenOrderTrackerTest`

| Method | Validates |
|--------|-----------|
| `should_increment_restingCount_on_addOrder` | Count increases |
| `should_decrement_restingCount_on_removeOrder` | Count decreases |
| `should_reject_when_maxRestingCountReached` | `tryAddOrder` returns false at limit |
| `should_reject_when_maxExposureReached` | `tryAddOrder` returns false when notional sum would exceed cap |
| `should_update_notional_on_replace` | `tryReplaceOrder` adjusts running sum correctly |
| `should_accept_replace_when_deltaIsNegative` | Decreasing notional always passes |

### `PositionStoreTest`

| Method | Validates |
|--------|-----------|
| `should_track_longQty_on_buyFill` | `longQty` increases |
| `should_track_shortQty_on_sellFill` | `shortQty` increases |
| `should_reject_buy_when_netLongLimitBreached` | `checkAndReserveBuy` returns false |
| `should_reject_sell_when_netShortLimitBreached` | `checkAndReserveSell` returns false |
| `should_reject_when_grossLimitBreached` | Gross cap enforced |
| `should_reset_all_positions_on_resetAll` | `resetAll()` zeroes all records |
| `should_be_thread_safe_under_concurrent_fills` | Two threads updating same `PositionRecord`; final total consistent |

### `DailyVolumeStoreTest`

| Method | Validates |
|--------|-----------|
| `should_accumulate_dailyCumQty_on_fills` | Running qty sum grows |
| `should_accumulate_dailyCumNotional_on_fills` | Running notional sum grows |
| `should_reject_when_dailyQtyLimitBreached` | Returns false |
| `should_reject_when_dailyNotionalLimitBreached` | Returns false |
| `should_reset_all_records_on_resetAll` | `resetAll()` zeroes all records |

### `SessionTradingStateCacheTest`

| Method | Validates |
|--------|-----------|
| `should_return_initialState_on_get` | State from construction |
| `should_reflect_updatedState_after_set` | `set()` then `get()` returns new value |
| `should_see_writtenState_from_differentThread` | Cross-thread visibility via `ConcurrentHashMap` |
| `should_return_null_for_unknownInstrumentId` | No NPE, null returned |

### `GtdExpiryMonitorTest`

| Method | Validates |
|--------|-----------|
| `should_synthesizeCancel_when_gtdOrderExpires` | `Cancel` command dispatched to `SessionDispatcher` |
| `should_removeOrderFromTracker_before_sendingCancel` | `openOrderTracker.removeOrder()` called before `send()` |
| `should_not_double_decrement_when_matchingEventAlsoArrives` | Guard against double-decrement |
| `should_fire_at_correctExpireTime` | Uses `FixedClock`; fires when `now >= expireAt` |
| `should_handle_multipleExpiriesAtSameTime` | All orders expiring at same `Instant` are processed in one batch |

### `MarketConfigValidatorPreTradeTest`

| Method | Validates | AC |
|--------|-----------|-----|
| `should_failStartup_when_priceBandEnabledWithZeroWidthBps` | `price-band.enabled=true`, `width-bps=0` → startup fails with descriptive error | AC-PT-110 |
| `should_failStartup_when_washTradePrevention_enabled_and_smpIsNone` | `firm-level-smp=true`, `self-match-prevention=NONE` → `ConfigurationException` | — |
| `should_succeed_startup_when_priceBandWidthBpsIsOne` | `width-bps=1` → valid | — |
| `should_succeed_startup_when_washTradePrevention_enabled_and_smpIsNotNone` | `firm-level-smp=true`, `self-match-prevention=CANCEL_AGGRESSIVE` → valid | — |

---

## Integration Tests

Integration tests wire real implementations of all `market-session` components together without a Spring context. They use `InProcessTransport` with `market-matching` to exercise the full path from `FIXTranslator` through `PreTradeValidator` to the matching engine and back via `ExecutionReportBuilder`.

### `PreTradeChecksIntegrationTest`

Tests AC-IDs labelled "Integration" that require a real matching layer response.

| Method | Validates | AC |
|--------|-----------|-----|
| `should_cancelDayOrder_at_marketClose` | Day order resting; `TradingScheduler` fires close; client receives `ExecType=Cancelled` | AC-PT-21 |
| `should_cancelGtcOrder_at_marketClose` | GTC resting at close → same cancellation as Day | AC-PT-22 |
| `should_freeRestingCount_after_fill_allowingNewOrder` | Fill reduces count; subsequent NOS that was at limit now accepted | AC-PT-53 |
| `should_freeOpenExposure_after_fill_allowingNewOrder` | Fill reduces exposure; previously blocked NOS now accepted | AC-PT-60 |
| `should_freePositionLimit_after_sellFill_allowingBuyOrder` | Sell fill reduces net long; subsequent buy accepted | AC-PT-64 |
| `should_resetDailyVolumeCounters_at_marketOpen` | Counters reach daily cap; market open fires; counters reset; next order accepted | AC-PT-67 |
| `should_skipN1_marketOrder_no_referencePrice_matching_rejects` | Market order, collar configured, no reference → pre-trade passes; matching layer rejects | AC-PT-106 |

### `GtdLifecycleIntegrationTest`

| Method | Validates | AC |
|--------|-----------|-----|
| `should_expireGtdOrder_at_expireTime_delivering_expiryReport` | GTD order; `FixedClock` advances past `ExpireTime`; `GtdExpiryMonitor` fires; client receives `ExecType=Expired` | AC-PT-23 |
| `should_cancelGtdOrder_at_marketClose_when_expireTimeIsAfterClose` | GTD with far-future `ExpireTime`; market close fires first → cancel, not expiry | AC-PT-24 |

### `FirmExposureIntegrationTest`

| Method | Validates | AC |
|--------|-----------|-----|
| `should_freeFirmLevelExposure_after_fill_allowingSecondSessionOrder` | Two sessions same firm; session A fill reduces firm exposure; session B order now accepted | AC-PT-116 |
| `should_freeFirmLevelExposure_for_cancelReplace_withNegativeDelta` | C/R decreasing notional reduces firm exposure | — |

---

## Performance Tests (JMH)

Benchmarks live in `market-session/src/test/java/.../bench/`. Run with:

```bash
cd market/
mvn package
java -jar market-session/target/benchmarks.jar -f 1 -wi 5 -i 10
```

### `PreTradeValidatorBenchmark`

Measures hot-path throughput and latency of the full 29-step validation pipeline for a `NewOrderSingle` in the no-rejection (accepted) path with all optional checks enabled.

**Setup:** Pre-allocate all validator dependencies with populated caches (`LastTradePriceCache`, `BestPriceCache`, `OpenOrderTracker` below limits, `PositionStore` below limits). Use a `@State(Scope.Benchmark)` object to hold a reusable `OrderContext`.

| Benchmark Method | Mode | Target | Description |
|-----------------|------|--------|-------------|
| `validateNewOrderSingle_allChecksEnabled` | `throughput` | ≥ 500,000 calls/s | Full 29-step pipeline, all optional checks active, order accepted |
| `validateNewOrderSingle_minimalChecks` | `throughput` | ≥ 1,000,000 calls/s | Only tick-size and TIF checks enabled |
| `validateCancelReplace_priceChanged` | `throughput` | ≥ 400,000 calls/s | C/R with changed price: price checks re-run |
| `rateLimiter_tryConsume` | `throughput` | ≥ 50,000,000 calls/s | Isolated `TokenBucket.tryConsume()` micro-benchmark |

**Target rationale:** The session layer is not the allocation-free hot path (N-03 applies only to the matching layer), but `PreTradeValidator` runs on the QFJ session thread for every inbound order. At 10,000 matched orders/second (N-02) with a typical accept rate, the session thread must process inbound orders at least 2–5× the matching rate to avoid queue buildup. 500,000 calls/s is well above this requirement and leaves headroom for QFJ parsing overhead.

---

## Acceptance Criteria Coverage

| AC-ID | Rule | Test Class | Test Method |
|-------|------|-----------|-------------|
| AC-PT-01 | P-1 | `PreTradeValidatorPriceTest` | `should_reject_when_priceNotMultipleOfTickSize` |
| AC-PT-02 | P-1 | `PreTradeValidatorPriceTest` | `should_accept_when_priceIsMultipleOfTickSize` |
| AC-PT-03 | P-1 | `PreTradeValidatorPriceTest` | `should_reject_stopLimit_when_stopPriceNotMultipleOfTickSize`, `should_reject_stopLimit_when_limitPriceNotMultipleOfTickSize` |
| AC-PT-04 | P-2 | `PreTradeValidatorPriceTest` | `should_reject_when_priceBelowMinPrice` |
| AC-PT-05 | P-2 | `PreTradeValidatorPriceTest` | `should_reject_when_priceAboveMaxPrice` |
| AC-PT-06 | P-3 | `PreTradeValidatorPriceTest` | `should_accept_when_priceWithinPriceBand_lastTradeReference` |
| AC-PT-07 | P-3 | `PreTradeValidatorPriceTest` | `should_reject_when_priceOutsidePriceBand_lastTradeReference` |
| AC-PT-08 | P-3 | `PreTradeValidatorPriceTest` | `should_skip_priceBandCheck_when_noLastTradeAvailable` |
| AC-PT-09 | P-3 | `PreTradeValidatorPriceTest` | `should_skip_priceBandCheck_for_marketOrder` |
| AC-PT-10 | P-3 | `PreTradeValidatorPriceTest` | `should_use_bestAsk_asPriceBandReference_for_buyOrder_when_configuredBestOpposite`, `should_use_bestBid_asPriceBandReference_for_sellOrder_when_configuredBestOpposite` |
| AC-PT-11 | Q-1 | `PreTradeValidatorQuantityTest` | `should_reject_when_quantityBelowMinQty` |
| AC-PT-12 | Q-2 | `PreTradeValidatorQuantityTest` | `should_reject_when_quantityAboveMaxQty` |
| AC-PT-13 | Q-3 | `PreTradeValidatorQuantityTest` | `should_reject_when_quantityNotMultipleOfLotSize` |
| AC-PT-14 | Q-1 | `PreTradeValidatorQuantityTest` | `should_accept_when_quantityEqualsMinQty` |
| AC-PT-15 | T-1 | `PreTradeValidatorTransactTimeTest` | `should_reject_when_transactTimeIsTooStale` |
| AC-PT-16 | T-1 | `PreTradeValidatorTransactTimeTest` | `should_accept_when_transactTimeIsWithinStalenessThreshold` |
| AC-PT-17 | T-3 | `PreTradeValidatorTradingHoursTest` | `should_reject_newOrder_when_outsideTradingHours` |
| AC-PT-18 | T-3 | `PreTradeValidatorTradingHoursTest` | `should_accept_cancel_when_outsideTradingHours` |
| AC-PT-19 | T-4 | `PreTradeValidatorGtdExpiryTest` | `should_reject_gtdOrder_when_expireDateIsInPast` |
| AC-PT-20 | T-4 | `PreTradeValidatorGtdExpiryTest` | `should_accept_gtdOrder_when_expireDateIsInFuture` |
| AC-PT-21 | TIF-1 | `PreTradeChecksIntegrationTest` | `should_cancelDayOrder_at_marketClose` |
| AC-PT-22 | TIF-1 | `PreTradeChecksIntegrationTest` | `should_cancelGtcOrder_at_marketClose` |
| AC-PT-23 | TIF-2 | `GtdLifecycleIntegrationTest` | `should_expireGtdOrder_at_expireTime_delivering_expiryReport` |
| AC-PT-24 | TIF-2/TIF-1 | `GtdLifecycleIntegrationTest` | `should_cancelGtdOrder_at_marketClose_when_expireTimeIsAfterClose` |
| AC-PT-25 | TIF | `PreTradeValidatorTifTest` | `should_reject_when_timeInForce_isSessions` |
| AC-PT-26 | P-1/CR-1 | `PreTradeValidatorCancelReplaceTest` | `should_reject_cancelReplace_when_newPriceNotMultipleOfTickSize` |
| AC-PT-27 | Q-1/CR-1 | `PreTradeValidatorCancelReplaceTest` | `should_reject_cancelReplace_when_newQtyBelowMinQty` |
| AC-PT-28 | — | `PreTradeValidatorUnconfiguredTest` | `should_accept_all_orders_when_noPreTradeLimitsConfigured` |
| AC-PT-29 | I-1 | `PreTradeValidatorInstrumentStateTest` | `should_reject_newOrder_when_instrumentIsHalted` |
| AC-PT-30 | I-1 | `PreTradeValidatorInstrumentStateTest` | `should_reject_newOrder_when_instrumentIsSuspended` |
| AC-PT-31 | I-1 | `PreTradeValidatorInstrumentStateTest` | `should_accept_newOrder_when_instrumentIsContinuous` |
| AC-PT-32 | I-1 | `PreTradeValidatorInstrumentStateTest` | `should_accept_cancel_when_instrumentIsHalted` |
| AC-PT-33 | I-2 | `PreTradeValidatorMarketPhaseTest` | `should_reject_marketOrder_when_phaseIsPreOpen` |
| AC-PT-34 | I-2 | `PreTradeValidatorMarketPhaseTest` | `should_accept_limitOrder_when_phaseIsPreOpen` |
| AC-PT-35 | I-2 | `PreTradeValidatorMarketPhaseTest` | `should_reject_iocOrder_when_phaseIsClosingAuction` |
| AC-PT-36 | A-1 | `PreTradeValidatorParticipantTest` | `should_reject_newOrder_when_participantIsSuspended` |
| AC-PT-37 | A-1 | `PreTradeValidatorParticipantTest` | `should_accept_cancel_when_participantIsSuspended` |
| AC-PT-38 | A-1 | `PreTradeValidatorParticipantTest` | `should_accept_newOrder_when_participantIsNotSuspended` |
| AC-PT-39 | A-2 | `PreTradeValidatorParticipantTest` | `should_reject_newOrder_when_symbolNotInAuthorizationList` |
| AC-PT-40 | A-2 | `PreTradeValidatorParticipantTest` | `should_accept_newOrder_when_symbolInAuthorizationList` |
| AC-PT-41 | A-2 | `PreTradeValidatorParticipantTest` | `should_accept_allSymbols_when_noAuthorizationListConfigured` |
| AC-PT-42 | D-1 | `PreTradeValidatorDuplicateClOrdIdTest` | `should_reject_newOrder_when_clOrdIdAlreadyUsedInSameSession` |
| AC-PT-43 | D-1 | `PreTradeValidatorDuplicateClOrdIdTest` | `should_accept_sameClOrdId_inDifferentSession` |
| AC-PT-44 | D-1 | `PreTradeValidatorDuplicateClOrdIdTest` | `should_reject_when_clOrdIdOfCancelledOrderReused` |
| AC-PT-45 | D-1 | `PreTradeValidatorDuplicateClOrdIdTest` | `should_reject_cancelReplace_when_newClOrdIdPreviouslyUsed` |
| AC-PT-46 | T-2 | `PreTradeValidatorTransactTimeTest` | `should_reject_when_transactTimeIsTooFarInFuture` |
| AC-PT-47 | T-2 | `PreTradeValidatorTransactTimeTest` | `should_accept_when_transactTimeIsSlightlyInFuture_withinTolerance` |
| AC-PT-48 | R-1 | `PreTradeValidatorRateLimitTest` | `should_accept_orders_within_rateLimit` |
| AC-PT-49 | R-1 | `PreTradeValidatorRateLimitTest` | `should_reject_when_rateLimitExceeded` |
| AC-PT-50 | R-1 | `PreTradeValidatorRateLimitTest` | `should_not_consume_rateLimit_token_for_cancelRequest` |
| AC-PT-51 | R-2 | `PreTradeValidatorRestingOrdersTest` | `should_reject_when_maxRestingOrdersReached` |
| AC-PT-52 | R-2 | `PreTradeValidatorRestingOrdersTest` | `should_accept_when_belowMaxRestingOrders` |
| AC-PT-53 | R-2 | `PreTradeChecksIntegrationTest` | `should_freeRestingCount_after_fill_allowingNewOrder` |
| AC-PT-54 | N-1 | `PreTradeValidatorNotionalTest` | `should_reject_when_limitOrderNotionalExceedsCap` |
| AC-PT-55 | N-1 | `PreTradeValidatorNotionalTest` | `should_accept_when_limitOrderNotionalWithinCap` |
| AC-PT-56 | N-1 | `PreTradeValidatorNotionalTest` | `should_reject_marketOrder_when_collarLimitNotionalExceedsCap` |
| AC-PT-57 | N-1 | `PreTradeValidatorNotionalTest` | `should_skip_n1_for_marketOrder_when_noCollarConfigured` |
| AC-PT-57a | N-1 | `PreTradeValidatorNotionalTest` | `should_skip_n1_for_marketOrder_when_collarConfigured_but_noReferencePrice` |
| AC-PT-58 | N-2 | `PreTradeValidatorOpenExposureTest` | `should_reject_when_newOrderExceedsOpenExposureLimit` |
| AC-PT-59 | N-2 | `PreTradeValidatorOpenExposureTest` | `should_accept_when_newOrderWithinOpenExposureLimit` |
| AC-PT-60 | N-2 | `PreTradeChecksIntegrationTest` | `should_freeOpenExposure_after_fill_allowingNewOrder` |
| AC-PT-61 | N-3 | `PreTradeValidatorPositionTest` | `should_reject_buyOrder_when_wouldExceedNetLongPosition` |
| AC-PT-62 | N-3 | `PreTradeValidatorPositionTest` | `should_reject_sellOrder_when_wouldExceedNetShortPosition` |
| AC-PT-63 | N-3 | `PreTradeValidatorPositionTest` | `should_reject_when_wouldExceedGrossPosition` |
| AC-PT-64 | N-3 | `PreTradeChecksIntegrationTest` | `should_freePositionLimit_after_sellFill_allowingBuyOrder` |
| AC-PT-65 | N-4 | `PreTradeValidatorDailyVolumeTest` | `should_reject_when_dailyCumQtyPlusOrderQtyExceedsDailyLimit` |
| AC-PT-66 | N-4 | `PreTradeValidatorDailyVolumeTest` | `should_accept_when_dailyVolumeWithinLimit` |
| AC-PT-67 | N-4 | `PreTradeChecksIntegrationTest` | `should_resetDailyVolumeCounters_at_marketOpen` |
| AC-PT-68 | C-1 | `PreTradeValidatorStopPriceTest` | `should_reject_stopBuy_when_stopPriceBelowLastTrade` |
| AC-PT-69 | C-1 | `PreTradeValidatorStopPriceTest` | `should_reject_stopSell_when_stopPriceAboveLastTrade` |
| AC-PT-70 | C-1 | `PreTradeValidatorStopPriceTest` | `should_accept_stopBuy_when_stopPriceAboveLastTrade` |
| AC-PT-71 | C-1 | `PreTradeValidatorStopPriceTest` | `should_skip_stopSanityCheck_when_noReferenceAvailable` |
| AC-PT-71a | C-1 | `PreTradeValidatorStopPriceTest` | `should_reject_buyStopLimit_when_limitPriceLessThanStopPrice` |
| AC-PT-71b | C-1 | `PreTradeValidatorStopPriceTest` | `should_reject_sellStopLimit_when_limitPriceGreaterThanStopPrice` |
| AC-PT-71c | C-1 | `PreTradeValidatorStopPriceTest` | `should_accept_buyStopLimit_when_limitPriceAtLeastStopPrice` |
| AC-PT-71d | C-1 | `PreTradeValidatorStopPriceTest` | `should_accept_sellStopLimit_when_limitPriceAtMostStopPrice` |
| AC-PT-72 | SS-1 | `PreTradeValidatorShortSellTest` | `should_accept_shortSell_when_locateObtained` |
| AC-PT-73 | SS-1 | `PreTradeValidatorShortSellTest` | `should_reject_shortSell_when_locateAbsent_and_enforcementEnabled` |
| AC-PT-74 | SS-1 | `PreTradeValidatorShortSellTest` | `should_skip_ss1_when_enforcementNotConfigured` |
| AC-PT-75 | SS-2 | `PreTradeValidatorShortSellTest` | `should_accept_shortSell_when_ssrActive_and_pricedAboveBestBid` |
| AC-PT-76 | SS-2 | `PreTradeValidatorShortSellTest` | `should_reject_shortSell_when_ssrActive_and_pricedAtBestBid`, `should_reject_shortSell_when_ssrActive_and_pricedBelowBestBid` |
| AC-PT-77 | SS-2 | `PreTradeValidatorShortSellTest` | `should_skip_ss2_when_ssrNotTriggeredForInstrument` |
| AC-PT-78 | WT-1 | `PreTradeValidatorWashTradeTest` | `should_reject_when_aggressorWouldMatchRestingOrder_fromSameFirm` |
| AC-PT-79 | WT-1 | `PreTradeValidatorWashTradeTest` | `should_accept_when_aggressorWouldMatchRestingOrder_fromDifferentFirm` |
| AC-PT-80 | WT-1 | `PreTradeValidatorWashTradeTest` | `should_skip_wt1_when_firmLevelSmpNotConfigured` |
| AC-PT-81 | RF-1 | `PreTradeValidatorRfqTest` | `should_reject_quoteRequest_when_instrumentIsOrderModeOnly` |
| AC-PT-82 | RF-1 | `PreTradeValidatorRfqTest` | `should_accept_quoteRequest_when_instrumentIsRfqMode` |
| AC-PT-83 | RF-1 | `PreTradeValidatorRfqTest` | `should_accept_quoteRequest_when_instrumentIsBothMode` |
| AC-PT-84 | RF-1/TM-1 | `PreTradeValidatorTradingModeTest` | `should_reject_newOrder_when_tradingModeUnconfigured_defaultsToOrder_forRfqCheck` |
| AC-PT-85 | RF-2 | `PreTradeValidatorRfqTest` | `should_reject_quoteRequest_from_dealerRole` |
| AC-PT-86 | RF-2 | `PreTradeValidatorRfqTest` | `should_accept_quoteRequest_from_requesterRole` |
| AC-PT-87 | RF-2 | `PreTradeValidatorRfqTest` | `should_accept_quoteRequest_from_bothRole` |
| AC-PT-88 | RF-3 | `PreTradeValidatorRfqTest` | `should_reject_quote_from_requesterRole` |
| AC-PT-89 | RF-3 | `PreTradeValidatorRfqTest` | `should_accept_quote_from_dealerRole` |
| AC-PT-90 | RF-4 | `PreTradeValidatorRfqTest` | `should_reject_quote_when_dealerNotInAllowlist` |
| AC-PT-91 | RF-4 | `PreTradeValidatorRfqTest` | `should_accept_quote_when_dealerInAllowlist` |
| AC-PT-92 | RF-4 | `PreTradeValidatorRfqTest` | `should_accept_quote_when_noAllowlistConfigured` |
| AC-PT-93 | RF-5/Q-1 | `PreTradeValidatorRfqTest` | `should_reject_quote_when_qtyBelowMinQty` |
| AC-PT-94 | RF-5/Q-1 | `PreTradeValidatorRfqTest` | `should_reject_twoSidedQuote_when_askQtyBelowMinQty` |
| AC-PT-95 | RF-6 | `PreTradeValidatorRfqTest` | `should_reject_quote_referencing_unknownRfqId` |
| AC-PT-96 | RF-6 | `PreTradeValidatorRfqTest` | `should_reject_quote_referencing_closedRfq` |
| AC-PT-97 | RF-6 | `PreTradeValidatorRfqTest` | `should_accept_quote_referencing_openRfq` |
| AC-PT-98 | RF-1 | `PreTradeValidatorRfqTest` | `should_reject_quoteResponse_when_instrumentIsOrderModeOnly` |
| AC-PT-99 | TM-1 | `PreTradeValidatorTradingModeTest` | `should_reject_newOrder_when_instrumentTradingModeIsRfq` |
| AC-PT-100 | TM-1 | `PreTradeValidatorTradingModeTest` | `should_reject_cancelReplace_when_instrumentTradingModeIsRfq` |
| AC-PT-101 | TM-1 | `PreTradeValidatorTradingModeTest` | `should_accept_cancel_when_instrumentTradingModeIsRfq` |
| AC-PT-102 | TM-1 | `PreTradeValidatorTradingModeTest` | `should_accept_newOrder_when_instrumentTradingModeIsOrder` |
| AC-PT-103 | TM-1 | `PreTradeValidatorTradingModeTest` | `should_accept_newOrder_when_instrumentTradingModeIsBoth` |
| AC-PT-104 | P-3 | `PreTradeValidatorPriceTest` | `should_use_persistedReference_when_noLiveReferenceAvailable` |
| AC-PT-105 | P-3 | `PreTradeValidatorPriceTest` | `should_skip_priceBand_when_noPersistedOrLiveReference` |
| AC-PT-106 | N-1 | `PreTradeChecksIntegrationTest` | `should_skipN1_marketOrder_no_referencePrice_matching_rejects` |
| AC-PT-107 | N-1 | `PreTradeValidatorNotionalTest` | `should_use_persistedReference_for_marketOrderNotional` |
| AC-PT-108 | C-1 | `PreTradeValidatorStopPriceTest` | `should_use_persistedReference_for_stopSanity` |
| AC-PT-109 | C-1 | `PreTradeValidatorStopPriceTest` | `should_skip_stopSanity_when_noPersistedOrLiveReference` |
| AC-PT-110 | Config | `MarketConfigValidatorPreTradeTest` | `should_failStartup_when_priceBandEnabledWithZeroWidthBps` |
| AC-PT-111 | N-2F | `PreTradeValidatorOpenExposureTest` | `should_reject_when_firmAggregateExposureExceedsLimit` |
| AC-PT-112 | N-2F | `PreTradeValidatorOpenExposureTest` | `should_accept_when_firmAggregateExposureWithinLimit` |
| AC-PT-113 | N-2F | `PreTradeValidatorOpenExposureTest` | `should_apply_perFirmOverride_forFirmExposure` |
| AC-PT-114 | N-2F | `PreTradeValidatorOpenExposureTest` | `should_skip_firmExposure_when_perFirmOverrideIsZero` |
| AC-PT-115 | N-2F | `PreTradeValidatorOpenExposureTest` | `should_skip_firmExposure_when_sessionHasNoFirmId` |
| AC-PT-116 | N-2F | `FirmExposureIntegrationTest` | `should_freeFirmLevelExposure_after_fill_allowingSecondSessionOrder` |
| AC-PT-117 | P-PEG-1 | `PreTradeValidatorPegOrderTest` | `should_reject_pegOrder_when_instrumentDoesNotSupportPegOrders` |
| AC-PT-118 | P-PEG-2 | `PreTradeValidatorPegOrderTest` | `should_reject_pegOrder_when_pegTypeIsInvalid`, `should_reject_pegOrder_when_pegTypeIsAbsent` |
| AC-PT-119 | P-PEG-3 | `PreTradeValidatorPegOrderTest` | `should_reject_pegOrder_when_offsetNotMultipleOfTickSize` |
| AC-PT-120 | P-PEG-4 | `PreTradeValidatorTifTest` | `should_reject_when_pegOrder_hasIocTif` |
| AC-PT-121 | P-PEG-4 | `PreTradeValidatorTifTest` | `should_reject_when_pegOrder_hasFokTif` |
| AC-PT-122 | I-2 | `PreTradeValidatorMarketPhaseTest` | `should_reject_pegOrder_when_phaseIsPreOpen` |
| AC-PT-123 | P-PEG-1..4 | `PreTradeValidatorPegOrderTest` | `should_accept_pegOrder_when_allPegChecksPass` |
| AC-PT-124 | R-1F | `PreTradeValidatorFirmRateLimitTest` | `should_reject_when_firmRateLimitExceeded_acrossTwoSessions` |
| AC-PT-125 | R-1F | `PreTradeValidatorFirmRateLimitTest` | `should_apply_perFirmOverride_not_globalDefault` |
| AC-PT-126 | R-1F | `PreTradeValidatorFirmRateLimitTest` | `should_skip_firmRateLimit_when_perFirmOverrideIsZero` |
| AC-PT-127 | R-1F | `PreTradeValidatorFirmRateLimitTest` | `should_skip_firmRateLimit_when_sessionHasNoFirmId` |
| AC-PT-128 | RF-N-1D | `PreTradeValidatorRfqTest` | `should_reject_dealerQuote_when_notionalExceedsCap` |
| AC-PT-129 | RF-N-1D | `PreTradeValidatorRfqTest` | `should_accept_dealerQuote_when_notionalWithinCap` |
| AC-PT-130 | RF-N-1D | `PreTradeValidatorRfqTest` | `should_reject_twoSidedDealerQuote_when_askSideExceedsNotionalCap` |
| AC-PT-131 | RF-N-1D | `PreTradeValidatorRfqTest` | `should_apply_perFirmNotionalOverride_for_dealerQuote` |
| AC-PT-132 | RF-N-3 | `FirmExposureIntegrationTest` (or `PreTradeChecksIntegrationTest`) | `should_reject_when_dealerPositionLimitBreached_on_hitLift` |
| AC-PT-133 | RF-N-3 | same | `should_accept_when_dealerPositionWithinLimit_on_hitLift` |
| AC-PT-134 | RF-N-3 | same | `should_reject_when_dealerBreachesLimit_even_though_requesterIsWithinLimit` |
| AC-PT-NR-1 | N-2/CR-1 | `PreTradeValidatorOpenExposureTest` | `should_apply_deltaOnly_for_cancelReplace_openExposure` |

---

## Test Configuration

### JUnit 5 Setup

No Spring context is loaded in unit tests. All dependencies are injected directly via constructor. Integration tests use a custom `@BeforeEach` bootstrap that wires the session layer components in-process.

```java
// Example unit test structure
class PreTradeValidatorPriceTest {

    private StubInstrumentRegistry instrumentRegistry;
    private PreTradeValidator validator;

    @BeforeEach
    void setUp() {
        instrumentRegistry = new StubInstrumentRegistry();
        instrumentRegistry.put(1, InstrumentConfigBuilder.defaults()
            .withTickSize(100L)  // tick = 0.01 in fixed-point
            .build());
        validator = PreTradeValidatorFactory.withDefaults(instrumentRegistry,
            ParticipantRecordBuilder.defaults().buildRegistry());
    }

    @Test
    void should_reject_when_priceNotMultipleOfTickSize() {
        OrderContext ctx = OrderContextBuilder.defaults()
            .orderType(OrderType.LIMIT)
            .price(10050L)   // not a multiple of 100
            .build();

        ValidationResult result = validator.validate(ctx, 1, false);

        assertThat(result).isNotNull();
        assertThat(result.ordRejReason()).isEqualTo(0);
        assertThat(result.text()).contains("tick size");
    }
}
```

### `FixedClock` Usage Pattern

```java
FixedClock clock = new FixedClock(Instant.parse("2026-01-15T10:00:00Z"));
// Inject into RateLimiter, PreTradeValidator transact-time checks, GtdExpiryMonitor

// Advance time in test
clock.setNow(Instant.parse("2026-01-15T10:00:01Z")); // next second → token bucket refills
```

### AssertJ Custom Assertions

`PreTradeAssertions` helper class providing:

```java
// Returns AssertJ ObjectAssert on ValidationResult
PreTradeAssertions.assertThat(result)
    .isRejected()
    .withOrdRejReason(3)
    .withTextContaining("exposure limit");

PreTradeAssertions.assertThat(result)
    .isAccepted();  // null result = accepted
```

### Fixed-Point Price Convention

All price values in tests use the fixed-point convention `price × 10⁹` (`PriceScale.UNIT`, ADR 046):

| Human price | Fixed-point value |
|-------------|------------------|
| 10.00 | 10_000_000_000 |
| 10.01 | 10_010_000_000 |
| 100.00 | 100_000_000_000 |

This convention is consistent with the domain model and prevents confusion in test data.

### Mocking Strategy

| Component | Approach | Rationale |
|-----------|----------|-----------|
| `InstrumentRegistry` | `StubInstrumentRegistry` (real in-memory impl) | Simple enough to use a real stub; avoids Mockito verbosity for per-instrument config lookups |
| `ParticipantRegistry` | `StubParticipantRegistry` (real in-memory impl) | Same rationale |
| `LastTradePriceCache` | Mockito mock for focused price-band tests; real impl for integration tests | Mock allows precise control of returned price; real impl used when cache update path is under test |
| `BestPriceCache` | Mockito mock | Same as `LastTradePriceCache` |
| `SessionTradingStateCache` | `StubSessionTradingStateCache` (pre-populated map) | Straightforward |
| `OrderContextStore` | `StubOrderContextStore` | Only `clOrdIdExists()` method is called from `PreTradeValidator`; stub is simpler |
| `RateLimiter` | Real implementation with `FixedClock` | Rate-limit tests need precise second-boundary control |
| `FirmRateLimiter` | Real implementation | Shared-bucket concurrency tested with real threads |
| `OpenOrderTracker` | Real implementation | State accumulation tests need real behaviour |
| `SessionDispatcher` | Mockito mock in unit tests; real transport in integration tests | Integration tests verify actual `Cancel` command delivery |
| `PositionStore` | Real implementation | Thread-safety tests require real `synchronized` blocks |

---

## Gaps and Risks

### Gaps

1. **RF-N-3 and RF-N-4 integration coverage (AC-PT-132, 133, 134):** These ACs require a live RFQ engine session (HIT/LIFT execution path). They depend on Feature 011 (RFQ engine) being implemented alongside Feature 004. Until the RFQ engine exists, these tests must be deferred or stubbed. The test class structure and method stubs should be committed with `@Disabled("Requires Feature 011 RFQ engine")` annotations so the coverage gap is visible.

2. **`GtdExpiryMonitor` race condition coverage:** The design calls for `GtdExpiryMonitor` to pre-remove orders from `OpenOrderTracker` before sending the `Cancel` command. The guard against double-decrement when the `MatchingEvent` also arrives relies on an orderId existence check before decrement. Testing this race correctly requires either: (a) a single-threaded test that simulates both paths in sequence, or (b) a multi-threaded test with coordinated arrival ordering. The design document does not specify the guard's exact mechanism; this should be clarified before implementation to ensure the test covers the correct code path.

3. **Kill switch notification (FIX `TradingSessionStatus` 35=h):** `KillSwitchNotifier` is documented as sending `35=h` messages on activation/deactivation. No AC-ID covers this notification; it is not present in the requirements ACs for Feature 004. Tests for `KillSwitchNotifier` message content should be added in Feature 020.

4. **SSR update path:** `ShortSaleStateCache.setSSRActive()` is called by `MarketStateManager` or an external price feed. The update trigger mechanism is not documented in Feature 004 — it is an integration point with an external feed. Unit tests mock the cache directly. Integration coverage for the update path requires the external feed integration design.

5. **`SellShortExempt` audit record:** Requirements state that SS-1 acceptance of `SELL_SHORT_EXEMPT` (Side=6) produces an async audit record via `market-audit`. No test class in this design covers the audit record production. This falls under Feature 004's stated audit obligation but is best tested in `market-audit` unit tests that consume a mock `AuditEventConsumer`.

6. **`max-gtd-days` rejection (AC absent):** The requirement for rejecting GTD orders with `ExpireDate` beyond `max-gtd-days` is specified in Rule T-4. No explicit AC-ID in the requirements covers this case. A test method (`should_reject_gtdOrder_when_expireDateExceedsMaxGtdDays`) is designed above; this AC gap should be flagged to the requirements owner for an explicit AC-ID.

### Risks

1. **Step ordering regression:** The 29-step validation pipeline is expressed as an imperative method chain, not a polymorphic rule list. Adding new rules or reordering existing steps risks changing the observable rejection reason for orders that would fail multiple steps. The `PreTradeValidatorOrderingTest` class is specifically designed to catch ordering regressions; it should be the first test added after any change to the pipeline step sequence.

2. **`synchronized` contention in `PositionStore` and `DailyVolumeStore`:** The per-record `synchronized` approach is acceptable for v1 (session layer is not the hot path). If future profiling identifies contention, the migration path to `LongAdder`-based sharding (documented in requirements) will change the concurrency contract and require test updates. Thread-safety tests should be written to assert the final state rather than relying on execution ordering.

3. **`FirmRateLimiter` `synchronized` contention test:** The concurrent correctness test for `FirmRateLimiter.tryConsume()` (`should_be_thread_safe_on_sameTokenBucket`) uses multiple threads and a `CountDownLatch`. This test is inherently non-deterministic without additional synchronization scaffolding. The assertion should check that total consumptions never exceed capacity, not that a specific number of consumptions succeeded — only exhaustion-guarantee tests are deterministic in a concurrent setting.

4. **Price band formula precision:** The price band formula `|price - reference| <= reference × (width-bps / 10000)` involves integer fixed-point arithmetic. Edge-case tests should verify correct behaviour at exactly the boundary value (neither rounding up nor rounding down to an incorrect accept/reject decision). The formula should use integer arithmetic throughout — no floating-point conversion.

5. **`clOrdid-dedup-window-hours` scope:** The D-1 deduplication window (`market.session.clordid-dedup-window-hours`, default 24h) means `ClOrdID` values from orders terminated before that window are not detected as duplicates. The test for this (`should_reject_when_clOrdIdOfCancelledOrderReused`) correctly uses `StubOrderContextStore.recordSeen()` which treats any entry as within-window. A separate test should verify that entries beyond the dedup window are not present in the stub, ensuring the window-based cleanup logic (when implemented) does not cause false negatives.
