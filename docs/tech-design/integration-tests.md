# Test Design: Integration

> Source: `docs/tech-design/reference/build-and-test.md`, `docs/tech-design/reference/java-conventions.md`, `docs/tech-design/reference/framework-patterns.md`, `docs/system-design/system/architecture.md`, `docs/system-design/system/api-contracts.md`, `docs/system-design/components/_index.md`, `docs/tech-design/modules/market-*.md`, `docs/tech-design/concurrency.md`, `docs/tech-design/serialization.md`, `docs/system-design/system/constitution.md`
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Integration Test Infrastructure

### Test Harness Architecture

All integration tests run in **Topology A** (single-process, `InProcessTransport`, no persistence, no external processes). This eliminates external dependencies from CI and keeps test startup time under one second. No warm-up is required; the N-01 latency NFR does not apply in Topology A.

The harness wires the real production stack end-to-end:

- `TopologyAHarness` starts a Spring `ApplicationContext` with profile `topology-a` and an in-memory configuration. The FIX acceptor opens on a random port selected by the OS (`port=0` in QuickFIX/J session config), eliminating port-conflict failures on parallel test runs.
- `FIXClientDriver` is a QuickFIX/J `Initiator` that connects to the harness acceptor, performs Logon, and exposes blocking helpers: `sendAndAwait(message, execType)` returns the first `ExecutionReport` matching the given `ExecType`, with a configurable timeout (default 2 s) backed by a `CompletableFuture` populated by the QFJ callback thread.
- `MarketDataClientDriver` is a separate QFJ `Initiator` connecting to port B; it subscribes to instruments and collects `MarketDataSnapshotFullRefresh` messages via a `BlockingQueue`.
- `InProcessMatchingDriver` exposes direct access to `InstrumentProcessor` state (order book depth, stop list size, pool counters) for white-box assertions that complement the FIX-message black-box checks.

What is real:
- `FIXTranslator`, `PreTradeValidator`, all pre-trade rules, `OrderContextStore`, `SessionDispatcher`
- `EmbeddedSequencer` (Topology A trivial counter, no log)
- `ClobMatchingEngine`, `OrderBook`, `OrderManager`, `StopList`, `InstrumentProcessor`
- `BookChangeConsumer`, `DepthCacheStore`, `SnapshotPublisher`
- `AuditEventConsumer`, `TradeRecordWriter` (in-memory `SpscArrayQueue`)
- `RfqEngine` and all `RfqProcessor` components (when RFQ is enabled)

What is stubbed:
- External time: integration tests inject a `ManualClock` into `GtdExpiryMonitor`, `TradingScheduler`, and `QuoteWindowManager` so timer-dependent scenarios can be driven deterministically without `Thread.sleep`.
- External persistence: Chronicle Queue, etcd, PostgreSQL are never started. The `EmbeddedSequencer`, `InMemoryLeaseManager`, and H2 (where JDBC config loading is tested) replace them.
- Time-series sinks: `TimeSeriesSink` is replaced by `CapturingTimeSeriesSink` that accumulates `MarketDataPoint` records in a list for assertion.
- Metrics backends: Prometheus and StatsD registries are not activated. Only the Agrona `CountersManager` is wired.

Configuration is provided via a `@TestPropertySource` YAML snippet or a `MarketPropertiesFixture` builder. A `TestMarketProperties` base class provides factory methods for the most common setups.

### Shared Fixtures

| Fixture / Helper | Used By | Purpose |
|-----------------|---------|---------|
| `TopologyAHarness` | All integration tests | Starts and tears down the Spring context; exposes `FIXClientDriver`, `MarketDataClientDriver`, `InProcessMatchingDriver` |
| `FIXClientDriver` | Order flow tests, market data tests, recovery tests | Sends FIX messages; awaits specific execution reports; verifies no unexpected messages arrive |
| `MarketDataClientDriver` | Market data tests, end-to-end tests | Subscribes to instruments; captures `MarketDataSnapshotFullRefresh` messages |
| `InProcessMatchingDriver` | White-box cross-layer tests | Reads order book depth, stop list size, pool counters directly from `InstrumentProcessor` |
| `FixMessageFactory` | All integration tests | Builds well-formed FIX messages (NewOrderSingle, OrderCancelRequest, OrderCancelReplaceRequest, QuoteRequest, Quote) with minimal required fields |
| `ManualClock` | Timer-driven tests (GTD expiry, RFQ window, circuit breaker, trading schedule) | Deterministic time control; injected at wiring time |
| `CapturingTimeSeriesSink` | Market data sink tests | Records all `MarketDataPoint` objects written; exposes list for assertion |
| `CapturingTradeRecordWriter` | Audit tests | Records all `TradeRecord` objects written; exposes list for assertion |
| `TestMarketProperties` | All integration tests | Base class with factory methods: `topologyA()`, `topologyAWithRfq()`, `topologyAWithDepth(int)`, `topologyAWithMultipleInstruments()` |
| `OrderContextStoreAssert` | Recovery tests, context store tests | Custom AssertJ assertion for `OrderContextStore` state |
| `ExecutionReportCaptor` | All order-flow integration tests | Captures all `ExecutionReport` messages for a session; filters by `ClOrdID`, `ExecType`, `OrdStatus` |

---

## Test Class Inventory

| Test Class | Package | Category | Tests | Purpose |
|------------|---------|----------|-------|---------|
| `NewOrderLimitIntegrationTest` | `com.soliscode.market.integration` | integration | 12 | FIX Logon → NewOrderSingle (limit, no match) → ExecType=New end-to-end |
| `FullMatchIntegrationTest` | `com.soliscode.market.integration` | integration | 15 | Two opposing limit orders at matching price → ExecType=Fill for both sides |
| `PartialMatchIntegrationTest` | `com.soliscode.market.integration` | integration | 10 | Partial fill → ExecType=PartialFill, residual rests in book |
| `OrderCancelIntegrationTest` | `com.soliscode.market.integration` | integration | 10 | Cancel a resting order → ExecType=Cancelled; no residual in book |
| `OrderCancelReplaceIntegrationTest` | `com.soliscode.market.integration` | integration | 14 | Cancel/replace price, quantity, or both; priority rules |
| `MarketOrderIntegrationTest` | `com.soliscode.market.integration` | integration | 10 | Market orders: full consume, partial consume, no-liquidity cancel/hold modes |
| `StopOrderIntegrationTest` | `com.soliscode.market.integration` | integration | 12 | Stop and stop-limit order activation via fill price trigger |
| `IocFokIntegrationTest` | `com.soliscode.market.integration` | integration | 8 | IOC/FOK partial and zero fill; residual cancel |
| `GtdExpiryIntegrationTest` | `com.soliscode.market.integration` | integration | 6 | GTD order expires at configured time via `ManualClock` |
| `CancelOnDisconnectIntegrationTest` | `com.soliscode.market.integration` | integration | 8 | FIX Logout (clean and simulated disconnect) cancels all open orders for session |
| `PreTradeValidationIntegrationTest` | `com.soliscode.market.integration` | integration | 25 | End-to-end rejection of invalid orders: tick size, price band, notional cap, quantity, lot size, trading hours |
| `DropCopyIntegrationTest` | `com.soliscode.market.integration` | integration | 8 | Drop copy sessions receive `TradeCaptureReport` for all fills |
| `MarketDataIntegrationTest` | `com.soliscode.market.integration` | integration | 14 | Book changes propagate to FIX market data subscribers; depth snapshot correctness |
| `RfqLifecycleIntegrationTest` | `com.soliscode.market.integration` | integration | 18 | Full RFQ lifecycle: QuoteRequest → Quote collection → QuoteAck → accept → fill |
| `RfqWindowStrategyIntegrationTest` | `com.soliscode.market.integration` | integration | 10 | Timer, min-dealer, requester-controlled, first-response window strategies |
| `CrossLayerOrderFlowIntegrationTest` | `com.soliscode.market.integration` | integration | 12 | Multi-session, multi-instrument order flow; verifies correct SPSC routing |
| `KillSwitchIntegrationTest` | `com.soliscode.market.integration` | integration | 8 | Kill switch cancels all orders for session/firm/account; new orders rejected |
| `AdminApiIntegrationTest` | `com.soliscode.market.integration` | integration | 10 | Admin REST commands: halt, resume, kill switch; outcome verified via FIX |
| `AuditIntegrationTest` | `com.soliscode.market.integration` | integration | 6 | Fill events reach `AuditEventConsumer`; `TradeRecord` written for both sides |
| `ConfigValidationIntegrationTest` | `com.soliscode.market.integration` | integration | 12 | Invalid YAML configs fail fast at startup with descriptive errors |
| `MultiInstrumentRoutingIntegrationTest` | `com.soliscode.market.integration` | integration | 8 | Orders for different instruments routed to correct `InstrumentProcessor` threads |
| `MatchingThroughputBenchmark` | `com.soliscode.market.benchmark` | performance | — | JMH: single-thread limit order throughput target ≥ 10 000 matched orders/s |

