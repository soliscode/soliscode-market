# Test Design: Feature 002 — Order Lifecycle

> Source: docs/system-design/features/002-order-lifecycle/requirements.md, docs/system-design/features/002-order-lifecycle/design.md, docs/tech-design/features/002-order-lifecycle.md, docs/tech-design/reference/build-and-test.md, docs/tech-design/reference/java-conventions.md, docs/tech-design/reference/framework-patterns.md, docs/system-design/system/constitution.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Test Class | Package | Category | Tests | Purpose |
|------------|---------|----------|-------|---------|
| `OrderManagerLifecycleTest` | `com.soliscode.market.matching` | Unit | 22 | Core lifecycle dispatch in `OrderManager.process()`: new order, cancel, cancel/replace, GTD expiry, pool release |
| `OrderManagerFillTrackingTest` | `com.soliscode.market.matching` | Unit | 8 | `cumQty`, `leavesQty`, and pool-release mechanics across multiple fill events |
| `OrderManagerStopLifecycleTest` | `com.soliscode.market.matching` | Unit | 8 | Stop and stop-limit order acceptance, resting in stop list, trigger, re-entry report, and cancel before trigger |
| `OrderStateMachineTest` | `com.soliscode.market.matching` | Unit | 10 | `OrderState` status field transitions, `timeInForce` field, `isExpiry` flag on `MutableMatchingCommand`, pool release on each terminal path |
| `ExecutionReportBuilderTest` | `com.soliscode.market.session` | Unit | 24 | SBE→FIX translation: all `execType` values, `OrdStatus` derivation, fill tracking on `OrderContext`, `avgPx` computation, `pendingReplace` clearance, stop-trigger report detection |
| `FIXTranslatorCancelTest` | `com.soliscode.market.session` | Unit | 12 | `translateCancel()`: all six validation rules, `pendingReplace` guard, correct `OrderCancelReject` fields |
| `FIXTranslatorCancelReplaceTest` | `com.soliscode.market.session` | Unit | 14 | `translateCancelReplace()`: all six validation rules, `pendingReplace` flag lifecycle, `pendingNewClOrdId` assignment, side-change rejection (Phase 3, AC-OL-29) |
| `OrderContextStoreTest` | `com.soliscode.market.session` | Unit | 10 | `clOrdId` secondary index lifecycle, `updateClOrdId()`, `isClOrdIdUsed()` retention invariant, terminal-entry retention through session lifetime |
| `PendingReplaceGuardTest` | `com.soliscode.market.session` | Unit | 10 | Interaction scenarios: partial fill while pending, full fill pre-empts replace, two concurrent replaces, cancel while replace in-flight |
| `AvgPxComputationTest` | `com.soliscode.market.session` | Unit | 6 | `cumNotional` accumulation in fixed-point arithmetic, `avgPx` rounding, zero on non-fill reports |
| `OrderLifecycleIntegrationTest` | `com.soliscode.market.app` | Integration | 18 | End-to-end lifecycle flows through session + matching layers using `InProcessTransport`; validates FIX message sequences received by a stub FIX client |
| `StopOrderIntegrationTest` | `com.soliscode.market.app` | Integration | 6 | Stop and stop-limit trigger and fill sequences; cancel-before-trigger; trigger followed by immediate full fill |
| `OrderLifecycleBenchmark` | `com.soliscode.market.matching` | Performance | 3 | JMH: `OrderManager.process()` throughput for new-order, cancel, and cancel/replace paths; baseline for N-02 and N-03 |
| `GtdExpiryMonitorTest` | `com.soliscode.market.session` | Unit | 5 | `GtdExpiryMonitor` register/unregister lifecycle, expiry-time ordering, per-order Cancel dispatch (commandType=2), past-expiry immediate dispatch, injectable clock for determinism (covers AC-OL-22..26) |
| `OrderManagerCancelReplacePriceCrossTest` | `com.soliscode.market.matching` | Unit | 2 | Cancel/replace whose new price crosses the opposite book; aggressor fully filled and partial-fill-with-residual cases. Drove the Phase 3 fix to `ClobMatchingEngine.processCancelReplace` `emitReplaceEvent` cumQty (AC-OL-28) |
| `OrderManagerCancelReplaceStopOrderTest` | `com.soliscode.market.matching` | Unit | 1 | Cancel of a stop order that is still resting on the `StopList` pre-trigger; verifies stop list removal and `ExecType=Cancelled` emission (AC-OL-30) |
| `OrderCancelReplaceSystemTest` (extended) | `com.soliscode.market.systemtest` | System | +2 | Phase 3 additions: `cancelReplacePriceUpCrossesBookAndFills` (AC-OL-28), `cancelReplaceSideChangeRejected` (AC-OL-29). Built on `TopologyASystemTest` |

---

## Fixtures and Builders

### `MatchingCommandFixture`

Located in `com.soliscode.market.matching.test` (test-scope helper).

Provides static factory methods that return pre-configured `MutableMatchingCommand` instances:

```java
// Example factory signatures (not compilable — design only)
static MutableMatchingCommand newLimitOrder(long orderId, int sessionId, int instrumentId,
    Side side, long price, long quantity)

static MutableMatchingCommand newStopOrder(long orderId, int sessionId, int instrumentId,
    Side side, long stopPrice, long quantity)

static MutableMatchingCommand newStopLimitOrder(long orderId, int sessionId, int instrumentId,
    Side side, long stopPrice, long limitPrice, long quantity)

static MutableMatchingCommand cancelOrder(long orderId, int sessionId, int instrumentId)

static MutableMatchingCommand cancelOrderExpiry(long orderId, int sessionId, int instrumentId)
// sets isExpiry=true for GTD expiry path

static MutableMatchingCommand cancelReplace(long orderId, int sessionId, int instrumentId,
    long newPrice, long newQuantity)
```

