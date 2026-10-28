# Test Design: Feature 005 — FIX Session

> Source: docs/system-design/features/005-fix-session/requirements.md, docs/system-design/features/005-fix-session/design.md, docs/tech-design/features/005-fix-session.md, docs/tech-design/reference/build-and-test.md, docs/tech-design/reference/java-conventions.md, docs/tech-design/reference/framework-patterns.md, docs/system-design/system/constitution.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Class | Package | Category | What It Validates |
|-------|---------|----------|-------------------|
| `MarketAcceptorLogonTest` | `com.soliscode.market.session` | Unit | Logon gating (recovery, PendingCancelAll), heartbeat negotiation, double-logon policies |
| `MarketAcceptorSessionIdTest` | `com.soliscode.market.session` | Unit | sessionId allocation: skip 0, skip active IDs, skip PendingCancelAll IDs, wrap-around |
| `FIXTranslatorNewOrderTest` | `com.soliscode.market.session` | Unit | NewOrderSingle translation, field mapping, HandlInst validation, Stop-IOC/FOK rejection, ClOrdID dedup |
| `FIXTranslatorCancelTest` | `com.soliscode.market.session` | Unit | OrderCancelRequest translation, lookup failures, terminal-order rejection, pendingReplace guard |
| `FIXTranslatorCancelReplaceTest` | `com.soliscode.market.session` | Unit | OrderCancelReplaceRequest translation, pendingReplace flag lifecycle |
| `FIXTranslatorOrdTypeMappingTest` | `com.soliscode.market.session` | Unit | FIX OrdType + TimeInForce → SBE orderType matrix exhaustive coverage |
| `SessionHandlerCrossPortTest` | `com.soliscode.market.session` | Unit | MarketDataRequest on order-entry session produces BusinessMessageReject |
| `SessionHandlerOrderIdTest` | `com.soliscode.market.session` | Unit | orderId assignment: bit layout, counter increment, sessionId encoding, 48-bit exhaustion guard |
| `SessionHandlerDrainEventsTest` | `com.soliscode.market.session` | Unit | drainEvents dispatches ExecReport events and PriceReference events to correct handlers |
| `ExecutionReportBuilderTest` | `com.soliscode.market.session` | Unit | execType → FIX ExecType/OrdStatus mapping, fill field population, AvgPx computation, OrderContext update, LastTradePriceCache update, pendingReplace clearing |
| `OrderContextStoreTest` | `com.soliscode.market.session` | Unit | put/get/remove/lookupByClOrdId, resetClOrdIdIndex, single-writer integrity, no cross-session access |
| `InstrumentRegistryTest` | `com.soliscode.market.session` | Unit | symbol → instrumentId lookup, unknown symbol returns -1, lookupById, immutability after startup |
| `AccountRegistryTest` | `com.soliscode.market.session` | Unit | Account string → accountId mapping, 0 reserved, lazy population |
| `ParticipantRegistryTest` | `com.soliscode.market.session` | Unit | allowlist enforcement: empty allowlist = all instruments, restricted allowlist, multi-session independence |
| `PendingCancelAllRegistryTest` | `com.soliscode.market.session` | Unit | register/clearForSession/contains by sessionId, contains by SenderCompID/TargetCompID, concurrent access |
| `ExecIdGeneratorTest` | `com.soliscode.market.session` | Unit | monotonically increasing ExecID, no duplicate IDs |
| `SessionDispatcherTest` | `com.soliscode.market.session` | Unit | routes by instrumentId to correct shard transport, queue-full produces immediate rejection ExecutionReport without blocking |
| `SymbolAllowlistTest` | `com.soliscode.market.session` | Unit | allowed instrument passes, unlisted instrument rejected with ExecType=Rejected |
| `HeartbeatPolicyTest` | `com.soliscode.market.session` | Unit | SERVER_WINS overrides client tag 108, CLIENT_WINS echoes client tag 108, min-heartbeat-interval enforcement |
| `DoubleLogonPolicyTest` | `com.soliscode.market.session` | Unit | FORCE_LOGOUT_OLD logs out old session, REJECT_NEW throws RejectLogon |
| `SeqNumResetPolicyTest` | `com.soliscode.market.session` | Unit | HONOR_RESET_FLAG + tag 141=Y resets ClOrdID index, CONTINUE preserves it |
| `SessionHandlerUnsupportedMsgTypeTest` | `com.soliscode.market.session` | Unit | Verifies AC-FS-27 / AC-FS-28: unknown application MsgType throws `quickfix.UnsupportedMessageType` (so QFJ emits `BusinessMessageReject 35=j`); D/F/G dispatch normally; missing MsgType is logged and dropped without throwing |
| `FIXSessionIntegrationTest` | `com.soliscode.market.session` | Integration | Full Logon → NewOrderSingle → ExecutionReport round-trip in Topology A |
| `SessionReconnectTest` | `com.soliscode.market.session` | Integration | CONTINUE seq-num policy reconnect scenarios, ResendRequest trigger |
| `CancelOnDisconnectSessionTest` | `com.soliscode.market.session` | Integration | CoD Cancelled reports stored in FileStore, replayed on ResendRequest after reconnect |
| `DoubleLogonIntegrationTest` | `com.soliscode.market.session` | Integration | FORCE_LOGOUT_OLD and REJECT_NEW end-to-end with real QFJ sessions |
| `MessageStoreTypeTest` | `com.soliscode.market.session` | Integration | FILE store persists across restart, MEMORY store starts fresh |
| `FIXTranslatorBenchmark` | `com.soliscode.market.session` | Performance | Translation throughput for NewOrderSingle on the hot path |

---