---

## Integration Test Infrastructure Classes

### `TopologyAHarness`

**Purpose:** Manages the Spring `ApplicationContext` lifecycle for integration tests. Starts the full Topology A stack on a random FIX port; tears it all down after each test class.

**Key methods/fields:**
- `start(MarketProperties)` — loads a Spring context with `topology-a` profile and the supplied properties; waits for `RecoveryHealthIndicator` to be `UP` before returning
- `stop()` — closes the context; waits for the QFJ acceptor to shut down
- `fixClient(String senderCompId)` — returns a connected and logged-on `FIXClientDriver` for the given session
- `marketDataClient(String senderCompId)` — returns a connected `MarketDataClientDriver`
- `matchingDriver()` — returns `InProcessMatchingDriver`
- `clock()` — returns the shared `ManualClock` for timer manipulation
- Annotated `@BeforeAll` / `@AfterAll` in a base class `BaseIntegrationTest` so each test class starts with a fresh harness

### `FIXClientDriver`

**Purpose:** Wraps a QFJ `Initiator` session; provides high-level helpers for test code to send messages and await responses without manual `Thread.sleep` calls.

**Key methods/fields:**
- `send(Message)` — sends a FIX message to the acceptor
- `awaitExecReport(String clOrdId, ExecType, Duration timeout) → ExecutionReport` — blocks until an `ExecutionReport` matching `ClOrdID` and `ExecType` is received, or throws `TimeoutException`
- `awaitOrderCancelReject(String clOrdId) → OrderCancelReject`
- `awaitNoMessage(Duration window)` — asserts no message arrives within the window; used to verify a command is correctly rejected before reaching the acceptor
- `capturedReports() → List<ExecutionReport>` — all received execution reports since last clear
- `logon()` / `logout()` / `simulateDisconnect()` — lifecycle helpers

### `InProcessMatchingDriver`

**Purpose:** White-box access to in-process matching state; complements FIX-message assertions with direct state verification.

**Key methods/fields:**
- `bidDepth(int instrumentId) → int` — number of resting bid price levels
- `askDepth(int instrumentId) → int` — number of resting ask price levels
- `stopListSize(int instrumentId) → int` — total resting stop orders for instrument
- `poolAvailable() → int` — free slots in `OrderStatePool` (verifies no pool leak)
- `orderCount(int instrumentId) → int` — total resting orders (bid + ask)
- `assertNoCrossedBook(int instrumentId)` — throws `AssertionError` if best bid >= best ask

### `FixMessageFactory`

**Purpose:** Builds well-formed FIX messages with minimal required fields pre-populated. Tests supply only the fields specific to their scenario.

**Key methods/fields:**
- `newOrderSingle(String clOrdId, String symbol, Side, OrderType, BigDecimal qty, BigDecimal price) → NewOrderSingle`
- `marketOrder(String clOrdId, String symbol, Side, BigDecimal qty) → NewOrderSingle`
- `stopOrder(String clOrdId, String symbol, Side, BigDecimal qty, BigDecimal stopPrice) → NewOrderSingle`
- `cancelRequest(String origClOrdId, String clOrdId, String symbol) → OrderCancelRequest`
- `cancelReplaceRequest(String origClOrdId, String clOrdId, String symbol, BigDecimal newQty, BigDecimal newPrice) → OrderCancelReplaceRequest`
- `quoteRequest(String rfqId, String symbol, BigDecimal qty, Side) → QuoteRequest`
- `quote(String rfqId, String quoteId, BigDecimal bidPx, BigDecimal offerPx) → Quote`

### `ManualClock`

**Purpose:** Injected into all timer-dependent components; allows tests to advance time programmatically without sleeping.

**Key methods/fields:**
- `setNow(Instant)` — sets the current clock value; components calling `Instant.now()` or `System.currentTimeMillis()` via the injected clock will see this value
- `advance(Duration)` — convenience shorthand for `setNow(currentNow + duration)`
- Injected into: `GtdExpiryMonitor`, `TradingScheduler`, `QuoteWindowManager`, `PerQuoteExpiryMonitor`

---

## Integration Tests

### `NewOrderLimitIntegrationTest`

**Scope:** Session layer → EmbeddedSequencer → MatchingLayer → Session layer (Topology A end-to-end)
**Topology:** A
**Setup:** Single instrument (AAPL, `tick: "0.0001"`), one FIX session (CLIENT1), `MarketStateManager` OPEN

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_receiveExecTypeNew_when_limitOrderSubmittedWithNoOpposite` | Limit buy at price below best ask (empty book) | FIX client → `FIXTranslator` → `EmbeddedSequencer` → `InstrumentProcessor` → `OrderBook.insert()` → `MatchingEvent(execType=New)` → session SPSC → `ExecutionReportBuilder` → `ExecutionReport(ExecType=0)` returned to FIX client |
| `should_receiveExecTypeNew_when_limitSellSubmittedWithNoOpposite` | Limit sell at price above best bid (empty book) | Same flow; verifies sell-side bid key inversion in `SortedLongKeyMap` |
| `should_assignOrderId_with_sessionIdInUpperBits` | Order ID encoding | Captures `OrderID` (tag 37) from exec report; verifies upper 16 bits equal the assigned `sessionId` |
| `should_storeOrderContext_when_newOrderAccepted` | `OrderContextStore` populated | After exec type New, `OrderContextStore` contains entry for the returned `OrderID`; `ClOrdID` secondary index resolves correctly |
| `should_rejectOrder_when_symbolUnknown` | Unknown instrument | `FIXTranslator` cannot resolve symbol; `PreTradeValidator` emits `BusinessMessageReject` before command is enqueued |
| `should_rejectOrder_when_tickSizeViolation` | Tick size | Price not a multiple of the instrument's `tick`; exec report `ExecType=Rejected`, `OrdRejReason=5` |
| `should_rejectOrder_when_quantityBelowMinimum` | Min quantity | Configured `minQty` exceeded; rejected before matching layer |
| `should_rejectOrder_when_marketIsClosed` | Market closed | `MarketStateManager.isClosed()=true`; rejected with `OrdRejReason=2` |
| `should_reportBidDepthOne_after_restingLimitBuy` | Order book state | `InProcessMatchingDriver.bidDepth(AAPL)` returns 1 after accepted limit buy |
| `should_reportAskDepthOne_after_restingLimitSell` | Order book state | `InProcessMatchingDriver.askDepth(AAPL)` returns 1 after accepted limit sell |
| `should_returnPoolSlot_after_cancel` | Pool leak check | Submit and cancel an order; `InProcessMatchingDriver.poolAvailable()` equals initial value |
| `should_deliverExecTypeNew_within_timeout` | Latency sanity | End-to-end latency (send to ExecReport receipt) < 500 ms in Topology A test environment |

---

### `FullMatchIntegrationTest`

**Scope:** Two FIX sessions, end-to-end fill for both sides
**Topology:** A
**Setup:** Two sessions (CLIENT1=aggressor, CLIENT2=resting), AAPL instrument

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_receiveFill_both_sides_when_opposing_limit_orders_cross` | Full fill | CLIENT2 rests sell at 100; CLIENT1 sends buy at 100 → both get `ExecType=Fill` |
| `should_fillAtRestingPrice_when_aggressorPriceHigher` | Price-time priority | CLIENT1 buy at 105 against resting CLIENT2 sell at 100 → fill at 100 (resting price) |
| `should_reportZeroDepth_after_full_fill` | Book state | `InProcessMatchingDriver.orderCount(AAPL)` returns 0 after full fill |
| `should_releasePoolSlots_after_full_fill` | Pool integrity | Pool available slots unchanged vs. pre-test baseline |
| `should_emitBookChanged_to_marketData_after_fill` | Off-path market data | After fill, `MarketDataClientDriver` receives `MarketDataSnapshotFullRefresh` with 0 bid and 0 ask levels |
| `should_not_crossBook_after_fill` | Invariant N-05 | `InProcessMatchingDriver.assertNoCrossedBook(AAPL)` passes after fill |
| `should_deliverFillToRestoingSession_via_SPSC` | SPSC routing | CLIENT2 receives ExecType=Fill independently of CLIENT1; reports arrive on correct sessions |
| `should_fillMultipleRestingOrders_FIFO_within_price_level` | FIFO priority | Two resting sells at 100; one large buy sweeps both; fill events delivered in submission order |
| `should_assignCorrectCumQty_and_LeavesQty` | ExecReport fields | `CumQty` = filled amount; `LeavesQty` = 0 on full fill |
| `should_writeTradeRecord_for_both_sides` | Audit | `CapturingTradeRecordWriter` contains two records with same price and complementary sides |
| `should_updateOrderContextCumQty_after_fill` | OrderContextStore | `OrderContextStore.get(orderId).cumQty()` equals fill quantity |
| `should_deliverFill_for_selfMatchPrevention_NONE` | SMP=NONE default | Same account on both sides results in a fill (no SMP applied) |
| `should_cancelAggressor_for_selfMatchPrevention_CANCEL_AGGRESSIVE` | SMP=CANCEL_AGGRESSIVE | Same `accountId` on both sides → aggressor rejected, resting remains |
| `should_cancelResting_for_selfMatchPrevention_CANCEL_RESTING` | SMP=CANCEL_RESTING | Same `accountId` on both sides → resting cancelled, aggressor continues |
| `should_cancelBoth_for_selfMatchPrevention_CANCEL_BOTH` | SMP=CANCEL_BOTH | Same `accountId` on both sides → both cancelled |

