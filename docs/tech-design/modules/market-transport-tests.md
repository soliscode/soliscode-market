# Test Design: market-transport

> Source: `docs/tech-design/modules/market-transport.md`, `docs/tech-design/reference/build-and-test.md`, `docs/tech-design/reference/java-conventions.md`, `docs/tech-design/reference/framework-patterns.md`, `docs/system-design/system/constitution.md`, ADR-001, ADR-004
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Test Class | Package | Category | Tests | Purpose |
|------------|---------|----------|-------|---------|
| `InProcessTransportTest` | `com.soliscode.market.transport.inprocess` | unit | 18 | Core send/poll/drain contract for JCTools queue transport |
| `InProcessTransportFactoryTest` | `com.soliscode.market.transport.inprocess` | unit | 5 | Factory validation: capacity enforcement, mode selection |
| `FrameCodecTest` | `com.soliscode.market.transport.frame` | unit | 8 | Length-prefix header read/write, partial-read edge cases |
| `SbeCodecMatchingCommandTest` | `com.soliscode.market.transport.codec.sbe` | unit | 14 | Encode/decodeCommand round-trip for all `MatchingCommand` fields |
| `SbeCodecMatchingEventTest` | `com.soliscode.market.transport.codec.sbe` | unit | 10 | Encode/decode round-trip for all `MatchingEvent` fields |
| `SbeCodecBookChangedTest` | `com.soliscode.market.transport.codec.sbe` | unit | 8 | Variable-depth `BookChanged` encode/decode; boundary depths (0 levels, max levels) |
| `SbeCodecPriceReferenceTest` | `com.soliscode.market.transport.codec.sbe` | unit | 6 | `PriceReference` encode/decode round-trip; field value boundaries |
| `FlyweightMatchingCommandTest` | `com.soliscode.market.transport.codec.sbe` | unit | 10 | Flyweight delegates to decoder; validity window; field ordering |
| `FlyweightMatchingEventTest` | `com.soliscode.market.transport.codec.sbe` | unit | 8 | Flyweight delegates to decoder; validity window |
| `TextCodecMatchingCommandTest` | `com.soliscode.market.transport.codec.text` | unit | 10 | Key=value encode/decode round-trip; missing fields; malformed input |
| `TextCodecMatchingEventTest` | `com.soliscode.market.transport.codec.text` | unit | 8 | Key=value encode/decode round-trip for `MatchingEvent` |
| `MutableMatchingCommandTest` | `com.soliscode.market.transport.inprocess` | unit | 7 | Fluent builder; reset() zeroes all fields; accessor consistency |
| `MutableMatchingEventTest` | `com.soliscode.market.transport.inprocess` | unit | 6 | Fluent builder; reset() zeroes all fields |
| `MutableBookChangedTest` | `com.soliscode.market.transport.inprocess` | unit | 7 | Pre-allocated arrays; setBidLevel/setAskLevel; reset(); depth boundary |
| `SocketTransportSendReceiveTest` | `com.soliscode.market.transport.socket` | integration | 12 | TCP send/poll/drain over loopback with SbeCodec and TextCodec |
| `SocketTransportServerClientTest` | `com.soliscode.market.transport.socket` | integration | 8 | Server accept, client connect, multi-connection lifecycle |
| `SocketTransportErrorHandlingTest` | `com.soliscode.market.transport.socket` | integration | 9 | Malformed frames, max-frame-size exceeded, connection loss |
| `DurableTransportTest` | `com.soliscode.market.transport.durable` | unit | 10 | Persist-before-forward contract; SBE encoding of persisted log; close flush |
| `HighPerfTransportConstructionTest` | `com.soliscode.market.transport.highperf` | unit | 5 | TextCodec rejection; buffer pre-allocation; backpressure return code |
| `SbeCodecEncodeBenchmark` | `com.soliscode.market.transport.codec.sbe` | perf | 4 | `SbeCodec` encode/decode throughput and allocation profile |
| `InProcessTransportBenchmark` | `com.soliscode.market.transport.inprocess` | perf | 2 | MPSC and SPSC queue throughput baseline |

---

## Fixtures and Builders

### `MatchingCommandFixture`

**Purpose:** Builds `MutableMatchingCommand` instances with sensible defaults for all fields; allows per-field overrides.
**Used by:** `SbeCodecMatchingCommandTest`, `TextCodecMatchingCommandTest`, `FlyweightMatchingCommandTest`, `InProcessTransportTest`, `DurableTransportTest`, `SocketTransportSendReceiveTest`

**Key methods:**
- `newOrder()` — commandType=1, sessionId=42, instrumentId=1, orderId=2814749767106560L, side=0 (BUY), orderType=0 (LIMIT), accountId=100, firmId=1, price=15000000L, quantity=100, displayQuantity=0, minQuantity=0, stopPrice=0
- `cancel(long orderId)` — commandType=2, all other fields as above with specified orderId
- `cancelReplace()` — commandType=3 with updated price and quantity
- `cancelAll(int sessionId)` — commandType=4
- `withPrice(long price)` — overrides price on the default new-order template
- `withStopPrice(long stopPrice)` — for stop/stop-limit orders
- `withMinQuantity(long minQty)` — for minimum quantity orders
- `withMaxValues()` — sets all long fields to `Long.MAX_VALUE`, all int fields to `Integer.MAX_VALUE` (boundary test)
- `withZeroValues()` — sets all numeric fields to zero (boundary test)

### `MatchingEventFixture`

**Purpose:** Builds `MutableMatchingEvent` instances for encode/decode and transport tests.
**Used by:** `SbeCodecMatchingEventTest`, `TextCodecMatchingEventTest`, `FlyweightMatchingEventTest`, `InProcessTransportTest`, `SocketTransportSendReceiveTest`