## Fixtures and Builders

### `FIXMessageBuilder`

Fluent builder for QuickFIX/J `Message` objects used across all unit tests. Avoids scattered raw QFJ message construction.

```java
// Usage in tests
Message nos = FIXMessageBuilder.newOrderSingle()
    .clOrdId("ORD-001")
    .symbol("AAPL")
    .side(Side.BUY)
    .orderQty(100)
    .price(1_500_000_000L)   // 1.50 (price × 10⁹)
    .ordType(OrdType.LIMIT)
    .timeInForce(TimeInForce.DAY)
    .handlInst('1')
    .account("ACC1")
    .build();
```

Key builder methods: `clOrdId`, `symbol`, `side`, `orderQty`, `price`, `stopPx`, `ordType`, `timeInForce`, `handlInst`, `account`, `possDupFlag`, `resetSeqNumFlag`, `heartBtInt`.

### `LogonMessageBuilder`

Specialised builder for `Logon (35=A)` messages.

```java
Message logon = LogonMessageBuilder.logon()
    .heartBtInt(30)
    .resetSeqNumFlag(false)
    .build();
```

### `SessionFixtures`

Pre-built shared fixtures for `SessionSettings`, `MarketProperties.Sessions`, and `SessionConfig` objects.

```java
// Example fixture
SessionFixtures.serverWinsSettings()   // Sessions with SERVER_WINS, min=5
SessionFixtures.clientWinsSettings()   // Sessions with CLIENT_WINS
SessionFixtures.continuePolicy()       // CONTINUE seq-num policy
SessionFixtures.resetOnLogonPolicy()   // RESET_ON_LOGON policy
SessionFixtures.honorResetFlagPolicy() // HONOR_RESET_FLAG policy
SessionFixtures.defaultSessionConfig(serverComp, clientComp) // standard session with cancel-on-disconnect=true
```

### `InstrumentFixtures`

Pre-built `InstrumentRegistry` instances for test scenarios.

```java
InstrumentFixtures.singleInstrument("AAPL", 1)      // instrumentId=1
InstrumentFixtures.twoInstruments("AAPL", "MSFT")   // instrumentIds=1,2
InstrumentFixtures.empty()                           // no instruments configured
```

### `OrderContextFixtures`

Factory methods for `OrderContext` and `OrderContextStore` test objects.

```java
OrderContextFixtures.activeOrder(orderId, clOrdId, instrumentId)
OrderContextFixtures.terminalOrder(orderId, clOrdId)   // Filled status
OrderContextFixtures.pendingReplaceOrder(orderId, clOrdId)
```

### `MatchingEventFixtures`

Factory methods for `MatchingEvent` (via `MutableMatchingEvent` from market-matching, or a test-only stub implementing the `MatchingEvent` interface from market-api).

```java
MatchingEventFixtures.newAck(orderId)
MatchingEventFixtures.partialFill(orderId, fillPx, fillQty, leavesQty)
MatchingEventFixtures.fill(orderId, fillPx, fillQty)
MatchingEventFixtures.cancelled(orderId)
MatchingEventFixtures.rejected(orderId)
MatchingEventFixtures.replace(orderId)
MatchingEventFixtures.expired(orderId)
```

### `MockSessionDispatcher`

Mockito-backed or hand-written test double for `SessionDispatcher`. Captures dispatched `MatchingCommand` objects for assertion. Optionally configured to return `false` from `send()` to simulate queue-full.

```java
MockSessionDispatcher dispatcher = new MockSessionDispatcher();
dispatcher.configure(fullQueue = true);   // simulate queue full
MatchingCommand dispatched = dispatcher.lastDispatched();
```

### `MockTransport`

Test double for `Transport<MatchingCommand, MatchingEvent>`. Records sent commands; feeds events on demand.

---

## Unit Tests

### `MarketAcceptorLogonTest`

| Method | What It Validates |
|--------|------------------|
| `should_rejectLogon_when_recoveryIncomplete` | Gate 1: `RecoveryHealthIndicator.isUp()` returns false → `RejectLogon` thrown (AC-FS-01) |
| `should_rejectLogon_when_pendingCancelAllExists` | Gate 2: `PendingCancelAllRegistry.contains(senderCompId, targetCompId)` returns true → `RejectLogon` thrown (AC-FS-02) |
| `should_acceptLogon_when_recoveryCompleteAndNoPendingCancelAll` | Both gates pass → no exception; sessionId allocated |
| `should_overrideClientHeartBtInt_when_serverWinsPolicy` | SERVER_WINS: outgoing Logon tag 108 = server-configured value, ignoring client's value (AC-FS-03) |
| `should_echoClientHeartBtInt_when_clientWinsPolicy` | CLIENT_WINS: outgoing Logon tag 108 = client's proposed value (AC-FS-04) |
| `should_rejectLogon_when_clientHeartBtIntBelowMinimum_serverWinsPolicy` | SERVER_WINS + client tag 108 < `min-heartbeat-interval` → `RejectLogon` (AC-FS-05) |
| `should_useServerDefault_when_clientOmitsHeartBtInt_clientWinsPolicy` | CLIENT_WINS + client omits tag 108 → server default used |
| `should_forceLogoutOldSession_when_doubleLogon_forceLogoutOldPolicy` | FORCE_LOGOUT_OLD: `Session.logout()` called on existing session; new session proceeds (AC-FS-10) |
| `should_rejectNewSession_when_doubleLogon_rejectNewPolicy` | REJECT_NEW: `RejectLogon` for new connection; existing session undisturbed (AC-FS-11) |
| `should_resetClOrdIdIndex_when_honorResetFlagPolicy_andResetSeqNumFlagY` | HONOR_RESET_FLAG + tag 141=Y → `OrderContextStore.resetClOrdIdIndex(sessionId)` called (AC-FS-09) |
| `should_notResetClOrdIdIndex_when_honorResetFlagPolicy_andResetSeqNumFlagN` | HONOR_RESET_FLAG + tag 141=N → ClOrdID index unchanged |
| `should_notResetClOrdIdIndex_when_continuePolicy` | CONTINUE policy: tag 141 ignored; ClOrdID index unchanged |