---

### `PartialMatchIntegrationTest`

**Scope:** Partial fill; residual book state
**Topology:** A
**Setup:** AAPL, two sessions

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_receivePartialFill_when_aggressorLargerThanResting` | Partial fill — aggressor residual | Resting sell 50 at 100; aggressor buy 100 at 100 → ExecType=PartialFill(qty=50) for aggressor, ExecType=Fill for resting; residual 50 rests on bid |
| `should_receivePartialFill_when_restingLargerThanAggressor` | Partial fill — resting residual | Resting sell 100 at 100; aggressor buy 50 at 100 → ExecType=Fill(qty=50) for aggressor, ExecType=PartialFill(qty=50) for resting; residual 50 rests on ask |
| `should_reportCorrectLeavesQty_on_partialFill` | LeavesQty correctness | `LeavesQty` tag in execution report equals submitted qty minus fill qty |
| `should_reportCorrectCumQty_on_subsequent_partialFill` | CumQty accumulation | Three partial fills; cumulative qty accumulates correctly in `ExecutionReport.CumQty` |
| `should_maintainBookOrder_after_partialFill` | Book integrity | After partial fill, remaining resting order is at the head of its price level |
| `should_emitBookChanged_reflecting_reduced_size` | Market data | `MarketDataSnapshotFullRefresh` shows reduced depth after partial fill; `MDEntrySize` equals remaining quantity |
| `should_notCrossBook_after_partialFill` | Invariant N-05 | `assertNoCrossedBook` passes after partial fill scenario |
| `should_sweepMultiplePriceLevels_on_aggressiveBuy` | Multi-level sweep | Resting sells at 100, 101, 102; aggressive buy at 103 sweeps all three levels; PartialFill events in price order |
| `should_returnCorrectAvgPx_after_multiLevelFill` | AvgPx computation | `AvgPx` (tag 6) in final ExecReport equals (sum of price × qty) / totalFilled, computed by `ExecutionReportBuilder` |
| `should_preservePoolSlots_during_partialFill` | Pool integrity | Pool available count after partial fill = initial − 1 (residual resting) |

---

### `OrderCancelIntegrationTest`

**Scope:** Cancel resting order; order not found rejection
**Topology:** A
**Setup:** AAPL, one session

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_receiveCancelled_when_restingLimitOrderCancelled` | Cancel resting limit order | Submit limit buy; await ExecType=New; send cancel → ExecType=Cancelled |
| `should_removeOrderFromBook_after_cancel` | Book state | After cancel, `bidDepth(AAPL)` returns 0 |
| `should_receiveOrderCancelReject_when_orderNotFound` | Not found | Cancel request with unknown `OrigClOrdID` → `OrderCancelReject(CxlRejReason=1)` |
| `should_receiveOrderCancelReject_when_orderAlreadyFilled` | Already terminal | Cancel after full fill → `OrderCancelReject(CxlRejReason=3)` |
| `should_emitBookChanged_after_cancel` | Market data | Book change propagates to market data layer; subscriber receives `MarketDataSnapshotFullRefresh` with 0 bid levels |
| `should_returnPoolSlot_after_cancel` | Pool integrity | Pool available count returns to baseline after cancel |
| `should_cancelRestingStopOrder` | Stop order cancel | Resting stop buy cancelled before trigger; `StopList.stopListSize()` drops to 0 |
| `should_removeclOrdIdIndex_from_OrderContextStore_after_cancel` | OrderContextStore cleanup | `ClOrdID` secondary index removed after cancel; secondary lookup returns null |
| `should_cancelOnDisconnect_when_sessionLogout` | Cancel-on-disconnect (clean) | Session logs out; all resting orders receive `ExecType=Cancelled` via `CancelOnDisconnectHandler` |
| `should_cancelOnDisconnect_when_tcpDisconnect` | Cancel-on-disconnect (abrupt) | `simulateDisconnect()` called; all resting orders eventually cancelled; book depth returns to 0 |

---

### `OrderCancelReplaceIntegrationTest`

**Scope:** Cancel/replace price, quantity; priority rules
**Topology:** A
**Setup:** AAPL, two sessions; `cancelReplacePriority` varied per test

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_receiveExecTypeReplace_when_quantityDecreased` | Quantity decrease | Submit 100; replace to 80 → ExecType=Replace, LeavesQty=80 |
| `should_preserveQueuePriority_when_quantityDecreased_and_PRESERVE_ON_DECREASE_ONLY` | Priority: decrease only | PRESERVE mode; two resting orders at same price; decrease second → still behind first |
| `should_resetQueuePriority_when_quantityIncreased_and_PRESERVE_ON_DECREASE_ONLY` | Priority: increase | PRESERVE mode; quantity increase → order goes to tail of price level |
| `should_resetQueuePriority_when_priceChanged_and_PRESERVE_ON_DECREASE_ONLY` | Priority: price change | PRESERVE mode; any price change → order loses queue priority |
| `should_resetQueuePriority_on_any_change_and_RESET_ON_ANY_CHANGE` | Priority: RESET mode | RESET mode; even a quantity decrease → order goes to tail |
| `should_receiveOrderCancelReject_when_replacingUnknownOrder` | Not found | Replace with unknown `OrigClOrdID` → `OrderCancelReject(CxlRejReason=1)` |
| `should_receiveOrderCancelReject_when_replacingFilledOrder` | Already terminal | Replace after fill → `OrderCancelReject(CxlRejReason=3)` |
| `should_updateOrderContextOnReplace` | `OrderContextStore` update | After replace, `OrderContextStore` entry reflects new price and quantity |
| `should_updateClOrdIdIndex_on_replace` | Secondary index | New `ClOrdID` is indexed; old `ClOrdID` resolves to the same `orderId` (FIX chain) |
| `should_notCrossBook_after_replace_to_aggressor_price` | Invariant N-05 | Replace price to cross the spread → immediate match, no crossed book state |
| `should_replaceStopOrder_with_new_stopPrice` | Stop order replace | `StopList` entry updated with new stop price; original position in stop list maintained |
| `should_matchImmediately_if_replacePrice_crosses_spread` | Triggered by replace | Limit sell at 100 resting; replace buy order to 100 → immediate fill, ExecType=Fill |
| `should_rejectReplace_of_IOC_order` | IOC terminal | Replace targeting a resolved IOC order → `OrderCancelReject(CxlRejReason=3)` |
| `should_preserveIcebergDisplayQty_on_replace_preserveMode` | Iceberg replace | Iceberg order replace with display qty change; hidden reserve updated correctly |

---

### `MarketOrderIntegrationTest`

**Scope:** Market orders with various no-liquidity and collar configurations
**Topology:** A
**Setup:** AAPL, two sessions, `marketOrderNoLiquidity` varied per test

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_fillMarketOrder_against_restingLimitOrders` | Full consume | Resting sell 100; market buy → ExecType=Fill for both |
| `should_cancelResidual_when_marketOrderNoLiquidityIs_CANCEL` | No-liquidity cancel | Empty book; market buy → ExecType=Cancelled |
| `should_rejectMarketOrder_when_noLiquidityIs_REJECT_IF_EMPTY` | No-liquidity reject | Empty book; market buy → ExecType=Rejected |
| `should_holdMarketOrder_when_noLiquidityIs_HOLD` | No-liquidity hold | Empty book; market buy stays in book (market phase allows); awaits liquidity addition |
| `should_applyCancelCollar_when_marketOrderPriceProtectionEnabled` | Price collar | Collar mode with BEST_OPPOSITE reference; market buy executed within collar band; fill beyond collar triggers cancel |
| `should_sweepMultipleLevels_until_exhausted` | Multi-level sweep | Multiple resting sells at different prices; market buy sweeps all; remaining residual cancelled |
| `should_notLeaveMarketOrderInBook_after_partial_fill` | Book state | After partial fill and cancel of residual, `bidDepth(AAPL)` returns 0 |
| `should_deliverPartialFillThenCancelled_sequence` | ExecReport sequence | `PartialFill` exec report followed immediately by `Cancelled` exec report for market order |
| `should_cancelFOK_when_cannotFillEntirely` | FOK reject | Book has only 50 available; FOK buy for 100 → ExecType=Cancelled |
| `should_fillFOK_entirely_when_enoughLiquidity` | FOK fill | Book has >= 100 available; FOK buy for 100 → ExecType=Fill |