**Key methods:**
- `execReport(long orderId, int execType)` — eventType=1 with fill fields
- `partialFill(long orderId, long fillPrice, long fillQty)` — execType=1, sets leavesQty and cumQty
- `fullFill(long orderId, long fillPrice, long qty)` — execType=2, leavesQty=0
- `cancelled(long orderId)` — execType=3, fillQty=0
- `rejected(long orderId)` — execType=4
- `withMaxValues()` — all long fields at `Long.MAX_VALUE`

### `BookChangedFixture`

**Purpose:** Builds `MutableBookChanged` instances with configurable depth levels.
**Used by:** `SbeCodecBookChangedTest`, `MutableBookChangedTest`

**Key methods:**
- `singleLevel(int instrumentId, long bidPx, long bidQty, long askPx, long askQty)` — depth=1
- `fiveLevels(int instrumentId)` — builds a 5-level book with synthetic prices
- `emptyBook(int instrumentId)` — bidLevelCount=0, askLevelCount=0
- `asymmetric(int instrumentId, int bidLevels, int askLevels)` — different depth on each side

### `DirectBufferFixture`

**Purpose:** Allocates pre-sized `ByteBuffer` and Agrona `UnsafeBuffer` pairs for codec tests; provides clean buffers between tests.
**Used by:** `SbeCodecMatchingCommandTest`, `SbeCodecMatchingEventTest`, `SbeCodecBookChangedTest`, `SbeCodecPriceReferenceTest`, `FlyweightMatchingCommandTest`, `FlyweightMatchingEventTest`

**Key methods:**
- `commandBuffer()` — returns 128-byte `ByteBuffer` sufficient for one `MatchingCommand`
- `eventBuffer()` — returns 64-byte `ByteBuffer` sufficient for one `MatchingEvent`
- `largeBuffer(int size)` — configurable size for stress tests
- `filledBuffer(int size, byte value)` — pre-filled buffer to detect stale-byte bugs

---

## Unit Tests

### `InProcessTransportTest`

**Tests:** `InProcessTransport<MutableMatchingCommand, MutableMatchingEvent>`
**Mocks:** none (uses real JCTools queues with `MutableMatchingCommand`/`MutableMatchingEvent` fixtures)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_offerAndPollCommand_when_spscMode` | Single producer sends a command; consumer polls it | `send()` returns true; `pollCommand()` returns same object reference |
| `should_offerAndPollCommand_when_mpscMode` | Single producer sends a command via MPSC queue | Same reference returned; `poll()` returns null on event queue |
| `should_returnFalse_when_commandQueueFull` | Offer until queue at capacity (N+1 offers) | N-th offer returns true; N+1-th offer returns false |
| `should_returnNull_when_commandQueueEmpty` | `pollCommand()` on empty transport | Returns null without throwing |
| `should_sendEventAndPoll_when_consumerSendsEvent` | Consumer calls `sendEvent()`; producer-side calls `poll()` | Returned event is same object reference |
| `should_returnFalse_when_eventQueueFull` | Fill event queue then offer one more | Extra offer returns false |
| `should_drainAllEvents_when_limitExceedsDepth` | Three events enqueued; `drain(handler, 10)` called | Handler called exactly 3 times; returns 3 |
| `should_drainUpToLimit_when_limitLessThanDepth` | Five events enqueued; `drain(handler, 2)` called | Handler called exactly 2 times; 3 events remain |
| `should_returnFalse_on_send_when_closed` | `close()` then `send()` | Returns false immediately; no NPE |
| `should_returnNull_on_poll_when_closed` | `close()` then `poll()` | Returns null immediately |
| `should_returnNull_on_pollCommand_when_closed` | `close()` then `pollCommand()` | Returns null immediately |
| `should_beIdempotent_when_closedTwice` | `close()` twice | No exception; all subsequent operations return false/null |
| `should_acceptPowerOfTwoCapacity_when_constructing` | Construct with capacity=64, 128, 1024, 4096 | All succeed without exception |
| `should_isolateCommandAndEventQueues` | Send command and event simultaneously | Command polled via `pollCommand()`; event polled via `poll()`; no cross-contamination |
| `should_preserveOrderFifo_when_multipleCommandsSent` | Send 10 commands; poll 10 | Returned in same FIFO order |
| `should_returnZero_from_drain_when_queueEmpty` | `drain(handler, 5)` on empty transport | Returns 0; handler never called |
| `should_notAllocate_when_sendAndPollOnHotPath` | 1,000 send/poll cycles after warmup | No heap allocation detected (via `HeapAllocationInstrumentor` or `jol`) |
| `should_handleCapacityOf1_when_minimalQueue` | Construct with capacity=1; offer, then offer again | Second offer returns false; after poll, next offer succeeds |

### `InProcessTransportFactoryTest`

**Tests:** `InProcessTransportFactory`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_createMpscTransport_when_createMpscCalled` | `factory.createMpsc()` | Returns `InProcessTransport` with MPSC command queue |
| `should_createSpscTransport_when_createSpscCalled` | `factory.createSpsc()` | Returns `InProcessTransport` with SPSC command queue |
| `should_throwException_when_capacityNotPowerOfTwo` | Construct factory with capacity=100 | `IllegalArgumentException` thrown |
| `should_acceptAllPowerOfTwoCapacities` | Construct factory with 1, 2, 4, …, 65536 | All succeed; each created transport has correct capacity |
| `should_useConfiguredCapacity_when_creating` | Factory with capacity=64; create transport; fill to 64; verify 65th fails | Transport enforces the configured capacity |

### `FrameCodecTest`