### `MatchingEventAssert`

Located in `com.soliscode.market.matching.test`.

Custom AssertJ assertion that wraps a `MatchingEvent` and provides fluent assertions:

```java
// Example usage pattern (not compilable — design only)
MatchingEventAssert.assertThat(event)
    .hasExecType(ExecType.NEW)
    .hasLeavesQty(100)
    .hasCumQty(0)
    .hasFillPrice(0)
    .hasFillQty(0)
    .hasOrderType(0);  // non-zero only on stop trigger report
```

### `OrderContextFixture`

Located in `com.soliscode.market.session.test`.

Builder for `OrderContext` instances with sensible defaults, allowing per-field overrides for each test:

```java
// Example builder pattern (not compilable — design only)
OrderContext ctx = OrderContextFixture.builder()
    .orderId(1001L)
    .clOrdId("ORDER-1")
    .symbol("AAPL")
    .side(Side.BUY)
    .instrumentId(1)
    .sessionId(1)
    .leavesQty(100)
    .cumQty(0)
    .cumNotional(0)
    .pendingReplace(false)
    .build();
```

### `ExecutionReportAssert`

Located in `com.soliscode.market.session.test`.

Custom AssertJ assertion for QuickFIX/J `Message` instances of type `ExecutionReport`:

```java
// Example usage pattern (not compilable — design only)
ExecutionReportAssert.assertThat(message)
    .hasExecType('F')               // FIX 4.4 Trade
    .hasOrdStatus('1')              // Partially Filled
    .hasCumQty(50)
    .hasLeavesQty(50)
    .hasLastPx("100.0000")
    .hasLastQty(50)
    .hasAvgPx("100.0000");
```

### `StubbedMatchingEngine`

Located in `com.soliscode.market.matching.test`.

A test-only `ClobMatchingEngine` stub that accepts a pre-configured list of `MutableMatchingEvent` responses to return for each successive `submit()` call. Used to decouple `OrderManager` unit tests from the real CLOB engine.

```java
// Example configuration (not compilable — design only)
StubbedMatchingEngine engine = StubbedMatchingEngine.builder()
    .thenReturn(partialFillEvent(50, 100_000, 50))  // first submit: partial fill
    .thenReturn(fillEvent(50, 100_000))              // second submit: fill
    .build();
```

### `InProcessIntegrationHarness`

Located in `com.soliscode.market.app.test`.

Sets up a minimal Topology A Spring `ApplicationContext` for integration tests. Starts a real `InProcessTransport`, `OrderManager`, `ClobMatchingEngine`, and enough of the session layer to route FIX messages. Provides a stub FIX client that captures outbound `ExecutionReport` and `OrderCancelReject` messages in an ordered `List` for assertion. The harness resets all state between tests.

---

## Unit Tests

### `OrderManagerLifecycleTest`

Tests `OrderManager.process()` dispatch logic with a stubbed `ClobMatchingEngine` and a real `OrderStatePool` and `StopList`. All tests use a single-instrument setup (`instrumentId=1`, `sessionId=1`).

**Methods:**

| Method | Purpose |
|--------|---------|
| `should_emitExecTypeNew_when_newLimitOrderSubmitted` | Verifies first event in result is ExecType=New before any fill |
| `should_emitExecTypeNew_before_fillEvents_when_immediatelyFilled` | New event precedes fill event when engine returns fill on first submit |
| `should_claimOrderStateFromPool_when_newOrderAccepted` | Pool available count decreases by exactly 1 after new order |
| `should_releaseOrderStateToPool_when_orderFullyFilled` | Pool count returns to initial after engine returns final fill |
| `should_releaseOrderStateToPool_when_orderCancelled` | Pool count returns to initial after cancel command processed |
| `should_releaseOrderStateToPool_when_orderExpired` | Pool count returns to initial after GTD expiry cancel command |
| `should_emitExecTypeCancelled_when_cancelCommandReceived` | Cancel of resting order emits ExecType=Cancelled with current cumQty and leavesQty |
| `should_emitExecTypeExpired_when_expiryFlagSet` | `isExpiry=true` on cancel command → `execType=EXPIRED` (SBE 6) not `CANCELLED` (SBE 3) |
| `should_emitExecTypeRejected_when_cancelOrderNotFound` | Lookup miss on cancel → ExecType=Rejected |
| `should_emitExecTypeRejected_when_cancelOrderAlreadyTerminal` | Attempting cancel of filled order → ExecType=Rejected |
| `should_emitExecTypeReplace_before_fillEvents_when_cancelReplaceSubmitted` | Replace event precedes any fill events from engine on cancel/replace |
| `should_updateLeavesQty_when_cancelReplaceAccepted` | `leavesQty` = newQty - cumQty after replace |
| `should_emitExecTypeRejected_when_cancelReplaceOrderNotFound` | Cancel/replace for unknown orderId → ExecType=Rejected |
| `should_emitExecTypeRejected_when_cancelReplaceOrderAlreadyTerminal` | Cancel/replace for terminal order → ExecType=Rejected |
| `should_routeStopOrderToStopList_not_engine_when_newStopOrderSubmitted` | Stop order: engine.submit() not called; stopList.add() called |
| `should_routeStopLimitOrderToStopList_not_engine_when_newStopLimitOrderSubmitted` | Stop-limit order: same routing as stop |
| `should_removeFromStopList_when_cancelCommandForStopOrder` | Cancel of stop-order-in-stop-list → `stopList.remove()` called; ExecType=Cancelled emitted |
| `should_cancelAllOrdersForSession_when_cancelAllCommandReceived` | `cancelAll(sessionId)` cancels all resting orders for that session; no other sessions affected |
| `should_trackOrdersPerSession_in_sessionOrders_index` | New order registered in `sessionOrders[sessionId]`; removed on terminal event |
| `should_rejectWithReasonPoolExhausted_when_orderStatePoolFull` | Pool exhaustion policy=REJECT → ExecType=Rejected with text "Order pool exhausted" |
| `should_updateOrderStateStatus_to_CANCELLED_when_cancelProcessed` | `OrderState.status` == CANCELLED after cancel command |
| `should_updateOrderStateStatus_to_FILLED_when_fullFillReceived` | `OrderState.status` == FILLED when leavesQty reaches 0 |