---

### `StopOrderIntegrationTest`

**Scope:** Stop and stop-limit order placement, activation, cascade
**Topology:** A
**Setup:** AAPL, two sessions

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_restInStopList_when_stopBuySubmitted_above_market` | Stop rests | Stop buy at 110; last trade at 100; `stopListSize(AAPL)` = 1; no ExecType=New until trigger |
| `should_triggerStopBuy_when_trade_at_or_above_stopPrice` | Stop activation | Fill occurs at 110; stop buy triggered; `ClobMatchingEngine.submit()` called with synthetic market command |
| `should_triggerStopSell_when_trade_at_or_below_stopPrice` | Stop sell activation | Fill at 90; stop sell triggered |
| `should_triggerStopLimit_as_limit_when_activated` | Stop-limit | Stop-limit buy triggered at 110; synthesized limit order placed at limit price; may not fill if price moves |
| `should_not_trigger_stop_when_filledBelowStopPrice` | No trigger | Fill at 109; stop buy at 110 does not trigger; `stopListSize` remains 1 |
| `should_cascadeStop_when_triggered_stop_causes_further_fill` | Cascade | Triggered stop fills against resting order; that fill triggers a second stop; cascade limited by configured depth |
| `should_receiveCancelled_when_stopOrderExplicitlyCancelled` | Cancel stop | Cancel request for resting stop → ExecType=Cancelled; `stopListSize` drops to 0 |
| `should_receiveReplace_when_stopOrderReplaced_with_new_stopPrice` | Replace stop | Cancel/replace updates stop price in `StopList`; order retains position |
| `should_not_affect_rfq_lastTradePrice_when_clobFillTriggers_stop` | Price isolation | CLOB last trade price stored in `clobLastPx` slot; RFQ slot unchanged; stop uses `clobLastPx` only |
| `should_emitBookChanged_after_stop_triggered_and_filled` | Market data | Triggered stop fill produces `BookChanged` event; market data subscriber receives updated snapshot |
| `should_reportExecTypeNew_for_synthetic_stop_command` | Synthetic command trace | After stop activation, ExecType=New exec report is generated for the resting limit that the stop placed |
| `should_activateStopLimitOrder_and_restIfNotCrossed` | Stop-limit rests | Stop-limit sell activated; limit price does not cross bid; limit rests in `OrderBook` |

---

### `CancelOnDisconnectIntegrationTest`

**Scope:** `CancelOnDisconnectHandler` triggered by QFJ `onLogout` callback
**Topology:** A
**Setup:** Single session with `cancelOnDisconnect=true`; multiple resting orders

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_cancelAllOrders_when_sessionLogout_cleanly` | Clean logout | FIX `Logout` → `onLogout` callback → `CancelOnDisconnectHandler` → `CancelAll` command → all orders `ExecType=Cancelled` on audit queue |
| `should_cancelAllOrders_when_tcpDisconnectDetected` | TCP disconnect | `simulateDisconnect()` → QFJ heartbeat timeout fires `onLogout` → same cancel flow |
| `should_notCancel_when_cancelOnDisconnect_disabled` | Feature disabled | Session with `cancelOnDisconnect=false`; disconnect → orders remain in book |
| `should_emitSingleBookChanged_per_instrument_after_cancelAll` | BookChanged coalescing | `CancelAll` for N orders on one instrument → exactly one `BookChanged` emitted to market data queue |
| `should_blockLogon_until_cancelAll_resolved` | `PendingCancelAllRegistry` | New `Logon` for same session blocked until all pending cancels are processed (registry cleared) |
| `should_cancelStopOrders_as_part_of_cancelAll` | Stop order inclusion | Stop orders for the disconnected session are removed from `StopList` |
| `should_notEmitSPSC_events_after_session_torn_down` | No orphan events | After session logout, no events are enqueued to the torn-down SPSC queue |
| `should_cancelOrdersForAllInstruments_on_multiInstrumentSession` | Multi-instrument | Session had orders on AAPL and MSFT; both books cleared on disconnect |

---

### `MarketDataIntegrationTest`