**Tests:** `FrameCodec`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_writePayloadSize_when_writeHeaderCalled` | `writeHeader(buffer, 72)` | Buffer position 0 contains big-endian int 72 |
| `should_readPayloadSize_when_headerPresent` | Buffer has 4 bytes containing int 72; `readHeader()` called | Returns 72 |
| `should_returnNegativeOne_when_bufferHasFewerThan4Bytes` | Buffer with 3 bytes remaining; `readHeader()` called | Returns -1 |
| `should_readZeroPayloadSize_when_headerIsZero` | Buffer contains big-endian int 0 | Returns 0 (valid empty payload) |
| `should_writeMaxInt_when_maxPayloadSize` | `writeHeader(buffer, Integer.MAX_VALUE)` | `readHeader()` returns `Integer.MAX_VALUE` |
| `should_writeMinimumPayload_when_size1` | `writeHeader(buffer, 1)` | `readHeader()` returns 1 |
| `should_notAdvancePosition_when_writeHeader` | Check buffer position before and after `writeHeader()` | Position unchanged (writes at index 0 with absolute put) |
| `should_notAdvancePosition_when_readHeader` | Check buffer position before and after `readHeader()` | Position unchanged (reads at index 0 with absolute get) |

### `SbeCodecMatchingCommandTest`

**Tests:** `SbeCodec.encode()` and `SbeCodec.decodeCommand()` for `MatchingCommand`
**Mocks:** none (uses real SBE codec with pre-allocated buffers from `DirectBufferFixture`)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_encodeAndDecodeNewOrder_when_allFieldsPopulated` | Encode a newOrder fixture; decode; compare all fields | All 13 fields match exactly |
| `should_encodeAndDecodeCancel_when_commandType2` | commandType=2 encode/decode | `commandType()` returns 2; order fields preserved |
| `should_encodeAndDecodeMaxValues_when_longFieldsAtMaxLong` | Encode with all long fields = `Long.MAX_VALUE` | All long fields decode correctly (no sign truncation) |
| `should_encodeAndDecodeZeroValues_when_allFieldsZero` | Encode with all fields = 0 | All fields decode as 0 |
| `should_returnEncodedLength_of72Bytes` | Encode newOrder and check return value | Encoded length = 72 |
| `should_encodeAtOffset_when_nonZeroOffset` | Encode at offset=8 in a 128-byte buffer | Decode at same offset returns correct fields |
| `should_returnFlyweightNotCopy_when_decoding` | Decode; check returned type | Returned object is `FlyweightMatchingCommand` instance |
| `should_invalidateFlyweight_when_subsequentDecodeIsCalled` | Decode command A; store reference; decode command B; read from stored reference | Fields on stored reference now reflect command B (flyweight reuse contract) |
| `should_encodeSide0And1_when_buyAndSell` | Encode side=0 (BUY), decode; encode side=1 (SELL), decode | Decoded side values match encoded values |
| `should_encodeAllCommandTypes_when_1Through8` | Encode commandType 1–8 | Each decodes to the same value |
| `should_encodeAllOrderTypes_when_0Through5` | Encode orderType 0–5 | Each decodes correctly |
| `should_encodeNegativePrice_when_priceIsNegativeLong` | Encode price = -1L | Decodes to -1L |
| `should_encodeLargeOrderId_when_upperBitsSet` | orderId with upper 16 bits set (sessionId encoding) | Full 64-bit value survives encode/decode |
| `should_notAllocate_when_encodingAndDecoding` | 10,000 encode/decode cycles after warmup | No heap allocation in steady state |

### `SbeCodecMatchingEventTest`

**Tests:** `SbeCodec.encodeEvent()` and `SbeCodec.decode()` for `MatchingEvent`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_encodeAndDecodePartialFill_when_allFieldsPopulated` | Encode a partialFill fixture; decode; compare all fields | eventType, orderId, execType, fillPrice, fillQty, leavesQty, cumQty all match |
| `should_encodeAndDecodeFullFill_when_leavesQtyZero` | Encode fullFill; decode | leavesQty=0, cumQty equals original quantity |
| `should_encodeAndDecodeMaxValues_when_longFieldsAtMaxLong` | All long fields = `Long.MAX_VALUE` | All decode correctly |
| `should_returnEncodedLength_of44Bytes` | Encode event; check return value | Encoded length = 44 |
| `should_returnFlyweightNotCopy_when_decoding` | Decode returns `FlyweightMatchingEvent` | Correct runtime type |
| `should_invalidateFlyweight_when_subsequentDecodeIsCalled` | Decode event A; store reference; decode event B; read A's reference | Reflects event B (flyweight reuse) |
| `should_encodeAllEventTypes_when_1Through5` | Encode eventType 1–5; decode each | All decode to same value |
| `should_encodeAllExecTypes_when_0Through6` | Encode execType 0–6; decode each | All decode correctly |
| `should_encodeAtNonZeroOffset` | Encode at offset=4; decode at offset=4 | Fields match |
| `should_notAllocate_when_encodingAndDecoding` | 10,000 cycles after warmup | No heap allocation |

### `SbeCodecBookChangedTest`

**Tests:** `SbeCodec` BookChanged encode/decode
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_encodeAndDecodeSingleLevel_when_depth1` | `fiveLevels` fixture with 1 bid, 1 ask | instrumentId, bidLevelCount=1, askLevelCount=1, price/qty at level 0 all match |
| `should_encodeAndDecodeMultipleLevels_when_depth5` | 5 bid and 5 ask levels | All 10 levels' prices and quantities match |
| `should_encodeAndDecodeEmptyBook_when_zeroBidAskLevels` | bidLevelCount=0, askLevelCount=0 | Decodes without exception; level counts = 0 |
| `should_encodeAsymmetricBook_when_bidAndAskDepthDiffer` | 3 bid levels, 1 ask level | bidLevelCount=3, askLevelCount=1; all levels correct |
| `should_encodeInstrumentId_when_variousIds` | instrumentId=1, 100, `Integer.MAX_VALUE` | All decode correctly |
| `should_encodeMaxPriceAndQty_when_longMaxValue` | All price/qty fields at `Long.MAX_VALUE` | All decode correctly |
| `should_preserveLevelOrder_when_encodingMultipleLevels` | 5 levels with strictly ascending prices | Decoded levels in same order |
| `should_notAllocate_when_encodingAndDecoding` | 10,000 cycles after warmup | No heap allocation |