---

### `MarketAcceptorSessionIdTest`

| Method | What It Validates |
|--------|------------------|
| `should_skipZero_when_allocatingSessionId` | Counter wraps through 0 without emitting sessionId=0 |
| `should_skipActiveSessionId_when_allocatingSessionId` | Active session IDs are never reallocated |
| `should_skipPendingCancelAllSessionId_when_allocatingSessionId` | PendingCancelAll sessionIds are never reallocated |
| `should_wrapAround_when_counterExceedsUint16` | Counter wraps from 65535 → 1 without overflow or stall |
| `should_produceUniqueSessionIds_under_concurrent_logon` | Concurrent Logon calls from multiple acceptor threads produce distinct sessionIds (AtomicInteger contract) |

---

### `FIXTranslatorNewOrderTest`

| Method | What It Validates |
|--------|------------------|
| `should_translateValidNewOrderSingle_toMatchingCommand` | Happy path: all fields mapped correctly to SBE command fields |
| `should_rejectOrder_when_handlInstMissing` | Missing tag 21 → ExecType=Rejected, OrdRejReason=11, Text="Invalid HandlInst" (Rule F-01) |
| `should_rejectOrder_when_handlInstNotOne` | tag 21 != 1 → same rejection |
| `should_rejectOrder_when_symbolUnknown` | Unknown symbol → ExecType=Rejected, Text="Unknown symbol" (AC-FS-12, Rule F-05) |
| `should_rejectOrder_when_duplicateClOrdId_withoutPossDupFlag` | Duplicate ClOrdID without tag 43=Y → ExecType=Rejected, OrdRejReason=0, Text="Duplicate ClOrdID" (Rule D-1) |
| `should_bypassDuplicateCheck_when_possDupFlagY` | Duplicate ClOrdID with tag 43=Y → no rejection; proceeds (Rule D-1 bypass) |
| `should_rejectStopIoc_combination` | Stop + IOC TIF → ExecType=Rejected, OrdRejReason=11 (Rule F-12) |
| `should_rejectStopFok_combination` | Stop + FOK TIF → ExecType=Rejected, OrdRejReason=11 (Rule F-12) |
| `should_rejectStopLimitIoc_combination` | StopLimit + IOC TIF → ExecType=Rejected (Rule F-12) |
| `should_rejectStopLimitFok_combination` | StopLimit + FOK TIF → ExecType=Rejected (Rule F-12) |
| `should_assignOrderId_withCorrectBitLayout` | orderId upper 16 bits = sessionId, lower 48 bits = counter (AC-FS-16) |
| `should_insertOrderContext_into_store_on_successful_translation` | OrderContext inserted into OrderContextStore after successful validation |
| `should_notInsertOrderContext_when_translationFails` | OrderContextStore unchanged on rejection |
| `should_mapBuySide_correctly` | FIX Side 1 → SBE side 0 |
| `should_mapSellSide_correctly` | FIX Side 2 → SBE side 1 |

---

### `FIXTranslatorOrdTypeMappingTest`

Each row of the FIX OrdType × TimeInForce → SBE orderType matrix is a separate test method:

| Method | What It Validates |
|--------|------------------|
| `should_mapMarketOrder_toSbeMarket` | FIX OrdType=1 → SBE orderType=1 (Market), any TIF |
| `should_mapLimitWithIoc_toSbeIoc` | FIX OrdType=2, TIF=3 → SBE orderType=2 (IOC) |
| `should_mapLimitWithFok_toSbeFok` | FIX OrdType=2, TIF=4 → SBE orderType=3 (FOK) |
| `should_mapLimitWithDay_toSbeLimit` | FIX OrdType=2, TIF=0 → SBE orderType=0 (Limit) |
| `should_mapLimitWithGtc_toSbeLimit` | FIX OrdType=2, TIF=1 → SBE orderType=0 (Limit) |
| `should_mapLimitWithGtd_toSbeLimit` | FIX OrdType=2, TIF=6 → SBE orderType=0 (Limit) |
| `should_mapStop_toSbeStop` | FIX OrdType=3 → SBE orderType=4 (Stop) |
| `should_mapStopLimit_toSbeStopLimit` | FIX OrdType=4 → SBE orderType=5 (StopLimit) |

---

### `FIXTranslatorCancelTest`

| Method | What It Validates |
|--------|------------------|
| `should_translateValidCancelRequest_toMatchingCommand` | Happy path: looks up orderId via clOrdId, builds commandType=2 |
| `should_sendOrderCancelReject_when_origClOrdIdUnknown` | Unknown OrigClOrdID → OrderCancelReject, CxlRejReason=1 (UnknownOrder) |
| `should_sendOrderCancelReject_when_orderIsTerminal` | Terminal order state → OrderCancelReject, CxlRejReason=1 |
| `should_sendOrderCancelReject_when_pendingReplaceTrue` | pendingReplace=true → OrderCancelReject, CxlRejReason=3 (PendingStatus) |

---

### `FIXTranslatorCancelReplaceTest`

