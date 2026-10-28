# Test Design: Feature 020 — Kill Switch

> Source: docs/system-design/features/020-kill-switch/requirements.md, docs/system-design/features/020-kill-switch/design.md, docs/tech-design/features/020-kill-switch.md, docs/tech-design/reference/build-and-test.md, docs/tech-design/reference/java-conventions.md, docs/tech-design/reference/framework-patterns.md, docs/system-design/system/constitution.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Test Class | Module | Category | Primary SUT |
|-----------|--------|----------|-------------|
| `KillSwitchRegistryTest` | `market-session` | Unit | `KillSwitchRegistry` |
| `KillSwitchPreTradeCheckTest` | `market-session` | Unit | `PreTradeValidator` step 0 |
| `KillSwitchNotifierTest` | `market-session` | Unit | `KillSwitchNotifier` |
| `AdminCommandHandlerKillSwitchTest` | `market-session` | Unit | `AdminCommandHandler` (block/unblock/query paths) |
| `OrderManagerKillSwitchTest` | `market-matching` | Unit | `OrderManager.cancelAllForSession/Firm/Account()` |
| `OrderManagerKillSwitchCancelTest` | `market-matching` | Unit | AC-KS-01/04/06/30: cancel cascade across session/firm/account, index hygiene, pool release |
| `KillSwitchSystemTest` | `market-system-tests` | System | AC-KS-02/03/04/05/10/29: end-to-end firm-block + cancel cascade over a real FIX session, unblock-then-resume, multi-firm isolation |
| `InstrumentProcessorKillSwitchTest` | `market-matching` | Unit | `InstrumentProcessor` kill switch command dispatch and `KillSwitchAck` emission |
| `InstrumentRouterKillSwitchTest` | `market-matching` | Unit | `MdSbeInstrumentRouter` broadcast semantics for `KILL_SWITCH_*` commands |
| `OrderStateKillSwitchFieldsTest` | `market-matching` | Unit | `OrderState` — `firmId` / `accountId` field storage and index maintenance |
| `DuplicateEventFilterKillSwitchAckTest` | `market-session` | Unit | `DuplicateEventFilter` always-deliver for `eventType=5` |
| `SessionHandlerKillSwitchAckTest` | `market-session` | Unit | `SessionHandler.forwardKillSwitchToRfqEngine()` |
| `CommandTypeEnumTest` | `market-api` | Unit | `CommandType` wire values 6/7/8 |
| `EventTypeEnumTest` | `market-api` | Unit | `EventType.KILL_SWITCH_ACK` wire value 5 |
| `AdminCommandTypeEnumTest` | `market-api` | Unit | `AdminCommandType` wire values 12/13/14 |
| `RfqRegistryKillSwitchTest` | `market-rfq` | Unit | `RfqRegistry.processKillSwitch()` — requester and dealer paths |
| `AdminCommandRouterKillSwitchTest` | `market-admin` | Unit | Two-step protocol in `AdminCommandRouter.route()` |
| `AdminRestControllerKillSwitchTest` | `market-admin` | Unit | Unblock endpoints and `GET /admin/kill-switch/blocked` |
| `KillSwitchSessionIntegrationTest` | `market-app` | Integration | Session-scope kill switch end-to-end |
| `KillSwitchFirmIntegrationTest` | `market-app` | Integration | Firm-scope kill switch end-to-end |
| `KillSwitchAccountIntegrationTest` | `market-app` | Integration | Account-scope kill switch end-to-end |
| `KillSwitchUnblockIntegrationTest` | `market-app` | Integration | Unblock flow and notification |
| `KillSwitchRestartIntegrationTest` | `market-app` | Integration | Registry cleared on restart; WARN emitted; gauges read zero |
| `KillSwitchConcurrencyTest` | `market-session` | Unit (multithreaded) | `KillSwitchRegistry` concurrent read/write safety |
| `KillSwitchBenchmark` | `market-matching` | JMH | `isBlocked()` latency on hot path; `cancelAllForSession()` throughput |

---

## Fixtures and Builders

### `SessionIdentityFixture`

Provides pre-built `SessionIdentity` instances for tests. Methods:
- `client1()` — `SessionIdentity("MARKET", "CLIENT1")`
- `client2()` — `SessionIdentity("MARKET", "CLIENT2")`
- `unknown()` — `SessionIdentity("MARKET", "UNKNOWN")`

### `KillSwitchRegistryFixture`

Provides a pre-wired `KillSwitchRegistry` with a Mockito `MeterRegistry` stub that discards gauge registrations. Used when gauge side-effects are not under test.

```java
// Usage in tests
KillSwitchRegistry registry = KillSwitchRegistryFixture.empty();
// or with a real SimpleMeterRegistry for gauge value tests
KillSwitchRegistry registry = KillSwitchRegistryFixture.withRealMetrics();
```

### `MatchingCommandBuilder`

Fluent builder for `MutableMatchingCommand` covering kill switch variants:
- `.killSwitchSession(sessionId)` — sets `commandType=6`, `sessionId`
- `.killSwitchFirm(firmId)` — sets `commandType=7`, `firmId`
- `.killSwitchAccount(accountId)` — sets `commandType=8`, `accountId`
- `.newOrder(sessionId, firmId, accountId, ...)` — sets `commandType=1` with all index fields

### `OrderManagerFixture`

Builds a pre-populated `OrderManager` with N resting limit orders across multiple sessions, firms, and accounts. Configured with stub `OrderBook` and `StopList` mocks.

```java
// Example: 3 orders for session 1 (firmId=10, accountId=100), 2 for session 2 (firmId=10, accountId=101)
OrderManager om = OrderManagerFixture.builder()
    .order(sessionId(1), firmId(10), accountId(100))
    .order(sessionId(1), firmId(10), accountId(100))
    .order(sessionId(1), firmId(10), accountId(100))
    .order(sessionId(2), firmId(10), accountId(101))
    .order(sessionId(2), firmId(10), accountId(101))
    .build();
```

### `KillSwitchAckEventBuilder`