### `OrderManagerFillTrackingTest`

Tests `OrderState` fill accumulation across multiple fill events within a single `InstrumentProcessor` cycle.

| Method | Purpose |
|--------|---------|
| `should_accumulateCumQty_across_multiplePartialFills` | Three partial fills: cumQty = sum of fillQty from each event |
| `should_setLeavesQty_from_fillEvent_leavesQuantity_field` | `OrderState.leavesQty` = value from each successive `MatchingEvent.leavesQuantity()` |
| `should_keepOrderState_in_pool_ownership_until_leavesQty_reaches_zero` | Pool count unchanged after partial fill; decremented after final fill |
| `should_emitExecType_PartialFill_when_leavesQty_greaterThan_zero` | Each fill event with leavesQty > 0 → ExecType=PartialFill (SBE 1) |
| `should_emitExecType_Fill_when_leavesQty_equals_zero` | Final fill event with leavesQty=0 → ExecType=Fill (SBE 2) |
| `should_carry_cumQty_on_cancelAfterPartialFill` | Cancel after one partial fill: emitted ExecType=Cancelled carries non-zero cumQty |
| `should_not_emit_additional_events_after_terminal_state` | No events after FILLED status; pool released; subsequent cancel returns Rejected |
| `should_setOrderStateCumQty_from_cumulativeQuantity_field_of_matchingEvent` | `OrderState.cumQty` is set from `MatchingEvent.cumulativeQuantity()` on each fill |

### `OrderManagerStopLifecycleTest`

Tests the stop order path in `InstrumentProcessor`: acceptance, stop-list routing, trigger report emission, and cancel before trigger.

| Method | Purpose |
|--------|---------|
| `should_emitExecTypeNew_with_stopOrdType_when_stopOrderAccepted` | Acceptance report: execType=New, orderType=Stop |
| `should_emitExecTypeNew_with_stopLimitOrdType_when_stopLimitOrderAccepted` | Acceptance report: execType=New, orderType=StopLimit |
| `should_emitTriggerReport_with_marketOrdType_when_stopOrderTriggered` | Trigger from StopList: emits ExecType=New with orderType=Market before fill events |
| `should_emitTriggerReport_with_limitOrdType_when_stopLimitOrderTriggered` | Trigger from StopList: emits ExecType=New with orderType=Limit before fill events |
| `should_emitTriggerReport_even_when_triggeredOrder_immediatelyFullyFills` | Trigger report unconditionally emitted even if fill event follows immediately |
| `should_emitExecTypeCancelled_when_stopOrderCancelledBeforeTrigger` | Cancel of stop-list-resting order → ExecType=Cancelled, pool released |
| `should_not_callEngineSubmit_when_stopOrderAccepted` | `ClobMatchingEngine.submit()` is not called at stop order acceptance |
| `should_reuse_same_orderId_in_trigger_report_as_acceptance_report` | Trigger report carries same orderId as original acceptance report |

### `OrderStateMachineTest`

Tests `OrderState` fields and the `MutableMatchingCommand.isExpiry` flag in isolation.

| Method | Purpose |
|--------|---------|
| `should_have_status_WORKING_after_construction` | Freshly claimed OrderState has status WORKING |
| `should_transition_to_CANCELLED_on_cancel` | Status = CANCELLED after cancel |
| `should_transition_to_EXPIRED_on_expiry` | Status = EXPIRED (distinct from CANCELLED) when isExpiry=true on command |
| `should_transition_to_FILLED_when_leavesQty_reaches_zero` | Status = FILLED when cumQty == originalQty |
| `should_retain_cumQty_on_CANCELLED_transition` | cumQty field is preserved when order is cancelled |
| `should_retain_cumQty_on_EXPIRED_transition` | cumQty field is preserved when GTD order expires |
| `should_store_timeInForce_field_from_command` | timeInForce set from command.timeInForce() at claim time |
| `should_isExpiry_default_false_on_cancel_command` | Normal cancel command: isExpiry=false |
| `should_isExpiry_true_when_set_on_mutableCommand` | Expiry-flagged cancel command: isExpiry=true |
| `should_return_to_pool_on_all_three_terminal_transitions` | FILLED, CANCELLED, and EXPIRED all result in pool release |

### `ExecutionReportBuilderTest`

Tests `ExecutionReportBuilder.build()` against all SBE execType values and all edge cases for fill tracking and `pendingReplace` management. Uses a mock `OrderContextStore` and a pre-built `OrderContext` from `OrderContextFixture`.