| Method | What It Validates |
|--------|------------------|
| `should_translateValidCancelReplace_toMatchingCommand` | Happy path: commandType=3, new price/qty fields populated |
| `should_setPendingReplace_before_dispatching` | OrderContext.pendingReplace=true set before command dispatched |
| `should_sendOrderCancelReject_when_origClOrdIdUnknown` | Unknown OrigClOrdID → OrderCancelReject, CxlRejReason=1 |
| `should_sendOrderCancelReject_when_alreadyPendingReplace` | pendingReplace already true → OrderCancelReject, CxlRejReason=3 |
| `should_sendOrderCancelReject_when_orderIsTerminal` | Terminal order → OrderCancelReject, CxlRejReason=1 |

---

### `SessionHandlerCrossPortTest`

| Method | What It Validates |
|--------|------------------|
| `should_sendBusinessMessageReject_when_marketDataRequestOnOrderEntrySession` | MsgType=V on port A session → BusinessMessageReject, BusinessRejectReason=3 (AC-FS-14) |
| `should_populateRefMsgType_in_businessMessageReject` | RefMsgType field = original MsgType ("V") |
| `should_populateBusinessRejectRefId_when_clOrdIdPresent` | BusinessRejectRefID = ClOrdID if present |
| `should_includeCorrectText_in_businessMessageReject` | Text = "Message type not supported on this session" |

---

### `SessionHandlerOrderIdTest`

| Method | What It Validates |
|--------|------------------|
| `should_encodeSessionIdInUpperBits_of_orderId` | orderId bits 63..48 equal sessionId (AC-FS-16) |
| `should_encodeCounterInLowerBits_of_orderId` | orderId bits 47..0 equal per-session monotonic counter value |
| `should_incrementCounter_for_each_new_order` | Counter advances by 1 per order; no collisions within session |
| `should_handleNegativeOrderId_when_highSessionId` | sessionId ≥ 32768 produces negative orderId; LongObjectHashMap handles correctly (AC-FS-16) |
| `should_logFatalAndStopAccepting_when_48bitCounterExhausted` | Counter at 2^48-1: next call logs FATAL and rejects order; no overflow/wrap |
| `should_produceDistinctOrderIds_across_sessions_for_same_counter_value` | Two sessions with same counter value produce distinct orderIds (different sessionId upper bits) |

---

### `SessionHandlerDrainEventsTest`

| Method | What It Validates |
|--------|------------------|
| `should_routeExecReportEvent_to_executionReportBuilder` | eventType=1 (ExecReport) → ExecutionReportBuilder.build() called |
| `should_routePriceReferenceEvent_to_bestPriceCache` | eventType=3 (PriceReference) → BestPriceCache.update() called |
| `should_drainMultipleEvents_in_batch` | Multiple events in SPSC drained in single drainEvents call |
| `should_sendExecutionReport_via_sessionSendToTarget` | After building, calls Session.sendToTarget() |

---

### `ExecutionReportBuilderTest`

| Method | What It Validates |
|--------|------------------|
| `should_mapSbeNew_to_fixExecTypeNew_and_ordStatusNew` | execType=0 → FIX ExecType='0', OrdStatus='0' (AC-FS-12 indirectly via Rule E-01) |
| `should_mapSbePartialFill_to_fixExecTypeTrade` | execType=1 → FIX ExecType='F', OrdStatus='1' (PartiallyFilled) |
| `should_mapSbeFill_to_fixExecTypeTrade_ordStatusFilled` | execType=2 → FIX ExecType='F', OrdStatus='2' (Filled) |
| `should_mapSbeCancelled_to_fixExecTypeCancelled` | execType=3 → FIX ExecType='4', OrdStatus='4' |
| `should_mapSbeRejected_to_fixExecTypeRejected` | execType=4 → FIX ExecType='8', OrdStatus='8' |
| `should_mapSbeReplace_to_fixExecTypeReplace` | execType=5 → FIX ExecType='5'; OrdStatus NOT 5 (deviation: no OrdStatus=Replaced) |
| `should_mapSbeExpired_to_fixExecTypeExpired` | execType=6 → FIX ExecType='C' |
| `should_populateFillFields_on_partialFill` | LastPx, LastQty, CumQty, LeavesQty set correctly (Rule E-02) |
| `should_populateFillFields_on_fill` | Same fill fields; LeavesQty=0 |
| `should_computeAvgPx_correctly_for_singleFill` | AvgPx = fillPx (single fill) |
| `should_computeAvgPx_correctly_for_multipleFills` | AvgPx = cumNotional / cumQty (weighted average across fills, accumulated in OrderContext) |
| `should_enrichFromOrderContext_clOrdId_symbol_side_account` | ClOrdID, Symbol, Side, Account copied from OrderContext |
| `should_assignOrderId_from_orderId` | tag 37 = Long.toString(orderId) |
| `should_assignExecId_from_execIdGenerator` | tag 17 = ExecIdGenerator.next() |
| `should_updateOrderContext_cumQty_and_cumNotional_on_fill` | OrderContext.cumQty += fillQty; cumNotional += fillPx * fillQty after each fill |
| `should_updateOrderContext_leavesQty_from_event` | OrderContext.leavesQty = event.leavesQuantity() |
| `should_feedLastTradePriceCache_on_fill` | LastTradePriceCache.updateClob(instrumentId, fillPx) called on fill events |
| `should_feedLastTradePriceCache_on_partialFill` | Same for partial fills |
| `should_notFeedLastTradePriceCache_on_non_fill_events` | New, Cancelled, Rejected → no LastTradePriceCache update |
| `should_clearPendingReplace_on_replaceEvent` | OrderContext.pendingReplace=false on execType=Replace |
| `should_clearPendingReplace_on_cancelledEvent` | OrderContext.pendingReplace=false on execType=Cancelled |
| `should_clearPendingReplace_on_filledEvent` | OrderContext.pendingReplace=false on execType=Fill |
| `should_notClearPendingReplace_on_partialFillEvent` | pendingReplace remains true on PartialFill |
| `should_notEmitOrdStatusReplaced_ever` | OrdStatus=5 never appears in any built report (FIX 4.4 deviation) |