Builds a `MutableMatchingEvent` representing a `KillSwitchAck` (`eventType=5`):
- `scopeSession(sessionId, cancelledCount, commandSeqNo)`
- `scopeFirm(firmId, cancelledCount, commandSeqNo)`
- `scopeAccount(accountId, cancelledCount, commandSeqNo)`

Field encoding: `orderId` = target identifier, `execType` = scope discriminator (0/1/2), `fillQuantity` = cancelled count, `eventSeqNo` = originating command seqNo.

### `AdminCommandBuilder`

Builds `AdminCommand` instances for block/unblock/query:
- `.blockSession(sessionId, scope=0)` — `commandType=12`, `parameter=0`
- `.blockFirm(firmId, scope=1)` — `commandType=12`, `parameter=1`
- `.blockAccount(accountId, scope=2)` — `commandType=12`, `parameter=2`
- `.unblockSession(sessionId)` — `commandType=13`, `parameter=0`
- `.queryBlocked()` — `commandType=14`

### `RfqSessionBuilder`

Builds `RfqProcessor` instances with configurable requester and dealer state for kill switch tests. Supports methods:
- `.requester(sessionId, firmId, accountId)`
- `.dealer(sessionId, firmId, accountId)` — adds a dealer with an active quote
- `.build()` — returns pre-populated `RfqProcessor`

---

## Unit Tests

### `KillSwitchRegistryTest`

**Block/unblock/query behavior:**

| Test method | Assertion concept | AC |
|-------------|-------------------|-----|
| `blockSession_addsToBlockedSessions` | After `block(SESSION, ...)`, `isBlocked(sessionIdentity, ...)` returns `Blocked("session")` | AC-KS-02 |
| `blockFirm_addsToBlockedFirms` | After `block(FIRM, firmId=10)`, `isBlocked(session, firmId=10, ...)` returns `Blocked("firm 10")` | AC-KS-05 |
| `blockAccount_addsToBlockedAccounts` | After `block(ACCOUNT, accountId=100)`, `isBlocked(session, firm, accountId=100)` returns `Blocked("account 100")` | AC-KS-06 |
| `unblockSession_removesFromBlockedSessions` | After `block` then `unblock`, `isBlocked` returns `NotBlocked` | AC-KS-10 |
| `blockSession_idempotent_doubleBlockNoException` | Calling `block(SESSION)` twice for the same session does not throw; `isBlocked` returns `Blocked` | AC-KS-17 |
| `unblockNotBlocked_idempotent` | Calling `unblock` for a target that was never blocked does not throw; `isBlocked` returns `NotBlocked` | Requirements edge case |
| `firmBlockAndSessionBlockAreIndependent` | Block session, block firm; unblock session; `isBlocked` still returns `Blocked("firm ...")` | AC-KS-18 |
| `sessionBlockDoesNotBlockOtherSessions` | Blocking `CLIENT1` does not block `CLIENT2` | AC-KS-02 |
| `accountBlockDoesNotBlockOtherAccounts` | Blocking `accountId=100` does not block `accountId=101` in `isBlocked` | AC-KS-07 |
| `isBlocked_sessionCheckedBeforeFirm` | When both session and firm are blocked, return value is `Blocked("session")` (session evaluated first) | Design: `isBlocked` priority order |
| `queryBlocked_returnsSnapshotOfAllThreeSets` | After blocking one session, one firm, one account: `queryBlocked()` returns snapshot with one entry each | REST `/admin/kill-switch/blocked` |
| `blockedSessionCount_reflectsCurrentSize` | `blockedSessionCount()` increments on block, decrements on unblock | AC-KS-25 (gauge backing) |
| `blockedFirmCount_reflectsCurrentSize` | Same for firms | AC-KS-25 |
| `blockedAccountCount_reflectsCurrentSize` | Same for accounts | AC-KS-25 |
| `constructor_emitsWarnLog` | `KillSwitchRegistry` constructor logs `WARN: KillSwitchRegistry initialized empty` | AC-KS-25 |

**Gauge tests (use `SimpleMeterRegistry`):**

| Test method | Assertion concept | AC |
|-------------|-------------------|-----|
| `gauge_blockedSessions_readsCurrentCount` | Gauge `kill-switch.blocked.sessions` reads `0` initially; reads `1` after block; reads `0` after unblock | AC-KS-25 |
| `gauge_blockedFirms_readsCurrentCount` | Same for `kill-switch.blocked.firms` | AC-KS-25 |
| `gauge_blockedAccounts_readsCurrentCount` | Same for `kill-switch.blocked.accounts` | AC-KS-25 |

### `KillSwitchConcurrencyTest`

| Test method | Assertion concept |
|-------------|-------------------|
| `concurrentBlockUnblock_noExceptionNoDeadlock` | 8 threads alternately calling `block`/`unblock` for overlapping sessions; assert no exception thrown and no deadlock within 5 seconds |
| `concurrentIsBlocked_seesFreshState` | Writer thread calls `block`, then reader threads (x4) each call `isBlocked` and must see `Blocked` within one iteration of a spin-check |

### `KillSwitchPreTradeCheckTest`

**Step 0 — kill switch check in `PreTradeValidator`:**

| Test method | Assertion concept | AC |
|-------------|-------------------|-----|
| `newOrder_rejectedWhenSessionBlocked` | `PreTradeValidator` returns rejection with `Text="Kill switch active — order entry blocked for session"` | AC-KS-02 |
| `newOrder_rejectedWhenFirmBlocked` | Returns rejection with `Text="Kill switch active — order entry blocked for firm 10"` | AC-KS-05 |
| `newOrder_rejectedWhenAccountBlocked` | Returns rejection with `Text="Kill switch active — order entry blocked for account 100"` | AC-KS-06 |
| `orderCancelRequest_passedWhenSessionBlocked` | When session is blocked, `OrderCancelRequest` passes step 0 (returns `null`) | AC-KS-03 |
| `orderCancelRequest_passedWhenFirmBlocked` | Same for firm-blocked session | AC-KS-03 |
| `orderCancelReplaceRequest_rejectedWhenBlocked` | `OrderCancelReplaceRequest` is rejected at step 0 | Rule KS-9 |
| `quoteRequest_rejectedWhenBlocked` | `QuoteRequest` (RFQ) is rejected at step 0 with `BusinessMessageReject` | Rule KS-9 |
| `quote_rejectedWhenBlocked` | `Quote` is rejected at step 0 with `BusinessMessageReject` | Rule KS-9 |
| `noBlock_newOrderPassesStep0` | When no blocks active, `PreTradeValidator` proceeds past step 0 to remaining checks | Not a kill switch regression |
| `killSwitchCheckBeforeAllOtherChecks_orderRejectedBeforeRateLimit` | A blocked session submitting a `NewOrderSingle` returns kill switch rejection before rate limit tokens are consumed (mock `RateLimitChecker` never called) | AC-KS-24, Rule KS-dependency-027 |
| `accountBlockDoesNotBlockOtherAccountOnSameSession` | Session not blocked, firm not blocked, accountId=101 submits order while accountId=100 is blocked — order passes step 0 | AC-KS-07 |