**Scope:** `BookChangeConsumer` → `DepthCacheStore` → `SnapshotPublisher` → market data FIX subscriber
**Topology:** A
**Setup:** AAPL with depth=3; one order-entry session; one market data subscriber

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_receiveMdSnapshot_on_subscription` | Initial snapshot | `MarketDataRequest` (MsgType=V) → `SubscriptionRegistry` → `SnapshotPublisher` sends current `DepthCache` → `MarketDataSnapshotFullRefresh` (W) |
| `should_updateMdSnapshot_when_orderRests` | New resting order | Limit buy rests → `InstrumentProcessor` sends `BookChanged` → `BookChangeConsumer` updates `DepthCacheStore` → subscriber receives updated W |
| `should_showCorrectDepth_with_multipleRestingOrders` | Multi-level depth | Three resting buys at prices 100, 101, 102; depth snapshot shows three `NoMDEntries` in descending price order (best first) |
| `should_truncateToConfiguredDepth_when_moreLevelsThanDepth` | Depth truncation | Four resting levels; depth=3; subscriber sees exactly 3 bid entries |
| `should_updateMdSnapshot_after_fill` | Fill event | Full fill → book change → subscriber sees 0 bid entries |
| `should_not_receive_update_for_cancelled_order_on_differentInstrument` | Instrument isolation | Cancel on MSFT → AAPL subscriber does not receive new snapshot |
| `should_dropBookChanged_when_consumer_is_slow` | Drop-on-full | `DepthCacheStore` backlog full → `BookChanged` event dropped; `book_changed.dropped` counter incremented |
| `should_unsubscribe_on_marketDataRequest_cancel` | Unsubscription | `MarketDataRequest` with `SubscriptionRequestType=1` (cancel) → subscriber no longer receives updates |
| `should_deliverSnapshot_to_newSubscriber_while_existingSubscriberActive` | Multi-subscriber | Second subscriber joins; receives current snapshot without interrupting first subscriber |
| `should_writeMarketDataPoint_to_timeSeriesSink_after_bookChange` | Time-series sink | `CapturingTimeSeriesSink.records()` contains one entry per book change with correct `instrumentId`, `timestampNanos`, bid/ask arrays |
| `should_emitOrderCount_field_when_ORDER_COUNT_enabled` | ORDER_COUNT field | `DepthCacheEntry` populated with per-level order counts; `MarketDataSnapshotFullRefresh` includes `MDEntryBuyerID` encoding count |
| `should_emitLastTrade_field_when_LAST_TRADE_enabled` | LAST_TRADE field | Fill occurs; market data snapshot includes `MDEntryType=2` (Trade) entry with fill price and quantity |
| `should_maintain_bidAsk_price_ordering_in_snapshot` | Price ordering | Bid levels sorted descending; ask levels sorted ascending in `NoMDEntries` groups |
| `should_reflect_correct_depth_after_cancelAll` | Cancel-on-disconnect → market data | After session disconnect and cancel of all orders, subscriber receives snapshot with 0 bid/ask levels |

---

### `RfqLifecycleIntegrationTest`

**Scope:** Full RFQ lifecycle: `RfqEngine` ↔ `RfqProcessor` ↔ FIX dealer/requester sessions
**Topology:** A (RFQ enabled, `market.rfq.enabled=true`)
**Setup:** AAPL in BOTH mode; one requester session; two dealer sessions; `executionMode=EXPLICIT`

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_distributeQuoteRequest_to_eligibleDealers` | RFQ distribution | Requester sends `QuoteRequest` → `RfqEngine.NEW_RFQ` → `DealerRouter` resolves dealers → `QuoteRequest` delivered to both dealers |
| `should_collectQuotes_from_dealers` | Quote collection | Each dealer sends `Quote` → `QuoteCollector` records; `QuoteSelector` ranks |
| `should_presentRankedQuotes_to_requester_after_window_closes` | Quote presentation | `ManualClock.advance()` past timer → `QuoteWindowManager` fires `WINDOW_EXPIRED` → requester receives ranked `Quote` messages |
| `should_executeRfq_when_requester_accepts_quote` | Explicit acceptance | Requester sends `QuoteResponse` (MsgType=AH) accepting winning quote → `ExecType=Fill` for requester and winning dealer |
| `should_cancelRfq_when_requester_declines` | Decline | `QuoteResponse` with decline → `QuoteStatusReport` (MsgType=AI, QuoteStatus=5 = Removed) to all dealers |
| `should_expireRfq_when_noQuotesAndTimerExpires` | RFQ expiry | No dealers quote; `ManualClock.advance()` → `QuoteRequestReject` to requester |
| `should_anonymizeDealer_when_strategy_ANONYMOUS` | Disclosure model | `anonymization.strategy=ANONYMOUS`; no Parties (453) on the invitation, the quotes or the fills; drop copy leaves out the other side's Account and ClOrdID |
| `should_discloseDealer_post_trade_when_strategy_POST_TRADE` | Post-trade disclosure | No Parties while quoting; each fill names the other side in Parties (453) (role 35 to the requester, 17 to the dealer). Covered by `RfqDisclosureSystemTest` (T-0313). |
| `should_rejectNewRfq_when_pool_exhausted` | Pool exhaustion | `RfqProcessorPool` at capacity; new `QuoteRequest` → `QuoteRequestReject(AG)` without allocating heap |
| `should_rejectRfqTrade_when_instrument_in_CLOB_only_mode` | Mode check | Instrument configured for CLOB only; `QuoteRequest` rejected |
| `should_not_affect_orderBook_when_rfqExecuted_on_BOTH_instrument` | CLOB isolation | RFQ fill on AAPL; `InProcessMatchingDriver.orderCount(AAPL)` unchanged |
| `should_not_trigger_clobStopOrders_when_rfqFillOccurs` | Price isolation | Resting CLOB stop order; RFQ fill at trigger price → stop not activated (RFQ last trade in `rfqLastPx` slot only) |
| `should_publishLastTradePriceUpdate_to_sessionLayer_after_rfqFill` | RFQ price cache | `LastTradePriceCache.rfqLastPx` updated after RFQ fill; `BestPriceCache` unchanged |
| `should_publishRfqTradeEvent_to_marketData_after_rfqFill` | Market data | `RfqTradeReporter` emits `RfqTradeEvent`; market data layer receives and publishes last trade snapshot |
| `should_expireIndividualQuote_when_validUntil_passes` | Per-quote expiry | Dealer quote has `ValidUntilTime`; `ManualClock.advance()` past `ValidUntilTime` → `QUOTE_EXPIRED` → quote removed from ranking |
| `should_autoSelectBestQuote_when_executionMode_AUTO_BEST` | Auto-best execution | `executionMode=AUTO_BEST`; window closes → best quote automatically executed without requester involvement |
| `should_sendTradeCaptureReport_to_dropCopy_after_rfqFill` | Drop copy | Drop copy session receives `TradeCaptureReport(AE)` with both sides after RFQ execution |
| `should_acceptQuoteTypeOverride_when_dealerOmitsTag537` | QuoteType default | Dealer omits `QuoteType` (tag 537); `QuoteTypeEnforcer` applies configured default |

---

### `RfqWindowStrategyIntegrationTest`

**Scope:** Quote window strategies; `QuoteWindowManager`, `ManualClock`
**Topology:** A (RFQ enabled)
**Setup:** AAPL; two dealers; one requester

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_closeWindow_after_configured_timer_when_TIMER_strategy` | TIMER strategy | `ManualClock.advance(timerDuration)` → `WINDOW_EXPIRED` → quotes presented |
| `should_closeWindow_when_minDealerThreshold_reached_and_MIN_DEALER_strategy` | MIN_DEALER strategy | N dealers respond; threshold met → window closes immediately |
| `should_not_closeWindow_early_when_fewer_than_minDealers_responded` | MIN_DEALER threshold not met | Only N-1 dealers respond; timer fires; window closes at timer |
| `should_closeWindow_on_explicit_close_when_REQUESTER_CLOSE_strategy` | REQUESTER_CLOSE | Requester sends `QuoteRequest` cancel → window closes; quotes presented |
| `should_closeWindow_on_first_response_when_FIRST_RESPONSE_strategy` | FIRST_RESPONSE | First dealer quote received → window immediately closes; other dealers notified |
| `should_expireRfq_when_no_dealer_responds_in_any_strategy` | No dealers | All strategies: no quotes by timer end → `QuoteRequestReject` to requester |
| `should_respectedSelectionTimeout_when_configuredNonZero` | Selection timeout | Requester does not accept within `selectionTimeoutSeconds` → RFQ cancelled |
| `should_not_expireInSelection_when_selectionTimeout_is_zero` | Selection timeout disabled | `selectionTimeoutSeconds=0`; requester can take arbitrarily long (within test timeout) |
| `should_respectNegotiationTimeout_when_configured` | Negotiation timeout | Counter-quote round: requester accepts counter, dealer goes silent → negotiation times out → cancel |
| `should_batchMultipleExpiries_at_same_millisecond` | Batch expiry | Two RFQs expire at same ms tick; both processed in single batch loop iteration |

---

### `CrossLayerOrderFlowIntegrationTest`

**Scope:** Multi-session, multi-instrument routing; SPSC isolation; sequencer ordering
**Topology:** A
**Setup:** Two instruments (AAPL id=1, MSFT id=2); two order-entry sessions; market data subscriber

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_routeOrderToCorrectInstrumentProcessor_by_instrumentId` | Instrument routing | AAPL order reaches AAPL `InstrumentProcessor`; MSFT order reaches MSFT processor; each book updated independently |
| `should_deliverFillOnlyToCorrectSessions_when_multiInstrumentFills` | SPSC isolation | CLIENT1 has AAPL resting order; CLIENT2 submits MSFT order; fill only on MSFT; no AAPL exec report delivered to CLIENT2 |
| `should_assignUniqueOrderIds_across_sessions` | OrderID uniqueness | CLIENT1 and CLIENT2 both submit; all `OrderID` values in `OrderContextStore` are distinct |
| `should_sequenceCommandsInSubmissionOrder_within_session` | Ordering | Rapid submit-then-cancel from same session; cancel processed after accept (never before) due to single MPSC per session |
| `should_preserveBookState_independently_per_instrument` | Book independence | Cancel of AAPL order has no effect on MSFT book state |
| `should_not_deliver_marketData_of_MSFT_to_AAPL_subscriber` | Market data routing | Subscriber subscribed to AAPL; MSFT book change does not produce AAPL snapshot |
| `should_handle_concurrent_sessions_without_corruption` | Concurrent sessions | 10 sessions concurrently submitting and cancelling on same instrument; no data race; `assertNoCrossedBook` passes after all |
| `should_wrap_sessionId_at_16bit_boundary` | SessionId wrap | Provision 65,534 Logon events (simulated); counter wraps; new sessionId skips reserved 0; no collision with active session |
| `should_enforce_instrumentAllowlist_per_session` | Instrument access | Session configured with restricted instrument list; order for disallowed instrument rejected by `PreTradeValidator` |
| `should_handle_cancelAll_across_multiple_instruments` | CancelAll scope | Session has orders on AAPL and MSFT; single `CancelAll(sessionId)` clears both books |
| `should_fan_marketData_to_multiple_subscribers` | Fan-out | Three market data subscribers; single book change → all three receive `MarketDataSnapshotFullRefresh` |
| `should_independently_track_lastTradePrice_per_instrument` | Price cache isolation | AAPL fill at 100; MSFT fill at 200; `LastTradePriceCache` for each session reflects per-instrument `clobLastPx` correctly |