---

### `OrderContextStoreTest`

| Method | What It Validates |
|--------|------------------|
| `should_storeAndRetrieve_orderContext_by_orderId` | put/get round-trip |
| `should_index_clOrdId_to_orderId_on_put` | lookupByClOrdId returns orderId after put |
| `should_returnNull_when_orderIdNotFound` | get returns null for unknown orderId |
| `should_returnNull_when_clOrdIdNotFound` | lookupByClOrdId returns null for unknown clOrdId |
| `should_removeFromBothIndexes_on_remove` | get and lookupByClOrdId both return null after remove |
| `should_resetClOrdIdIndex_without_affecting_primary_index` | resetClOrdIdIndex clears secondary index; primary index intact (Rule S-05) |
| `should_allowClOrdIdReuse_after_resetClOrdIdIndex` | ClOrdID previously in index accepted as new entry after reset |
| `should_maintainSingleWriterInvariant` | OrderContextStore is not accessed concurrently; test asserts no synchronization primitives are held (design-level check, documented) |

---

### `InstrumentRegistryTest`

| Method | What It Validates |
|--------|------------------|
| `should_returnInstrumentId_when_symbolKnown` | lookup("AAPL") returns configured instrumentId |
| `should_returnMinusOne_when_symbolUnknown` | lookup("UNKNOWN") returns -1 |
| `should_returnInstrumentConfig_by_id` | lookupById returns populated InstrumentConfig |
| `should_returnNull_by_unknownId` | lookupById for unmapped id returns null |
| `should_beImmutable_after_startup` | No mutation methods exposed; registry populated at construction only |

---

### `AccountRegistryTest`

| Method | What It Validates |
|--------|------------------|
| `should_returnAccountId_when_accountKnown` | Mapped Account string → compact int accountId |
| `should_reserve_zero_for_no_account` | Absent Account tag → 0 returned |
| `should_allocateNewAccountId_lazily` | First seen Account string → new accountId assigned, consistent on subsequent lookup |
| `should_neverAllocate_zero_as_accountId` | No real account receives accountId=0 |

---

### `ParticipantRegistryTest`

| Method | What It Validates |
|--------|------------------|
| `should_allowAllInstruments_when_allowlistIsEmpty` | No allowlist entries → all instruments permitted (AC-FS-18) |
| `should_allowAllInstruments_when_allowlistContainsWildcard` | allowedInstruments=["*"] → all instruments permitted |
| `should_restrictToConfiguredInstruments_when_allowlistPresent` | Listed instruments pass; unlisted rejected (AC-FS-17) |
| `should_isolateAllowlists_across_sessions` | Session A's allowlist does not affect Session B |

---

### `PendingCancelAllRegistryTest`

| Method | What It Validates |
|--------|------------------|
| `should_containsSessionId_after_register` | contains(sessionId) returns true after register |
| `should_notContainSessionId_after_clearForSession` | contains(sessionId) returns false after clear |
| `should_containsBySenderTargetComp_when_registered` | contains(senderCompId, targetCompId) returns true |
| `should_notContainsBySenderTargetComp_after_clear` | contains(senderCompId, targetCompId) returns false after clear |
| `should_supportConcurrentReadWrite` | ConcurrentHashMap contract: simultaneous register and contains do not throw or corrupt state |

---

### `ExecIdGeneratorTest`

| Method | What It Validates |
|--------|------------------|
| `should_incrementExecId_monotonically` | Each call to next() returns a higher decimal string value |
| `should_neverRepeatExecId_within_session` | 10,000 calls produce 10,000 distinct values |

---

### `SessionDispatcherTest`

| Method | What It Validates |
|--------|------------------|
| `should_routeCommand_to_correctShard_by_instrumentId` | instrumentId % shardCount selects correct Transport |
| `should_sendImmediateRejection_when_inboundQueueFull` | transport.send() returns false → ExecutionReport ExecType=Rejected emitted; session thread not blocked |
| `should_neverSpin_when_queueFull` | Verifies non-blocking: method returns immediately on queue full (no looping) |
| `should_includeCorrectRejectionText_when_queueFull` | Text = "Sequencer queue full" in rejection report |

---

### `SymbolAllowlistTest`

| Method | What It Validates |
|--------|------------------|
| `should_rejectOrder_when_instrumentNotInAllowlist` | Instrument not in session's allowlist → ExecType=Rejected (AC-FS-17) |
| `should_acceptOrder_when_instrumentInAllowlist` | Instrument in allowlist → proceeds to matching |
| `should_acceptAllInstruments_when_sessionHasNoAllowlist` | No allowlist configured → all known instruments accepted (AC-FS-18) |

---

### `HeartbeatPolicyTest`

| Method | What It Validates |
|--------|------------------|
| `should_useServerValue_when_serverWins` | SERVER_WINS: Logon response tag 108 = server-configured HeartBtInt (AC-FS-03) |
| `should_useClientValue_when_clientWins` | CLIENT_WINS: Logon response tag 108 = client's proposed HeartBtInt (AC-FS-04) |
| `should_rejectLogon_when_serverWins_clientBelowMinimum` | SERVER_WINS + client < min → RejectLogon (AC-FS-05) |
| `should_acceptLogon_when_serverWins_clientAtMinimum` | SERVER_WINS + client == min → accepted |
| `should_useServerDefault_when_clientWins_clientOmitsTag108` | CLIENT_WINS + tag 108 absent → server default used |