### `KillSwitchNotifierTest`

| Test method | Assertion concept | AC |
|-------------|-------------------|-----|
| `notifyActivated_session_sendsTradingSessionStatus_TradSesStatus3` | `notifyKillSwitchActivated(SESSION, ...)` sends FIX `TradingSessionStatus` with `TradSesStatus=3` | AC-KS-08, AC-KS-09 |
| `notifyActivated_session_textContainsScope` | `Text` field equals `"Kill switch activated — order entry blocked for session"` | AC-KS-09 |
| `notifyActivated_firm_textIncludesFirmId` | `Text` field equals `"Kill switch activated — order entry blocked for firm 10"` | AC-KS-09 |
| `notifyActivated_account_textIncludesAccountId` | `Text` field equals `"Kill switch activated — order entry blocked for account 100"` | AC-KS-09 |
| `notifyReleased_sendsTradingSessionStatus_TradSesStatus17` | `notifyKillSwitchReleased(...)` sends `TradingSessionStatus` with `TradSesStatus=17` | AC-KS-11 |
| `notifyReleased_textContainsScopeAndId` | `Text` equals `"Kill switch released — order entry resumed for session"` | AC-KS-12 (released notification) |
| `notifyActivated_disconnectedSession_noFIXSend` | When session is not currently active (mock `Session.sendToTarget` returns false), no exception is thrown | Design: send-only-if-active |

### `AdminCommandHandlerKillSwitchTest`

| Test method | Assertion concept | AC |
|-------------|-------------------|-----|
| `handleBlockTarget_session_blocksRegistry` | `BLOCK_TARGET` with scope=0 calls `killSwitchRegistry.block(SESSION, ...)` | AC-KS-08 |
| `handleBlockTarget_session_sendsNotification` | `BLOCK_TARGET` calls `killSwitchNotifier.notifyKillSwitchActivated(...)` | AC-KS-08 |
| `handleBlockTarget_session_returnsOk` | `AdminResponse.status` is `OK` | Requirements |
| `handleBlockTarget_unknownSession_returnsNotFound` | When `ParticipantRegistry` does not know the compId, returns `NOT_FOUND`; `block` is not called | AC-KS-23 |
| `handleUnblockTarget_session_unblocksRegistry` | `UNBLOCK_TARGET` calls `killSwitchRegistry.unblock(SESSION, ...)` | AC-KS-10 |
| `handleUnblockTarget_sendsReleaseNotification` | `UNBLOCK_TARGET` calls `killSwitchNotifier.notifyKillSwitchReleased(...)` | AC-KS-11 |
| `handleQueryBlocked_returnsCurrentSnapshot` | `QUERY_BLOCKED` calls `killSwitchRegistry.queryBlocked()` and encodes result in response payload | Requirements |
| `handleBlockTarget_alreadyBlocked_returnsOk` | `BLOCK_TARGET` for already-blocked target returns `OK` without exception | AC-KS-17 |
| `notificationSentBeforeSequencerStep_blockConfirmedFirst` | For block flow, verify `notifyKillSwitchActivated` is invoked and `AdminResponse(OK)` returned before caller proceeds to step 2 | AC-KS-16 (session-layer half) |

### `OrderManagerKillSwitchTest`

| Test method | Assertion concept | AC |
|-------------|-------------------|-----|
| `cancelAllForSession_cancelsAllOrdersForThatSession` | After `cancelAllForSession(sessionId=1)`, `sessionOrders[1]` is empty; events emitted with `execType=Cancelled` per order | AC-KS-01 |
| `cancelAllForSession_doesNotCancelOrdersForOtherSession` | Orders for `sessionId=2` remain in book | AC-KS-01 |
| `cancelAllForSession_returnsCorrectCancelledCount` | Return value equals the number of orders cancelled | Design: count used by `InstrumentProcessor` for `KillSwitchAck.fillQuantity` |
| `cancelAllForFirm_cancelsAllOrdersAcrossAllSessionsInFirm` | Two sessions share `firmId=10`; `cancelAllForFirm(10)` cancels orders from both sessions | AC-KS-04 |
| `cancelAllForFirm_doesNotCancelOrdersForOtherFirm` | Orders for `firmId=20` remain | AC-KS-04 |
| `cancelAllForAccount_cancelsAllOrdersForThatAccount` | `cancelAllForAccount(100)` cancels orders tagged with `accountId=100` | AC-KS-06 |
| `cancelAllForAccount_doesNotCancelOrdersForOtherAccountOnSameSession` | Orders with `accountId=101` on the same session remain in book | AC-KS-07 |
| `cancelledEvent_textIsKillSwitch` | Each `ExecType=Cancelled` event carries `text="Kill switch"` | KS-5 |
| `cancelAllForSession_emptyIndex_noCancelsNoException` | `cancelAllForSession` on a session with no orders returns `0`; no exception | Edge case: session with no open orders |
| `firmIndex_maintainedOnNewOrder` | After submitting a `NEW_ORDER` command with `firmId=10`, `firmOrders[10]` contains the `orderId` | Index maintenance |
| `firmIndex_clearedOnOrderCompletion` | After fill/cancel, `firmOrders` no longer references the completed `orderId` | Index maintenance |
| `accountIndex_maintainedOnNewOrder` | Same for `accountOrders` | Index maintenance |
| `accountIndex_notPopulatedWhenAccountIdIsZero` | `NEW_ORDER` with `accountId=0` does not insert into `accountOrders` | Design: `accountId=0` guard |
| `cancelAllForSession_commandType4vs6_areDifferentPaths` | `CancelAll` (commandType=4) and `KILL_SWITCH_SESSION` (commandType=6) are both handled but via separate routing paths — verify `cancelAllForSession` is NOT invoked for `commandType=4` | AC-KS-15 |

