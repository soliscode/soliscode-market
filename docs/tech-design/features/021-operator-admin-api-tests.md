# Test Design: Feature 021 — Operator Admin API

> Source: docs/system-design/features/021-operator-admin-api/requirements.md, docs/system-design/features/021-operator-admin-api/design.md, docs/tech-design/features/021-operator-admin-api.md, docs/system-design/system/constitution.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Class | Module | Category | ACs Covered |
|-------|--------|----------|-------------|
| `AdminCommandTypeTest` | `market-api` | Unit | AC-AD-28 (partial) |
| `AdminCommandTest` | `market-api` | Unit | AC-AD-28 (partial) |
| `AdminResponseTest` | `market-api` | Unit | AC-AD-28 (partial) |
| `SbeAdminCommandCodecTest` | `market-transport` | Unit | AC-AD-28 |
| `SbeAdminResponseCodecTest` | `market-transport` | Unit | AC-AD-28 |
| `InProcessAdminTransportTest` | `market-transport` | Unit | AC-AD-25 |
| `SocketAdminTransportTest` | `market-transport` | Unit | AC-AD-21, AC-AD-29, AC-AD-30 |
| `AdminCommandListenerTest` | `market-transport` | Unit | AC-AD-21 |
| `AdminCommandProcessorTest` | `market-matching` | Unit | AC-AD-03 to AC-AD-11, AC-AD-16, AC-AD-26, AC-AD-27 (existing class only covers BUST/CORRECTION today; the HALT/RESUME/SUSPEND/UNSUSPEND/RESUME_AUCTION/TRIGGER_INTRADAY_AUCTION paths are covered by the new `AdminCommandProcessorHaltResumeTest` below) |
| `AdminCommandProcessorHaltResumeTest` | `market-matching` | Unit | AC-AD-03 through AC-AD-08 (matching-layer leg only): drives `AdminCommandProcessor.onCommand` with each of the six instrument state-mutating admin commands and asserts that `InstrumentStateStore.getState()` reflects the expected target state. Also covers the broadcast (`instrumentId=-1`) fan-out and the out-of-range instrumentId guard. Fills the gap left by the existing class which only exercised BUST_TRADE / CORRECT_TRADE. |
| `OrderManagerKillSwitchTest` | `market-matching` | Unit | AC-AD-09, AC-AD-10, AC-AD-11, AC-AD-26 |
| `InstrumentRouterAdminDispatchTest` | `market-matching` | Unit | AC-AD-25 |
| `InstrumentStateStoreTransitionTest` | `market-matching` | Unit | AC-AD-16, AC-AD-27 |
| `ParticipantSuspensionRegistryTest` | `market-session` | Unit | AC-AD-12, AC-AD-13 |
| `SessionAdminCommandHandlerTest` | `market-session` | Unit | AC-AD-12, AC-AD-13, AC-AD-18 |
| `SessionAdminCommandHandlerSuspendParticipantTest` | `market-session` | Unit | AC-AD-12, AC-AD-13: drives `SessionAdminCommandHandler.handle(SUSPEND_PARTICIPANT/UNSUSPEND_PARTICIPANT)` against a real `ParticipantRegistry` and `ParticipantSuspensionRegistry`; verifies the registry mutation, idempotency on already-suspended CompID, and the NOT_FOUND branch for unknown sessionId. |
| `AdminApiSystemTest` | `market-system-tests` | System | AC-AD-12, AC-AD-13: end-to-end participant suspension over the FIX wire. Mutates `ParticipantSuspensionRegistry` directly (mirroring `TradingStateSystemTest`'s pattern of writing to `SessionTradingStateCache`) and asserts that subsequent NewOrderSingle messages are rejected by `PreTradeValidator` step A-1 with `Text="Participant suspended"` while cancels remain permitted. Also covers the unsuspend → restore flow. **Production bug uncovered:** the system test must suspend the string `"MARKET"` rather than `"CLIENT1"` because `MarketAcceptor.fromApp` propagates the acceptor's own SenderCompID — see Phase 7.1 production-bug note in `progress.md`. |
| `PreTradeValidatorSuspensionTest` | `market-session` | Unit | AC-AD-12, AC-AD-13 |
| `AdminCompIdValidatorTest` | `market-admin` | Unit | AC-AD-01, AC-AD-02 |
| `AdminFIXTranslatorTest` | `market-admin` | Unit | AC-AD-14, AC-AD-15 |
| `AdminCommandRouterTest` | `market-admin` | Unit | AC-AD-24, AC-AD-25 |
| `AdminCommandLoggerTest` | `market-admin` | Unit | AC-AD-24 |
| `AdminResponseConverterTest` | `market-admin` | Unit | — |
| `AdminHealthAggregatorTest` | `market-admin` | Unit | AC-AD-19 |
| `AdminRestControllerTest` | `market-admin` | Unit | AC-AD-03 to AC-AD-13, AC-AD-17 to AC-AD-19 |
| `AdminConfigValidatorTest` | `market-app` | Unit | — |
| `AdminFIXSessionIntegrationTest` | `market-admin` | Integration | AC-AD-01, AC-AD-02, AC-AD-14, AC-AD-15 |
| `AdminRestInstrumentIntegrationTest` | `market-admin` | Integration | AC-AD-03 to AC-AD-08, AC-AD-17 |
| `AdminRestKillSwitchIntegrationTest` | `market-admin` | Integration | AC-AD-09, AC-AD-10, AC-AD-11 |
| `AdminRestParticipantIntegrationTest` | `market-admin` | Integration | AC-AD-12, AC-AD-13 |
| `AdminRestQueryIntegrationTest` | `market-admin` | Integration | AC-AD-17, AC-AD-18, AC-AD-19 |
| `AdminConcurrentCommandIntegrationTest` | `market-admin` | Integration | AC-AD-22 |
| `AdminTopologyAWiringTest` | `market-app` | Integration | AC-AD-25 |
| `AdminSequencerIntegrationTest` | `market-sequencer` | Integration | AC-AD-03, AC-AD-20 |
| `AdminStandbyFencingIntegrationTest` | `market-matching` | Integration | AC-AD-29, AC-AD-30 |
| `AdminAdminTransportBenchmark` | `market-transport` | JMH | — |

---

## Fixtures and Builders

### `AdminCommandFixtures` (shared test utility)

Provides pre-built `AdminCommand` instances for all 26 command types. All builders set `correlationId` to a predictable value (e.g. `42L`) and leave optional fields at `0` unless the test needs them.

```java
class AdminCommandFixtures {
    static AdminCommand haltInstrument(int instrumentId) { ... }
    static AdminCommand resumeInstrument(int instrumentId) { ... }
    static AdminCommand resumeInstrumentAuction(int instrumentId) { ... }
    static AdminCommand suspendInstrument(int instrumentId) { ... }
    static AdminCommand unsuspendInstrument(int instrumentId) { ... }
    static AdminCommand triggerIntradayAuction(int instrumentId) { ... }
    static AdminCommand killSwitchSession(short sessionId) { ... }
    static AdminCommand killSwitchFirm(int firmId) { ... }
    static AdminCommand killSwitchAccount(int accountId) { ... }
    static AdminCommand suspendParticipant(String compId)  { ... }  // compId encoded in parameter field
    static AdminCommand unsuspendParticipant(String compId) { ... }
    static AdminCommand queryInstrumentState(int instrumentId) { ... }
    static AdminCommand querySystemHealth() { ... }
}
```

### `AdminResponseAssert` (AssertJ custom assert)

Fluent assertions over `AdminResponse`:

```java
AdminResponseAssert.assertThat(response)
    .hasStatus(AdminResponseStatus.OK)
    .hasCorrelationId(42L)
    .hasSequenceNumberGreaterThan(0)
    .hasPayloadContaining("HALTED");
```

### `SbeBufferFixtures`

Pre-allocated `UnsafeBuffer` instances (64 bytes) reused across SBE codec tests. Each test method calls `buffer.setMemory(0, buffer.capacity(), (byte) 0)` at the start to ensure clean state.

### `MockAdminTransport`

A test double for `AdminTransport` that records calls and returns configurable `AdminResponse` instances. Used wherever `AdminCommandRouter` or `AdminRestController` tests need to avoid real network I/O.

```java
class MockAdminTransport implements AdminTransport {
    private AdminResponse stubbedResponse = AdminResponseFixtures.ok();
    private final List<AdminCommand> receivedCommands = new ArrayList<>();

    public AdminResponse send(AdminCommand command) {
        receivedCommands.add(command);
        return stubbedResponse;
    }

    public void stubResponse(AdminResponse response) { ... }
    public List<AdminCommand> received() { ... }
    public AdminCommand lastReceived() { ... }
}
```

### `InstrumentStateStoreFixtures`

Builder that constructs an `InstrumentStateStore` pre-populated with a set of instruments at specified states:

```java
InstrumentStateStore store = InstrumentStateStoreFixtures.builder()
    .withInstrument(1, TradingState.CONTINUOUS)
    .withInstrument(2, TradingState.HALTED)
    .withInstrument(3, TradingState.SUSPENDED)
    .build();
```

### `OrderManagerFixtures`

Builder that constructs an `OrderManager` with pre-seeded orders spread across session, firm, and account indexes. Used by kill-switch tests to verify all correct orders are cancelled.

### `MockLeaseFacade`

Test double for `LeaseFacade` / `LeaseManager` that exposes `setHeld(boolean)` to control the lease state in fencing tests.

---

## Unit Tests

### `AdminCommandTypeTest`

| Method | Description | AC |
|--------|-------------|-----|
| `isStateMutating_returnsTrueForTypes1To11` | Verifies `isStateMutating()` for each type 1–11 | — |
| `isStateMutating_returnsFalseForQueryTypes` | Verifies `isStateMutating()` returns false for types 20–26 | — |
| `isSequenced_returnsTrueForTypes1To9` | Verifies `isSequenced()` for each type 1–9 | — |
| `isSequenced_returnsFalseForSessionAndQueryTypes` | Types 10, 11, 20–26 are not sequenced | — |

### `SbeAdminCommandCodecTest`

| Method | Description | AC |
|--------|-------------|-----|
| `encode_thenDecode_allFieldsPreserved` | Round-trip encode/decode of a fully populated `AdminCommand` using `SbeAdminCommandEncoder` and `SbeAdminCommandDecoder`; asserts each field value is identical | AC-AD-28 |
| `templateId_isSevenOnEncodedFrame` | Asserts that the SBE `MessageHeader.templateId` is `7` after encoding | AC-AD-28 |
| `encode_haltInstrument_commandTypeFieldIsOne` | Encodes `HALT_INSTRUMENT` command; asserts `commandType=1` at byte offset 0 of block | — |
| `encode_killSwitchSession_sessionIdFieldIsPreserved` | Encodes kill switch command with non-zero `sessionId`; asserts field survives codec round-trip | — |
| `blockLength_is28Bytes` | Asserts `SbeAdminCommandDecoder.BLOCK_LENGTH == 28` | AC-AD-28 |
| `correlationId_surviveRoundTrip` | Tests boundary values: `Long.MAX_VALUE`, `Long.MIN_VALUE`, `0L` | — |

### `SbeAdminResponseCodecTest`

| Method | Description | AC |
|--------|-------------|-----|
| `encode_thenDecode_allFixedFieldsPreserved` | Round-trip of correlationId, status, sequenceNumber, payloadLength | AC-AD-28 |
| `templateId_isEightOnEncodedFrame` | Asserts `MessageHeader.templateId == 8` | AC-AD-28 |
| `status_okEncoded_asZero` | Verifies `AdminResponseStatus.OK` maps to wire value `0` | — |
| `status_notLeaderEncoded_asFive` | Verifies `NOT_LEADER` maps to wire value `5` | AC-AD-29 |
| `variablePayload_emptyPayload_payloadLengthIsZero` | Zero-length payload encodes `payloadLength=0` | — |
| `variablePayload_jsonPayload_decodesCorrectly` | Encodes a 50-byte JSON string as payload; decodes back to identical bytes | — |
| `status_allValues_mapToExpectedOrdinals` | Parametrized test over all 6 status values | — |

### `InProcessAdminTransportTest`

| Method | Description | AC |
|--------|-------------|-----|
| `send_delegatesToHandlerOnCallingThread` | Verifies `send()` invokes `AdminCommandHandler.handle()` synchronously; thread name of calling thread matches | AC-AD-25 |
| `send_returnsHandlerResponse` | Verifies the `AdminResponse` returned by the handler is propagated to the caller | AC-AD-25 |
| `targetName_returnsConfiguredName` | Verifies `targetName()` returns the injected target label | — |

### `SocketAdminTransportTest`

Tests use a real loopback socket (ephemeral port) started per test method via a helper that runs an `AdminCommandListener` backed by a stub `AdminCommandHandler`.

| Method | Description | AC |
|--------|-------------|-----|
| `send_command_receivesResponse` | Sends a single command over the socket; asserts response fields match the stub response | — |
| `send_commandWithPayload_payloadPreserved` | Response payload bytes survive the socket round-trip | — |
| `send_stubReturnsNotLeader_responseStatusIsNotLeader` | Stub returns `NOT_LEADER`; caller receives `status=5` | AC-AD-29 |
| `send_targetUnavailable_returnsTimeoutResponse` | No listener running on the target port; `send()` must return `AdminResponse(status=TIMEOUT)` within 200 ms (timeout configured to 100 ms for test) | AC-AD-21 |
| `send_connectionLost_reconnectsOnNextSend` | Listener closes the connection after the first command; a second `send()` must reconnect and succeed | — |
| `send_concurrentCallers_serialized` | Two threads call `send()` concurrently; both receive correct correlated responses | — |

### `AdminCommandProcessorTest`

Uses a real `InstrumentStateStore` (via `InstrumentStateStoreFixtures`) and a mock `OrderManager`.

| Method | Description | AC |
|--------|-------------|-----|
| `haltInstrument_fromContinuous_transitionsToHalted` | Instrument 1 in CONTINUOUS; HALT_INSTRUMENT → state becomes HALTED | AC-AD-03 |
| `resumeInstrument_fromHalted_transitionsToContinuous` | Instrument in HALTED; RESUME_INSTRUMENT → CONTINUOUS | AC-AD-04 |
| `resumeInstrumentAuction_fromHalted_transitionsToIntradayAuction` | Instrument in HALTED; RESUME_INSTRUMENT_AUCTION → INTRADAY_AUCTION | AC-AD-05 |
| `suspendInstrument_fromContinuous_transitionsToSuspended` | Instrument in CONTINUOUS; SUSPEND_INSTRUMENT → SUSPENDED | AC-AD-06 |
| `unsuspendInstrument_fromSuspended_transitionsToHalted` | Instrument in SUSPENDED; UNSUSPEND_INSTRUMENT → HALTED (per PH-10) | AC-AD-07 |
| `triggerIntradayAuction_fromContinuous_transitionsToIntradayAuction` | TRIGGER_INTRADAY_AUCTION from CONTINUOUS | AC-AD-08 |
| `killSwitchSession_delegatesToOrderManagerCancelAll` | Verifies `OrderManager.cancelAll(sessionId)` is called with correct argument | AC-AD-09 |
| `killSwitchFirm_delegatesToOrderManagerCancelAllForFirm` | Verifies `OrderManager.cancelAllForFirm(firmId)` is called | AC-AD-10 |
| `killSwitchAccount_delegatesToOrderManagerCancelAllForAccount` | Verifies `OrderManager.cancelAllForAccount(accountId)` is called | AC-AD-11 |
| `haltInstrument_alreadyHalted_noStateChange_warningLogged` | Instrument already in HALTED; HALT_INSTRUMENT returns without changing state; warning is logged | AC-AD-16 |
| `haltInstrument_duringOpeningAuction_noStateChange` | Instrument in OPENING_AUCTION; HALT_INSTRUMENT is not in the valid-transition table; state unchanged | AC-AD-27 |
| `haltInstrument_duringClosingAuction_noStateChange` | Same as above for CLOSING_AUCTION | AC-AD-27 |
| `killSwitch_unknownSessionId_returnsNotFound` | `OrderManager.cancelAll()` returns `NOT_FOUND`; `AdminCommandProcessor` propagates | AC-AD-26 |
| `haltInstrument_unknownInstrumentId_returnsNotFound` | `InstrumentStateStore.get()` returns empty; NOT_FOUND response | — |
| `process_allValidStateTransitions_parametrized` | Parametrized test over all rows of the Rule AD-13 valid-transition table | AC-AD-16 |
| `process_allInvalidStateTransitions_noStateChange_parametrized` | Parametrized test for transitions not in the valid table; verifies state is unchanged | AC-AD-16 |

### `OrderManagerKillSwitchTest`

| Method | Description | AC |
|--------|-------------|-----|
| `cancelAll_sessionWithOrders_allOrdersCancelled` | Seeds orders for session 1; `cancelAll(1)` removes all orders and emits cancel events | AC-AD-09 |
| `cancelAll_unknownSession_returnsNotFound` | `cancelAll()` for a sessionId not in the index returns `NOT_FOUND` | AC-AD-26 |
| `cancelAllForFirm_multipleSessionsSameFirm_allOrdersCancelled` | Two sessions for firm 10; `cancelAllForFirm(10)` cancels orders from both sessions | AC-AD-10 |
| `cancelAllForFirm_unknownFirm_returnsNotFound` | `cancelAllForFirm()` for unknown firmId returns `NOT_FOUND` | AC-AD-10 |
| `cancelAllForAccount_ordersFromMultipleFirms_onlyTargetAccountCancelled` | Two accounts; `cancelAllForAccount(accountId)` only touches the target account | AC-AD-11 |
| `cancelAllForAccount_unknownAccount_returnsNotFound` | — | AC-AD-11 |
| `firmOrderIndex_maintainedOnOrderEntry` | On order entry (`commandType=1`), the firmId → orderId index is populated | — |
| `firmOrderIndex_clearedOnOrderTermination` | On fill/cancel/reject, the firmId → orderId index entry is removed | — |
| `accountOrderIndex_maintainedOnOrderEntry` | Same as firmOrderIndex tests for accountId | — |

### `InstrumentRouterAdminDispatchTest`

| Method | Description | AC |
|--------|-------------|-----|
| `route_adminCommandTemplateId7_dispatchedToAdminCommandProcessor` | Frame with `templateId=7` is routed to `AdminCommandProcessor`, not `InstrumentProcessor` | — |
| `route_matchingCommandTemplateId1_dispatchedToInstrumentProcessor` | Frame with `templateId=1` routes to the correct `InstrumentProcessor` by `instrumentId % poolSize` | — |
| `route_adminCommandOnAnyThread_routedToThread0` | Regardless of the calling thread index, admin commands are dispatched to the thread-0 processor | — |

### `InstrumentStateStoreTransitionTest`

| Method | Description | AC |
|--------|-------------|-----|
| `transition_validTransition_returnsTrue_stateUpdated` | CONTINUOUS → HALTED; `transition()` returns true; `get()` returns HALTED | AC-AD-16 |
| `transition_invalidTransition_returnsFalse_stateUnchanged` | CLOSED → CONTINUOUS (not in valid table); `transition()` returns false; state remains CLOSED | AC-AD-16 |
| `transition_openingAuction_haltBlocked` | OPENING_AUCTION cannot be halted | AC-AD-27 |
| `transition_closingAuction_haltBlocked` | CLOSING_AUCTION cannot be halted | AC-AD-27 |
| `transition_suspended_onlyUnsuspendAllowed` | From SUSPENDED, only UNSUSPEND (→ HALTED) is valid; all other transitions rejected | — |

### `ParticipantSuspensionRegistryTest`

| Method | Description | AC |
|--------|-------------|-----|
| `suspend_compId_isSuspendedReturnsTrue` | After `suspend("FIRM1")`, `isSuspended("FIRM1")` returns true | AC-AD-12 |
| `unsuspend_previouslySuspended_isSuspendedReturnsFalse` | After `suspend` then `unsuspend`, `isSuspended` returns false | AC-AD-13 |
| `unsuspend_unknownCompId_noException` | `unsuspend()` on a never-suspended compId is a no-op | — |
| `suspend_isConcurrentlySafe` | 8 threads concurrently call `suspend` and `unsuspend` on different compIds; no exception; final state is consistent | — |
| `isSuspended_unknownCompId_returnsFalse` | Default state is not suspended | — |

### `SessionAdminCommandHandlerTest`

| Method | Description | AC |
|--------|-------------|-----|
| `handle_suspendParticipant_delegatesToRegistry` | Verifies `ParticipantSuspensionRegistry.suspend()` is invoked with the correct compId | AC-AD-12 |
| `handle_unsuspendParticipant_delegatesToRegistry` | Verifies `unsuspend()` is invoked | AC-AD-13 |
| `handle_querySessionDetail_returnsOpenOrderCount` | `OrderContextStore.snapshotOpenOrderCount()` result appears in the response payload | AC-AD-18 |
| `handle_querySessionDetail_returnsRateLimitUtilization` | Rate-limit counter from session state appears in the response payload (stubbed until Feature 027 is implemented) | AC-AD-18 |
| `handle_queryAllSessions_returnsAllConnectedSessions` | Response payload JSON contains all session compIds from the connected-session list | — |
| `handle_queryParticipant_suspendedParticipant_indicatesSuspended` | Response payload includes `"suspended":true` when the compId is in the registry | — |

### `PreTradeValidatorSuspensionTest`

| Method | Description | AC |
|--------|-------------|-----|
| `validate_suspendedParticipant_rejectsOrder` | `PreTradeValidator` with a registry containing `"FIRM1"` rejects a `NewOrder` command with `OrdRejReason=BROKER_OPTION` | AC-AD-12 |
| `validate_unsuspendedParticipant_acceptsOrder` | After removing from registry, the same order is accepted | AC-AD-13 |
| `validate_suspension_checkedBeforeAllOtherRules` | The suspension check is the first rule; no other validator mock is invoked when suspended | — |

### `AdminCompIdValidatorTest`

| Method | Description | AC |
|--------|-------------|-----|
| `isAuthorized_authorizedCompId_returnsTrue` | CompId from the `authorized-comp-ids` list is authorized | AC-AD-01 |
| `isAuthorized_unauthorizedCompId_returnsFalse` | CompId not in the list is rejected | AC-AD-02 |
| `isAuthorized_emptyList_alwaysFalse` | An empty authorized-comp-ids list rejects everything | AC-AD-02 |
| `isAuthorized_caseInsensitive` | CompId lookup is case-insensitive | — |

### `AdminFIXTranslatorTest`

| Method | Description | AC |
|--------|-------------|-----|
| `fromSecurityStatusRequest_haltTrading_returnsHaltInstrumentCommand` | `SecurityTradingStatus=2` maps to `HALT_INSTRUMENT` | AC-AD-14 |
| `fromSecurityStatusRequest_readyToTrade_returnsResumeInstrumentCommand` | `SecurityTradingStatus=17` maps to `RESUME_INSTRUMENT` | AC-AD-14 |
| `fromSecurityStatusRequest_suspended_returnsSuspendInstrumentCommand` | `SecurityTradingStatus=3` maps to `SUSPEND_INSTRUMENT` | AC-AD-14 |
| `fromSecurityStatusRequest_resumeViaAuction_returnsResumeAuctionCommand` | Vendor `SecurityTradingStatus=21` (ResumeViaAuction) maps to `RESUME_INSTRUMENT_AUCTION` | AC-AD-14 |
| `fromUserRequest_killSwitchType_returnsKillSwitchSessionCommand` | `UserRequestType=4` maps to `KILL_SWITCH_SESSION` | AC-AD-15 |
| `fromUserRequest_suspendParticipantType_returnsSuspendCommand` | `UserRequestType=5` maps to `SUSPEND_PARTICIPANT` | — |
| `fromUserRequest_querySessionType_returnsQuerySessionDetailCommand` | `UserRequestType=7` maps to `QUERY_SESSION_DETAIL` | — |
| `unknownSecurityTradingStatus_throwsAdminUnknownCommandException` | An unrecognized `SecurityTradingStatus` value throws `AdminUnknownCommandException` | — |

### `AdminCommandRouterTest`

| Method | Description | AC |
|--------|-------------|-----|
| `route_haltInstrument_routedToSequencerTransport` | `HALT_INSTRUMENT` is dispatched to the sequencer `MockAdminTransport` | — |
| `route_suspendParticipant_routedToSessionTransport` | `SUSPEND_PARTICIPANT` is dispatched to the session `MockAdminTransport` | — |
| `route_queryInstrumentState_routedToMatchingTransport` | `QUERY_INSTRUMENT_STATE` is dispatched to the matching `MockAdminTransport` | — |
| `route_querySessions_routedToSessionTransport` | `QUERY_ALL_SESSIONS` dispatched to session transport | — |
| `route_allSequencedTypes_routedToSequencerTransport` | Parametrized test for types 1–9 | — |
| `route_command_logsCommandBeforeDispatch` | `AdminCommandLogger.log()` is called with the correct command and operator identity | AC-AD-24 |
| `route_command_logsResponseAfterDispatch` | Response status is included in the log entry | AC-AD-24 |
| `route_transportReturnsTimeout_propagatedToCaller` | `MockAdminTransport` returns `TIMEOUT`; caller receives the same response | AC-AD-21 |
| `route_transportReturnsNotLeader_propagatedToCaller` | `MockAdminTransport` returns `NOT_LEADER`; caller receives it | AC-AD-29 |

### `AdminCommandLoggerTest`

| Method | Description | AC |
|--------|-------------|-----|
| `log_stateChangingCommand_includesCommandTypeAndParams` | Log entry contains `commandType`, `instrumentId`, `firmId`, `accountId` | AC-AD-24 |
| `log_includesOperatorIdentity` | Log entry includes the FIX CompID or REST source address passed to `log()` | AC-AD-24 |
| `log_includesResponseStatus` | Log entry includes the `AdminResponseStatus` | AC-AD-24 |
| `log_sequencedCommand_includesSequenceNumber` | For commands with a non-zero `sequenceNumber` in the response, the sequence number appears in the log | AC-AD-24 |
| `log_nanosecondTimestampIsPresent` | Log entry timestamp is nanosecond precision | AC-AD-24 |
| `log_readOnlyCommand_alsoLogged` | Read-only query commands (types 20–26) produce a log entry | AC-AD-24 |

### `AdminResponseConverterTest`

| Method | Description | AC |
|--------|-------------|-----|
| `toResponseEntity_okStatus_returns200` | `AdminResponseStatus.OK` → HTTP 200 | — |
| `toResponseEntity_invalidState_returns409` | `INVALID_STATE` → HTTP 409 | — |
| `toResponseEntity_notFound_returns404` | `NOT_FOUND` → HTTP 404 | — |
| `toResponseEntity_timeout_returns504` | `TIMEOUT` → HTTP 504 | — |
| `toResponseEntity_notLeader_returns503` | `NOT_LEADER` → HTTP 503 | AC-AD-29 |
| `toResponseEntity_okWithSequenceNumber_includesSequenceNumberInBody` | JSON body contains `"sequenceNumber"` field | — |
| `toResponseEntity_okWithPayload_payloadEmbeddedInBody` | JSON payload from `AdminResponse` is embedded in the response body | — |
| `toResponseEntity_errorResponse_includesCodeAndMessage` | Error body contains `"code"` and `"message"` fields per Rule AD-7 schema | — |

### `AdminHealthAggregatorTest`

| Method | Description | AC |
|--------|-------------|-----|
| `queryHealth_allProcessesRespond_aggregatesAllResponses` | Four `MockAdminTransport` instances each return a health payload; aggregated JSON contains four process entries | AC-AD-19 |
| `queryHealth_oneProcessTimesOut_aggregatedResponseMarksItDown` | One transport returns `TIMEOUT`; aggregated response flags that process as unreachable | AC-AD-19 |
| `queryHealth_allProcessesTimeout_aggregatedResponseReturnsError` | All four time out; aggregate still returns a valid JSON structure (not an exception) | AC-AD-19 |
| `queryHealth_issuesFourConcurrentRequests` | Asserts all four transports are called concurrently (timing check: 4 transports each with 50 ms delay; total wall time < 150 ms) | AC-AD-19 |

### `AdminRestControllerTest`

Uses Spring's `MockMvc` with mocked `AdminCommandRouter`.

| Method | Description | AC |
|--------|-------------|-----|
| `postHalt_validSymbol_returns200WithSequenceNumber` | `POST /admin/instruments/AAPL/halt`; router returns OK with seqNo=12345; response JSON matches Rule AD-7 success schema | AC-AD-03 |
| `postResume_validSymbol_returns200` | `POST /admin/instruments/AAPL/resume` | AC-AD-04 |
| `postResumeAuction_validSymbol_returns200` | `POST /admin/instruments/AAPL/resume-auction` | AC-AD-05 |
| `postSuspend_validSymbol_returns200` | `POST /admin/instruments/AAPL/suspend` | AC-AD-06 |
| `postUnsuspend_validSymbol_returns200` | `POST /admin/instruments/AAPL/unsuspend` | AC-AD-07 |
| `postTriggerAuction_validSymbol_returns200` | `POST /admin/instruments/AAPL/trigger-auction` | AC-AD-08 |
| `postHalt_unknownSymbol_returns404` | Router returns `NOT_FOUND`; HTTP 404 with error body | — |
| `postHalt_invalidState_returns409WithMessage` | Router returns `INVALID_STATE`; HTTP 409; body contains `"code":"INVALID_STATE"` | AC-AD-16 |
| `postKillSwitchSession_validCompId_returns200` | `POST /admin/kill-switch/session/CLIENT1` | AC-AD-09 |
| `postKillSwitchFirm_validFirmId_returns200` | `POST /admin/kill-switch/firm/PRIME_DEALER` | AC-AD-10 |
| `postKillSwitchAccount_validAccountId_returns200` | `POST /admin/kill-switch/account/ACC001` | AC-AD-11 |
| `postSuspendParticipant_validCompId_returns200` | `POST /admin/participants/CLIENT1/suspend` | AC-AD-12 |
| `postUnsuspendParticipant_validCompId_returns200` | `POST /admin/participants/CLIENT1/unsuspend` | AC-AD-13 |
| `getInstrumentState_validSymbol_returns200WithState` | `GET /admin/instruments/AAPL/state`; response body contains `"state"` field | AC-AD-17 |
| `getInstrumentBook_validSymbol_returns200` | `GET /admin/instruments/AAPL/book` | — |
| `getAllInstruments_returns200WithList` | `GET /admin/instruments` | — |
| `getAllSessions_returns200WithList` | `GET /admin/sessions` | — |
| `getSessionDetail_validCompId_returns200` | `GET /admin/sessions/CLIENT1`; response contains rate limit and open order count fields | AC-AD-18 |
| `getHealth_returns200WithAllProcessStatuses` | `GET /admin/health` | AC-AD-19 |
| `getHealth_oneProcessTimesOut_stillReturns200` | Health query with one timed-out process returns 200 with that process marked unreachable | AC-AD-19 |
| `postHalt_routerReturnsTimeout_returns504` | `TIMEOUT` status → HTTP 504 | AC-AD-21 |

### `AdminConfigValidatorTest`

| Method | Description | AC |
|--------|-------------|-----|
| `validate_adminEnabled_fixPortMissing_failsWithMessage` | `admin.enabled=true`, `admin.fix.port` absent → validation error includes `"market.admin.fix.port is required"` | — |
| `validate_adminEnabled_restPortMissing_failsWithMessage` | `admin.rest.port` absent | — |
| `validate_adminEnabled_authorizedCompIdsEmpty_failsWithMessage` | Empty `authorized-comp-ids` list | — |
| `validate_socketTransport_sessionPortMissing_failsWithMessage` | `transport.type=SOCKET` with no `session-port` | — |
| `validate_adminFixPortConflictsWithOrderEntryPort_failsWithMessage` | Same port for admin FIX and order-entry | — |
| `validate_allRequiredFieldsPresent_passes` | Valid full admin config passes without error | — |
| `validate_adminDisabled_noValidationEnforced` | `admin.enabled=false` suppresses all admin validation constraints | — |

---

## Integration Tests

Integration tests in `market-admin` use Spring Boot's `@SpringBootTest` with an embedded server. Tests in `market-matching` and `market-session` start only the relevant component(s) without a full Spring context.

### `AdminFIXSessionIntegrationTest`

Starts an `AdminFIXAcceptor` (QuickFIX/J `ThreadedSocketAcceptor`) on an ephemeral port with one authorized CompID (`ADMIN/MARKET_ADMIN`). A test FIX initiator connects using QuickFIX/J initiator.

| Method | Description | AC |
|--------|-------------|-----|
| `logon_withAuthorizedCompId_accepted` | Initiator with CompID `ADMIN` completes Logon (HeartBtInt exchange) | AC-AD-01 |
| `logon_withUnauthorizedCompId_rejected` | Initiator with CompID `ROGUE` receives a Logout or rejection; never reaches state Logon | AC-AD-02 |
| `securityStatusRequest_halt_adminCommandRoutedAndSecurityStatusReturned` | Sends `SecurityStatusRequest` with `SecurityTradingStatus=2` (HaltTrading); mock `AdminCommandRouter` returns OK; test asserts a `SecurityStatus` (35=f) response is sent back to the FIX session | AC-AD-14 |
| `userRequest_killSwitch_adminCommandRoutedAndUserResponseReturned` | Sends `UserRequest(UserRequestType=4)`; mock router returns OK; asserts `UserResponse` (35=BF) received | AC-AD-15 |

### `AdminRestInstrumentIntegrationTest`

Uses `@SpringBootTest(webEnvironment = RANDOM_PORT)` + `TestRestTemplate`. The `AdminCommandRouter` bean is replaced by a test double via `@TestConfiguration`.

| Method | Description | AC |
|--------|-------------|-----|
| `halt_instrument_routerCalledWithHaltCommand_returns200` | POST halt; verifies `AdminCommandRouter.route()` is called with `HALT_INSTRUMENT` command for correct instrumentId | AC-AD-03 |
| `halt_instrument_responseBodyContainsSequenceNumber` | Sequence number from mock router response appears in JSON body | AC-AD-03 |
| `resume_instrument_routerCalledWithResumeCommand` | POST resume → `RESUME_INSTRUMENT` | AC-AD-04 |
| `resumeAuction_instrument_routerCalledWithResumeAuctionCommand` | POST resume-auction → `RESUME_INSTRUMENT_AUCTION` | AC-AD-05 |
| `suspend_instrument_routerCalledWithSuspendCommand` | POST suspend → `SUSPEND_INSTRUMENT` | AC-AD-06 |
| `unsuspend_instrument_routerCalledWithUnsuspendCommand` | POST unsuspend → `UNSUSPEND_INSTRUMENT` | AC-AD-07 |
| `triggerAuction_instrument_routerCalledWithTriggerCommand` | POST trigger-auction → `TRIGGER_INTRADAY_AUCTION` | AC-AD-08 |
| `getInstrumentState_queryRoutedToMatchingTransport` | GET state → mock matching transport receives `QUERY_INSTRUMENT_STATE` | AC-AD-17 |

### `AdminRestKillSwitchIntegrationTest`

| Method | Description | AC |
|--------|-------------|-----|
| `killSwitchSession_routerCalledWithCorrectSessionId` | POST to `/admin/kill-switch/session/CLIENT1`; mock router receives `KILL_SWITCH_SESSION` with the resolved sessionId | AC-AD-09 |
| `killSwitchFirm_routerCalledWithCorrectFirmId` | POST to `/admin/kill-switch/firm/PRIME_DEALER` | AC-AD-10 |
| `killSwitchAccount_routerCalledWithCorrectAccountId` | POST to `/admin/kill-switch/account/ACC001` | AC-AD-11 |
| `killSwitchSession_unknownCompId_routerReturnsNotFound_returns404` | — | AC-AD-26 |

### `AdminRestParticipantIntegrationTest`

| Method | Description | AC |
|--------|-------------|-----|
| `suspendParticipant_routerCalledWithSuspendParticipantCommand` | POST suspend → router receives `SUSPEND_PARTICIPANT` | AC-AD-12 |
| `unsuspendParticipant_routerCalledWithUnsuspendParticipantCommand` | POST unsuspend → router receives `UNSUSPEND_PARTICIPANT` | AC-AD-13 |

### `AdminRestQueryIntegrationTest`

| Method | Description | AC |
|--------|-------------|-----|
| `queryInstrumentState_matchingTransportReturnsState_stateInResponse` | Mock matching transport returns `{"state":"CONTINUOUS"}` in payload; HTTP response body includes `"state":"CONTINUOUS"` | AC-AD-17 |
| `querySessionDetail_sessionTransportReturnsDetail_detailInResponse` | Mock session transport returns open order count and rate limit fields | AC-AD-18 |
| `querySystemHealth_allTransportsRespond_allProcessesInResponse` | Mock transports for all four processes return health payloads; aggregated response includes all four | AC-AD-19 |
| `querySystemHealth_oneTransportTimesOut_affectedProcessMarkedUnreachable` | One mock transport returns TIMEOUT; that process is flagged in the response | AC-AD-19 |

### `AdminConcurrentCommandIntegrationTest`

This test exercises Rule AD-22 (concurrent halt from FIX and REST). It uses a real `InProcessAdminTransport` backed by a slow `AdminCommandHandler` stub with a latch so the first command holds the lock while the second is submitted.

| Method | Description | AC |
|--------|-------------|-----|
| `concurrentHalt_fromFIXAndREST_firstSucceeds_secondReceivesInvalidState` | Two threads race to send `HALT_INSTRUMENT` to the same sequencer transport; the `SocketAdminTransport` serializes them via `ReentrantLock`; both receive responses; one is OK, the other has INVALID_STATE (from `InstrumentStateStore`) | AC-AD-22 |

### `AdminTopologyAWiringTest`

Uses `@SpringBootTest` with `market.admin.transport.type=IN_PROCESS`.

| Method | Description | AC |
|--------|-------------|-----|
| `inProcess_adminTransport_beansCreatedOfCorrectType` | Application context loads; asserts that the `sequencerAdminTransport` bean is an `InProcessAdminTransport` | AC-AD-25 |
| `inProcess_haltInstrument_commandProcessedSynchronously` | POST halt via `TestRestTemplate`; with Topology A wiring, the `AdminCommandProcessor` stub processes the command on the HTTP handler thread | AC-AD-25 |

### `AdminSequencerIntegrationTest`

Tests `SequencerProcessor` with an `AdminCommandListener` over a loopback socket. Uses an in-memory stand-in for the Chronicle Queue log (Topology A `EmbeddedSequencer`).

| Method | Description | AC |
|--------|-------------|-----|
| `adminCommand_sequenced_responseContainsSequenceNumber` | Sends `HALT_INSTRUMENT` to sequencer; response carries a non-zero `sequenceNumber` | AC-AD-03 |
| `multipleAdminCommands_assignedConsecutiveSequenceNumbers` | Three admin commands; sequence numbers are monotonically increasing | AC-AD-20 |
| `adminCommand_sequenceNumberSharedWithMatchingCommands` | Interleave one `MatchingCommand` and one `AdminCommand`; their sequence numbers are adjacent (no gaps) | AC-AD-20 |

### `AdminStandbyFencingIntegrationTest`

Uses a real `AdminCommandListener` backed by a `SessionAdminCommandHandler` and `AdminCommandProcessor`, each injected with a `MockLeaseFacade`.

| Method | Description | AC |
|--------|-------------|-----|
| `stateMutatingCommand_leasNotHeld_returnsNotLeader` | `MockLeaseFacade.isHeld()=false`; send `HALT_INSTRUMENT` → `AdminResponse(status=NOT_LEADER)` | AC-AD-29 |
| `readOnlyQuery_leaseNotHeld_returnsValidResponse` | `MockLeaseFacade.isHeld()=false`; send `QUERY_INSTRUMENT_STATE` → `AdminResponse(status=OK)` with state payload | AC-AD-30 |
| `stateMutatingCommand_leaseHeld_appliedSuccessfully` | `MockLeaseFacade.isHeld()=true`; `HALT_INSTRUMENT` → `status=OK` and state changes | AC-AD-29 |

---

## Performance Tests (JMH)

All benchmarks live in `market-transport/src/test/java/.../benchmarks/` and are run with `java -jar market-transport/target/benchmarks.jar -f 1 -wi 5 -i 10`.

### `AdminTransportBenchmark`

These benchmarks measure round-trip latency of the admin transport, not the matching hot path. Admin commands are off the hot path; the benchmark target is informational (no hard NFR). A guideline of under 1 ms loopback round-trip is expected.

```java
@State(Scope.Thread)
public class AdminTransportBenchmark {

    // Benchmark 1: In-process round-trip
    @Benchmark
    public AdminResponse inProcess_singleCommand(InProcessState state) {
        return state.transport.send(state.haltCommand);
    }

    // Benchmark 2: SBE encode only (no transport)
    @Benchmark
    public void sbeEncode_adminCommand(SbeState state) {
        state.encoder.wrap(state.buffer, 0);
        state.encoder.commandType((short) 1);
        state.encoder.correlationId(42L);
        state.encoder.instrumentId(1);
        // ... other fields
    }

    // Benchmark 3: SBE decode only
    @Benchmark
    public int sbeDecode_adminCommand(SbeState state) {
        state.decoder.wrap(state.buffer, 0, SbeAdminCommandDecoder.BLOCK_LENGTH, 0);
        return state.decoder.instrumentId();
    }
}
```

**Target:** In-process round-trip (Benchmark 1) average < 1 µs. SBE encode/decode (Benchmarks 2 and 3) < 50 ns. These are non-binding guidelines; admin commands are operator-driven, not automated order flow.

---

## Acceptance Criteria Coverage

| AC ID | Criterion Summary | Test Class(es) | Category |
|-------|-------------------|----------------|----------|
| AC-AD-01 | Authorized FIX Logon accepted | `AdminCompIdValidatorTest`, `AdminFIXSessionIntegrationTest` | Unit + Integration |
| AC-AD-02 | Unauthorized FIX Logon rejected | `AdminCompIdValidatorTest`, `AdminFIXSessionIntegrationTest` | Unit + Integration |
| AC-AD-03 | REST halt: OK with seqNo, instrument → HALTED | `AdminCommandProcessorTest`, `AdminRestControllerTest`, `AdminRestInstrumentIntegrationTest`, `AdminSequencerIntegrationTest` | Unit + Integration |
| AC-AD-04 | REST resume: HALTED → CONTINUOUS | `AdminCommandProcessorTest`, `AdminRestControllerTest`, `AdminRestInstrumentIntegrationTest` | Unit + Integration |
| AC-AD-05 | REST resume via auction: HALTED → INTRADAY_AUCTION | `AdminCommandProcessorTest`, `AdminRestControllerTest`, `AdminRestInstrumentIntegrationTest` | Unit + Integration |
| AC-AD-06 | REST suspend: → SUSPENDED | `AdminCommandProcessorTest`, `AdminRestControllerTest`, `AdminRestInstrumentIntegrationTest` | Unit + Integration |
| AC-AD-07 | REST unsuspend: SUSPENDED → HALTED | `AdminCommandProcessorTest`, `AdminRestControllerTest`, `AdminRestInstrumentIntegrationTest` | Unit + Integration |
| AC-AD-08 | REST trigger auction: CONTINUOUS → INTRADAY_AUCTION | `AdminCommandProcessorTest`, `AdminRestControllerTest`, `AdminRestInstrumentIntegrationTest` | Unit + Integration |
| AC-AD-09 | Kill switch by session | `OrderManagerKillSwitchTest`, `AdminCommandProcessorTest`, `AdminRestKillSwitchIntegrationTest` | Unit + Integration |
| AC-AD-10 | Kill switch by firm | `OrderManagerKillSwitchTest`, `AdminCommandProcessorTest`, `AdminRestKillSwitchIntegrationTest` | Unit + Integration |
| AC-AD-11 | Kill switch by account | `OrderManagerKillSwitchTest`, `AdminCommandProcessorTest`, `AdminRestKillSwitchIntegrationTest` | Unit + Integration |
| AC-AD-12 | Suspend participant: new orders rejected | `ParticipantSuspensionRegistryTest`, `SessionAdminCommandHandlerTest`, `PreTradeValidatorSuspensionTest`, `AdminRestParticipantIntegrationTest` | Unit + Integration |
| AC-AD-13 | Unsuspend participant: orders accepted | `ParticipantSuspensionRegistryTest`, `SessionAdminCommandHandlerTest`, `PreTradeValidatorSuspensionTest`, `AdminRestParticipantIntegrationTest` | Unit + Integration |
| AC-AD-14 | FIX SecurityStatusRequest halt | `AdminFIXTranslatorTest`, `AdminFIXSessionIntegrationTest` | Unit + Integration |
| AC-AD-15 | FIX UserRequest kill switch | `AdminFIXTranslatorTest`, `AdminFIXSessionIntegrationTest` | Unit + Integration |
| AC-AD-16 | Invalid state transition returns INVALID_STATE | `AdminCommandProcessorTest`, `InstrumentStateStoreTransitionTest`, `AdminRestControllerTest` | Unit |
| AC-AD-17 | Query instrument state returns current state | `AdminRestControllerTest`, `AdminRestQueryIntegrationTest` | Unit + Integration |
| AC-AD-18 | Query session detail returns rate limit and open order count | `SessionAdminCommandHandlerTest`, `AdminRestQueryIntegrationTest` | Unit + Integration |
| AC-AD-19 | Query system health returns all process statuses | `AdminHealthAggregatorTest`, `AdminRestControllerTest`, `AdminRestQueryIntegrationTest` | Unit + Integration |
| AC-AD-20 | Primary and standby apply at same sequence position | `AdminSequencerIntegrationTest` | Integration |
| AC-AD-21 | Admin command timeout when target unavailable | `SocketAdminTransportTest`, `AdminRestControllerTest` | Unit |
| AC-AD-22 | Concurrent halt: first succeeds, second returns INVALID_STATE | `AdminConcurrentCommandIntegrationTest` | Integration |
| AC-AD-23 | Admin crash: no impact on trading | Not directly testable (architectural guarantee; covered by constitution review) | Design |
| AC-AD-24 | All commands produce structured audit log entries | `AdminCommandLoggerTest`, `AdminCommandRouterTest` | Unit |
| AC-AD-25 | Topology A: direct method calls | `InProcessAdminTransportTest`, `AdminTopologyAWiringTest` | Unit + Integration |
| AC-AD-26 | Kill switch for unknown session returns NOT_FOUND | `OrderManagerKillSwitchTest`, `AdminCommandProcessorTest` | Unit |
| AC-AD-27 | Halt during auction returns INVALID_STATE | `AdminCommandProcessorTest`, `InstrumentStateStoreTransitionTest` | Unit |
| AC-AD-28 | SBE encoding/decoding round-trip | `SbeAdminCommandCodecTest`, `SbeAdminResponseCodecTest` | Unit |
| AC-AD-29 | Passive standby rejects state-changing commands (NOT_LEADER) | `SocketAdminTransportTest`, `AdminStandbyFencingIntegrationTest` | Unit + Integration |
| AC-AD-30 | Passive standby serves read-only queries | `AdminStandbyFencingIntegrationTest` | Integration |

**AC-AD-23 note:** This criterion is an architectural guarantee (admin process is stateless). It is satisfied by design review and the constitution's layer isolation laws rather than a functional test. A smoke test that starts the admin process and kills it while trading is simulated (using existing matching unit tests) can be added in a follow-up iteration.

---

## Test Configuration

### Spring Boot Test Config (`src/test/resources/application-test.yml`)

```yaml
market:
  admin:
    enabled: true
    fix:
      port: 0            # ephemeral port for tests
      authorized-comp-ids:
        - sender-comp-id: ADMIN
          target-comp-id: MARKET_ADMIN
    rest:
      port: 0
      bind-address: "127.0.0.1"
    transport:
      type: IN_PROCESS
      timeout-ms: 200    # short timeout for failure-path tests
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
  topology: SINGLE_PROCESS
```

### H2 usage

Admin tests do not require a database. The `InstrumentRegistry` (admin-side symbol → id lookup) is populated from the `instruments` config list. No H2 in-memory database is needed for Feature 021 tests.

### Test lifecycle

- `AdminFIXSessionIntegrationTest`: QFJ acceptor and initiator are started in `@BeforeAll` and stopped in `@AfterAll`; each test method uses a fresh QFJ initiator session state.
- `SocketAdminTransportTest`: listener socket is started and stopped per test method (`@BeforeEach`/`@AfterEach`) to guarantee port availability.
- `AdminConcurrentCommandIntegrationTest`: uses `CountDownLatch` to synchronize the two competing threads; test timeout is set to 5 seconds via `@Timeout`.

### Tags and filtering

| Tag | Test classes | Purpose |
|-----|-------------|---------|
| `@Tag("unit")` | All `*Test` classes without `Integration` or `Wiring` | Fast, no I/O — run on every commit |
| `@Tag("integration")` | All `*IntegrationTest` and `*WiringTest` classes | Require network sockets — run in CI per-PR |
| `@Tag("benchmark")` | All JMH benchmark classes | Run on dedicated benchmark jobs only |

---

## Gaps and Risks

### Gap: Feature 016 dependency

`AdminCommandProcessorTest` and `InstrumentStateStoreTransitionTest` depend on a working `InstrumentStateStore` with the Feature 016 state transition table. If Feature 016 is not yet implemented, those tests must use a stub `InstrumentStateStore` that hard-codes the AD-13 valid-transition table. This is acceptable as an interim measure; the stub must be replaced once Feature 016 is implemented.

**Mitigation:** Create `StubInstrumentStateStore` in the test source set of `market-matching`. When Feature 016 lands, remove the stub and verify tests still pass against the real implementation.

### Gap: Feature 027 dependency for `QUERY_SESSION_DETAIL`

AC-AD-18 requires rate limit utilization in the session detail query. Until Feature 027 (Rate Limiting) is implemented, `SessionAdminCommandHandler` returns placeholder values (`rateLimitUtilization: null`). The test for AC-AD-18 must accept the placeholder and document this in the test name:

```java
@Test
@Disabled("Rate limit fields placeholder until Feature 027 is implemented")
void querySessionDetail_returnsRateLimitUtilization_feature027Prerequisite() { ... }
```

### Gap: AC-AD-22 concurrency test fragility

The concurrent-halt test relies on timing to ensure both commands actually race. If the first command completes before the second is submitted, the second will always see `INVALID_STATE` for the wrong reason (state already changed rather than transport serialization). The test must use a `CountDownLatch` inside the stub handler to guarantee the race window.

### Gap: AC-AD-20 standby consistency (Chronicle Queue dependency)

The full standby consistency test (primary and standby apply at the same sequence position) requires Chronicle Queue and two running matching processes. This is out of scope for Topology A unit/integration tests. `AdminSequencerIntegrationTest` verifies the sequencer assigns sequence numbers to admin commands; the standby-application invariant is tested via `AdminStandbyFencingIntegrationTest` using only the `MdSbeInstrumentRouter` → `AdminCommandProcessor` path with a mock lease. A full end-to-end Topology B/C test is deferred to the persistence/HA integration test suite (Feature 009/012).

### Risk: QuickFIX/J test session overhead

`AdminFIXSessionIntegrationTest` starts a real QFJ acceptor and initiator. QFJ initializes file-based session state stores by default. Tests must configure QFJ with `MemoryStoreFactory` and `NullLogFactory` in the test settings file to avoid file I/O overhead and state leakage between test runs.

### Risk: SBE generated sources

`SbeAdminCommandCodecTest` and `SbeAdminResponseCodecTest` depend on SBE-generated classes (`SbeAdminCommandEncoder`, etc.). These classes are produced during the `generate-sources` Maven phase. If the schema has not been updated with the new AdminCommand (templateId=7) and AdminResponse (templateId=8) messages before the tests are added, the test classes will not compile. The schema changes described in the tech design document must land in the same commit as the test classes.