---

### `DoubleLogonPolicyTest`

| Method | What It Validates |
|--------|------------------|
| `should_logoutExistingSession_when_forceLogoutOldPolicy` | FORCE_LOGOUT_OLD: Session.logout() called for old sessionID (AC-FS-10) |
| `should_proceedWithNewSession_after_forceLogout` | New Logon succeeds after forcing logout of old session |
| `should_throwRejectLogon_for_newSession_when_rejectNewPolicy` | REJECT_NEW: new connection gets RejectLogon (AC-FS-11) |
| `should_notDisturb_existingSession_when_rejectNewPolicy` | Existing session undisturbed when new Logon rejected |

---

### `SeqNumResetPolicyTest`

| Method | What It Validates |
|--------|------------------|
| `should_resetClOrdIdIndex_when_honorResetFlag_and_tag141Y` | resetClOrdIdIndex() called (AC-FS-09) |
| `should_notResetClOrdIdIndex_when_honorResetFlag_and_tag141N` | No reset when tag 141=N |
| `should_notCallResetClOrdIdIndex_when_continuePolicy_regardless_of_tag141` | CONTINUE policy: tag 141 ignored in all cases |

---

## Integration Tests

Integration tests use Topology A (single process, no Chronicle Queue, no persistence). They wire a real `MarketAcceptor`, `SessionHandler`, `FIXTranslator`, and `ExecutionReportBuilder` against a stub matching layer that echoes predictable events. A minimal QFJ `SocketInitiator` acting as the FIX client connects over loopback on a test port.

**Setup approach:** each test class starts a dedicated `SocketAcceptor` on an ephemeral port (0) and a `SocketInitiator` client. Teardown disconnects both and deletes any FileStore files created in a temporary directory.

---

### `FIXSessionIntegrationTest`

| Method | What It Validates |
|--------|------------------|
| `should_completeLogon_and_receiveSessionLevel_ack` | Client logs on successfully; both sides exchange Logon (35=A) |
| `should_receiveNewAcknowledgement_when_newOrderSingleSubmitted` | NewOrderSingle → ExecType=New execution report back on same session |
| `should_receiveFillReport_when_matchingLayerEmitsFill` | Matching stub emits fill event → ExecType=F (Trade) execution report with correct fill fields (Rule E-02, Rule E-03) |
| `should_receiveCancelledReport_when_cancelRequestSent` | OrderCancelRequest → ExecType=Cancelled execution report |
| `should_receiveReplaceConfirmation_when_cancelReplaceRequestSent` | OrderCancelReplaceRequest → ExecType=Replace; OrdStatus not 5 |
| `should_receiveBusinessMessageReject_when_marketDataRequestSentOnOrderEntryPort` | MarketDataRequest (V) → BusinessMessageReject (j), BusinessRejectReason=3 (AC-FS-14) |

---

### `SessionReconnectTest`

| Method | What It Validates |
|--------|------------------|
| `should_reconnect_without_gapFill_when_continuePolicy_correctSeqNum` | CONTINUE: client reconnects with correct next seq → no ResendRequest issued (AC-FS-06) |
| `should_triggerResendRequest_when_continuePolicy_seqNumGap` | CONTINUE: client reconnects with sequence gap → QFJ sends ResendRequest (AC-FS-07) |
| `should_resetSeqNumbers_on_everyLogon_when_resetOnLogonPolicy` | RESET_ON_LOGON: both sides at seq 1 after reconnect (AC-FS-08) |
| `should_honorResetFlag_when_clientSendsTag141Y` | HONOR_RESET_FLAG: client Logon with tag 141=Y triggers reset (AC-FS-09) |

---

### `CancelOnDisconnectSessionTest`

| Method | What It Validates |
|--------|------------------|
| `should_storeCancellationReports_in_fileStore_on_disconnect` | CoD cancellation generates ExecType=Cancelled reports stored in QFJ FileStore |
| `should_replayCancellationReports_via_resendRequest_on_reconnect` | On reconnect with seq gap, client receives CoD reports via ResendRequest (AC-FS-19) |

---

### `DoubleLogonIntegrationTest`

| Method | What It Validates |
|--------|------------------|
| `should_sendLogoutToOldClient_when_newClientLogsOn_forceLogoutOldPolicy` | FORCE_LOGOUT_OLD: old client receives Logout (35=5) when new client logs on (AC-FS-10) |
| `should_rejectNewClient_when_sessionAlreadyActive_rejectNewPolicy` | REJECT_NEW: new client receives Logout immediately; old client still active (AC-FS-11) |

---

### `MessageStoreTypeTest`

| Method | What It Validates |
|--------|------------------|
| `should_persistMessagesAcrossRestart_when_fileStoreConfigured` | FILE: after restart, QFJ resumes from persisted sequence numbers (AC-FS-20) |
| `should_startFreshOnRestart_when_memoryStoreConfigured` | MEMORY: after restart, sequence numbers reset to 1 (AC-FS-20) |

---

## Performance Tests (JMH)

Benchmarks live in `market-session/src/jmh/java/com/soliscode/market/session/`. Run after `mvn package` with:

```
java -jar market-session/target/benchmarks.jar -f 1 -wi 5 -i 10
```

### `FIXTranslatorBenchmark`

Tests the translation hot path for the common case (valid `NewOrderSingle`) without QFJ overhead. Uses a pre-built `Message` object to isolate the translation logic itself.