### `InstrumentProcessorKillSwitchTest`

| Test method | Assertion concept | AC |
|-------------|-------------------|-----|
| `processKillSwitchSession_callsCancelAllForSession` | `KILL_SWITCH_SESSION` command routes to `OrderManager.cancelAllForSession()` | AC-KS-01 |
| `processKillSwitchFirm_callsCancelAllForFirm` | `KILL_SWITCH_FIRM` command routes to `OrderManager.cancelAllForFirm()` | AC-KS-04 |
| `processKillSwitchAccount_callsCancelAllForAccount` | `KILL_SWITCH_ACCOUNT` command routes to `OrderManager.cancelAllForAccount()` | AC-KS-06 |
| `processKillSwitchSession_emitsKillSwitchAck` | After mass cancel, `InstrumentProcessor` emits event with `eventType=5` to all session SPSC queues | AC-KS-13 (forwarding mechanism) |
| `killSwitchAck_sessionScope_fieldEncoding` | Emitted event: `execType=0` (Session), `orderId=sessionId`, `fillQuantity=cancelledCount`, `eventSeqNo=commandSeqNo` | Design: `KillSwitchAck` field encoding table |
| `killSwitchAck_firmScope_fieldEncoding` | `execType=1` (Firm), `orderId=firmId` | Design |
| `killSwitchAck_accountScope_fieldEncoding` | `execType=2` (Account), `orderId=accountId` | Design |
| `killSwitchAck_broadcastToAllSessionQueues_notJustAffectedSession` | Verify event is offered to all known session SPSC queues, not filtered to affected session | Design: broadcast semantics |
| `killSwitchAck_fillQuantityIsZero_whenNoOrdersCancelled` | When no orders are resting, emitted ack has `fillQuantity=0` | Edge case: no open orders |
| `processStateTransition_doesNotTriggerKillSwitch` | `commandType=5` (`StateTransition`) is not handled as a kill switch command | AC-KS-15 |
| `processCancelAll_doesNotEmitKillSwitchAck` | `commandType=4` (`CancelAll`) does not emit `eventType=5` | AC-KS-15 |

### `InstrumentRouterKillSwitchTest`

| Test method | Assertion concept | AC |
|-------------|-------------------|-----|
| `routeKillSwitchSession_broadcastsToAllProcessors` | `KILL_SWITCH_SESSION` is delivered to all `InstrumentProcessor` instances in the pool | Design: broadcast routing |
| `routeKillSwitchFirm_broadcastsToAllProcessors` | Same for `KILL_SWITCH_FIRM` | Design |
| `routeKillSwitchAccount_broadcastsToAllProcessors` | Same for `KILL_SWITCH_ACCOUNT` | Design |
| `routeCancelAll_broadcastsToAllProcessors` | `CANCEL_ALL` (commandType=4) also broadcasts — confirms existing behavior unchanged | Regression |
| `routeNewOrder_routesOnlyToOwningProcessor` | `NEW_ORDER` routes only to `instrumentId % poolSize` processor, not all | Regression |
| `killSwitchSessionWireValue6_triggersKillSwitchBranch` | Router uses numeric `commandType` check; value `6` enters broadcast branch | AC-KS-15 |

### `OrderStateKillSwitchFieldsTest`

| Test method | Assertion concept |
|-------------|-------------------|
| `orderState_storesFirmId` | `OrderState.firmId()` returns the value set at NEW_ORDER time |
| `orderState_storesAccountId` | `OrderState.accountId()` returns the value set at NEW_ORDER time |
| `orderState_firmIdDefaultsToZero_whenPooled` | Freshly claimed `OrderState` from pool has `firmId=0` |
| `orderState_accountIdDefaultsToZero_whenPooled` | Freshly claimed `OrderState` from pool has `accountId=0` |

### `DuplicateEventFilterKillSwitchAckTest`

| Test method | Assertion concept | AC |
|-------------|-------------------|-----|
| `killSwitchAck_alwaysDelivered_ignoresEventSeqNo` | `DuplicateEventFilter.shouldDeliver(event)` returns `true` for `eventType=5` regardless of `eventSeqNo` value | Design: `KillSwitchAck` always-deliver |
| `killSwitchAck_doesNotUpdateLastSeen` | After delivering `KillSwitchAck` with `eventSeqNo=N`, normal `ExecReport` with `eventSeqNo=N-1` is still delivered (last seen was not overwritten) | Design: command seqNo namespace |
| `normalExecReport_highWaterMarkStillEnforced` | `ExecReport` with `eventSeqNo <= lastSeen` is filtered; `KillSwitchAck` path does not interfere | Regression |

### `SessionHandlerKillSwitchAckTest`

| Test method | Assertion concept | AC |
|-------------|-------------------|-----|
| `drainEvents_killSwitchAck_forwardsToRfqEngine` | When SPSC queue contains `eventType=5`, `SessionHandler.drainEvents()` calls `forwardKillSwitchToRfqEngine()` | AC-KS-13 |
| `forwardKillSwitchToRfqEngine_enqueuesRfqCommand` | `RfqCommand` of type `KILL_SWITCH_RFQ` is offered to the RFQ engine's `MpscArrayQueue` | AC-KS-13 |
| `forwardKillSwitchToRfqEngine_rfqQueueFull_incrememntsOverflowCounter` | When `offer()` returns `false`, `queue.rfq.overflow` counter is incremented; no exception thrown | Design: error handling |
| `drainEvents_execReport_doesNotForwardToRfqEngine` | Normal `ExecReport` events do not invoke `forwardKillSwitchToRfqEngine()` | Regression |

### `CommandTypeEnumTest`