---

### `KillSwitchIntegrationTest`

**Scope:** `KillSwitchRegistry` → `AdminCommandHandler` → matching layer `CancelAll` → `FIXTranslator` rejection
**Topology:** A
**Setup:** AAPL; two sessions under same firm

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_cancelAllOrders_for_session_when_killSwitchSession` | Session kill switch | Admin: `KillSwitchSession(sessionId)` → matching layer cancels all orders for session; orders from other session intact |
| `should_rejectNewOrders_when_session_kill_switched` | Post-kill rejection | After kill switch, further orders from blocked session rejected at `PreTradeValidator` step 0 |
| `should_cancelAllOrders_for_firm_when_killSwitchFirm` | Firm kill switch | Admin: `KillSwitchFirm(firmId)` → all orders for both sessions of firm cancelled |
| `should_cancelAllOrders_for_account_when_killSwitchAccount` | Account kill switch | `KillSwitchAccount(accountId)` → only orders with that `accountId` cancelled |
| `should_sendTradingSessionStatus_on_killSwitch_activation` | Status notification | `KillSwitchNotifier` sends `TradingSessionStatus(35=h)` to blocked sessions |
| `should_allow_new_orders_after_killSwitch_released` | Release | Admin sends `ReleaseKillSwitch`; `KillSwitchRegistry` clears session/firm entry; new orders accepted |
| `should_sendTradingSessionStatus_on_killSwitch_release` | Release notification | `KillSwitchNotifier` sends `TradingSessionStatus(35=h)` with `TradSesStatus=2` (Open) on release |
| `should_notAffect_otherFirm_when_firmKillSwitch` | Firm isolation | Two firms; kill switch one firm; other firm's orders unaffected |

---

### `AdminApiIntegrationTest`

**Scope:** `AdminRestController` → `AdminCommandRouter` → matching layer via `InProcessAdminTransport` → FIX observable outcome
**Topology:** A
**Setup:** AAPL; REST admin enabled

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_haltInstrument_via_REST_and_reject_new_orders` | Halt instrument | `POST /admin/halt?symbol=AAPL` → `StateTransition(commandType=5, targetState=HALTED)` → `InstrumentStateStore` updated → new orders rejected with `OrdRejReason=2` |
| `should_resumeInstrument_via_REST_and_accept_orders` | Resume | `POST /admin/resume?symbol=AAPL` after halt → `StateTransition(targetState=CONTINUOUS)` → orders accepted again |
| `should_return_200_for_valid_haltCommand` | HTTP response | Halt succeeds → HTTP 200 with `AdminResponseBody` containing command and sequenceNumber |
| `should_return_400_for_unknown_symbol` | Bad request | `POST /admin/halt?symbol=UNKNOWN` → `AdminInstrumentResolver` fails → HTTP 400 with `AdminErrorBody` |
| `should_logAdminCommand_to_auditLog` | Admin audit | Every admin command produces structured log entry via `AdminCommandLogger` |
| `should_kill_switch_session_via_REST` | REST kill switch | `POST /admin/killswitch/session?sessionId=2` → session blocked; FIX client receives rejection on next order |
| `should_return_systemHealth_when_queried` | Health aggregate | `GET /admin/health` → `AdminHealthAggregator` returns status of all components; `RecoveryHealthIndicator` state reflected |
| `should_transition_instrument_through_auction_phase_via_REST` | Auction state | `POST /admin/state?symbol=AAPL&state=OPENING_AUCTION` → `InstrumentStateStore.transition()` → instrument in OPENING_AUCTION |
| `should_reject_adminCommand_with_invalid_fencingToken` | Fencing token | Replayed admin command with stale `fencingToken` → rejected by `AdminCommandProcessor`; no state change |
| `should_process_adminCommand_via_FIX_admin_session` | FIX admin path | FIX `TradingSessionStatus(35=h)` sent via admin FIX session → `AdminFIXHandler` → same `AdminCommand` path |

---

### `AuditIntegrationTest`

**Scope:** Fill events reach `AuditEventConsumer`; `TradeRecord` written for both sides
**Topology:** A
**Setup:** AAPL; two sessions; `CapturingTradeRecordWriter`

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_write_tradeRecord_for_aggressor_and_resting_side` | Two-sided record | Full fill produces two `TradeRecord` entries in `CapturingTradeRecordWriter`; one per side |
| `should_include_correct_price_qty_in_tradeRecord` | Record fields | `TradeRecord.price()` = fill price × 10 000; `TradeRecord.quantity()` = fill quantity |
| `should_write_tradeRecord_for_each_partial_fill` | Partial fills | Three partial fills produce six `TradeRecord` entries (two per fill) |
| `should_not_write_tradeRecord_for_cancel_events` | Event filtering | Cancel event does not produce a `TradeRecord` entry |
| `should_not_block_matching_thread_when_audit_queue_is_full` | Off-path isolation | Audit `SpscArrayQueue` is full; matching thread continues processing; no timeout or stall |
| `should_record_nanosecond_timestamp_in_tradeRecord` | Timestamp precision | `TradeRecord.timestampNanos()` is a positive value populated from matching event |

---

### `PreTradeValidationIntegrationTest`

**Scope:** `PreTradeValidator` rules exercised end-to-end; all 30 steps covered
**Topology:** A
**Setup:** AAPL with all pre-trade features enabled (price band, notional cap, rate limits, trading hours)

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_reject_when_killSwitch_active_step0` | Step 0 | Kill switch active → immediate rejection before any other check |
| `should_reject_when_tickSize_violated` | Tick size | Price not a multiple of `tick` → `ExecType=Rejected`, `OrdRejReason=5` |
| `should_reject_when_price_exceeds_maxPrice` | Price bounds | Price > `highest-price` → rejection |
| `should_reject_when_price_below_minPrice` | Price bounds low | Price < `lowest-price` → rejection |
| `should_reject_when_priceBand_exceeded_lastTrade` | Price band (LAST_TRADE) | `LastTradePriceCache.clobLastPx` is set; order price deviates more than `widthBps` → rejection |
| `should_reject_when_priceBand_exceeded_bestOpposite` | Price band (BEST_OPPOSITE) | `BestPriceCache` populated from `PriceReference` events; band check against best opposite side |
| `should_reject_when_quantity_exceeds_maxQty` | Quantity bounds | Quantity > `maxQty` → rejection |
| `should_reject_when_quantity_below_minQty` | Min quantity | Quantity < `minQty` → rejection |
| `should_reject_when_lotSize_not_multiple` | Lot size | Quantity not multiple of `lotSize` → rejection |
| `should_reject_when_notionalExceedsPerOrderCap_N1` | Notional cap | The order's notional (`qty × price × multiplier`, ÷ 100 for PERCENT_OF_PAR; both it and `maxOrderNotional` in currency × 10,000, T-0289) `> maxOrderNotional` → rejection |
| `should_reject_when_firmNotionalCapExceeded` | Firm notional | Aggregate open exposure > `maxFirmOpenExposure` → rejection |
| `should_reject_when_transactTime_stale` | TransactTime staleness | `TransactTime` > configured staleness threshold → rejection |
| `should_reject_when_outside_tradingHours` | Trading hours | `ManualClock` set to before open time → `OrdRejReason=2` |
| `should_reject_when_gtdExpiryBeforeNow` | GTD validation | `ExpireDate` in the past → rejection |
| `should_reject_when_participant_suspended` | Suspension | `ParticipantSuspensionRegistry.contains(senderCompId)` true → rejection |
| `should_throttle_when_sessionRateExceeded` | Session rate limit | `WeightedTokenBucket` depleted → rejection with `OrdRejReason=0, Text="Rate limit exceeded"` |
| ~~`should_throttle_when_firmRateExceeded`~~ | Removed (T-0375) | The firm bucket is gone: each session of a firm has its own bucket (`TopologyCRateLimitSystemTest#sessionsOfOneFirmHaveTheirOwnBuckets`) |
| `should_reject_when_orderToTradeRatioExceeded` | OTR limit | High cancel-to-fill ratio beyond configured OTR threshold → rejection |
| `should_reject_when_instrument_not_allowed_for_session` | Instrument access | Session has restricted allowlist; instrument not in allowlist → rejection |
| `should_pass_all_checks_when_order_is_valid` | Happy path | All checks pass; order reaches matching layer; `ExecType=New` returned |
| `should_reject_at_step0_skipping_all_others_when_killSwitch_active` | Step 0 short-circuit | Kill switch active; no subsequent check logic executed (verified via mock at step 1) |
| `should_reject_when_minQtyLargerThanOrderQty_for_minQtyOrder` | Min qty semantics | `MinQty` order where `minQty > qty` → rejected |
| `should_reject_when_market_order_submitted_and_notionalCheckCannotBeComputed` | Market order notional | Market order with no price → notional check skipped (MARKET exempt) per design |
| `should_accept_when_priceBand_has_noReferencePrice_and_referenceNotRequired` | Price band no reference | No last trade price; band check configured to skip when no reference → order accepted |
| `should_reject_when_priceBand_has_noReferencePrice_and_referenceRequired` | Price band required | Band check configured to reject when no reference price available |