```java
@Benchmark
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public void translateNewOrderSingle(BenchmarkState state, Blackhole bh) {
    // Pre-built FIX Message reused on each iteration (no QFJ parsing)
    MatchingCommand cmd = state.translator.translateNewOrder(state.prebuiltMessage, state.sessionContext);
    bh.consume(cmd);
}
```

**Target:** ≥ 500,000 translations/second per thread (translation overhead < 2 µs per order at target throughput of 10,000 orders/s; N-02).

**State setup:** `FIXTranslatorBenchmark.BenchmarkState` pre-allocates a `FIXTranslator`, a mock `InstrumentRegistry`, a mock `AccountRegistry`, a mock `OrderContextStore`, and a pre-built `NewOrderSingle` message. No allocation occurs per benchmark iteration beyond what is under test.

---

## Acceptance Criteria Coverage

| AC ID | Criterion Summary | Test Class(es) | Test Method(s) |
|-------|------------------|----------------|----------------|
| AC-FS-01 | Logon rejected when recovery incomplete | `MarketAcceptorLogonTest` | `should_rejectLogon_when_recoveryIncomplete` |
| AC-FS-02 | Logon rejected when PendingCancelAll exists | `MarketAcceptorLogonTest` | `should_rejectLogon_when_pendingCancelAllExists` |
| AC-FS-03 | SERVER_WINS overrides client HeartBtInt | `HeartbeatPolicyTest`, `MarketAcceptorLogonTest` | `should_useServerValue_when_serverWins`, `should_overrideClientHeartBtInt_when_serverWinsPolicy` |
| AC-FS-04 | CLIENT_WINS echoes client HeartBtInt | `HeartbeatPolicyTest`, `MarketAcceptorLogonTest` | `should_useClientValue_when_clientWins`, `should_echoClientHeartBtInt_when_clientWinsPolicy` |
| AC-FS-05 | SERVER_WINS: client below min → RejectLogon | `HeartbeatPolicyTest`, `MarketAcceptorLogonTest` | `should_rejectLogon_when_clientHeartBtIntBelowMinimum_serverWinsPolicy` |
| AC-FS-06 | CONTINUE: correct seq reconnect without gap-fill | `SessionReconnectTest` | `should_reconnect_without_gapFill_when_continuePolicy_correctSeqNum` |
| AC-FS-07 | CONTINUE: seq gap triggers ResendRequest | `SessionReconnectTest` | `should_triggerResendRequest_when_continuePolicy_seqNumGap` |
| AC-FS-08 | RESET_ON_LOGON: both sides reset to 1 | `SessionReconnectTest` | `should_resetSeqNumbers_on_everyLogon_when_resetOnLogonPolicy` |
| AC-FS-09 | HONOR_RESET_FLAG: tag 141=Y triggers reset | `SeqNumResetPolicyTest`, `MarketAcceptorLogonTest`, `SessionReconnectTest` | `should_resetClOrdIdIndex_when_honorResetFlag_and_tag141Y`, `should_resetClOrdIdIndex_when_honorResetFlagPolicy_andResetSeqNumFlagY`, `should_honorResetFlag_when_clientSendsTag141Y` |
| AC-FS-10 | FORCE_LOGOUT_OLD: old session receives Logout | `DoubleLogonPolicyTest`, `DoubleLogonIntegrationTest`, `MarketAcceptorLogonTest` | `should_logoutExistingSession_when_forceLogoutOldPolicy`, `should_sendLogoutToOldClient_when_newClientLogsOn_forceLogoutOldPolicy`, `should_forceLogoutOldSession_when_doubleLogon_forceLogoutOldPolicy` |
| AC-FS-11 | REJECT_NEW: new session rejected | `DoubleLogonPolicyTest`, `DoubleLogonIntegrationTest`, `MarketAcceptorLogonTest` | `should_throwRejectLogon_for_newSession_when_rejectNewPolicy`, `should_rejectNewClient_when_sessionAlreadyActive_rejectNewPolicy`, `should_rejectNewSession_when_doubleLogon_rejectNewPolicy` |
| AC-FS-12 | Unknown symbol → ExecType=Rejected | `FIXTranslatorNewOrderTest` | `should_rejectOrder_when_symbolUnknown` |
| AC-FS-13 | Malformed tag → Reject (MsgType=3) | Integration: tested by QFJ itself with `RejectInvalidMessage=Y`; `FIXSessionIntegrationTest` (structural; QFJ-owned behaviour, verified by observation) | — |
| AC-FS-14 | MarketDataRequest on port A → BusinessMessageReject | `SessionHandlerCrossPortTest`, `FIXSessionIntegrationTest` | `should_sendBusinessMessageReject_when_marketDataRequestOnOrderEntrySession`, `should_receiveBusinessMessageReject_when_marketDataRequestSentOnOrderEntryPort` |
| AC-FS-15 | NewOrderSingle on port B → BusinessMessageReject | Feature 006 test scope; noted as gap here | — |
| AC-FS-16 | orderId bit layout; negative orderId handled | `SessionHandlerOrderIdTest`, `FIXTranslatorNewOrderTest` | `should_encodeSessionIdInUpperBits_of_orderId`, `should_handleNegativeOrderId_when_highSessionId`, `should_assignOrderId_withCorrectBitLayout` |
| AC-FS-17 | Restricted allowlist rejects unlisted instrument | `SymbolAllowlistTest`, `ParticipantRegistryTest` | `should_rejectOrder_when_instrumentNotInAllowlist`, `should_restrictToConfiguredInstruments_when_allowlistPresent` |
| AC-FS-18 | No allowlist → all instruments permitted | `SymbolAllowlistTest`, `ParticipantRegistryTest` | `should_acceptAllInstruments_when_sessionHasNoAllowlist`, `should_allowAllInstruments_when_allowlistIsEmpty` |
| AC-FS-19 | CoD Cancelled reports replayed via ResendRequest | `CancelOnDisconnectSessionTest` | `should_replayCancellationReports_via_resendRequest_on_reconnect` |
| AC-FS-20 | FILE store persists; MEMORY store starts fresh | `MessageStoreTypeTest` | `should_persistMessagesAcrossRestart_when_fileStoreConfigured`, `should_startFreshOnRestart_when_memoryStoreConfigured` |