| Test method | Assertion concept | AC |
|-------------|-------------------|-----|
| `killSwitchSession_wireValueIs6` | `CommandType.KILL_SWITCH_SESSION.wireValue() == 6` | AC-KS-15 |
| `killSwitchFirm_wireValueIs7` | `CommandType.KILL_SWITCH_FIRM.wireValue() == 7` | AC-KS-15 |
| `killSwitchAccount_wireValueIs8` | `CommandType.KILL_SWITCH_ACCOUNT.wireValue() == 8` | AC-KS-15 |
| `cancelAll_wireValueIs4_unchanged` | `CommandType.CANCEL_ALL.wireValue() == 4` (regression: wire value not shifted) | AC-KS-15 |
| `stateTransition_wireValueIs5_unchanged` | `CommandType.STATE_TRANSITION.wireValue() == 5` | Feature 016 / CM-14 regression |
| `killSwitchSession_distinctFromCancelAll` | `KILL_SWITCH_SESSION.wireValue() != CancelAll.wireValue()` | AC-KS-15 |

### `EventTypeEnumTest`

| Test method | Assertion concept |
|-------------|-------------------|
| `killSwitchAck_wireValueIs5` | `EventType.KILL_SWITCH_ACK.wireValue() == 5` |
| `phaseChange_wireValueIs4_unchanged` | `EventType.PHASE_CHANGE.wireValue() == 4` (regression) |

### `AdminCommandTypeEnumTest`

| Test method | Assertion concept |
|-------------|-------------------|
| `blockTarget_wireValueIs12` | `AdminCommandType.BLOCK_TARGET.wireValue() == 12` |
| `unblockTarget_wireValueIs13` | `AdminCommandType.UNBLOCK_TARGET.wireValue() == 13` |
| `queryBlocked_wireValueIs14` | `AdminCommandType.QUERY_BLOCKED.wireValue() == 14` |

### `RfqRegistryKillSwitchTest`

| Test method | Assertion concept | AC |
|-------------|-------------------|-----|
| `processKillSwitch_session_cancelsRfqSessionWhenRequesterMatches` | RFQ session where requester's `sessionId` matches is cancelled | AC-KS-13 |
| `processKillSwitch_session_cancelsRfqSession_allDealersNotified` | On requester cancel: all invited dealers receive `QuoteStatusReport(QuoteStatus=17)` | AC-KS-13 |
| `processKillSwitch_session_requesterReceivesQuoteStatusReport17` | Requester also receives `QuoteStatusReport(QuoteStatus=17 Cancelled)` | AC-KS-13 |
| `processKillSwitch_firm_cancelsRfqSessionWhenRequesterFirmMatches` | RFQ session cancelled when requester's `firmId` matches kill switch target | AC-KS-13 |
| `processKillSwitch_account_cancelsRfqSessionWhenRequesterAccountMatches` | RFQ session cancelled when requester's `accountId` matches | AC-KS-13 |
| `processKillSwitch_dealer_withdrawsQuote_doesNotCancelSession` | When dealer `sessionId` matches (as dealer role), quote is withdrawn but RFQ session continues | AC-KS-14 |
| `processKillSwitch_dealer_withdrawnDealerReceivesQuoteStatus11` | Affected dealer receives `QuoteStatusReport(QuoteStatus=11 PassedDealerWithdrawn)` | AC-KS-14 |
| `processKillSwitch_dealer_remainingDealersUnaffected` | Other dealers' quotes remain active after one dealer is withdrawn | AC-KS-14 |
| `processKillSwitch_noMatchingRfqSessions_noException` | When no active RFQ sessions match the kill switch target, no exception thrown | Edge case |
| `processKillSwitch_duplicateKillSwitchRfqCommand_idempotent` | Second `KILL_SWITCH_RFQ` command for already-cancelled session is a no-op | Design: idempotency (Topology B/C duplicate acks) |

### `AdminCommandRouterKillSwitchTest`

| Test method | Assertion concept | AC |
|-------------|-------------------|-----|
| `routeKillSwitch_step1SentToSessionFirst` | `KILL_SWITCH_SESSION` trigger: `sessionTransport.send(BLOCK_TARGET)` is called before `sequencerTransport.send(KILL_SWITCH_SESSION)` | AC-KS-16 |
| `routeKillSwitch_step2NotSentIfStep1Fails` | If `sessionTransport.send` returns non-OK response, `sequencerTransport.send` is never called | AC-KS-16 |
| `routeKillSwitch_step2SentAfterStep1Confirms` | `sequencerTransport.send` is called only after `blockResp.status() == OK` | AC-KS-16 |
| `routeKillSwitchFirm_blockCommandHasCorrectScope` | `BLOCK_TARGET` derived from `KILL_SWITCH_FIRM` carries `scope=1` (FIRM) and the same `firmId` | Design: `buildBlockCommand` |
| `routeKillSwitchAccount_blockCommandHasCorrectScope` | `scope=2` (ACCOUNT) and same `accountId` | Design |
| `routeUnblockTarget_sentToSessionTransportNotSequencer` | `UNBLOCK_TARGET` routes to `sessionTransport` only; `sequencerTransport` not called | Design: unblock does not go through sequencer |
| `routeQueryBlocked_sentToSessionTransport` | `QUERY_BLOCKED` routes to `sessionTransport` | Design |

### `AdminRestControllerKillSwitchTest`

Uses `MockMvc` / Spring MVC test slice:

| Test method | Assertion concept | AC |
|-------------|-------------------|-----|
| `postUnblockSession_returns200` | `POST /admin/kill-switch/session/{compId}/unblock` returns HTTP 200 | AC-KS-10 |
| `postUnblockFirm_returns200` | `POST /admin/kill-switch/firm/{firmId}/unblock` returns HTTP 200 | AC-KS-10 |
| `postUnblockAccount_returns200` | `POST /admin/kill-switch/account/{accountId}/unblock` returns HTTP 200 | AC-KS-10 |
| `getBlocked_returns200WithPayload` | `GET /admin/kill-switch/blocked` returns HTTP 200 with JSON body | Requirements |
| `postUnblockSession_notFound_returns404` | When router returns `NOT_FOUND`, HTTP 404 is returned | AC-KS-23 |