### `SbeCodecPriceReferenceTest`

**Tests:** `SbeCodec` `PriceReference` encode/decode
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_encodeAndDecodeAllFields_when_typicalValues` | Encode instrumentId=1, bestBidPrice=14990000, bestAskPrice=15010000 | All three fields match |
| `should_encodeMaxValues_when_longMaxValue` | bestBidPrice and bestAskPrice at `Long.MAX_VALUE` | Decode correctly |
| `should_encodeZeroValues_when_allZero` | All fields=0 | Decode as 0 |
| `should_returnEncodedLength_of24Bytes` | Check return value of encode | Returns 24 |
| `should_encodeAtOffset_when_nonZeroOffset` | Encode at offset=16 | Decode at same offset returns correct fields |
| `should_notAllocate_when_encodingAndDecoding` | 10,000 cycles after warmup | No heap allocation |

### `FlyweightMatchingCommandTest`

**Tests:** `FlyweightMatchingCommand`
**Mocks:** `SbeMatchingCommandDecoder` (Mockito mock to control return values)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_delegateCommandType_when_accessorCalled` | Mock returns 3; read `commandType()` | Returns 3 |
| `should_delegateSessionId_when_accessorCalled` | Mock returns 42; read `sessionId()` | Returns 42 |
| `should_delegateInstrumentId_when_accessorCalled` | Mock returns 1; read `instrumentId()` | Returns 1 |
| `should_delegateOrderId_when_accessorCalled` | Mock returns large long; read `orderId()` | Returns same long |
| `should_delegateSide_when_accessorCalled` | Mock returns 1 (SELL); read `side()` | Returns 1 |
| `should_delegatePrice_when_accessorCalled` | Mock returns 15000000L; read `price()` | Returns same value |
| `should_delegateStopPrice_when_accessorCalled` | Mock returns 14800000L; read `stopPrice()` | Returns same value |
| `should_delegateQuantity_when_accessorCalled` | Mock returns 500L; read `quantity()` | Returns 500 |
| `should_delegateDisplayQuantity_when_accessorCalled` | Mock returns 100L; read `displayQuantity()` | Returns 100 |
| `should_delegateMinQuantity_when_accessorCalled` | Mock returns 50L; read `minQuantity()` | Returns 50 |

### `FlyweightMatchingEventTest`

**Tests:** `FlyweightMatchingEvent`
**Mocks:** `SbeMatchingEventDecoder` (Mockito mock)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_delegateEventType_when_accessorCalled` | Mock returns 1; read `eventType()` | Returns 1 |
| `should_delegateOrderId_when_accessorCalled` | Mock returns large long; read `orderId()` | Returns same value |
| `should_delegateExecType_when_accessorCalled` | Mock returns 2 (FILL); read `execType()` | Returns 2 |
| `should_delegateFillPrice_when_accessorCalled` | Mock returns 15000000L; read `fillPrice()` | Returns same value |
| `should_delegateFillQuantity_when_accessorCalled` | Mock returns 100L; read `fillQuantity()` | Returns 100 |
| `should_delegateLeavesQuantity_when_accessorCalled` | Mock returns 0L; read `leavesQuantity()` | Returns 0 |
| `should_delegateCumulativeQuantity_when_accessorCalled` | Mock returns 200L; read `cumulativeQuantity()` | Returns 200 |
| `should_reflectNewDecoder_when_wrappedWithNewDecoder` | Wrap decoder A, read; wrap decoder B, read | Second read reflects decoder B values |

### `TextCodecMatchingCommandTest`

**Tests:** `TextCodec.encode()` and `TextCodec.decodeCommand()`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_encodeAllFields_when_newOrderCommand` | Encode newOrder; check encoded string | Contains all 13 key=value pairs in `key=value|key=value` format |
| `should_decodeAllFields_when_validEncodedString` | Decode the wire example from the design doc | All 13 fields correct |
| `should_roundTrip_when_encodeAndDecode` | Encode then decode | All fields identical |
| `should_roundTrip_when_cancelCommand` | commandType=2, encode then decode | commandType() returns 2 |
| `should_roundTrip_when_maxValues` | Encode with `Long.MAX_VALUE` fields; decode | All long fields preserved as strings |
| `should_roundTrip_when_negativeValues` | Encode price=-1L; decode | price() returns -1L |
| `should_returnMutableMatchingCommand_when_decoding` | Decode returns `MutableMatchingCommand` | Correct runtime type |
| `should_reuseDecodeTarget_when_decodingTwice` | Decode command A; store reference; decode command B; read A | Same object reference but with B's values (reuse contract) |
| `should_encodeFieldsInExpectedOrder` | Encode and check first two fields in output | Output starts with `commandType=` |
| `should_throw_when_requiredFieldMissing` | Decode a string missing `commandType` field | `IllegalArgumentException` or equivalent thrown |

### `TextCodecMatchingEventTest`