---

## Test Configuration

### Unit Test Configuration

Unit tests have no Spring context, no network I/O, and no file I/O. All dependencies are injected via constructor; collaborators are mocked with Mockito where they cross module boundaries. Tests run in under 50 ms each.

```java
// Example unit test structure
class FIXTranslatorNewOrderTest {

    private InstrumentRegistry instrumentRegistry;
    private AccountRegistry accountRegistry;
    private OrderContextStore orderContextStore;
    private SessionDispatcher sessionDispatcher;
    private FIXTranslator translator;

    @BeforeEach
    void setUp() {
        instrumentRegistry = InstrumentFixtures.singleInstrument("AAPL", 1);
        accountRegistry = new AccountRegistry();
        orderContextStore = new OrderContextStore();
        sessionDispatcher = mock(SessionDispatcher.class);
        translator = new FIXTranslator(instrumentRegistry, accountRegistry, orderContextStore, sessionDispatcher);
    }
}
```

### Integration Test Configuration

Integration tests use a temporary directory for QFJ FileStore and session logs (JUnit 5 `@TempDir`). The matching layer stub is an in-memory implementation of `Transport<MatchingCommand, MatchingEvent>` that records commands and allows tests to inject events. Tests bind the acceptor to a random available port using `port=0`.

```yaml
# test application properties (Topology A)
market:
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
  persistence:
    enabled: false
  order-entry:
    port: 0   # ephemeral port
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
  sessions:
    - sender-comp-id: MARKET
      target-comp-id: CLIENT1
      cancel-on-disconnect: true
      allowed-instruments: "*"
```

Integration tests wait for Logon acknowledgement with a 5-second timeout before proceeding, to avoid flakiness on slow CI machines.

### JMH Benchmark Configuration

Benchmarks are compiled as a separate Maven execution profile using the JMH Maven plugin. They do not run as part of `mvn test`; they run only when the benchmark JAR is explicitly invoked:

```
java -jar market-session/target/benchmarks.jar \
  -f 1 -wi 5 -i 10 \
  -rff results.csv -rf csv \
  FIXTranslatorBenchmark
```

Target environment: single core, no NUMA pinning required for session-layer benchmarks (session thread is not pinned in production).

---

## Gaps and Risks

| Gap / Risk | Description | Mitigation |
|-----------|-------------|-----------|
| AC-FS-13 (malformed message Reject) | QFJ `RejectInvalidMessage=Y` handles structural rejection before `fromApp` is called. This behaviour is owned by QFJ internals and cannot be fully unit-tested without a real QFJ session. | Verified via integration test by sending a message with a missing required tag; assert client receives `Reject (35=3)`. Document as QFJ-owned behaviour. |
| AC-FS-15 (port B cross-port rejection) | Port B acceptor (`MarketDataAcceptor`) is Feature 006 scope. Cross-port rejection for `NewOrderSingle` on port B is tested in Feature 006 tests, not here. | AC-FS-15 coverage is delegated to the Feature 006 test suite. This gap is intentional and documented. |
| 48-bit counter exhaustion | Counter exhaustion is unreachable in normal operation (~281 trillion IDs). The test (`should_logFatalAndStopAccepting_when_48bitCounterExhausted`) must artificially initialize the counter near max value. | Test uses package-private constructor or reflection to seed the counter at `2^48 - 2`; then submits two orders and asserts second order is rejected. |
| ClOrdID index reset + concurrent Logon | HONOR_RESET_FLAG reset runs on the QFJ acceptor thread while the prior session is tearing down. There is a narrow window if QFJ delivers Logon callbacks out of strict session-teardown order. | Document the single-writer invariant; assert in the integration test that the old session's thread has fully stopped before the new Logon fires (`SessionHandler` reference is null). |
| QFJ FileStore restart fidelity | FileStore-backed recovery (AC-FS-19, AC-FS-20) requires the QFJ FileStore to survive process restart. Integration tests simulate this by recreating the `SocketAcceptor` against the same `@TempDir` store path. | Integration tests assert the exact sequence numbers resumed; flag test failure if sequence numbers reset unexpectedly. |
| OrderContextStore compaction | The `clordid-dedup-window-hours` aging/compaction cycle is not within Feature 005 scope but affects dedup correctness over long sessions. | Note for Feature 009 test design to cover compaction. Not covered here. |
| PossDupFlag bypass in integration | D-1 bypass for `PossDupFlag=Y` is tested at the unit level in `FIXTranslatorNewOrderTest`. The integration path (QFJ ResendRequest sets PossDupFlag=Y automatically) is covered indirectly by `SessionReconnectTest`. | Adequate coverage; no additional integration test needed. |
| sessionId wrap-around under load | Wrap-around from 65535 back to 1 while skipping active IDs could theoretically stall if nearly all IDs are in use. | Unit test `should_wrapAround_when_counterExceedsUint16` covers the basic wrap; a stress scenario with 65,534 simultaneously active sessions is left as a system-level concern beyond normal test scope. |