---

## Integration Tests

All integration tests run under Topology A (single-process, `InProcessTransport`, no persistence), using `@SpringBootTest` with the `topology-a` profile. FIX connectivity is simulated using `QuickFIX/J` test initiators. The `AdminCommandRouter` is called directly (not via HTTP) to issue kill switch and unblock commands without requiring a live admin HTTP server.

### `KillSwitchSessionIntegrationTest`

Tests AC-KS-01, AC-KS-02, AC-KS-08, AC-KS-15, AC-KS-16, AC-KS-19, AC-KS-20, AC-KS-21, AC-KS-22:

| Test method | AC(s) |
|-------------|-------|
| `sessionKillSwitch_allRestingOrdersCancelled` | AC-KS-01 |
| `sessionKillSwitch_newOrdersRejectedAfterBlock` | AC-KS-02 |
| `sessionKillSwitch_orderCancelRequestAcceptedWhileBlocked` | AC-KS-03 |
| `sessionKillSwitch_tradingSessionStatusSentBeforeCancelReports` | AC-KS-08 — assert `TradingSessionStatus` message timestamp precedes first `ExecutionReport(Cancelled)` in receive order |
| `sessionKillSwitch_usesCommandType6NotCommandType4` | AC-KS-15 — inspect `MatchingCommand.commandType` captured by test stub before dispatch to sequencer |
| `sessionKillSwitch_blockAppliedBeforeMatchingLayerProcesses` | AC-KS-16 — simulate delay in matching layer processing; assert that orders submitted after block-confirmed but before matching-processes-cancel are rejected |
| `sessionKillSwitch_duringAuction_cancellationSequencedAfterUncrossing` | AC-KS-19 — place orders into auction state, trigger kill switch, verify uncrossing fills are not reversed |
| `sessionKillSwitch_concurrentFillInQueue_fillDeliveredNormally` | AC-KS-20 — fill event produced before kill switch processed arrives at client |
| `sessionReconnect_afterKillSwitch_remainsBlocked` | AC-KS-21 — session reconnects via FIX Logon; first order is rejected with kill switch message |
| `marketClose_doesNotUnblockKillSwitchedSession` | AC-KS-22 — `TradingScheduler.marketClose()` runs; session is still blocked post-close |

### `KillSwitchFirmIntegrationTest`

Tests AC-KS-04, AC-KS-05:

| Test method | AC(s) |
|-------------|-------|
| `firmKillSwitch_allOrdersForAllSessionsInFirmCancelled` | AC-KS-04 — two sessions share `firmId`; both sessions' orders cancelled |
| `firmKillSwitch_newOrdersFromAnySessionInFirmRejected` | AC-KS-05 — both sessions reject new orders after firm block |
| `firmKillSwitch_notificationSentToAllSessions` | AC-KS-09 — both sessions receive `TradingSessionStatus(TradSesStatus=3)` with firm identifier in `Text` |
| `firmKillSwitch_sessionOutsideFirmUnaffected` | AC-KS-04 — a third session with different `firmId` continues trading |

### `KillSwitchAccountIntegrationTest`

Tests AC-KS-06, AC-KS-07:

| Test method | AC(s) |
|-------------|-------|
| `accountKillSwitch_allOrdersWithThatAccountIdCancelled` | AC-KS-06 |
| `accountKillSwitch_ordersWithDifferentAccountIdOnSameSessionAccepted` | AC-KS-07 — session submits order for `accountId=101` while `accountId=100` is blocked; order accepted |
| `accountKillSwitch_acrossMultipleSessions_allAffected` | Requirements: account spans multiple sessions |

### `KillSwitchUnblockIntegrationTest`

Tests AC-KS-10, AC-KS-11, AC-KS-12:

| Test method | AC(s) |
|-------------|-------|
| `unblockSession_ordersAcceptedAgain` | AC-KS-10 |
| `unblockSession_tradingSessionStatus17Sent` | AC-KS-11 |
| `noAutomaticUnblock_blockPersistsWithoutOperatorAction` | AC-KS-12 — wait multiple seconds; assert session still blocked without explicit unblock |
| `unblockNotBlocked_returnsOk` | Requirements edge case: unblock a target that was never blocked |

### `KillSwitchRestartIntegrationTest`

Tests AC-KS-25, AC-KS-26:

| Test method | AC(s) |
|-------------|-------|
| `onStartup_registryIsEmpty_warnIsLogged` | AC-KS-25 — start a fresh `ApplicationContext`; assert WARN message appears in captured log output |
| `onStartup_allGaugesReadZero` | AC-KS-25 — `kill-switch.blocked.sessions/firms/accounts` gauges all read `0` at startup |
| `afterRestart_blockedSessionCanReconnect_noLogonRejection` | AC-KS-26 — session was blocked before restart; after restart (registry cleared), session connects via FIX Logon without rejection; first order attempt produces step-0 rejection (not a Logon-level rejection) |
| `afterRestart_killSwitchReissuedByOperator_blockActiveAgain` | AC-KS-26 context — operator re-issues kill switch after restart; verify blocking is restored |

### `KillSwitchRfqIntegrationTest`

Tests AC-KS-13, AC-KS-14:

| Test method | AC(s) |
|-------------|-------|
| `killSwitch_cancelsInFlightRfqSession_requesterIsTarget` | AC-KS-13 — active RFQ with matching requester session is cancelled; all dealers receive `QuoteStatusReport(17)` |
| `killSwitch_withdrawsDealerQuote_rfqContinuesWithRemainingDealers` | AC-KS-14 |

---

## Performance Tests (JMH)

### `KillSwitchBenchmark`

**Location:** `market-matching/src/test/java/.../KillSwitchBenchmark.java`

**Run after `mvn package` with:** `java -jar market-matching/target/benchmarks.jar -f 1 -wi 5 -i 10 -t 1`

#### Benchmarks