---

### `GtdExpiryIntegrationTest`

**Scope:** `GtdExpiryMonitor` → synthetic Cancel → `ClobMatchingEngine`
**Topology:** A
**Setup:** AAPL; `ManualClock` injected into `GtdExpiryMonitor`

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_cancelGtdOrder_when_expireDate_reached` | GTD expiry | Submit GTD limit buy with `ExpireDate=tomorrow`; `ManualClock.advance()` past expiry → `GtdExpiryMonitor` fires Cancel → `ExecType=Expired` |
| `should_notCancel_before_expireDate` | No premature expiry | `ManualClock` before `ExpireDate`; order remains in book |
| `should_expireMultipleGtdOrders_at_same_time` | Batch expiry | Two GTD orders with same `ExpireDate`; both cancelled in same monitor fire |
| `should_removeGtdOrderFromQueue_when_filled_before_expiry` | Fill before expiry | GTD order filled; `GtdExpiryMonitor` fires at expiry time but cancel ignored (order already terminal) |
| `should_removeGtdOrderFromQueue_when_cancelled_before_expiry` | Cancel before expiry | Explicit cancel before expiry; `GtdExpiryMonitor` fires; no double-cancel |
| `should_sendExecTypeExpired_not_Cancelled_for_gtdExpiry` | ExecType distinction | `GtdExpiryMonitor`-triggered cancel produces `ExecType=Expired` (6) not `ExecType=Cancelled` (3) |

---

### `DropCopyIntegrationTest`

*T-0606 (ADR 064): `DropCopyDispatcher`, `DropCopyConsumerThread` and `TradeReportIdGenerator` are gone; drop copy is `DropCopyPairer` → `DropCopyService` (window, `drop-copy-sender`), tested by `DropCopyServiceTest` and the system tests `DropCopySystemTest`, `TopologyCDropCopySystemTest` and `DropCopyRoleSystemTest`. The plan below is the design before T-0606.*

**Scope:** `DropCopyDispatcher` → `DropCopyConsumerThread` (T-DC) → drop copy FIX sessions
**Topology:** A
**Setup:** One order-entry session; one drop copy session registered for same firm; `DropCopyConsumerThread` active

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_deliver_tradeCaptureReport_to_dropCopy_on_fill` | Fill fan-out | Full fill → `TradeCaptureReportBuilder` builds `TradeCaptureReport(AE)` → `DropCopyDispatcher` enqueues → `DropCopyConsumerThread` drains → DC session receives `TradeCaptureReport` |
| `should_include_both_sides_in_tradeCaptureReport_NoSides` | NoSides group | `TradeCaptureReport` contains two `NoSides` groups: aggressor side and resting side with correct FIX side codes |
| `should_not_deliver_tradeCaptureReport_for_other_firm` | Firm isolation | Fill for FIRM-A; DC session registered for FIRM-B; no `TradeCaptureReport` delivered |
| `should_route_to_multiple_dropCopy_sessions_for_same_firm` | Multi-DC fan-out | Two DC sessions for same firm; both receive `TradeCaptureReport` |
| `should_generate_unique_tradeReportId` | ID uniqueness | `TradeReportIdGenerator` produces unique monotonically increasing `TradeReportID` across fills |
| `should_not_create_dropCopyThread_when_no_DC_sessions_configured` | Conditional thread | No `DROP_COPY` sessions in config → `DropCopyConsumerThread` (T-DC) not created |
| `should_deliver_tradeCaptureReport_for_rfq_fill_to_dropCopy` | RFQ drop copy | RFQ execution → `RfqTradeReporter` → `TradeCaptureReport` → DC session |
| `should_report_execId_and_orderId_in_tradeCaptureReport` | Report fields | `TradeCaptureReport` contains `ExecID` (tag 17) and `OrderID` (tag 37) for both sides |

---

### `ConfigValidationIntegrationTest`

**Scope:** `MarketConfigValidator` rejects invalid configs at startup
**Topology:** A (Spring context started with `@SpringBootTest`)

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_failStartup_when_collarWidthBps_is_zero` | Collar width | `market-order-price-protection=COLLAR` + `width-bps=0` → startup fails with descriptive batch error |
| `should_failStartup_when_priceBandWidthBps_is_zero` | Price band width | `price-band.enabled=true` + `width-bps=0` → startup fails |
| `should_failStartup_when_poolSize_less_than_maxRestingOrders` | Pool undersized | `order-state-pool-size < max-resting-orders` → startup fails with constraint message |
| `should_failStartup_when_referencePrice_file_path_missing` | File path missing | `reference-price.store-type=FILE` + no `file-path` → startup fails |
| `should_failStartup_when_invalidTopology_enum` | Enum binding | Invalid `market.topology` value → `BindException` at property binding phase |
| `should_failStartup_when_queueCapacity_not_power_of_two` | Queue sizing | Queue capacity not power of two → startup fails with `MarketConfigValidator` error |
| `should_startSuccessfully_with_minimal_valid_topologyA_config` | Happy path | Minimal valid Topology A YAML → context starts; `RecoveryHealthIndicator` transitions to UP |
| `should_startSuccessfully_with_persistence_disabled` | Persistence disabled | `persistence.enabled=false` → no `SnapshotWriter`, no `EventLogWriter` beans; context starts |
| `should_failStartup_when_rfq_enabled_but_no_instruments_configured` | RFQ no instruments | `rfq.enabled=true` + no instruments → startup fails |
| `should_report_all_failures_in_batch_not_fail_fast` | Batch reporting | Multiple invalid configs → all errors reported together in single failure message |
| `should_report_all_failures_in_batch_not_fail_fast` | Config isolation | Each invalid field produces a distinct error message; no cross-field dependency in error reporting |
| `should_failStartup_when_topologyA_and_persistence_enabled` | Invalid combination | `topology=SINGLE_PROCESS` + `persistence.enabled=true` → startup fails (N-A + persistence is illegal) |

---

### `MultiInstrumentRoutingIntegrationTest`

**Scope:** `MdSbeInstrumentRouter` → `InstrumentProcessor` assignment by `instrumentId % threadCount`
**Topology:** A
**Setup:** Four instruments; `matchingThreadCount=2`

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_route_instrument1_to_correct_thread` | Routing by modulo | `instrumentId=1` → thread `1 % 2 = 1`; `instrumentId=2` → thread `2 % 2 = 0`; verifies processor assignment |
| `should_isolate_books_across_instruments` | Book isolation | Order on instrument 1 has no visible effect on instrument 2 book state |
| `should_broadcast_cancelAll_to_all_processors` | CancelAll broadcast | `MdSbeInstrumentRouter` broadcasts `CANCEL_ALL` and `KILL_SWITCH_*` commands to all `InstrumentProcessor` instances |
| `should_route_adminCommand_to_thread0` | Admin command routing | `AdminCommand` frames (templateId=7) routed to `AdminCommandProcessor` on thread 0 |
| `should_match_simultaneously_on_different_instruments` | Concurrent matching | Orders on instrument 1 and 2 submitted concurrently; both match and produce fills without interfering |
| `should_emit_separate_bookChanged_per_instrument` | Market data isolation | Two instruments book-changed; market data layer receives two independent events; each subscriber sees correct instrument snapshot |
| `should_assign_instruments_statically_at_startup` | Static assignment | Instruments assigned at startup; no re-assignment during operation; `InstrumentProcessor.instrumentIds()` returns constant set |
| `should_reject_order_for_unknown_instrumentId` | Unknown instrument | Order with unknown `instrumentId` in `MatchingCommand` → `ExecType=Rejected` from `InstrumentProcessor` |