**Tests:** `TextCodec.encodeEvent()` and `TextCodec.decode()`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_encodeAllFields_when_partialFillEvent` | Encode partialFill fixture | Contains all 7 key=value pairs |
| `should_decodeAllFields_when_validEncodedString` | Decode a valid event wire string | All 7 fields correct |
| `should_roundTrip_when_encodeAndDecode` | Encode then decode | All fields identical |
| `should_roundTrip_when_maxValues` | Encode with `Long.MAX_VALUE` fields | All preserved |
| `should_returnMutableMatchingEvent_when_decoding` | Decode returns `MutableMatchingEvent` | Correct runtime type |
| `should_reuseDecodeTarget_when_decodingTwice` | Decode event A, decode event B, read from A's reference | Reflects B's values (reuse contract) |
| `should_throw_when_requiredFieldMissing` | Decode string missing `eventType` | Exception thrown |
| `should_roundTrip_when_zeroValues` | Encode zeros; decode | All fields decode as 0 |

### `MutableMatchingCommandTest`

**Tests:** `MutableMatchingCommand`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnFluentBuilder_when_setterCalled` | `cmd.commandType(1).sessionId(2)` | Returns same instance; fields set |
| `should_readBackAllFields_when_allSet` | Set all 13 fields; read all back | All values match |
| `should_zeroAllFields_when_reset` | Set all fields; call `reset()`; read all | All fields return 0 |
| `should_implementMatchingCommandInterface` | Assign to `MatchingCommand` reference | Compiles; all accessor methods accessible |
| `should_setAndReadNegativeLongFields` | price = Long.MIN_VALUE | Reads back correctly |
| `should_setAndReadMaxLongFields` | All long fields = `Long.MAX_VALUE` | All read back correctly |
| `should_initialiseAllFieldsToZero_when_constructed` | New instance, read all fields | All return 0 without explicit set |

### `MutableMatchingEventTest`

**Tests:** `MutableMatchingEvent`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnFluentBuilder_when_setterCalled` | `event.eventType(1).orderId(99L)` | Returns same instance; fields set |
| `should_readBackAllFields_when_allSet` | Set all 7 fields; read all back | All values match |
| `should_zeroAllFields_when_reset` | Set all fields; call `reset()`; read all | All fields return 0 |
| `should_implementMatchingEventInterface` | Assign to `MatchingEvent` reference | Compiles; all accessors work |
| `should_setAndReadMaxValues` | All long fields at `Long.MAX_VALUE` | All read back correctly |
| `should_initialiseAllFieldsToZero_when_constructed` | New instance, read all fields | All return 0 |

### `MutableBookChangedTest`

**Tests:** `MutableBookChanged`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_allocateArraysAtConstruction_when_maxDepthSet` | Construct with maxDepth=5 | Internal arrays have length 5; no NPE on `bidPrice(0)` |
| `should_setBidLevel_when_setterCalled` | `setBidLevel(2, 14000000L, 500L)` | `bidPrice(2)` and `bidQuantity(2)` return correct values |
| `should_setAskLevel_when_setterCalled` | `setAskLevel(1, 15010000L, 200L)` | `askPrice(1)` and `askQuantity(1)` return correct values |
| `should_setLevelCounts_when_populating` | Set 3 bid levels and 2 ask levels, update counts | `bidLevelCount()` = 3, `askLevelCount()` = 2 |
| `should_resetLevelCounts_when_resetCalled` | Populate; call `reset()` | `bidLevelCount()` = 0, `askLevelCount()` = 0 |
| `should_preserveArraysAfterReset_when_resetCalled` | Reset does not set array elements to zero | Arrays retain old values (caller must not rely on reset clearing arrays) |
| `should_throwException_when_levelIndexOutOfBounds` | `setBidLevel(maxDepth, ...)` | `ArrayIndexOutOfBoundsException` |

### `DurableTransportTest`

**Tests:** `DurableTransport`
**Mocks:** `Transport<MatchingCommand, MatchingEvent>` inner transport (Mockito mock); `ExcerptAppender` (Mockito mock via Chronicle Queue fake)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_persistBeforeForward_when_sendCalled` | Send one command | Appender write occurs before `inner.send()` is invoked (verified via mock invocation order) |
| `should_forwardCommand_when_sendCalled` | Send one command | `inner.send()` called exactly once with same command |
| `should_encodePersistWithSbeCodec_when_sendCalled` | Capture bytes written to appender; decode with SbeCodec | Decoded command matches sent command |
| `should_returnInnerResult_when_innerSendReturnsFalse` | Configure inner mock to return false | `durableTransport.send()` returns false |
| `should_returnInnerResult_when_innerSendReturnsTrue` | Configure inner mock to return true | Returns true |
| `should_delegatePoll_when_pollCalled` | Configure inner mock to return event | `poll()` returns same event from inner |
| `should_returnNull_when_innerPollReturnsNull` | Inner mock returns null | Returns null |
| `should_notPersistOnPoll_when_pollCalled` | Call `poll()` | Appender is never called (persistence is send-only) |
| `should_closeInnerAndFlushAppender_when_closeCalled` | Call `close()` | Inner transport `close()` called; appender resources released |
| `should_notForward_when_persistFails` | Appender throws exception | Inner `send()` not called; exception propagates |

### `HighPerfTransportConstructionTest`

**Tests:** `HighPerfTransport` construction-time validations
**Mocks:** `Publication` and `Subscription` (Mockito mocks; no real Aeron MediaDriver)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_throwException_when_textCodecProvided` | Construct `HighPerfTransport` with `TextCodec` | `IllegalArgumentException` with descriptive message |
| `should_succeed_when_sbeCodecProvided` | Construct with real `SbeCodec` instance | No exception |
| `should_preallocateSendBuffer_when_constructed` | Construct with maxFrameSize=4096 | Send buffer is non-null; subsequent `send()` does not allocate |
| `should_returnFalse_when_publicationBackPressured` | Mock `Publication.offer()` to return `Publication.BACK_PRESSURED` | `send()` returns false |
| `should_returnFalse_when_publicationNotConnected` | Mock `Publication.offer()` to return `Publication.NOT_CONNECTED` | `send()` returns false |