| Benchmark method | What is measured | Target |
|-----------------|-----------------|--------|
| `isBlockedHotPath_noBlock` | `KillSwitchRegistry.isBlocked()` when no blocks are active — three `ConcurrentHashMap.contains()` calls | < 100 ns per call |
| `isBlockedHotPath_sessionBlocked` | `isBlocked()` when session is in the blocked set — returns on first lookup | < 100 ns per call |
| `isBlockedHotPath_firmBlocked` | `isBlocked()` when only firm is blocked — two lookups before match | < 100 ns per call |
| `cancelAllForSession_100orders` | `OrderManager.cancelAllForSession()` with 100 resting orders; measures bulk cancel throughput | > 500,000 cancels/second |
| `cancelAllForFirm_100ordersAcross5Sessions` | Firm-scope cancel across 5 sessions; 100 orders total | > 200,000 cancels/second |
| `cancelAllForAccount_50orders` | Account-scope cancel | > 200,000 cancels/second |

#### JMH Setup Notes

- `KillSwitchRegistry` tests use a `SimpleMeterRegistry` stub to avoid Prometheus overhead
- `OrderManager` benchmarks use a pre-populated fixture with pooled `OrderState` instances; no heap allocation should occur after warm-up
- Benchmarks are annotated `@BenchmarkMode(Mode.AverageTime)` with `@OutputTimeUnit(TimeUnit.NANOSECONDS)` for `isBlocked` and `@BenchmarkMode(Mode.Throughput)` for cancel benchmarks
- `@State(Scope.Thread)` is used on fixtures to avoid shared-state contention between benchmark threads
- JMH warm-up: 5 iterations, 1 second each; measurement: 10 iterations, 1 second each (`-f 1 -wi 5 -i 10`)

---

## Acceptance Criteria Coverage

| AC ID | Criterion | Test Class(es) | Category |
|-------|-----------|----------------|----------|
| AC-KS-01 | Session kill switch: all resting CLOB orders cancelled | `OrderManagerKillSwitchTest`, `KillSwitchSessionIntegrationTest` | Unit + Integration |
| AC-KS-02 | Session kill switch: new orders rejected with "Kill switch active" | `KillSwitchPreTradeCheckTest`, `KillSwitchSessionIntegrationTest` | Unit + Integration |
| AC-KS-03 | OrderCancelRequest accepted while blocked | `KillSwitchPreTradeCheckTest`, `KillSwitchSessionIntegrationTest` | Unit + Integration |
| AC-KS-04 | Firm kill switch: all orders for all sessions in firm cancelled | `OrderManagerKillSwitchTest`, `KillSwitchFirmIntegrationTest` | Unit + Integration |
| AC-KS-05 | Firm kill switch: new orders from any session in firm rejected | `KillSwitchPreTradeCheckTest`, `KillSwitchFirmIntegrationTest` | Unit + Integration |
| AC-KS-06 | Account kill switch: all orders with that accountId cancelled | `OrderManagerKillSwitchTest`, `KillSwitchAccountIntegrationTest` | Unit + Integration |
| AC-KS-07 | Account kill switch: orders with different accountId on same session accepted | `KillSwitchPreTradeCheckTest`, `KillSwitchAccountIntegrationTest` | Unit + Integration |
| AC-KS-08 | TradingSessionStatus notification sent before cancel reports | `AdminCommandHandlerKillSwitchTest`, `KillSwitchSessionIntegrationTest` | Unit + Integration |
| AC-KS-09 | Notification Text includes scope and identifier | `KillSwitchNotifierTest` | Unit |
| AC-KS-10 | Unblock via admin API: orders accepted again | `KillSwitchUnblockIntegrationTest` | Integration |
| AC-KS-11 | Unblock notification (TradSesStatus=17) sent | `KillSwitchNotifierTest`, `KillSwitchUnblockIntegrationTest` | Unit + Integration |
| AC-KS-12 | No automatic unblock | `KillSwitchRegistryTest`, `KillSwitchUnblockIntegrationTest` | Unit + Integration |
| AC-KS-13 | Kill switch cancels in-flight RFQ sessions for affected requester | `RfqRegistryKillSwitchTest`, `KillSwitchRfqIntegrationTest` | Unit + Integration |
| AC-KS-14 | Kill switch withdraws quotes from affected dealer in active RFQs | `RfqRegistryKillSwitchTest`, `KillSwitchRfqIntegrationTest` | Unit + Integration |
| AC-KS-15 | Kill switch uses distinct command type from CancelAll (Feature 008) | `CommandTypeEnumTest`, `InstrumentProcessorKillSwitchTest`, `KillSwitchSessionIntegrationTest` | Unit + Integration |
| AC-KS-16 | Block applied before sequencer processes kill switch | `AdminCommandRouterKillSwitchTest`, `KillSwitchSessionIntegrationTest` | Unit + Integration |
| AC-KS-17 | Kill switch for already-blocked target is idempotent | `KillSwitchRegistryTest`, `AdminCommandHandlerKillSwitchTest` | Unit |
| AC-KS-18 | Firm block and session block are independent | `KillSwitchRegistryTest` | Unit |
| AC-KS-19 | Kill switch during auction: cancellation sequenced after uncrossing | `KillSwitchSessionIntegrationTest` | Integration |
| AC-KS-20 | Concurrent fill in SPSC queue delivered normally | `KillSwitchSessionIntegrationTest` | Integration |
| AC-KS-21 | Session reconnect after kill switch: session remains blocked | `KillSwitchSessionIntegrationTest` | Integration |
| AC-KS-22 | Market close does not unblock a kill-switched target | `KillSwitchSessionIntegrationTest` | Integration |
| AC-KS-23 | Kill switch for unknown target returns NOT_FOUND | `AdminCommandHandlerKillSwitchTest`, `AdminRestControllerKillSwitchTest` | Unit |
| AC-KS-24 | Kill switch blocking checked before all other pre-trade checks | `KillSwitchPreTradeCheckTest` | Unit |
| AC-KS-25 | On session layer restart, registry empty; WARN emitted; gauges read zero | `KillSwitchRegistryTest`, `KillSwitchRestartIntegrationTest` | Unit + Integration |
| AC-KS-26 | Participant blocked before unplanned restart can reconnect via FIX Logon | `KillSwitchRestartIntegrationTest` | Integration |

---

## Test Configuration

### Topology A YAML for Integration Tests