---

## Performance / Load Tests

### `MatchingThroughputBenchmark`

**Target:** Single-instrument matched order throughput in Topology A; validates NFR N-02 (≥ 10 000 matched orders/second)
**Metric:** Ops/second for a matched buy-sell pair; target: ≥ 10 000 ops/s on a single `InstrumentProcessor` thread
**Setup:** JMH benchmark in `market-matching/src/jmh/java/`; pre-allocates pool, pre-populates book; no FIX encoding; calls `InstrumentProcessor.process(MutableMatchingCommand)` directly; no QFJ overhead

```java
@Benchmark
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
public void matchedLimitOrderPair(BenchmarkState state) {
    state.instrumentProcessor.process(state.buyCommand);
    state.instrumentProcessor.process(state.sellCommand);
}
```

| Parameter | Value |
|-----------|-------|
| Forks | 1 |
| Warmup iterations | 5 (10 s each) |
| Measurement iterations | 10 (10 s each) |
| Threads | 1 (matching thread model) |
| Heap | 512 MB, `-XX:+UseZGC` for fidelity |
| Target | ≥ 10 000 ops/s (each op = one buy + one sell + one fill event) |

### `OrderBookDepthBenchmark`

**Target:** Price-level depth traversal cost; validates allocation-free `SortedLongKeyMap` iteration
**Metric:** Throughput of `OrderBook.depthSnapshot(int levels, DepthCacheEntry)` for N resting levels
**Setup:** Pre-populate `OrderBook` with 100 resting price levels; measure snapshot extraction; assert zero allocation via `AllocationInstrumenter` (JOL)

### `PreTradeValidatorBenchmark`

**Target:** Pre-trade validation throughput (session layer hot path)
**Metric:** ≥ 100 000 ops/s for a fully-populated validation chain (all 30 rules, passing order)
**Setup:** Calls `PreTradeValidator.validate(matchingCommand, orderContext)` directly; no FIX parsing; no network I/O

### `SbeCodecRoundTripBenchmark`

**Target:** SBE encode + decode round trip for `MatchingCommand` (72 bytes)
**Metric:** ≥ 1 000 000 round trips/s; zero allocation confirmed via JVM allocation profiling
**Setup:** Pre-allocate `UnsafeBuffer`; call `SbeCodec.encode()` then `SbeCodec.decode()`; measure throughput and heap allocation (should be zero after warmup)

---

## Test Configuration

### Topology A Test Profile

```yaml
# src/test/resources/application-test.yml
market:
  config:
    source: YAML
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
    inbound-queue-capacity: 128
    outbound-queue-capacity: 64
  persistence:
    enabled: false
  metrics:
    enabled: false
  rfq:
    enabled: false   # overridden in RFQ-specific tests
  order-entry:
    port: 0   # OS-assigned random port
  market-data:
    port: 0
    depth: 3
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
      lowest-price: "0.0001"
      highest-price: "999999"
      min-qty: 1
      max-qty: 1000000
      lot-size: 1
  sessions:
    - sender-comp-id: MARKET
      target-comp-id: CLIENT1
      cancel-on-disconnect: true
      allowed-instruments: "*"
    - sender-comp-id: MARKET
      target-comp-id: CLIENT2
      cancel-on-disconnect: false
      allowed-instruments: "*"
  matching:
    thread-count: 1
    order-state-pool-size: 10000
    self-match-prevention: NONE
    cancel-replace-priority: RESET_ON_ANY_CHANGE
    market-order-no-liquidity: CANCEL
    market-order-price-protection: NONE
```

### RFQ Test Profile Override

```yaml
# src/test/resources/application-rfq-test.yml
market:
  rfq:
    enabled: true
    max-concurrent-rfqs: 64
    quote-window:
      default-type: TIMER
      timer-seconds: 10
    quote-selection:
      strategy: BEST_PRICE
    anonymization:
      strategy: FULL_DISCLOSURE
    execution-mode: EXPLICIT
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
      execution-mode: BOTH   # CLOB + RFQ
```

### JUnit Tags for Selective Execution

```java
// All integration tests are tagged:
@Tag("integration")
// RFQ-specific tests:
@Tag("rfq")
// Performance benchmarks:
@Tag("performance")
// Timer-driven tests requiring ManualClock:
@Tag("timer")
```

Maven commands for selective execution:

```bash
mvn test -Dgroups=integration          # all integration tests
mvn test -Dgroups=integration,rfq      # RFQ integration tests
mvn test -Dgroups="!performance"       # exclude benchmarks from CI
java -jar market-matching/target/benchmarks.jar -f 1 -wi 5 -i 10
```

---

## Gaps and Risks

| Gap | Description | Mitigation |
|-----|-------------|-----------|
| Topology B/C recovery path | Integration tests run only in Topology A; Chronicle Queue replay, snapshot load/restore, and `SequencerLogReplayer` startup sequences are not exercised end-to-end | Recovery unit tests in `market-matching-tests.md` and `market-sequencer-tests.md` cover the individual components; constitution success criteria 11–13 require a dedicated Topology B recovery integration test suite (future work: use Chronicle Queue in-process with a temp directory) |
| FIX heartbeat and sequence reset | QFJ heartbeat logic and `ResendRequest` handling are internal to QuickFIX/J; testing them requires wall-clock waits | Covered by QFJ's own test suite; for this system, integration tests use `@Tag("slow")` heartbeat tests that run with a 5-second heartbeat interval and tolerate wall-clock waiting |
| Aeron IPC transport | `HighPerfTransport` (Topology C) is not covered by any integration test; Aeron requires a running Aeron media driver process | Defer to manual system test or a separate CI step that starts a media driver in the background |
| etcd lease management | `EtcdLeaseManager` requires a running etcd cluster; `InMemoryLeaseManager` is used in all tests | Covered by unit tests with mock `LeaseManager`; HA failover scenarios (planned handoff, unplanned failover) require a multi-process system test not yet designed |
| Persistence sinks (TimescaleDB, InfluxDB) | Testcontainers-based tests for `market-sink-timescaledb` and `market-sink-influxdb` require Docker; may not be available on all CI agents | Mark with `@Tag("docker-required")`; skip when `DOCKER_AVAILABLE` env variable is absent; QuestDB sink uses embedded `CairoEngine` and needs no Docker |
| Duplicate event filter (P-17) | `DuplicateEventFilter` is tested via unit tests; the scenario of matching-layer failover mid-stream and subsequent duplicate event delivery to the session layer cannot be replicated in Topology A | Add a Topology B integration test suite (future) using a controlled matching-layer restart with in-process Chronicle Queue |
| Order pool exhaustion under load | Behavior when `OrderStatePool` is exhausted (reject vs. throw policy) is exercised in unit tests but not in an end-to-end test | Add an integration test that fills the pool by submitting `pool-size` limit orders, then submits one more and verifies the rejection response |
| Drop copy TCP flow control | If a drop copy consumer is slow, the `MpscArrayQueue` fills; the matching thread drops events; this backpressure scenario is not covered by integration tests | Simulate a slow DC consumer by blocking the `DropCopyConsumerThread` drain loop in a test; verify `matchingOutboundDrops` counter increments and matching continues unblocked |