| Method | Purpose |
|--------|---------|
| `should_setExecType_New_and_OrdStatus_New_for_sbeExecType_0` | SBE 0 → FIX ExecType=0, OrdStatus=0 |
| `should_setExecType_Trade_and_OrdStatus_PartiallyFilled_for_sbeExecType_1` | SBE 1 → FIX ExecType=F, OrdStatus=1 |
| `should_setExecType_Trade_and_OrdStatus_Filled_for_sbeExecType_2` | SBE 2 → FIX ExecType=F, OrdStatus=2 |
| `should_setExecType_Cancelled_and_OrdStatus_Cancelled_for_sbeExecType_3` | SBE 3 → FIX ExecType=4, OrdStatus=4 |
| `should_setExecType_Rejected_and_OrdStatus_Rejected_for_sbeExecType_4` | SBE 4 → FIX ExecType=8, OrdStatus=8 |
| `should_setExecType_Replace_and_OrdStatus_New_for_sbeExecType_5_unfilled` | SBE 5, cumQty=0 → FIX ExecType=5, OrdStatus=0 |
| `should_setExecType_Replace_and_OrdStatus_PartiallyFilled_for_sbeExecType_5_partialFilled` | SBE 5, cumQty>0 and leavesQty>0 → OrdStatus=1 |
| `should_setExecType_Expired_and_OrdStatus_Expired_for_sbeExecType_6` | SBE 6 → FIX ExecType=C, OrdStatus=C |
| `should_accumulateCumQty_in_orderContext_on_fill_event` | `ctx.cumQty` incremented by fillQty on each fill event |
| `should_accumulateCumNotional_in_orderContext_on_fill_event` | `ctx.cumNotional` += fillPrice × fillQty on each fill event |
| `should_setLeavesQty_from_event_leavesQuantity_on_fill_event` | `ctx.leavesQty` = event.leavesQuantity() on each fill event |
| `should_computeAvgPx_as_cumNotional_divided_by_cumQty` | AvgPx field = cumNotional / cumQty across multiple fills |
| `should_computeAvgPx_correctly_across_fills_at_different_prices` | Multiple fills at different prices: AvgPx reflects weighted average |
| `should_setAvgPx_to_zero_on_non_fill_reports` | ExecType=New, Cancelled, Rejected, Replace, Expired: AvgPx=0 |
| `should_clear_pendingReplace_when_execType_Replace_received` | pendingReplace cleared on SBE 5 |
| `should_clear_pendingReplace_when_execType_Fill_received` | pendingReplace cleared on SBE 2 |
| `should_clear_pendingReplace_when_execType_Cancelled_received` | pendingReplace cleared on SBE 3 |
| `should_clear_pendingReplace_when_execType_Rejected_received` | pendingReplace cleared on SBE 4 |
| `should_clear_pendingReplace_when_execType_Expired_received` | pendingReplace cleared on SBE 6 |
| `should_not_clear_pendingReplace_when_execType_PartialFill_received` | pendingReplace stays true on SBE 1 |
| `should_callUpdateClOrdId_when_execType_Replace_received` | `orderContextStore.updateClOrdId()` called with old and new clOrdId |
| `should_use_current_clOrdId_on_fill_reports_while_pendingReplace_is_true` | Fill reports while pendingReplace=true use the last accepted (pre-replace) clOrdId. Built as `ArtioExecutionReportBuilderTest.fillWithACancelPendingCarriesTheLastAcceptedClOrdId` and its neighbours (T-0387) |
| `should_detect_stop_trigger_report_when_orderType_changed` | execType=NEW with differing orderType → trigger report path taken |
| `should_set_triggeredOrdType_on_orderContext_when_trigger_report_received` | ctx.triggeredOrdType set from event.orderType() on trigger detection |

### `FIXTranslatorCancelTest`

Tests `FIXTranslator.translateCancel()`. Each test provides a mock `OrderContextStore` via Mockito to control lookup behavior. The `FIXTranslator` is constructed directly without Spring context.

| Method | Purpose |
|--------|---------|
| `should_sendCancelReject_with_reason_1_when_origClOrdId_absent` | Missing tag 41 → OrderCancelReject, CxlRejReason=1, CxlRejResponseTo=1 |
| `should_sendCancelReject_with_reason_1_when_origClOrdId_unknown` | Lookup miss → OrderCancelReject, CxlRejReason=1 |
| `should_sendCancelReject_with_reason_0_when_order_is_terminal` | Terminal OrderContext → OrderCancelReject, CxlRejReason=0 |
| `should_sendCancelReject_with_reason_3_when_pendingReplace_true` | pendingReplace=true → OrderCancelReject, CxlRejReason=3, CxlRejResponseTo=1 |
| `should_sendCancelReject_with_reason_1_when_symbol_mismatch` | Symbol in request != ctx.symbol() → OrderCancelReject, CxlRejReason=1 |
| `should_return_cancel_command_when_all_validations_pass` | Valid cancel request → MatchingCommand returned; no OrderCancelReject sent |
| `should_not_forward_to_matchingQueue_when_validation_fails` | No command written to transport on any rejection path |
| `should_include_clOrdId_in_reject_message` | OrderCancelReject carries ClOrdID (tag 11) from original request |
| `should_include_origClOrdId_in_reject_message` | OrderCancelReject carries OrigClOrdID (tag 41) |
| `should_include_orderID_in_reject_message_when_order_found` | OrderCancelReject carries OrderID (tag 37) when order is found but terminal |
| `should_accept_cancel_for_partially_filled_order` | Non-terminal partially-filled order passes validation |
| `should_accept_cancel_for_stop_order_resting_in_stop_list` | Stop order in stop list is non-terminal; cancel passes |

### `FIXTranslatorCancelReplaceTest`

Tests `FIXTranslator.translateCancelReplace()` with Mockito-mocked `OrderContextStore` and `InstrumentRegistry`.