```yaml
market:
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
  persistence:
    enabled: false
  metrics:
    enabled: true   # required for gauge tests
  order-entry:
    port: 0         # ephemeral port; assigned by OS
  market-data:
    port: 0
    depth: 1
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
  sessions:
    - sender-comp-id: MARKET
      target-comp-id: CLIENT1
      cancel-on-disconnect: true
      allowed-instruments: "*"
    - sender-comp-id: MARKET
      target-comp-id: CLIENT2
      cancel-on-disconnect: true
      allowed-instruments: "*"
```

For firm/account tests, additional sessions `CLIENT3` / `CLIENT4` share the same `firmId` — configured by injecting the `FirmRegistry` directly in tests since firm membership is not yet a YAML-configurable property.

### Test Tags

Use JUnit 5 `@Tag` to categorize tests for selective CI execution:

```
@Tag("unit")         — KillSwitchRegistryTest, KillSwitchPreTradeCheckTest, etc.
@Tag("integration")  — KillSwitchSessionIntegrationTest, etc.
@Tag("benchmark")    — KillSwitchBenchmark (excluded from normal test runs)
```

### Mocking Strategy

| Dependency | Approach | Rationale |
|-----------|----------|-----------|
| `MeterRegistry` | `Mockito.mock(MeterRegistry.class)` or `SimpleMeterRegistry` | Use `SimpleMeterRegistry` when gauge values are asserted; use mock when gauges are irrelevant |
| `quickfix.Session` | `Mockito.mock(Session.class)` | Avoid starting a live FIX socket in unit tests |
| `AdminTransport` | `Mockito.mock(AdminTransport.class)` | Capture sent `AdminCommand` instances without live admin socket |
| `OrderBook`, `StopList` | Mockito stubs in `OrderManagerFixture` | Isolate `OrderManager` index logic from book traversal |
| `Consumer<MatchingEvent>` | `Mockito.mock(Consumer.class)` | Capture and inspect emitted events in `OrderManager` cancel tests |
| `RfqCommandQueue` | `MpscArrayQueue` with finite capacity | Test real enqueue behavior including overflow case |
| `ParticipantRegistry`, `AccountRegistry`, `FirmRegistry` | Stub returning test-specific IDs | Deterministic identity resolution |

### Integration Test Lifecycle

Integration tests extend a shared `AbstractKillSwitchIntegrationTest` base that:
1. Starts a `SpringBootTest` `ApplicationContext` with Topology A config
2. Connects one or more QuickFIX/J test initiators
3. Waits for `RecoveryHealthIndicator.isUp()` before each test via `Awaitility`
4. Holds a direct reference to `AdminCommandRouter` for issuing kill switch commands programmatically
5. Captures received FIX messages per session into `BlockingQueue<quickfix.Message>` per session for ordered assertion
6. Tears down all test initiators and `ApplicationContext` after each test class (`@AfterAll`)

---

## Gaps and Risks

| Gap / Risk | Severity | Notes |
|-----------|---------|-------|
| **Two-step protocol timing race in integration tests** | Medium | `KillSwitchSessionIntegrationTest.sessionKillSwitch_blockAppliedBeforeMatchingLayerProcesses` requires a controlled delay in matching-layer processing to reliably demonstrate the race window is closed. A Mockito `Spy` on `InstrumentProcessor` with a `CountDownLatch` is the recommended approach; this makes the test deterministic but increases test complexity. |
| **FIX message order in integration tests** | Medium | `AC-KS-08` (notification before cancel reports) is asserted by comparing receive timestamps or queue positions. Since both messages are delivered to the same FIX session, their relative order is deterministic within QFJ, but tests must not rely on wall-clock timestamps. Use `BlockingQueue.poll()` with `timeout` and compare `receiveIndex` to establish ordering. |
| **`KillSwitchAck` broadcast to all SPSC queues** | Low | In Topology A with many sessions, broadcasting `KillSwitchAck` to all SPSC queues on every kill switch may saturate queues. Integration tests should verify no `matchingOutboundDrops` counter increments during kill switch processing. |
| **RFQ integration tests depend on Feature 011** | Medium | `KillSwitchRfqIntegrationTest` requires a fully functional RFQ engine (Feature 011). If Feature 011 is not yet implemented when Feature 020 tests are run, these tests must be tagged `@Disabled("Requires Feature 011")` with a tracking comment. |
| **`DuplicateEventFilter` namespace collision** | Low | `KillSwitchAck.eventSeqNo` is a command sequence number (different namespace from event log). If command sequence numbers overlap with event log sequence numbers numerically, the always-deliver logic must be validated. `DuplicateEventFilterKillSwitchAckTest.killSwitchAck_doesNotUpdateLastSeen` specifically exercises this scenario. |
| **`OrderState` pool size impact** | Low | Adding `firmId` and `accountId` fields to `OrderState` increases its byte footprint from ~120 to ~128–136 bytes. JMH benchmarks should verify that pool sizing constraints from `java-conventions.md` are still satisfied. No test change needed, but capacity planning documentation (`java-conventions.md` Allocation Contract) should be updated. |
| **Topology B/C duplicate `KillSwitchAck`** | Low | In Topology B/C, both primary and standby emit `KillSwitchAck`. The `forwardKillSwitchToRfqEngine` idempotency test (`RfqRegistryKillSwitchTest.processKillSwitch_duplicateKillSwitchRfqCommand_idempotent`) covers this, but no multi-process integration test validates the full B/C path. This is acceptable for v1 testing scope (all integration tests run Topology A). |
| **Admin HTTP endpoints not tested at HTTP level** | Low | `AdminRestControllerKillSwitchTest` uses `MockMvc` which exercises the controller layer without a live HTTP server. Full HTTP testing (e.g. with `@SpringBootTest(webEnvironment=RANDOM_PORT)`) is deferred as it requires the full `market-admin` module to be wired up. |
| **Account-level blocking `accountId=0` edge case** | Low | `OrderManagerKillSwitchTest.accountIndex_notPopulatedWhenAccountIdIsZero` validates that `accountId=0` orders are not indexed. If `cancelAllForAccount(0)` were called, it would silently cancel no orders. A defensive guard or error should be verified — the test confirms the guard exists. |