---

## Integration Tests

### `SocketTransportSendReceiveTest`

**Scope:** `SocketTransportServer` + `SocketTransportClient` + `SocketTransport` + `SbeCodec` / `TextCodec` over loopback TCP.
**Setup:** Each test binds a `SocketTransportServer` on a random local port; client connects; both sides hold `SocketTransport` instances; server and client are shut down in `@AfterEach`.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_sendAndReceiveCommand_when_sbeCodecUsed` | Client sends newOrder command via SBE | Server-side `poll()` returns decoded command; all fields match |
| `should_sendAndReceiveEvent_when_sbeCodecUsed` | Server sends partialFill event | Client-side `poll()` returns decoded event; all fields match |
| `should_sendAndReceiveCommand_when_textCodecUsed` | Client sends newOrder via TextCodec | Server-side `poll()` returns decoded command; all fields match |
| `should_sendAndReceiveMultipleCommands_when_drainCalled` | Client sends 5 commands | Server `drain(handler, 10)` called; handler invoked 5 times in FIFO order |
| `should_returnNull_when_noDataAvailable` | `poll()` called on server before any send | Returns null |
| `should_sendMaxSizeFrame_when_frameAtMaxFrameSize` | Encode using buffer exactly at `max-frame-size` | Received without truncation |
| `should_returnFalse_when_channelClosed` | Close server connection; attempt client send | `send()` returns false |
| `should_drainPartially_when_limitLessThanAvailable` | 10 events queued; `drain(handler, 3)` | Handler called 3 times; returns 3 |
| `should_sendBothDirections_when_bidirectional` | Client sends command; server sends event | Both arrive correctly |
| `should_handleRapidSuccessiveFrames_when_100Commands` | Client sends 100 commands back-to-back | All 100 received in correct order |
| `should_handleLargePayload_when_booKChangedEncoded` | Send a 5-level `BookChanged` payload | Received and decoded correctly |
| `should_sendCommandAndEventConcurrently_when_parallelThreads` | Two threads send simultaneously on different transports | Both receive correctly; no data corruption |

### `SocketTransportServerClientTest`

**Scope:** `SocketTransportServer` lifecycle and multi-connection management.
**Setup:** Server binds on random port; each test connects one or more clients.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_fireConnectionHandler_when_clientConnects` | Client connects to server | `onConnection()` callback called with non-null `SocketTransport` |
| `should_fireConnectionHandlerForEachClient_when_multipleClientsConnect` | Three clients connect sequentially | Callback invoked three times; each with distinct transport |
| `should_closeAllConnections_when_serverClosed` | Server `close()` called with active connections | All connected `SocketTransport` instances are effectively closed |
| `should_acceptNewConnection_after_previousDisconnect` | Client connects, disconnects, new client connects | Second connection accepted without restart |
| `should_notAcceptConnections_when_serverClosed` | `close()` then connect attempt | Connection refused |
| `should_bindOnRandomAvailablePort_when_port0Used` | Bind on port 0 | Server starts; port assigned by OS; client can connect to the assigned port |
| `should_throwException_when_portAlreadyInUse` | Bind two servers on the same port | Second `start()` throws `IOException` |
| `should_startDaemonThread_when_selectorLoopStarted` | `start()` then check selector thread | Selector thread is daemon; will not prevent JVM shutdown |

### `SocketTransportErrorHandlingTest`

**Scope:** `SocketTransport` error path behaviour.
**Setup:** Server + client over loopback; errors injected by writing raw bytes to the underlying channel.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_returnNull_when_malformedSbeFrameReceived` | Write a valid length header but corrupt SBE payload bytes | Server `poll()` returns null; `transport.decode.errors` counter incremented |
| `should_continueReading_when_malformedFrameFollowedByGoodFrame` | Bad frame then good frame | Good frame decoded correctly after bad frame discarded |
| `should_rejectFrame_when_payloadExceedsMaxFrameSize` | Write length header with value > `max-frame-size` | Frame rejected; connection closed |
| `should_returnNull_when_channelClosedMidRead` | Close remote channel while read pending | `poll()` returns null; no exception thrown to caller |
| `should_returnFalse_when_channelClosedMidWrite` | Close remote channel; attempt `send()` | Returns false; `transport.connection.lost` counter incremented |
| `should_drainRemainingFrames_when_channelClosedAfterWrites` | 5 frames written; then channel closed | All 5 frames receivable before null returned |
| `should_notThrowException_when_decodeErrorOnEventPath` | Corrupt event payload sent to client | No uncaught exception; error counter incremented |
| `should_incrementDecodeErrorCounter_when_malformedFrame` | Inject malformed frame | `transport.decode.errors` Agrona counter is 1 after the event |
| `should_incrementConnectionLostCounter_when_peerDisconnects` | Peer TCP RST | `transport.connection.lost` counter incremented |

---

## Performance Tests (JMH)

### `SbeCodecEncodeBenchmark`

**Target:** `SbeCodec.encode()` and `SbeCodec.decodeCommand()`
**Metric:** throughput (ops/sec) and average latency (ns/op)
**Baseline:** encode: > 10M ops/sec; decode: > 10M ops/sec; combined encode+decode: > 5M ops/sec

```java
@Benchmark
@BenchmarkMode(Mode.Throughput)
public int encodeMatchingCommand(BenchmarkState state) {
    return state.codec.encode(state.command, state.buffer, 0);
}