| Method | Purpose |
|--------|---------|
| `should_sendCancelReject_with_reason_1_when_origClOrdId_unknown` | Lookup miss → OrderCancelReject (CxlRejResponseTo=2) |
| `should_sendCancelReject_with_reason_0_when_order_is_terminal` | Terminal order → OrderCancelReject, CxlRejReason=0, CxlRejResponseTo=2 |
| `should_sendCancelReject_with_reason_3_when_pendingReplace_true` | pendingReplace=true → OrderCancelReject, CxlRejReason=3, CxlRejResponseTo=2 — checked before field validations |
| `should_sendCancelReject_when_newClOrdId_already_in_use` | isClOrdIdUsed(newClOrdId)=true → OrderCancelReject |
| `should_sendCancelReject_when_symbol_mismatch` | Symbol mismatch → OrderCancelReject |
| `should_sendCancelReject_when_newOrderQty_less_than_cumQty` | newQty < cumQty → OrderCancelReject |
| `should_sendCancelReject_when_no_field_changed` | price unchanged and qty unchanged → OrderCancelReject |
| `should_set_pendingReplace_true_before_sending_command` | After translateCancelReplace() returns a command, ctx.isPendingReplace() == true |
| `should_store_pendingNewClOrdId_on_orderContext` | ctx.pendingNewClOrdId() == newClOrdId from request after translation |
| `should_not_set_pendingReplace_when_validation_fails` | On any rejection path, pendingReplace remains false |
| `should_return_cancel_replace_command_with_correct_fields` | Returned command has correct orderId, instrumentId, side, newPrice, newQuantity |
| `should_reject_pendingReplace_check_before_duplicate_clOrdId_check` | pendingReplace guard fires before isClOrdIdUsed() check |
| `should_accept_price_only_change` | New price different from current, qty unchanged → valid replace |
| `should_accept_quantity_increase` | New qty > current qty → valid replace |

### `OrderContextStoreTest`

Tests `OrderContextStore` index lifecycle, `clOrdId` retention, and `updateClOrdId()`.

| Method | Purpose |
|--------|---------|
| `should_lookupByClOrdId_return_orderId_after_register` | Newly registered order is findable by clOrdId |
| `should_lookupByOrderId_return_context_after_register` | Newly registered order is findable by orderId |
| `should_isClOrdIdUsed_return_true_after_order_reaches_terminal_state` | Terminal orders remain in clOrdId index |
| `should_isClOrdIdUsed_return_false_for_never_used_clOrdId` | Unknown clOrdId returns false |
| `should_updateClOrdId_update_secondary_index` | After updateClOrdId(), new clOrdId resolves to orderId; old clOrdId retained (for dedup) |
| `should_updateClOrdId_update_clOrdId_field_on_orderContext` | ctx.clOrdId() reflects new value after updateClOrdId() |
| `should_retain_terminal_entries_during_session_lifetime` | Entries for Filled/Cancelled orders remain in both indexes until session teardown |
| `should_not_find_clOrdId_after_session_teardown` | After onLogout(), clOrdId index is cleared |
| `should_distinguish_orders_from_different_sessions` | Two sessions with same orderId value do not collide (session-scoped store) |
| `should_isClOrdIdUsed_return_true_for_old_clOrdId_after_cancel_replace` | Old clOrdId retained in index after updateClOrdId() |

### `PendingReplaceGuardTest`

Tests the interaction scenarios between `pendingReplace` flag management and concurrent events, driven through `ExecutionReportBuilder` and `FIXTranslatorCancelReplaceTest` stubs.

| Method | Purpose |
|--------|---------|
| `should_emitPartialFillReport_on_currentClOrdId_while_pendingReplace_true` | Fill event while pendingReplace=true uses the last accepted (pre-replace) clOrdId, though the order is already renamed to the request's (T-0387); flag stays true |
| `should_emitReplaceReport_on_newClOrdId_after_partialFill_while_pending` | ExecType=Replace after partial fill: clOrdId updated, report uses new clOrdId |
| `should_clearPendingReplace_and_not_emitReplaceReport_when_fullFill_preempts_replace` | Full fill arrives before replace: pendingReplace cleared; no replace report |
| `should_emit_orderCancelReject_for_second_cancelReplace_while_pending` | Second CancelReplaceRequest while first in-flight → immediate reject, no command forwarded |
| `should_emit_orderCancelReject_for_cancelRequest_while_pendingReplace_true` | CancelRequest while replace in-flight → reject, CxlRejReason=3, CxlRejResponseTo=1 |
| `should_not_change_pendingReplace_flag_on_partial_fill_events` | Multiple partial fills while pending: flag remains true throughout |
| `should_process_replace_result_after_full_fill_as_rejected_no_replace_report` | Matching layer returns ExecType=Rejected for the replace after full fill: mapped to OrderCancelReject, no ExecType=Replace emitted |
| `should_update_clOrdId_exactly_once_on_replace_confirmed` | `updateClOrdId()` called exactly once when ExecType=Replace arrives |
| `should_handle_cancelled_event_clearing_pendingReplace` | System cancel (e.g. CoD) arriving while pendingReplace=true clears the flag |
| `should_preserve_fill_state_in_replace_report_ordStatus` | ExecType=Replace after partial fill: OrdStatus=PartiallyFilled |

### `AvgPxComputationTest`

Tests `avgPx` arithmetic in `ExecutionReportBuilder` in isolation.

| Method | Purpose |
|--------|---------|
| `should_computeAvgPx_correctly_for_single_fill_at_whole_price` | 100 shares at price 10.0000 → avgPx=10.0000 |
| `should_computeAvgPx_correctly_for_two_fills_at_different_prices` | 50 at 10.0000 + 50 at 20.0000 → avgPx=15.0000 |
| `should_computeAvgPx_rounded_half_up_to_9_decimals` | Uneven division: cumNotional/cumQty rounded half up to the price scale (9 decimals, ADR 046) |
| `should_setAvgPx_zero_on_new_report` | ExecType=New: AvgPx=0 in FIX message |
| `should_setAvgPx_zero_on_cancelled_report` | ExecType=Cancelled: AvgPx=0 |
| `should_accumulate_cumNotional_in_fixed_point_without_floating_point` | Verify integer-only arithmetic path: no floating-point until final `BigDecimal` conversion |

---

## Integration Tests

### `OrderLifecycleIntegrationTest`

Uses `InProcessIntegrationHarness`. All tests start the harness fresh per test (or use `@BeforeEach` reset). Uses `@Tag("integration")`.

**Infrastructure:** Topology A Spring context, `InProcessTransport`, real `ClobMatchingEngine`, real `OrderManager`, stub FIX client. No Spring Boot full startup required — a slim `@SpringBootTest(classes = TopologyAConfiguration.class)` or direct constructor wiring is acceptable.

