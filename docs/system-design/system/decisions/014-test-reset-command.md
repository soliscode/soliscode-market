# Decision 014 — Test Reset Command

## Decision

A dedicated **RESET** command type (`commandType=10`) is added to the `MatchingCommand` vocabulary. When dispatched to the matching layer, it clears all order book state, stop lists, order state pools, and per-session indexes, returning the matching engine to its post-startup initial state. The session layer simultaneously clears its `OrderContextStore`, `PendingCancelAllRegistry`, and per-session counters.

The reset command is **gated by configuration**: `market.testing.reset-enabled=true`. The flag defaults to `false` and must never be enabled in production. The gate is enforced at the Spring wiring level — the `TestResetService` bean is only created when the flag is set, so no reset codepath exists in the production bean graph.

## Consequences

- **Test isolation**: system tests can reset the entire order lifecycle pipeline between test methods without restarting the Spring context. Each test starts with a clean book, empty context store, and zero resting order counts.
- **No production risk**: the `TestResetService` bean does not exist in the production application context. The `RESET` command type is defined in `CommandType` but is never dispatched outside the test harness. The matching engine's `processCommand` method handles it as a no-op fast path if it ever arrives unexpectedly.
- **Shared Spring context**: system tests share a single Spring application context across all test classes (for performance). Without a reset mechanism, order book state, `OrderContextStore` entries, `PendingCancelAllRegistry` entries, and per-session counters would leak between test methods, causing cascading assertion failures.
- **Components reset**: the reset clears state in three layers:
  - **Matching layer**: `OrderManager.reset()` returns all `OrderState` objects to the pool, clears session/firm/account indexes, calls `ClobMatchingEngine.reset()` (clears bids/asks/price state), and calls `StopList.clear()`.
  - **Session layer**: `OrderContextStore.reset()` clears all contexts and the `ClOrdID` dedup index. `PendingCancelAllRegistry.reset()` clears all pending entries. `SessionHandler.resetState()` resets the `restingOrderCount` counter.
  - **Transport**: the `SessionResponsePoller` drains any residual events from the shared event queue after the reset.

## Rationale

The alternative approaches considered for test isolation were:

- **Restart Spring context per test class**: correct but slow (2-3 seconds per restart, with 18+ test classes). Rejected for CI performance reasons.
- **Each test cancels its own orders**: brittle — requires every test to know about and clean up all side effects. Failed in practice because some tests leave orders in the stop list, some trigger fills that create new state, and cancel-on-disconnect interactions between test classes create pending entries that block reconnection.
- **Separate Spring profile with in-memory-only state**: would require duplicating all bean definitions. Rejected for complexity.

The reset command approach is the simplest mechanism that provides complete isolation with a single method call (`testResetService.resetAll()`), works with the shared Spring context, and has zero production risk due to the configuration gate.

## Implementation

- `CommandType.RESET` wire value: `10`
- Config flag: `market.testing.reset-enabled` (boolean, default `false`)
- Coordinator: `TestResetService` (in `market-app`, conditional bean)
- Matching handler: `InstrumentProcessor.processCommand()` handles `commandType=10` by calling `orderManager.reset(engine)` and resetting `lastAppliedSeqNo` to 0
- Test integration: `TopologyASystemTest.@BeforeEach` calls `testResetService.resetAll()` before every test method