@Benchmark
@BenchmarkMode(Mode.Throughput)
public MatchingCommand decodeMatchingCommand(BenchmarkState state) {
    return state.codec.decodeCommand(state.buffer, 0);
}

@Benchmark
@BenchmarkMode(Mode.Throughput)
public MatchingCommand encodeAndDecodeRoundTrip(BenchmarkState state) {
    state.codec.encode(state.command, state.buffer, 0);
    return state.codec.decodeCommand(state.buffer, 0);
}

@Benchmark
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public MatchingCommand encodeDecodeLatencyNs(BenchmarkState state) {
    state.codec.encode(state.command, state.buffer, 0);
    return state.codec.decodeCommand(state.buffer, 0);
}
```

**State setup:** Pre-allocate one `SbeCodec`, one `MutableMatchingCommand` (newOrder fixture), one 128-byte `ByteBuffer`. No allocation inside `@Benchmark` methods.

**Allocation assertion:** Use JMH's `-prof gc` profiler; `norm.alloc` must be 0 B/op in steady state.

### `InProcessTransportBenchmark`

**Target:** `InProcessTransport.send()` + `pollCommand()` round-trip
**Metric:** throughput (ops/sec)
**Baseline:** MPSC mode single-producer: > 10M ops/sec; SPSC mode: > 15M ops/sec

```java
@Benchmark
@BenchmarkMode(Mode.Throughput)
public boolean mpscSendAndPoll(MpscState state) {
    state.transport.send(state.command);
    return state.transport.pollCommand() != null;
}

@Benchmark
@BenchmarkMode(Mode.Throughput)
public boolean spscSendAndPoll(SpscState state) {
    state.transport.send(state.command);
    return state.transport.pollCommand() != null;
}
```

**State setup:** Pre-allocate transport with capacity=4096, one `MutableMatchingCommand`. No allocation inside benchmark methods.

---

## Acceptance Criteria Coverage

The `market-transport` module does not have a standalone `requirements.md` — it implements ADR-004 and the N-0x NFRs from the constitution. The following table maps each architectural constraint to the test(s) that verify it.

| Constraint | Source | Test Class | Test Method(s) | Notes |
|------------|--------|-----------|----------------|-------|
| In-process transport passes objects by reference with no encoding | ADR-004 | `InProcessTransportTest` | `should_offerAndPollCommand_when_spscMode`, `should_offerAndPollCommand_when_mpscMode` | Same object reference returned from pollCommand |
| MPSC queue used for multiple-session → one-consumer direction | ADR-004, java-conventions | `InProcessTransportTest` | `should_returnFalse_when_commandQueueFull` (MPSC mode) | MPSC mode construction verified in `InProcessTransportFactoryTest` |
| SPSC queue used for single-consumer → single-session event direction | ADR-004 | `InProcessTransportTest` | `should_sendEventAndPoll_when_consumerSendsEvent` | |
| Queue capacity must be power of two | build-and-test.md | `InProcessTransportFactoryTest` | `should_throwException_when_capacityNotPowerOfTwo`, `should_acceptAllPowerOfTwoCapacities` | |
| Transport closes cleanly; send returns false after close | Transport contract | `InProcessTransportTest` | `should_returnFalse_on_send_when_closed`, `should_beIdempotent_when_closedTwice` | |
| SocketTransport uses length-prefixed frames | ADR-004, market-transport.md §4.3 | `SocketTransportSendReceiveTest`, `FrameCodecTest` | Multiple tests | Header = 4-byte big-endian length |
| Max-frame-size enforced; oversized frames rejected | market-transport.md §4.3 | `SocketTransportErrorHandlingTest` | `should_rejectFrame_when_payloadExceedsMaxFrameSize` | |
| Malformed frames are discarded; transport continues | market-transport.md §4.3 | `SocketTransportErrorHandlingTest` | `should_returnNull_when_malformedSbeFrameReceived`, `should_continueReading_when_malformedFrameFollowedByGoodFrame` | |
| HighPerfTransport rejects TextCodec | ADR-004, market-transport.md §4.6 | `HighPerfTransportConstructionTest` | `should_throwException_when_textCodecProvided` | |
| DurableTransport persists before forwarding | ADR-004, market-transport.md §4.7 | `DurableTransportTest` | `should_persistBeforeForward_when_sendCalled` | Invocation order verified via Mockito `InOrder` |
| DurableTransport always uses SBE for persistence log | market-transport.md §4.7 | `DurableTransportTest` | `should_encodePersistWithSbeCodec_when_sendCalled` | |
| SBE encode/decode is zero-allocation (N-03) | NFR N-03, constitution §3 | `SbeCodecMatchingCommandTest`, `SbeCodecMatchingEventTest`, `SbeCodecEncodeBenchmark` | `should_notAllocate_when_encodingAndDecoding`, JMH `norm.alloc=0` | |
| InProcessTransport hot-path is zero-allocation (N-03) | NFR N-03 | `InProcessTransportTest`, `InProcessTransportBenchmark` | `should_notAllocate_when_sendAndPollOnHotPath` | |
| Flyweight valid only until next decode call | market-transport.md §9 | `FlyweightMatchingCommandTest`, `FlyweightMatchingEventTest` | `should_invalidateFlyweight_when_subsequentDecodeIsCalled` | |
| SBE encoded MatchingCommand is 72 bytes | market-transport.md §8 | `SbeCodecMatchingCommandTest` | `should_returnEncodedLength_of72Bytes` | |
| SBE encoded MatchingEvent is 44 bytes | market-transport.md §8 | `SbeCodecMatchingEventTest` | `should_returnEncodedLength_of44Bytes` | |
| SBE encoded PriceReference is 24 bytes | market-transport.md §8 | `SbeCodecPriceReferenceTest` | `should_returnEncodedLength_of24Bytes` | |
| Mutable POJOs support reset() for object reuse | market-transport.md §9 | `MutableMatchingCommandTest`, `MutableMatchingEventTest`, `MutableBookChangedTest` | `should_zeroAllFields_when_reset`, `should_resetLevelCounts_when_resetCalled` | |
| TextCodec produces parseable key=value output | ADR-004 | `TextCodecMatchingCommandTest`, `TextCodecMatchingEventTest` | `should_roundTrip_when_encodeAndDecode`, `should_encodeAllFields_when_newOrderCommand` | |
| market-transport has no dependency on Spring or business modules | constitution §4, ADR-001 | Compile-time (Maven module graph) | n/a — enforced by Maven dependency declarations | Verified implicitly: no Spring imports; runtime tests use no Spring context |
| Transport metrics counters use Agrona (no allocation) | market-transport.md §6 | `SocketTransportErrorHandlingTest` | `should_incrementDecodeErrorCounter_when_malformedFrame`, `should_incrementConnectionLostCounter_when_peerDisconnects` | Counter type verification (Agrona `CountersManager` slot) |

---

## Test Configuration

```yaml
# src/test/resources/application-test.yml  (no Spring context needed; shown for reference only)
# Unit tests in market-transport do not start a Spring context.
# Integration tests allocate resources directly (random-port TCP servers).