| Method | Purpose |
|--------|---------|
| `should_receive_execReport_New_when_limitOrder_submitted` | AC-OL-01: FIX client receives ExecType=0, OrdStatus=0 |
| `should_receive_execReport_PartialFill_when_partial_match_occurs` | AC-OL-02: cumQty, leavesQty, lastPx, lastQty, avgPx correct |
| `should_receive_execReport_Filled_with_leavesQty_zero_when_fully_matched` | AC-OL-03: leavesQty=0, OrdStatus=2 |
| `should_receive_execReport_Cancelled_when_cancel_request_sent_for_resting_order` | AC-OL-04 |
| `should_retain_cumQty_in_cancelled_report_when_partially_filled_order_cancelled` | AC-OL-05 |
| `should_receive_orderCancelReject_with_reason_0_when_cancel_of_filled_order` | AC-OL-06: CxlRejReason=0 |
| `should_receive_orderCancelReject_with_reason_1_when_cancel_of_unknown_clOrdId` | AC-OL-07: CxlRejReason=1 |
| `should_receive_execReport_Replace_when_cancel_replace_changes_price` | AC-OL-08: ExecType=5, OrdStatus reflects fill state |
| `should_receive_orderCancelReject_when_cancel_replace_uses_duplicate_clOrdId` | AC-OL-09 |
| `should_receive_orderCancelReject_when_cancel_replace_qty_less_than_cumQty` | AC-OL-10 |
| `should_receive_correct_avgPx_across_multiple_fills_at_different_prices` | AC-OL-13: weighted average across 3 fills |
| `should_receive_execReport_Rejected_with_no_further_reports_for_unknown_symbol` | AC-OL-15: single Rejected report; message queue empty afterward |
| `should_receive_orderCancelReject_reason_3_and_then_replace_report_when_second_replace_in_flight` | AC-OL-16: second replace rejected; first completes normally |
| `should_receive_orderCancelReject_reason_3_when_cancel_while_replace_in_flight` | AC-OL-17 |
| `should_receive_partial_fill_then_replace_report_when_fill_arrives_while_pending` | AC-OL-18: message ordering preserved |
| `should_receive_fill_report_no_replace_report_when_full_fill_preempts_replace` | AC-OL-19: only ExecType=F; no ExecType=5 |
| `should_receive_exactly_one_report_per_state_transition` | AC-OL-14: for new, fill, cancel, replace — count reports per event |
| `should_receive_fill_reports_for_both_sides_on_crossing_orders` | Two opposing orders: both sides receive fill reports |

### `StopOrderIntegrationTest`

Uses `InProcessIntegrationHarness`. Each test submits order sequences that include stop orders.

| Method | Purpose |
|--------|---------|
| `should_receive_acceptance_report_when_stop_order_submitted` | AC-OL-11 partial: ExecType=New with OrdType=Stop |
| `should_receive_trigger_report_then_fill_when_stop_triggered_by_matching_trade` | AC-OL-11: trigger report (ExecType=New, OrdType=Market) followed by fill |
| `should_receive_trigger_report_even_when_stop_immediately_fully_fills` | Stop triggered and fully consumed in one sweep: trigger report still arrives first |
| `should_receive_execReport_Cancelled_when_stop_order_cancelled_before_trigger` | AC-OL-12 |
| `should_receive_trigger_report_then_partial_fill_for_stop_limit` | StopLimit triggered: ExecType=New (OrdType=Limit), then partial fill as resting order |
| `should_allow_cancel_of_triggered_stop_limit_resting_in_book` | StopLimit after trigger and partial fill: cancel request succeeds |

---

## Performance Tests (JMH)

Benchmark class: `OrderLifecycleBenchmark` in `com.soliscode.market.matching`. Lives in `market-matching/src/jmh/java/`. Run via the shaded JAR after `mvn package`.

### Benchmark Setup

State class pre-allocates a configured `OrderManager`, `ClobMatchingEngine`, `OrderStatePool`, and a fixed set of pre-built `MutableMatchingCommand` instances. The benchmark loops reuse the same command objects. Pool is sized to 10× the benchmark iteration depth so pool exhaustion never occurs during measurement.

### Benchmark Methods

| Method | Operation | Target Metric | Rationale |
|--------|-----------|---------------|-----------|
| `benchmarkNewOrder` | One `processNewOrder()` call with a limit order that rests (no immediate fill) | ≥ 10,000 ops/ms (N-02 at single-instrument scale) | Baseline throughput for the primary hot path |
| `benchmarkCancelOrder` | Submit new order then cancel it; measure cancel throughput in steady state | ≥ 10,000 ops/ms | Cancel path is also on the hot path |
| `benchmarkCancelReplace` | Submit new order then apply one cancel/replace; measure cancel/replace throughput | ≥ 5,000 ops/ms | Cancel/replace involves two engine calls; lower bound than new-order |

### JVM Flags

Run with the production ZGC flags documented in `build-and-test.md §6` for meaningful N-03 validation:

```
java -jar market-matching/target/benchmarks.jar \
  -f 1 -wi 5 -i 10 \
  -jvmArgs "-XX:+UseZGC -XX:+ZGenerational -Xms2g -Xmx2g -XX:+AlwaysPreTouch"
```

### Allocation Verification

After each benchmark run, verify zero allocation on the hot path by adding a JMH `@Measurement` iteration with `-prof gc` and asserting `gc.alloc.rate.norm` is 0 bytes/op for `benchmarkNewOrder` and `benchmarkCancelOrder`. A non-zero allocation rate on these paths indicates a regression against N-03.

---

## Acceptance Criteria Coverage