# For SocketTransport integration tests:
market:
  transport:
    socket:
      max-frame-size: 8192
      send-buffer-size: 65536
      recv-buffer-size: 65536
      tcp-no-delay: true
  transport:
    in-process:
      queue-capacity: 4096
```

**JUnit 5 tags:**

```java
@Tag("unit")         // All unit tests (no I/O, no Spring, sub-millisecond)
@Tag("integration")  // SocketTransport tests (use loopback TCP; may need port)
@Tag("perf")         // JMH benchmarks (excluded from normal test runs)
```

**Maven Surefire configuration to run only unit tests in CI:**

```xml
<configuration>
  <groups>unit</groups>
</configuration>
```

**Maven Failsafe configuration to run integration tests in a separate phase:**

```xml
<configuration>
  <groups>integration</groups>
</configuration>
```

**JMH benchmark execution (after `mvn package`):**

```bash
java -jar market-transport/target/benchmarks.jar \
  -f 1 -wi 5 -i 10 \
  -prof gc \
  ".*SbeCodecEncode.*|.*InProcessTransport.*"
```

---

## Gaps and Risks

| Gap | Description | Mitigation |
|-----|-------------|------------|
| **Chronicle Queue in unit tests** | `DurableTransport` and `SequencerLogTransport` depend on Chronicle Queue, which requires file I/O and is heavyweight for unit tests. | Mock the `ExcerptAppender`/`ExcerptTailer` interfaces via Mockito in unit tests. Provide a dedicated `ChronicleQueueIntegrationTest` in a separate test class tagged `@Tag("integration")` that uses a temp directory (JUnit 5 `@TempDir`) to exercise the real Chronicle Queue code path. |
| **Aeron MediaDriver in tests** | `HighPerfTransport` requires a live Aeron `MediaDriver` for send/poll integration tests. Starting a real MediaDriver in CI is feasible but slow and requires native library availability. | The construction and backpressure unit tests in `HighPerfTransportConstructionTest` use mocked `Publication`/`Subscription` and cover the Java code paths. Full Aeron integration tests are deferred to a separate `HighPerfTransportAeronIntegrationTest` class marked `@Disabled` unless the environment has Aeron native libraries present (check via `@EnabledIf("aeronLibraryAvailable")`). |
| **Zero-allocation verification tooling** | JUnit 5 does not natively detect heap allocation. The `should_notAllocate_when_*` tests require an external tool (e.g., `jvm-alloc-rate-meter`, `ByteBuddy`-based `HeapAllocationInstrumentor`, or JMH `-prof gc`). | Use JMH `-prof gc` in the performance benchmark suite as the authoritative allocation check. Add a `@Disabled("requires JMH; run via benchmark JAR")` annotation on in-test allocation assertions that depend on external agents. Document the JMH invocation in the test class Javadoc. |
| **SBE generated sources in tests** | Tests for `FlyweightMatchingCommand` that mock `SbeMatchingCommandDecoder` depend on the generated class being on the classpath. The `generate-sources` Maven phase must run before tests compile. | This is enforced by the Maven lifecycle; document in module README that `mvn generate-sources` must be run before importing the project into an IDE. A `@BeforeAll` guard can detect absence of generated classes and `@Assumptions.assumeTrue()` to skip rather than fail. |
| **SocketTransport port allocation in CI** | Integration tests allocate loopback TCP ports. Port conflicts are possible in parallel CI environments. | Use port 0 (`SocketTransportServer` bound to port 0 lets the OS assign a free port); `SocketTransportServerClientTest.should_bindOnRandomAvailablePort_when_port0Used` already verifies this capability. All integration tests should use port 0. |
| **SequencerLogTransport and BookChangedLogTransport coverage** | These classes are Topology B/C only and require Chronicle Queue or Aeron. Their integration tests are not in scope for the standard test run. | Cover the Java code path (frame parsing logic, position tracking) with `SequencerLogTransportUnitTest` using mocked `ExcerptTailer`. End-to-end log write/read is covered by the Chronicle Queue integration test suite. |