| AC ID | Test Class | Test Method(s) | Notes |
|-------|-----------|----------------|-------|
| AC-OL-01 | `OrderLifecycleIntegrationTest` | `should_receive_execReport_New_when_limitOrder_submitted` | Also covered by `OrderManagerLifecycleTest.should_emitExecTypeNew_before_fillEvents_when_immediatelyFilled` |
| AC-OL-02 | `OrderLifecycleIntegrationTest` | `should_receive_execReport_PartialFill_when_partial_match_occurs` | Fill tracking also unit-tested in `ExecutionReportBuilderTest` |
| AC-OL-03 | `OrderLifecycleIntegrationTest` | `should_receive_execReport_Filled_with_leavesQty_zero_when_fully_matched` | |
| AC-OL-04 | `OrderLifecycleIntegrationTest` | `should_receive_execReport_Cancelled_when_cancel_request_sent_for_resting_order` | Unit path: `FIXTranslatorCancelTest.should_accept_cancel_for_partially_filled_order` |
| AC-OL-05 | `OrderLifecycleIntegrationTest` | `should_retain_cumQty_in_cancelled_report_when_partially_filled_order_cancelled` | Also `OrderManagerFillTrackingTest.should_carry_cumQty_on_cancelAfterPartialFill` |
| AC-OL-06 | `OrderLifecycleIntegrationTest`, `FIXTranslatorCancelTest` | `should_receive_orderCancelReject_with_reason_0_when_cancel_of_filled_order`, `should_sendCancelReject_with_reason_0_when_order_is_terminal` | |
| AC-OL-07 | `OrderLifecycleIntegrationTest`, `FIXTranslatorCancelTest` | `should_receive_orderCancelReject_with_reason_1_when_cancel_of_unknown_clOrdId`, `should_sendCancelReject_with_reason_1_when_origClOrdId_unknown` | |
| AC-OL-08 | `OrderLifecycleIntegrationTest`, `ExecutionReportBuilderTest` | `should_receive_execReport_Replace_when_cancel_replace_changes_price`, `should_setExecType_Replace_and_OrdStatus_PartiallyFilled_for_sbeExecType_5_partialFilled` | OrdStatus for unfilled and partially-filled cases each validated |
| AC-OL-09 | `OrderLifecycleIntegrationTest`, `FIXTranslatorCancelReplaceTest` | `should_receive_orderCancelReject_when_cancel_replace_uses_duplicate_clOrdId`, `should_sendCancelReject_when_newClOrdId_already_in_use` | |
| AC-OL-10 | `OrderLifecycleIntegrationTest`, `FIXTranslatorCancelReplaceTest` | `should_receive_orderCancelReject_when_cancel_replace_qty_less_than_cumQty`, `should_sendCancelReject_when_newOrderQty_less_than_cumQty` | |
| AC-OL-11 | `StopOrderIntegrationTest`, `OrderManagerStopLifecycleTest` | `should_receive_trigger_report_then_fill_when_stop_triggered_by_matching_trade`, `should_emitTriggerReport_with_marketOrdType_when_stopOrderTriggered` | |
| AC-OL-12 | `StopOrderIntegrationTest`, `OrderManagerStopLifecycleTest` | `should_receive_execReport_Cancelled_when_stop_order_cancelled_before_trigger`, `should_emitExecTypeCancelled_when_stopOrderCancelledBeforeTrigger` | |
| AC-OL-13 | `OrderLifecycleIntegrationTest`, `AvgPxComputationTest` | `should_receive_correct_avgPx_across_multiple_fills_at_different_prices`, `should_computeAvgPx_correctly_for_two_fills_at_different_prices` | |
| AC-OL-14 | `OrderLifecycleIntegrationTest`, `OrderManagerLifecycleTest` | `should_receive_exactly_one_report_per_state_transition`, `should_not_emit_additional_events_after_terminal_state` | |
| AC-OL-15 | `OrderLifecycleIntegrationTest` | `should_receive_execReport_Rejected_with_no_further_reports_for_unknown_symbol` | Note: rejection from `PreTradeValidator` path, not `OrderManager`; covered by integration test |
| AC-OL-16 | `OrderLifecycleIntegrationTest`, `PendingReplaceGuardTest` | `should_receive_orderCancelReject_reason_3_and_then_replace_report_when_second_replace_in_flight`, `should_emit_orderCancelReject_for_second_cancelReplace_while_pending` | |
| AC-OL-17 | `OrderLifecycleIntegrationTest`, `FIXTranslatorCancelTest`, `PendingReplaceGuardTest` | `should_receive_orderCancelReject_reason_3_when_cancel_while_replace_in_flight`, `should_sendCancelReject_with_reason_3_when_pendingReplace_true`, `should_emit_orderCancelReject_for_cancelRequest_while_pendingReplace_true` | |
| AC-OL-18 | `OrderLifecycleIntegrationTest`, `PendingReplaceGuardTest` | `should_receive_partial_fill_then_replace_report_when_fill_arrives_while_pending`, `should_emitPartialFillReport_on_currentClOrdId_while_pendingReplace_true` | |
| AC-OL-19 | `OrderLifecycleIntegrationTest`, `PendingReplaceGuardTest` | `should_receive_fill_report_no_replace_report_when_full_fill_preempts_replace`, `should_clearPendingReplace_and_not_emitReplaceReport_when_fullFill_preempts_replace` | |

---

## Test Configuration

### JUnit Tags

| Tag | Meaning | Run With |
|-----|---------|----------|
| `@Tag("unit")` | No Spring context; no I/O; < 10 ms per test | `mvn test` (default profile) |
| `@Tag("integration")` | Thin Spring context; `InProcessTransport`; no network/DB | `mvn test -Dgroups=integration` |
| `@Tag("performance")` | JMH benchmarks; run after `mvn package` | `java -jar target/benchmarks.jar` |

All unit test classes carry `@Tag("unit")`. Integration test classes carry `@Tag("integration")`. The JMH benchmark class does not use JUnit tags.

### Module Placement

| Test Class | Maven Module | `src/test/java` Package |
|------------|-------------|------------------------|
| `OrderManagerLifecycleTest` | `market-matching` | `com.soliscode.market.matching` |
| `OrderManagerFillTrackingTest` | `market-matching` | `com.soliscode.market.matching` |
| `OrderManagerStopLifecycleTest` | `market-matching` | `com.soliscode.market.matching` |
| `OrderStateMachineTest` | `market-matching` | `com.soliscode.market.matching` |
| `ExecutionReportBuilderTest` | `market-session` | `com.soliscode.market.session` |
| `FIXTranslatorCancelTest` | `market-session` | `com.soliscode.market.session` |
| `FIXTranslatorCancelReplaceTest` | `market-session` | `com.soliscode.market.session` |
| `OrderContextStoreTest` | `market-session` | `com.soliscode.market.session` |
| `PendingReplaceGuardTest` | `market-session` | `com.soliscode.market.session` |
| `AvgPxComputationTest` | `market-session` | `com.soliscode.market.session` |
| `OrderLifecycleIntegrationTest` | `market-app` | `com.soliscode.market.app` |
| `StopOrderIntegrationTest` | `market-app` | `com.soliscode.market.app` |
| `OrderLifecycleBenchmark` | `market-matching` | `com.soliscode.market.matching` (JMH source set) |

### Shared Fixture Placement

Test helpers (`MatchingCommandFixture`, `MatchingEventAssert`, `OrderContextFixture`, `ExecutionReportAssert`, `StubbedMatchingEngine`, `InProcessIntegrationHarness`) live in dedicated test-utility packages within their respective modules:

- `market-matching`: `com.soliscode.market.matching.test`
- `market-session`: `com.soliscode.market.session.test`
- `market-app`: `com.soliscode.market.app.test`

Utilities that span modules (e.g. `MatchingCommandFixture` used from session-module tests) may be factored into a `market-test-support` module with `test` scope, or duplicated — whichever keeps the build graph acyclic. Prefer duplication over adding a cross-module test dependency that would introduce a compile-time cycle.

### Spring Context Scope

Integration tests use a minimal configuration class that wires only the components needed for the tested feature. They must not load `MarketApplication` (full Spring Boot context). A dedicated `OrderLifecycleTestConfiguration` class in `market-app/src/test/java` wires:

- `InProcessTransport`
- `OrderStatePool` (small, e.g. 1024 entries)
- `ClobMatchingEngine`
- `OrderManager`
- `StopList` (per instrument)
- `InstrumentProcessor` (single instrument, `instrumentId=1`, symbol=`AAPL`)
- `FIXTranslator`, `ExecutionReportBuilder`, `OrderContextStore` (session layer)
- A stub FIX client capturing outbound messages

No `@SpringBootApplication` scanning; no Flyway; no scheduler threads.

---

## Gaps and Risks

| Gap / Risk | Description | Mitigation |
|------------|-------------|------------|
| `pendingReplace` timing in multi-thread scenarios | The design document guarantees single-session-thread ownership of `pendingReplace`. Integration tests run single-threaded and cannot expose a bug introduced by violating this ownership. | Add a concurrency note in the test class Javadoc. Add a `@Tag("threading")` canary test that uses two concurrent sessions, each with independent `pendingReplace` state, to verify no cross-session contamination. |
| Stop trigger ordering guarantee | The trigger report must always precede fill reports. The integration test validates the ordering end-to-end, but the matching-layer unit test only checks that the trigger event is emitted; it does not verify queue insertion order. | `OrderManagerStopLifecycleTest` should capture the full `List<MatchingEvent>` from `InstrumentProcessor` and assert the trigger event is at index 0 when a fill follows immediately. |
| AvgPx fixed-point overflow | `cumNotional` = Σ fillPrice × fillQty. At the price scale of 10⁹ a `long` would overflow once the quantity passes about 9 × 10⁷ at a price of 100. Resolved by ADR 046: `cumNotional` is a 128-bit sum (`WideSum`) and AvgPx is the quotient rounded half up. | Keep a test that fills near-maximum price × quantity and checks AvgPx exactly (`WideSumTest`, `MutableOrderContext.averagePrice()`). |
| `isClOrdIdUsed` retention across session reconnect | Feature 002 Rule 4 states the prohibition resets only on `Logon` with `ResetSeqNumFlag=Y`. This is a session-layer rule that depends on the FIX session lifecycle (Feature 005). The `OrderContextStoreTest.should_not_find_clOrdId_after_session_teardown` test covers teardown but not the `ResetSeqNumFlag=Y` case. | Note this as a dependency on Feature 005 tests. Ensure a `FIXTranslatorCancelReplaceTest` method covers the case where a clOrdId is reused after session reconnect with `ResetSeqNumFlag=Y`. |
| GTD expiry marker design not finalised | The tech design proposes `MutableMatchingCommand.isExpiry` boolean field as the preferred mechanism, but notes an alternative (overloading `side=2`). The test for `should_emitExecTypeExpired_when_expiryFlagSet` will need to be updated if the marker mechanism changes. | Lock down the `isExpiry` field design in Feature 002 implementation before writing tests. |
| AC-OL-15 scope boundary | AC-OL-15 (rejected order for unknown symbol) is owned by `PreTradeValidator` (Feature 004), not by `OrderManager`. The integration test covers the observable behavior, but unit-level coverage for the rejection path belongs in Feature 004 test design. | Mark the integration test method with a cross-reference comment to Feature 004 acceptance criteria. |
| Performance targets not profiled on CI | JMH benchmarks require warm-up and are not suitable for standard CI gating. | The benchmarks are design targets; CI should run unit and integration tests only. Manual benchmark runs after each sprint provide regression detection for N-02 and N-03. |
