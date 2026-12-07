# Test Design: market-session

> Source: `docs/tech-design/modules/market-session.md`, `docs/system-design/components/session-layer/overview.md`, `docs/system-design/components/session-layer/domain-model.md`, `docs/system-design/features/005-fix-session/requirements.md`, `docs/system-design/features/008-cancel-on-disconnect/requirements.md`, `docs/system-design/features/004-pre-trade-checks/requirements.md`, `docs/system-design/features/020-kill-switch/requirements.md`, `docs/system-design/features/027-rate-limiting/requirements.md`, `docs/system-design/features/017-drop-copy/requirements.md`, `docs/system-design/features/014-session-ha/requirements.md`
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Test Class | Package | Category | Tests | Purpose |
|------------|---------|----------|-------|---------|
| `OrderIdEncodingTest` | `com.soliscode.market.session` | unit | 6 | orderId bit layout, sessionId extraction, negative orderId handling |
| `SessionIdAllocatorTest` | `com.soliscode.market.session` | unit | 8 | sessionId wrap-around, 0-skip, collision avoidance with live sessions and PendingCancelAll |
| `FIXTranslatorNewOrderTest` | `com.soliscode.market.session` | unit | 18 | NewOrderSingle translation: field extraction, enum mapping, orderId assignment, unknown symbol, Stop-IOC rejection |
| `FIXTranslatorCancelTest` | `com.soliscode.market.session` | unit | 8 | OrderCancelRequest: clOrdId lookup, unknown order, symbol mismatch, terminal status, pending replace |
| `FIXTranslatorCancelReplaceTest` | `com.soliscode.market.session` | unit | 10 | OrderCancelReplaceRequest: pendingReplace flag set, duplicate clOrdId rejection, field propagation |
| `PreTradeValidatorStepOrderTest` | `com.soliscode.market.session` | unit | 12 | Step ordering: first failure stops; each step fires before later steps |
| `PreTradeValidatorKillSwitchTest` | `com.soliscode.market.session` | unit | 8 | Kill switch step 0: session/firm/account block; cancel exemption |
| `PreTradeValidatorPriceTest` | `com.soliscode.market.session` | unit | 20 | P-1 tick size, P-2 absolute bounds, P-3 price band (LAST_TRADE and BEST_OPPOSITE reference), P-4 positive price guard |
| `PreTradeValidatorQuantityTest` | `com.soliscode.market.session` | unit | 14 | Q-1 through Q-5: min/max qty, lot size, MinQty, DisplayQty |
| `PreTradeValidatorTimeTest` | `com.soliscode.market.session` | unit | 10 | T-1 staleness, T-2 future skew, T-3 trading hours, T-4 GTD expiry |
| `PreTradeValidatorInstrumentStateTest` | `com.soliscode.market.session` | unit | 14 | I-1 trading states, I-2 order type compatibility per phase; TM-1 mode check |
| `PreTradeValidatorParticipantTest` | `com.soliscode.market.session` | unit | 10 | A-1 suspension, A-2 symbol allowlist, cancel exemption from suspension |
| `PreTradeValidatorRateLimitTest` | `com.soliscode.market.session` | unit | 6 | Step 11 integration with RateLimitChecker; a cancel consumes no token at its default weight; max resting orders |
| `ExecutionReportBuilderTest` | `com.soliscode.market.session` | unit | 22 | SBE-to-FIX ExecType mapping, OrdStatus derivation, fill tracking, AvgPx computation, duplicate filter, pendingReplace clearing |
| `TradeCaptureReportBuilderTest` | `com.soliscode.market.session` | unit | 10 | MsgType=AE construction, NoSides group, TradeReportID, TransType mapping, both-side field population |
| `OrderContextStoreTest` | `com.soliscode.market.session` | unit | 12 | put/get/lookupByClOrdId, updateClOrdId atomicity, isClOrdIdUsed retention, countNonTerminal, index pruning |
| `DuplicateEventFilterTest` | `com.soliscode.market.session` | unit | 10 | Accept/discard by eventSeqNo, multi-shard independence, primeFromCatchUp, seqNo=0 always-pass |
| `SessionDispatcherTest` | `com.soliscode.market.session` | unit | 8 | Instrument-to-shard routing, CancelAll broadcast, KillSwitch broadcast, queue-full backpressure rejection |
| `LastTradePriceCacheTest` | `com.soliscode.market.session` | unit | 10 | updateClob/updateRfq, source tracking, getForPriceBand returns most-recent source, getForStopTrigger CLOB-only, seed via ReferencePriceStore |
| `BestPriceCacheTest` | `com.soliscode.market.session` | unit | 6 | PriceReference event update, per-instrument isolation, zero sentinel for empty book |
| `GtdExpiryMonitorTest` | `com.soliscode.market.session` | unit | 8 | Register, expire-on-wake, already-past expiry on rebuild, cancel command construction |
| `KillSwitchRegistryTest` | `com.soliscode.market.session` | unit | 12 | block/unblock session, firm, account; isBlocked checks; idempotent block; firm and session independence; empty at init |
| `ParticipantSuspensionRegistryTest` | `com.soliscode.market.session` | unit | 8 | suspend/unsuspend, isSuspended, snapshot, thread-safety contract |
| `PendingCancelAllRegistryTest` | `com.soliscode.market.session` | unit | 10 | register, decrementAndClearIfZero, contains (blocks Logon), containsSessionId (blocks allocation) |
| `CancelOnDisconnectHandlerTest` | `com.soliscode.market.session` | unit | 10 | CoD=true: CancelAll dispatched, PendingCancelAll registered, SPSC routing removed; CoD=false: no dispatch; zero non-terminal orders: no dispatch |
| `WeightedTokenBucketTest` | `com.soliscode.market.session` | unit | 3 | Consume by weight, continuous refill, a runtime change keeps the tokens capped (T-0375) |
| `OrderToTradeMonitorTest` | `com.soliscode.market.session` | unit | 8 | recordOrder/recordTrade, currentRatio, zero-trade infinity, slot accumulation, single-slot window |
| `RateLimitCheckerTest` | `com.soliscode.market.session` | unit | 13 | Step 11 and the arrival gate: burst, rejection consumes nothing, cancel weights, switch off, DROP, QUEUE and its bounds, arrival order, release without deduction, disconnection, OTR, warning (T-0375) |
| `MessageWeightTableTest` | `com.soliscode.market.session` | unit | 3 | Configured weights, defaults (0 for 35=F, q, Z), counted types |
| `ArtioThrottleTest` | `com.soliscode.market.session` | unit | 14 | The acceptor's throttle runner with a recording host: release order, expiry, switch-off release, action change, disconnection sequence, logouts, DROP, warning (T-0375); a FIXP request keeps its protocol and number (T-0438) |
| `ArtioOutboundEventPollerSinkTest` | `com.soliscode.market.session` | unit | 10 | Feature 042 design §4.2 (T-0438): reports through `OrderEntrySink`s: live, not live (kept, cancel-all gate released), refused then offline, misrouted, offline, refusals, the journal shard and position; T-0439: another protocol's sinks after FIX's |
| `ArtioSessionSinkTest` | `com.soliscode.market.session` | unit | 5 | The FIX sink (T-0438): reports through the sender, the mass cancel report's fields, session identity, the per-session cache |
| `LogonGatesTest` | `com.soliscode.market.session` | unit | 3 | The logon gates in order with their causes and log texts (T-0438) |
| `FixpSessionSchemaTest` | `com.soliscode.market.session.fixp` | unit | 3 | The session schema byte-identical to the published FIXP 1.1 file; the codec's schema id, template ids and codes (T-0432) |
| `SofhTest` | `com.soliscode.market.session.fixp` | unit | 5 | SOFH written big-endian; incomplete, other encoding types, length bounds, an unsigned length (T-0432) |
| `FixpMessageStoreTest` | `com.soliscode.market.session.fixp` | unit | 20 | Both stores: numbering and read-back, retention by count and bytes with the eviction listener told of unwritten messages only, many times around the ring, the written mark, one message marked past a gap (T-0442), the end-of-day cut, two shards' positions, refusals, a call after close throws (T-0432) |
| `FixpEvictionListenerTest` | `com.soliscode.market.session.fixp` | unit | 3 | The default eviction WARN: an ExecutionReport evicted unwritten named by its ExecID; a written one not logged; another message by its template, one too short by its number alone (T-0432, T-0433) |
| `MappedFixpMessageStoreTest` | `com.soliscode.market.session.fixp` | unit | 6 | Reopen with the file's geometry, the last position reconciled, reopen empty, other session or version refused, I/O failure, geometry checks (T-0432) |
| `FixpSessionStateTest` | `com.soliscode.market.session.fixp` | unit | 6 | New state, supersession into the used ids, the end-of-day clear, the used ids full, reopen, a call after close throws, refusals (T-0432) |
| `FixpFilesTest` | `com.soliscode.market.session.fixp` | unit | 8 | The state and store places; CompIDs that cannot name a directory (T-0432) |
| `FixpEstablishmentTest` | `com.soliscode.market.session.fixp` | unit | 25 | Negotiate and Establish accepted; each refusal with its code and text (credentials, lockout, timestamp window, flow, session established, duplicate id, ids exhausted, unnegotiated, finalized, already established, keepalive bounds); each logon gate; the established connection undisturbed (T-0442); T-0439: the end-of-day cut asked for from another thread, made at the next poll; a session an operator removes ended and refused |
| `FixpConnectionTest` | `com.soliscode.market.session.fixp` | unit | 58 | Framing refusals and decoding errors; messages before Negotiate or Establish; the inbound sequencing table (numbering, gaps by Sequence, Establish and FinishedSending, NotApplied numbered and retransmitted as stored, not carried over, duplicates after a rewind); the cursor (order, partial writes, offline reports, slow consumer, store failure); retransmission and its limits, not interleaved, evicted mid-way; keepalive and the timeouts on a fake clock, frames held on a full send buffer (no keepalive lapse, the hold bounded), a Terminate kept until it fits, a retransmission in progress until its Sequence is written, finish messages of another session, a gap too large for NotApplied; a truncated application frame or Terminate; an Establish gap too large, refused before the Ack; the finish's cutoff taken late and finalized only once written; written marked per message, retransmitted included, a gap left unwritten; a retransmit of a message not yet sent refused; unknown enum bytes; termination, the close linger and the graceful finish; supersession; recovery after a reconnect (T-0442) |
| `FixpAcceptorTest` | `com.soliscode.market.session.fixp` | integration | 6 | Negotiate, Establish and a report over loopback TCP; a port in use; at most 16 accepts a poll; a connection that throws closed and the others served; a listener that throws logged; closing the acceptor closes its connections (T-0442) |
| `FixpSessionTest` | `com.soliscode.market.session.fixp` | unit | 11 | The venue header written by `append`; state, numbers and journal positions across a restart (mapped); supersession carrying the unwritten messages over with their positions; journal positions kept by a supersession; a failed removal of the old store logged; leftover stores removed and replaced; a stop inside `begin` keeps the named store, its id taken, and a torn id keeps the store left beside it; a message over the frame limit refused; the end-of-day cut (T-0442) |
| `FixpAuthenticatorTest` | `com.soliscode.market.session.fixp` | unit | 3 | Credentials parsed; the password never in `toString`; failure, success and lockout (T-0442) |
| `FixpSettingsTest` | `com.soliscode.market.session.fixp` | unit | 3 | The defaults; the ranges refused (T-0442) |
| `ArtioOrderEntrySessionsTest` | `com.soliscode.market.session` | unit | 10 | Another protocol's session registered with an id, its registry binding and rate-limit state; within the rate a message passes, over it queued at step 11 and behind a queue, released in order; an uncounted type not weighed; REJECT at the gate with the FIXP number; refused while the throttle ends the session; a failed registration undone; at the disconnect the queue discarded unanswered, the id released, cancel on disconnect once; without a throttle; the acceptor's allocator skipping the ids held (T-0443); the catalog's refusal of a type it gates (T-0433) |
| `FixpOrderEntryTest` | `com.soliscode.market.session.fixp` | unit | 23 | Over a real throttle and in-memory connections: the session registered at the Establish and its sink found by id and CompID; queued messages accepted (a resend dropped), released in order, discarded at the disconnect with `highestAccepted` falling back so the resend is taken; a number rejected behind the queue kept from the persisted number and from the fall-back; a queued message expired persisted at once; the graceful finish waiting for the queue; a message refused as the throttle ends the session not accepted; a queued message released while the connection is ending discarded; a failed registration ending the connection; an expiring head counting a reject above it; a released message that fails ending the connection, its resend taken, also when released ahead of an arrival, which is not taken; a throttle reject, an unsupported-message reject or a released message's reject the store cannot take leaving the message unaccepted; not live from a store failure on; a throttle reject referring to the FIXP number; the throttle's disconnect (Terminate, `Rate limit exceeded`, the reject stored); cancel on disconnect on a lost connection, a Terminate and a lapsed keepalive, none before an Establish; a second Establish; an unknown session refused; the template weights (T-0443) |
| `FixpSessionSinkTest` | `com.soliscode.market.session.fixp` | unit | 7 | Nothing stored before a Negotiate; reports, cancel rejects and mass cancel reports numbered and stored offline with their shard and position; an event at or below its shard's position skipped, other shards and messages with no shard not; skipping across a supersession and a restart (mapped); a shard the store does not keep fails the append; a live connection writes what the sink stores (T-0443) |
| `FixpParityTest` | `com.soliscode.market.session.fixp` | unit | 37 | TST-2 at unit level (T-0433): 35 requests (new orders of every type, TIF and peg, by SecurityID, refusals; cancels, replaces and mass cancels of each scope) through FIX's decoding and through the SBE views reach the shared core with the same commands, rejects and reports; a dispatch the venue cannot queue rejected alike; a Side or TimeInForce that is not a digit rejected on FIXP (FIX misreads it, T-0446) |
| `SbeRequestViewsTest` | `com.soliscode.market.session.fixp` | unit | 5 | Each SBE request's view getter for getter as FIX 4.4's decoder gives it, every field set and only the required ones; a template that is not a request, a short block; the character sequences (T-0433) |
| `SbeReportEncoderTest` | `com.soliscode.market.session.fixp` | unit | 6 | Each outbound message's fields as FIX 4.4's encoder writes its tags from the same view: new, fill, stop, reject, bust, order status, each peg, each ExecType and OrdStatus; the cancel reject; the mass cancel report accepted and rejected; the BusinessMessageReject, a Text cut at 4,000; the venue header left for the session (T-0433) |
| `FixpOrderRequestsTest` | `com.soliscode.market.session.fixp` | unit | 10 | Through the acceptor, a real throttle and the shared core: a new order applied; an order and a cancel refused with their rejects, numbered and echoing the request; a cancel without its ClOrdID; a replace and a cancel applied; a mass cancel's report; a template that is not a request, a short block; the throttle's rejects per type; the catalog's refusal before the throttle counts; no registration (T-0433) |
| `ArtioOrderEntryCoreTest` | `com.soliscode.market.session` | unit | 4 | The core's order ids, its throttle rejects per type, `CONFIRMED` mass cancel deferred to the last confirmation, a dispatch failure in a mass cancel (T-0433) |
| `FixpFieldLimitsTest` | `com.soliscode.market.session.fixp` | unit | 1 | The venue's values at the fields' limits fit, one character more named (T-0433) |
| `ThrottleQueueTest`, `BreachCounterTest` | `com.soliscode.market.session` | unit | 3, 3 | The queue's ring and the disconnection window (T-0375) |
| `RateLimitSettingsTest`, `SessionRateLimitContextFactoryTest`, `SessionRateLimitContextTest` | `com.soliscode.market.session` | unit | 2, 4, 3 | Defaults and per-concern generations; field-by-field overrides; switch-on and test reset (T-0375) |
| `RateLimitKeysTest`, `RateLimitConfigReloaderTest` | `com.soliscode.market.session` | unit | 4, 4 | Venue and per-session runtime keys, ranges, inherit and RESET (T-0375) |
| `AccountRegistryTest` | `com.soliscode.market.session` | unit | 6 | register, lookup, null/empty returns 0 |
| `InstrumentRegistryTest` | `com.soliscode.market.session` | unit | 6 | lookup by symbol, configFor, -1 for unknown symbol |
| `DropCopyServiceTest` | `com.soliscode.market.session` | unit | 9 | T-0606 (ADR 064; replaces `DropCopyDispatcherTest`): pairing whatever the firms, own firm's trades only, ids from the record's identity, `PossResend`, News first, AQ and snapshot, a request before the window refused, type 1's tagging, default subscription off, a slow session logged out |
| `ExecIdGeneratorTest` | `com.soliscode.market.session` | unit | 4 | monotonic, never repeats, decimal string format |
| `MarketStateManagerTest` | `com.soliscode.market.session` | unit | 4 | setOpen/isOpen volatile visibility |
| `SessionTradingStateCacheTest` | `com.soliscode.market.session` | unit | 6 | get/set, default CONTINUOUS when absent, concurrent read/write |
| `FileReferencePriceStoreTest` | `com.soliscode.market.session` | unit | 8 | loadInto from CSV, persist to CSV, missing file no-op, corrupt line skipped |
| `JdbcReferencePriceStoreTest` | `com.soliscode.market.session` | unit | 8 | loadInto from H2, persist to H2, missing rows no-op |
| `MarketAcceptorLogonTest` | `com.soliscode.market.session` | integration | 14 | Logon gates, double-logon policies, heartbeat negotiation, recovery gate, PendingCancelAll gate |
| `CancelOnDisconnectIntegrationTest` | `com.soliscode.market.session` | integration | 10 | Clean Logout, socket FIN, heartbeat timeout; CoD=false no-op; reconnect blocked until drain |
| `DropCopyIntegrationTest` | `com.soliscode.market.session` | integration | 8 | Fill triggers TradeCaptureReport on DC session, cross-firm, gap-fill on reconnect, order-entry message rejected on DC port |
| `SessionHaRecoveryTest` | `com.soliscode.market.session` | integration | 12 | OrderContextStore rebuild, event log catch-up, watermark fsync, Logon gating, DuplicateEventFilter prime |
| `QuiescenceMonitorTest` | `com.soliscode.market.session` | integration | 8 | Quiescence detection, ALERT timeout, FORCE timeout, blocking condition reporting |

---

## Fixtures and Builders

### `OrderContextFixture`

**Purpose:** Builds `OrderContext` instances for testing `ExecutionReportBuilder`, `OrderContextStore`, and `PreTradeValidator`.
**Used by:** `ExecutionReportBuilderTest`, `OrderContextStoreTest`, `PreTradeValidatorStepOrderTest`, `FIXTranslatorNewOrderTest`
**Key methods:**
- `withOrderId(long orderId)` — encodes sessionId in upper 16 bits
- `withClOrdId(String clOrdId)`
- `withSide(Side side)`
- `withLeavesQty(long qty)`, `withCumQty(long qty)`, `withCumNotional(long notional)`
- `withStatus(OrdStatus status)`
- `withPendingReplace(boolean pendingReplace)`
- `build()` returns an `OrderContext`

### `MatchingEventFixture`

**Purpose:** Builds `MatchingEvent` objects (as `MutableMatchingEvent`) for testing `ExecutionReportBuilder`, `DuplicateEventFilter`, and `SessionHandler`.
**Used by:** `ExecutionReportBuilderTest`, `DuplicateEventFilterTest`, `SessionHandlerTest`
**Key methods:**
- `withEventType(int eventType)`
- `withExecType(int execType)`
- `withOrderId(long orderId)`
- `withFillQuantity(long qty)`, `withFillPrice(long price)`, `withLeavesQuantity(long qty)`
- `withEventSeqNo(long seqNo)`, `withShardId(int shardId)`
- `asPartialFill(long fillPx, long fillQty, long leavesQty)`
- `asFill(long fillPx, long fillQty)`
- `asCancelled()`, `asRejected()`, `asNew()`, `asReplace()`, `asExpired()`
- `build()` returns a `MutableMatchingEvent`

### `InstrumentRegistryFixture`

**Purpose:** Provides a pre-configured `InstrumentRegistry` for testing `PreTradeValidator` and `FIXTranslator`.
**Used by:** `PreTradeValidatorPriceTest`, `PreTradeValidatorQuantityTest`, `PreTradeValidatorInstrumentStateTest`, `FIXTranslatorNewOrderTest`
**Key methods:**
- `withInstrument(int id, String symbol, int tickSize)` — minimal config
- `withPriceBoundsInstrument(int id, String symbol, int tickSize, long minPrice, long maxPrice)`
- `withPriceBandInstrument(int id, String symbol, int tickSize, int widthBps, String reference)`
- `withLotSizeInstrument(int id, String symbol, long minQty, long maxQty, int lotSize)`
- `withRfqOnlyInstrument(int id, String symbol)` — TM-1 tests
- `buildRegistry()` returns an `InstrumentRegistry`

### `SessionConfigBuilder`

**Purpose:** Constructs the `ParticipantRegistry` and `ParticipantRecord` entries for test scenarios.
**Used by:** `PreTradeValidatorParticipantTest`, `MarketAcceptorLogonTest`, `CancelOnDisconnectIntegrationTest`, `DropCopyIntegrationTest`
**Key methods:**
- `orderEntrySession(String senderCompId, String targetCompId, int firmId)`
- `dropCopySession(String senderCompId, String targetCompId, int firmId)`
- `withCancelOnDisconnect(boolean cod)`
- `withAllowedInstruments(List<String> symbols)` — empty list = all permitted
- `buildRegistry()` returns a `ParticipantRegistry`

### `FakeTransport`

**Purpose:** In-process stub implementing `Transport<MatchingCommand, MatchingEvent>` that captures sent commands and exposes them for assertion.
**Used by:** `SessionDispatcherTest`, `CancelOnDisconnectHandlerTest`, `FIXTranslatorNewOrderTest`, `FIXTranslatorCancelTest`
**Key methods:**
- `lastSent()` returns the most recently sent `MatchingCommand`
- `allSent()` returns `List<MatchingCommand>`
- `shouldReturnFull(boolean full)` — simulate queue-full on `send()`
- `enqueuePollEvent(MatchingEvent event)` — push event for next `poll()`

### `FakeClockSource`

**Purpose:** Deterministic time source for `WeightedTokenBucket`, `OrderToTradeMonitor`, and `PreTradeValidator` time-based rules.
**Used by:** `WeightedTokenBucketTest`, `OrderToTradeMonitorTest`, `PreTradeValidatorTimeTest`
**Key methods:**
- `advanceNanos(long nanos)` — advance `System.nanoTime()` substitute
- `advanceSeconds(long seconds)`
- `setEpochSecond(long epochSecond)` — for OTR slot advancement
- `setMillis(long epochMillis)` — for TransactTime tests

---

## Unit Tests

### `OrderIdEncodingTest`

**Tests:** `SessionHandler` orderId generation logic
**Mocks:** none (pure arithmetic)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_encodeSessionIdInUpperBits_when_orderIdAssigned` | sessionId=1, counter=1 | `orderId == (1L << 48) | 1L` |
| `should_encodeSessionIdInUpperBits_when_highSessionId` | sessionId=32768 (produces negative orderId) | upper 16 bits decode to 32768; value is negative |
| `should_extractSessionId_from_orderId` | orderId = `(5L << 48) | 12345L` | `(orderId >>> 48) & 0xFFFFL == 5` |
| `should_handleNegativeOrderId_correctly_when_highSessionId` | sessionId ≥ 32768 | LongHashMap lookup returns correct context |
| `should_incrementPerSessionCounter_independently` | two sessions each generate 3 orders | counters are per-session; no collision |
| `should_wrapAtBitBoundary_when_counterExceeds48Bits` | counter = 2^48 | matches expected wrap value; FATAL logged |

### `SessionIdAllocatorTest`

**Tests:** `MarketAcceptor.allocateSessionId()`
**Mocks:** `ParticipantRegistry`, `PendingCancelAllRegistry`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_allocateUniqueSessionIds_when_calledSequentially` | 5 sequential calls | returns 1,2,3,4,5 |
| `should_skip_zero_when_counterWrapsTo0` | counter artificially set to reach 0 | value 0 skipped; returns next valid value |
| `should_skip_activeSessionId_when_sessionAlreadyConnected` | sessionId=3 in live map | allocator skips 3; returns 4 |
| `should_skip_pendingCancelAllSessionId_when_draining` | sessionId=7 in PendingCancelAll registry | allocator skips 7 |
| `should_handleWrapAround_when_counter_exceeds_65535` | counter = 65535 + 2 forced | wraps to low 16 bits; skips active values |
| `should_skipMultipleConflicts_when_manyLiveSessionsAndPendingCancels` | 10 of 16 possible values occupied | finds first free value correctly |
| `should_returnValidId_after_liveSessionLogout_frees_slot` | session removed from live map | previously skipped value now returned |
| `should_notReturnReservedZero_ever` | wrap-around scenario touching 0 | 0 never returned across 1000 allocations |

### `FIXTranslatorNewOrderTest`

**Tests:** `FIXTranslator.translateNewOrder()`
**Mocks:** `InstrumentRegistry`, `AccountRegistry`, `OrderContextStore`, `PreTradeValidator` (returns null = pass), `SessionHandler.nextOrderId()`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_translateLimitOrder_when_allFieldsValid` | NOS with Side=1, OrdType=2, TIF=0 | MatchingCommand fields match; OrderContext stored |
| `should_mapFIXSideBuyToSBEZero_when_side1` | FIX Side=1 | SBE side=0 |
| `should_mapFIXSideSellToSBEOne_when_side2` | FIX Side=2 | SBE side=1 |
| `should_deriveIOCOrderType_when_ordTypeLimitAndTifIOC` | OrdType=2, TIF=3 | SBE orderType=IOC |
| `should_deriveFOKOrderType_when_ordTypeLimitAndTifFOK` | OrdType=2, TIF=4 | SBE orderType=FOK |
| `should_rejectUnknownSymbol_when_symbolNotInRegistry` | Symbol not in InstrumentRegistry | ExecType=Rejected returned; no MatchingCommand |
| `should_rejectStopIoc_when_ordTypeStopAndTifIoc` | OrdType=3, TIF=3 | Rejected; Rule F-12 |
| `should_rejectStopFok_when_ordTypeStopAndTifFok` | OrdType=3, TIF=4 | Rejected; Rule F-12 |
| `should_rejectMissingHandlInst_when_tagAbsent` | HandlInst tag absent | ExecType=Rejected, OrdRejReason=11 |
| `should_rejectHandlInstNot1_when_value2` | HandlInst=2 | ExecType=Rejected, OrdRejReason=11 |
| `should_assignOrderId_when_translatingNewOrder` | valid NOS | MatchingCommand.orderId matches generated value |
| `should_createOrderContext_when_orderAccepted` | valid NOS | OrderContext in store with correct fields |
| `should_mapAccountToAccountId_when_accountPresent` | Account tag present | MatchingCommand.accountId = AccountRegistry lookup result |
| `should_setAccountIdZero_when_accountTagAbsent` | Account tag absent | MatchingCommand.accountId = 0 |
| `should_forwardToPreTradeValidator_when_translating` | valid NOS | PreTradeValidator.validate() called exactly once |
| `should_returnRejection_when_preTradeValidatorFails` | PreTradeValidator returns non-null | no MatchingCommand sent; ExecType=Rejected returned |
| `should_recordOrder_on_OTR_when_orderAccepted` | OTR monitor present | otrMonitor.recordOrder() called after validate() returns null |
| `should_notRecordOrder_on_OTR_when_preTradeValidationFails` | validator fails | otrMonitor.recordOrder() not called |

### `FIXTranslatorCancelTest`

**Tests:** `FIXTranslator.translateCancel()`
**Mocks:** `OrderContextStore`, `InstrumentRegistry`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_translateCancel_when_origClOrdIdKnown` | clOrdId in store | MatchingCommand(CANCEL) with correct orderId |
| `should_rejectCancel_when_origClOrdIdUnknown` | clOrdId not in store | OrderCancelReject CxlRejReason=1 |
| `should_rejectCancel_when_orderInTerminalStatus` | status=FILLED | OrderCancelReject CxlRejReason=TOO_LATE |
| `should_rejectCancel_when_orderPendingReplace` | pendingReplace=true | OrderCancelReject CxlRejReason=ORDER_ALREADY_PENDING |
| `should_rejectCancel_when_symbolMismatch` | Symbol in request != OrderContext.symbol | OrderCancelReject CxlRejReason=1 |
| `should_lookupByOrigClOrdId_when_translatingCancel` | valid cancel | OrderContextStore.lookupByClOrdId() called with correct clOrdId |
| `should_routeToCancelCommand_with_correctInstrumentId` | valid cancel | MatchingCommand.instrumentId from InstrumentRegistry lookup |
| `should_exemptCancelFromPreTradeChecks_unconditionally` | PreTradeValidator mock not called | validate() never invoked for cancel |

### `FIXTranslatorCancelReplaceTest`

**Tests:** `FIXTranslator.translateCancelReplace()`
**Mocks:** `OrderContextStore`, `InstrumentRegistry`, `PreTradeValidator`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_setPendingReplaceFlag_when_requestAccepted` | valid G message | OrderContext.pendingReplace = true |
| `should_rejectDuplicateNewClOrdId_when_clOrdIdAlreadyUsed` | new ClOrdID already in store | OrderCancelReject returned |
| `should_updateClOrdId_when_replaceAccepted` | valid G | OrderContextStore.updateClOrdId() called |
| `should_rejectCancelReplace_when_orderPendingReplace` | existing pendingReplace=true | OrderCancelReject CxlRejReason=ORDER_ALREADY_PENDING |
| `should_applyPricePreTradeChecks_when_priceChanged` | new price differs from current | PreTradeValidator called with new price |
| `should_skipPricePreTradeChecks_when_priceUnchanged` | same price as current | price-related validator steps not re-run |
| `should_rejectCancelReplace_when_priceValidationFails` | P-1 fails | OrderCancelReject returned |
| `should_propagateNewQtyAndPrice_when_accepted` | valid G | MatchingCommand has new price and qty |
| `should_requireSymbolMatch_when_translatingCancelReplace` | Symbol mismatch | OrderCancelReject |
| `should_rejectCancelReplace_on_terminalOrder` | FILLED status | OrderCancelReject |

### `PreTradeValidatorStepOrderTest`

**Tests:** `PreTradeValidator.validate()` — step ordering
**Mocks:** all dependency registries and caches

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnNullAndStop_at_firstFailure_when_step3Fails` | Step 3 condition fails (HALTED instrument) | Returns non-null rejection; step 4 not evaluated |
| `shouldPassAllStepsWhenAllConditionsMet` | All checks pass | Returns null |
| `should_evaluateStep0BeforeStep1_when_killSwitchActive` | Kill switch active; step 1 would also fail | Rejection text references kill switch, not step 1 |
| `shouldExemptCancelFromAllSteps` | OrderCancelRequest; all steps would fail | Returns null (cancel exempt) |
| `should_stopAtStep3_not_reach_step4` | Step 3 fails; step 4 would also fail | Rejection from step 3 rule |
| `should_evaluateStep16After15_when_priceBoundsPass` | P-2 passes; P-3 fails | P-3 rejection text |
| `should_stopAtStep11_when_rateLimitExceeded` | RateLimitChecker returns rejection | Returns rate limit rejection; step 12 not checked |
| `should_exemptCancelReplace_from_steps_not_applicable` | G message; Q-1 would fail but qty unchanged | Q-1 not re-evaluated for unchanged qty |
| `should_applyStepOneA_afterStepOne_for_pegOrders` | Peg order; step 1 passes; step 1a (TIF=IOC) fails | P-PEG-4 rejection text |
| `should_applyAllApplicableSteps_for_cancelReplace_with_priceChange` | G with new price; P-3 fails | P-3 rejection |
| `should_evaluateInstrumentState_before_participantAuth` | Step 3 (HALTED) vs step 5 (unauthorized symbol) | Step 3 rejects first |
| `shouldReturnNullForCancelRequestWhenAllChecksWouldFail` | All step conditions fail; message type = F | null returned |

### `PreTradeValidatorKillSwitchTest`

**Tests:** `PreTradeValidator.validate()` — step 0, `KillSwitchRegistry`
**Mocks:** `KillSwitchRegistry`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `shouldRejectNewOrderWhenSessionBlocked` | Session in KillSwitchRegistry | ExecType=Rejected, Text contains "Kill switch" |
| `shouldRejectNewOrderWhenFirmBlocked` | Firm in KillSwitchRegistry | Rejected at step 0 |
| `shouldRejectNewOrderWhenAccountBlocked` | Account in KillSwitchRegistry | Rejected at step 0 |
| `shouldAcceptCancelRequestWhenSessionBlocked` | F message; session blocked | Returns null (cancel exempt from step 0) |
| `shouldAcceptCancelRequestWhenFirmBlocked` | F message; firm blocked | Returns null |
| `shouldRejectCancelReplaceWhenSessionBlocked` | G message; session blocked | Returns non-null |
| `shouldCheckKillSwitchBeforeInstrumentStateWhenBothFail` | Both step 0 and step 3 conditions fail | Step 0 rejection text |
| `shouldNotBlockOtherAccountsWhenOneAccountBlocked` | Account A blocked; order with account B | Returns null |

### `PreTradeValidatorPriceTest`

**Tests:** `PreTradeValidator.validate()` — price rules P-1 through P-4
**Mocks:** `InstrumentRegistry`, `LastTradePriceCache`, `BestPriceCache`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_rejectNonConformantPrice_when_priceNotMultipleOfTickSize` | price=10001, tickSize=5 | OrdRejReason=0, P-1 text |
| `should_acceptConformantPrice_when_priceMultipleOfTickSize` | price=10000, tickSize=5 | null (passes) |
| `should_notApplyTickSizeToMarketOrder_when_noLimitPrice` | market order | P-1 skipped |
| `should_rejectPriceBelowMin_when_absoluteBoundsConfigured` | price < minPrice | OrdRejReason=3, P-2 text |
| `should_rejectPriceAboveMax_when_absoluteBoundsConfigured` | price > maxPrice | OrdRejReason=3, P-2 text |
| `should_acceptPriceAtBoundary_when_absoluteBoundsConfigured` | price == minPrice | null |
| `should_rejectPriceOutsideBand_when_lastTradeReference` | price outside ±widthBps of lastTradePx | OrdRejReason=3, P-3 text |
| `should_rejectPriceOutsideBand_when_bestOppositeReference_buyOrder` | buy order price > bestAsk + band | OrdRejReason=3 |
| `should_rejectPriceOutsideBand_when_bestOppositeReference_sellOrder` | sell order price < bestBid - band | OrdRejReason=3 |
| `should_skipPriceBandCheck_when_noReferenceAvailable` | cache empty; no persisted price | null (accepted) |
| `should_usePersistentReferencePrice_when_liveReferenceAbsent` | persisted price loaded from ReferencePriceStore | price band enforced against persisted price |
| `should_rejectNonPositivePrice_when_priceZero` | price=0 | OrdRejReason=0, P-4 text |
| `should_rejectNonPositivePrice_when_priceNegative` | price=-1 | OrdRejReason=0 |
| `should_applyP4BeforeP1_when_priceBelowZero` | price=-10, tickSize=5 | P-4 text (not P-1) |
| `should_checkStopPriceInP1_when_stopLimitOrder` | stop price not multiple of tick | OrdRejReason=0, P-1 applied to stop price |
| `should_acceptMarketOrder_when_noPriceFields` | market order | P-4, P-1, P-2, P-3 all skipped |
| `should_rejectSellLimitBelowStopPrice_when_stopSanityFails` | Rule C-1: sell stop price above current market | OrdRejReason=0, stop sanity text |
| `should_rejectBuyLimitAboveStopPrice_when_stopSanityFails` | Rule C-1: buy stop price below current market | OrdRejReason=0 |
| `should_applyP3ToStopPrice_on_stopLimitOrders` | stop price outside band | P-3 text |
| `should_notApplyPriceBand_to_marketOrder` | market order | P-3 skipped |

### `PreTradeValidatorQuantityTest`

**Tests:** `PreTradeValidator.validate()` — quantity rules Q-1 through Q-5
**Mocks:** `InstrumentRegistry`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_rejectOrderBelowMinQty_when_minQtyConfigured` | qty < minQty | OrdRejReason=3, Q-1 text |
| `should_rejectOrderAboveMaxQty_when_maxQtyConfigured` | qty > maxQty | OrdRejReason=3, Q-2 text |
| `should_rejectNonConformantQty_when_lotSizeConfigured` | qty not multiple of lotSize | OrdRejReason=0, Q-3 text |
| `should_acceptQtyAtMinBoundary` | qty == minQty | null |
| `should_acceptQtyAtMaxBoundary` | qty == maxQty | null |
| `should_rejectZeroMinQty_on_MinQtyTag_when_Q4applies` | FIX tag 110 = 0 | OrdRejReason=0, Q-4 MinQty positive |
| `should_rejectMinQtyExceedingOrderQty_when_Q4applies` | MinQty > OrderQty | OrdRejReason=0, Q-4 text |
| `should_rejectMinQtyNotMultipleOfLotSize_when_bothConfigured` | MinQty not conformant | OrdRejReason=0, Q-4 lot size text |
| `should_skipQ4_when_minQtyTagAbsent` | MinQty tag absent | null |
| `should_rejectZeroDisplayQty_when_Q5applies` | DisplayQty=0 | OrdRejReason=0, Q-5 text |
| `should_rejectDisplayQtyExceedingOrderQty` | DisplayQty > OrderQty | OrdRejReason=0 |
| `should_rejectDisplayQtyBelowInstrumentMinimum` | DisplayQty < minDisplayQty | OrdRejReason=0, Q-5 instrument minimum text |
| `should_skipQ5_when_displayQtyTagAbsent` | DisplayQty tag absent | null |
| `should_skipAllQtyChecks_when_noneConfigured` | no min/max/lot size configured | null |

### `PreTradeValidatorTimeTest`

**Tests:** `PreTradeValidator.validate()` — time rules T-1 through T-4
**Mocks:** `FakeClockSource`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_rejectStaleTransactTime_when_T1Configured` | TransactTime > maxAgeSeconds old | OrdRejReason=4, T-1 text |
| `should_acceptTransactTimeAtStalenessEdge` | TransactTime exactly at boundary | null |
| `should_rejectFutureTransactTime_when_T2Configured` | TransactTime > maxAgeSeconds in future | OrdRejReason=4, T-2 text |
| `should_skipTransactTimeChecks_when_notConfigured` | maxAgeSeconds not set | null |
| `should_rejectOutsideTradingHours_when_T3Configured` | request at 00:00 UTC; hours=09:00-17:00 | OrdRejReason=2, T-3 text |
| `should_acceptOnTradingHoursBoundaryOpen_when_T3Configured` | request exactly at open time | null |
| `should_rejectGtdInPast_when_T4applies` | ExpireDate is yesterday | OrdRejReason=4, T-4 text |
| `should_acceptGtdInFuture_when_T4applies` | ExpireDate is tomorrow | null |
| `should_skipT4_when_tifIsNotGtd` | TIF=Day | null |
| `shouldRejectGtdOrderWhenExpiryIsPastTheLastAllowedDay` (and the boundary, venue-zone and unset cases beside it, T-0236) | Expiry one millisecond past the end of the 30th day; maxGtdDays=30 | `GTD expiry exceeds max-gtd-days limit` (`OrdRejReason=11`, asserted in `ArtioFixTranslatorNewOrderTest`) |

### `PreTradeValidatorInstrumentStateTest`

**Tests:** `PreTradeValidator.validate()` — I-1, I-2, TM-1
**Mocks:** `SessionTradingStateCache`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `shouldRejectNewOrderWhenInstrumentHalted` | TradingState=HALTED | OrdRejReason=2, I-1 text |
| `shouldRejectNewOrderWhenInstrumentSuspended` | TradingState=SUSPENDED | OrdRejReason=2 |
| `shouldRejectNewOrderWhenInstrumentClosed` | TradingState=CLOSED | OrdRejReason=2 |
| `shouldAcceptCancelWhenInstrumentHalted` | F message; HALTED | null |
| `should_rejectAllMessages_when_auctionUncrossing_including_cancel` | TradingState=OPENING_AUCTION | Returns non-null for F, D, G |
| `shouldAcceptNewOrderWhenInstrumentContinuous` | TradingState=CONTINUOUS | null |
| `should_rejectMarketOrder_in_preOpen_when_phaseEnforced` | TradingState=PRE_OPEN; market order | OrdRejReason=2, I-2 text |
| `should_acceptLimitOrder_in_preOpen_when_phaseEnforced` | TradingState=PRE_OPEN; limit order | null |
| `should_rejectStopOrder_in_closingAuction` | TradingState=CLOSING_AUCTION collection; stop order | OrdRejReason=2 |
| `should_rejectRfqOnlyInstrument_when_TM1applies` | tradingMode=RFQ | OrdRejReason=2, TM-1 text |
| `should_acceptOrderEntry_when_tradingModeIsOrder` | tradingMode=ORDER | null |
| `should_acceptOrderEntry_when_tradingModeBoth` | tradingMode=BOTH | null |
| `should_acceptCancel_from_rfqOnlyInstrument` | F message; tradingMode=RFQ | null (exempt) |
| `should_defaultToContinuous_when_stateNotInCache` | cache has no entry for instrument | null (CONTINUOUS default) |

### `PreTradeValidatorParticipantTest`

**Tests:** `PreTradeValidator.validate()` — A-1, A-2
**Mocks:** `ParticipantSuspensionRegistry`, `ParticipantRegistry`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_rejectNewOrder_when_participantSuspended` | ParticipantSuspensionRegistry.isSuspended = true | OrdRejReason=0, A-1 text |
| `should_acceptCancel_when_participantSuspended` | F message; suspended | null |
| `should_rejectCancelReplace_when_participantSuspended` | G message; suspended | non-null |
| `should_acceptNewOrder_when_participantNotSuspended` | not suspended | null |
| `should_rejectUnauthorizedSymbol_when_A2configured` | symbol not in allowlist | OrdRejReason=1, A-2 text |
| `should_acceptAuthorizedSymbol_when_A2configured` | symbol in allowlist | null |
| `should_acceptAllSymbols_when_noAllowlistConfigured` | allowlist empty | null |
| `shouldAcceptCancelForUnauthorizedSymbol` | F message; symbol not authorized | null |
| `should_evaluateSuspensionBeforeSymbolAuth_when_bothFail` | suspended and unauthorized | A-1 text (not A-2) |
| `should_checkSuspensionWithCorrectSenderCompId` | multiple sessions; correct one suspended | only the suspended session rejects |

### `ExecutionReportBuilderTest`

**Tests:** `ExecutionReportBuilder.build()`
**Mocks:** `DuplicateEventFilter`, `ExecIdGenerator`, `LastTradePriceCache`, `InstrumentRegistry`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `shouldMapSbeNewToFixExecType0` | SBE execType=0 (NEW) | FIX ExecType='0' |
| `shouldMapSbePartialFillToFixExecTypeF` | SBE execType=1 (PARTIAL_FILL) | FIX ExecType='F' |
| `shouldMapSbeFillToFixExecTypeF` | SBE execType=2 (FILL) | FIX ExecType='F' |
| `shouldMapSbeCancelledToFixExecType4` | SBE execType=3 | FIX ExecType='4' |
| `shouldMapSbeRejectedToFixExecType8` | SBE execType=4 | FIX ExecType='8' |
| `shouldMapSbeReplaceToFixExecType5` | SBE execType=5 | FIX ExecType='5' |
| `shouldMapSbeExpiredToFixExecTypeC` | SBE execType=6 | FIX ExecType='C' |
| `shouldDeriveOrdStatusFilledWhenLeavesQtyZeroAndFill` | leavesQty=0, execType=FILL | OrdStatus='2' (Filled) |
| `should_deriveOrdStatusPartiallyFilled_when_leavesQtyPositive_and_partialFill` | leavesQty>0, execType=PARTIAL_FILL | OrdStatus='1' |
| `shouldUpdateCumQtyWhenFillReceived` | partial fill qty=50 | OrderContext.cumQty += 50 |
| `shouldUpdateCumNotionalWhenFillReceived` | fill px=100, qty=10 | cumNotional += 1000 |
| `shouldComputeAvgPxFromCumNotionalAndCumQty` | cumNotional=15000, cumQty=100 | AvgPx=150 (fixed-point) |
| `shouldSetAvgPxZeroWhenNoFill` | NEW event (no fill) | AvgPx=0 |
| `shouldSetLastPxAndLastQtyWhenFillEvent` | fill event | LastPx, LastQty tags present |
| `shouldPopulateClOrdIdFromOrderContext` | fill event | ClOrdID = ctx.clOrdId() |
| `shouldPopulateOrderIdAsDecimalString` | any event | OrderID = Long.toString(orderId) |
| `shouldClearPendingReplaceFlagWhenResolutionEvent` | execType=CANCELLED | OrderContext.pendingReplace = false |
| `shouldNotClearPendingReplaceWhenPartialFill` | execType=PARTIAL_FILL | pendingReplace unchanged |
| `shouldReturnNullWhenDuplicateEventFilterRejects` | filter.accept() = false | null returned |
| `should_callFeedLastTradePrice_when_fillOccurs` | fill event | LastTradePriceCache.updateClob() called |
| `should_recordTrade_on_otrMonitor_when_fillOrPartialFill` | fill or partial fill | otrMonitor.recordTrade() called |
| `should_notRecordTrade_when_newOrCancelledEvent` | NEW event | otrMonitor.recordTrade() not called |

### `TradeCaptureReportBuilderTest`

**Tests:** `TradeCaptureReportBuilder.build()`
**Mocks:** `TradeReportIdGenerator` (gone since T-0606, ADR 064)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_setMsgTypeAE` | any fill pair | MsgType tag = "AE" |
| `should_setTradeReportId_from_generator` | fill pair | TradeReportID = generator.next() |
| `should_setTransTypeNew_when_normalFill` | transType=0 | TradeReportTransType='0' |
| `should_setTransTypeCancelForBust_when_transType1` | transType=1 | TradeReportTransType='1' |
| `should_buildNoSidesGroup_with_twoEntries` | fill pair | NoSides group has 2 entries |
| `should_populateAggressorSide_in_noSides` | aggressor=buy | Side='1' on aggressor entry; OrderID, ClOrdID, CumQty correct |
| `should_populatePassiveSide_in_noSides` | resting=sell | Side='2' on passive entry |
| `should_setCorrectTransactTime` | given timestamp | TransactTime = provided millis |
| `should_includeAccountInNoSides_when_present` | both sides have accounts | Account tag on each side entry |
| `should_handleNullAccount_when_accountAbsent` | passive has no account | Account tag absent on that side |

### `OrderContextStoreTest`

**Tests:** `OrderContextStore`
**Mocks:** none (pure state)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_retrieveContextByOrderId_when_contextStored` | put then get | returns same context |
| `shouldReturnNullWhenOrderIdNotFound` | get on unknown orderId | null |
| `should_lookupByClOrdId_when_secondaryIndexPopulated` | put then lookupByClOrdId | returns correct orderId |
| `should_returnNull_when_clOrdIdNotFound` | lookupByClOrdId on unknown | null |
| `should_updateClOrdId_atomically_when_cancelReplace` | updateClOrdId(old, new) | old key removed; new key maps to same orderId |
| `should_retainTerminalClOrdId_for_duplicateDetection` | put, mark terminal, then isClOrdIdUsed | returns true for terminal clOrdId |
| `should_detectDuplicate_when_clOrdIdUsedOnTerminalOrder` | isClOrdIdUsed after fill | returns true |
| `should_countNonTerminalOrders_by_sessionId` | mix of terminal and open orders | count = open orders only |
| `should_pruneBothIndexes_when_sessionTeardown` | teardown call | lookupByClOrdId and get return null |
| `should_storeMultipleContexts_for_sameSession` | 3 orders from same session | all retrievable |
| `should_handleConcurrentAccessPatterns` | single-writer invariant: one thread only | no assertions required; documents design constraint |
| `should_returnFalse_when_clOrdIdNotPreviouslyUsed` | new clOrdId | isClOrdIdUsed = false |

### `DuplicateEventFilterTest`

**Tests:** `DuplicateEventFilter`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_acceptEvent_when_seqNoHigherThanHighWatermark` | seqNo=5; last=4 | accept returns true |
| `should_rejectEvent_when_seqNoAtHighWatermark` | seqNo=4; last=4 | accept returns false |
| `should_rejectEvent_when_seqNoLowerThanHighWatermark` | seqNo=3; last=4 | accept returns false |
| `should_alwaysAccept_when_seqNoIsZero` | seqNo=0 (Topology A) | accept returns true regardless of watermark |
| `should_updateHighWatermark_when_eventAccepted` | accept seqNo=5 then seqNo=4 | second call rejected |
| `should_maintainIndependentWatermarks_per_shard` | shard0 at seqNo=10; shard1 at seqNo=3 | each shard checked independently |
| `should_primeFromCatchUp_when_higherThanCurrentWatermark` | primeFromCatchUp(shard=0, highWater=100) | subsequent seqNo=99 rejected |
| `should_notReduceWatermark_when_primeFromCatchUp_withLowerValue` | current=50; prime with 30 | watermark stays at 50 |
| `should_handleMultipleShards_independently` | 3 shards; interleaved events | each shard's watermark tracks independently |
| `should_initiallyAcceptAllEvents_when_freshlyConstructed` | seqNo=1 on new instance | accepted |

### `SessionDispatcherTest`

**Tests:** `SessionDispatcher.dispatch()`
**Mocks:** `FakeTransport` (one per shard)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_routeToCorrectShard_when_instrumentMapped` | instrumentId=1 → shard 0 | command sent to shard 0 transport only |
| `shouldRouteToDifferentShardWhenInstrumentOnShard1` | instrumentId=2 → shard 1 | command sent to shard 1 transport only |
| `shouldBroadcastCancelAllToAllShards` | CancelAll command | sent to every shard transport |
| `shouldBroadcastKillSwitchSessionToAllShards` | KILL_SWITCH_SESSION command | sent to every shard |
| `shouldBroadcastKillSwitchFirmToAllShards` | KILL_SWITCH_FIRM command | sent to every shard |
| `shouldBroadcastKillSwitchAccountToAllShards` | KILL_SWITCH_ACCOUNT command | sent to every shard |
| `shouldRejectOrderWhenInboundQueueFull` | FakeTransport.send returns false | returns false; backpressure propagated |
| `shouldReturnTrueWhenCommandSentSuccessfully` | normal routing | returns true |

### `CancelOnDisconnectHandlerTest`

**Tests:** `CancelOnDisconnectHandler.onDisconnect()`
**Mocks:** `ParticipantRegistry`, `OrderContextStore`, `SessionDispatcher`, `PendingCancelAllRegistry`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `shouldDispatchCancelAllWhenCodEnabledAndOpenOrders` | CoD=true; 3 open orders | SessionDispatcher.dispatch() called with CancelAll |
| `shouldRegisterInPendingCancelAllWhenCancelDispatched` | CoD=true; pendingCount=3 | PendingCancelAllRegistry.register(sessionId, senderComp, targetComp, 3) |
| `shouldNotDispatchWhenCodDisabledForSession` | CoD=false | SessionDispatcher.dispatch() not called |
| `shouldNotRegisterPendingCancelAllWhenCodDisabled` | CoD=false | PendingCancelAllRegistry.register not called |
| `shouldNotDispatchWhenNoOpenOrders` | CoD=true; 0 open orders | no CancelAll sent; no PendingCancelAll entry |
| `should_removeSpscQueueFromRouting_before_dispatching` | CoD=true | SPSC routing removed before CancelAll enqueued |
| `shouldCountNonTerminalOrdersAccurately` | 5 orders; 2 filled | pendingCount=3 |
| `shouldHandleCancelOnDisconnectForSessionWithoutAnyOrders` | no orders in store | no-op |
| `should_setCorrectSessionIdOnCancelAllCommand` | sessionId=42 | CancelAll.sessionId == 42 |
| `should_broadcastCancelAll_to_allShards_via_sessionDispatcher` | 2 shards | dispatcher called with broadcast command |

### Rate-limit tests (Feature 027)

`WeightedTokenBucketTest`, `RateLimitCheckerTest`, `ArtioThrottleTest` and the other rate-limit classes above are described, with their acceptance-criteria coverage, in [027-rate-limiting-tests.md](../features/027-rate-limiting-tests.md). `FirmTokenBucketTest` was removed with the firm bucket (T-0375).

### `OrderToTradeMonitorTest`

**Tests:** `OrderToTradeMonitor`
**Mocks:** `FakeClockSource`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_computeRatioAsOrdersPerTrade` | 10 orders, 2 trades in window | currentRatio() = 5.0 |
| `should_returnInfinity_when_tradeCountIsZero` | orders > 0; trades = 0 | Double.POSITIVE_INFINITY |
| `should_returnInfinity_when_bothZero` | no activity | Double.POSITIVE_INFINITY |
| `should_evictOldOrders_when_windowExpires` | orders in second 1; advance windowSeconds+1 | orders no longer counted |
| `should_evictOldTrades_when_windowExpires` | trades in second 1; advance | trades no longer counted |
| `should_advanceSlot_correctly_when_clockAdvances` | advance 1 second | new slot activated; old slot zeroed |
| `should_accumulate_correctly_in_sameSlot` | 3 orders in same second | all in one slot |
| `should_wrapCircularBuffer_correctly` | advance past windowSeconds | oldest slots reused |
| `should_countRecordOrder_and_recordTrade_incrementally` | interleaved calls | running counts correct |
| `should_sumAll_windowSlots_for_ratio` | activity spread across multiple seconds | all active slots summed |
| `shouldHandleSingleSlotWindow` | windowSeconds=1 | oldest data evicted after 1 second |
| `should_preserveInitialStateAsInfinity` | fresh monitor | infinity ratio |

### `DropCopyDispatcherTest`

*Removed by T-0606 with `DropCopyDispatcher` (ADR 064); `DropCopyServiceTest` covers drop copy's sessions and window.*

**Tests:** `DropCopyDispatcher`
**Mocks:** per-session `MpscArrayQueue` stubs

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_registerDcSession_when_logon` | register(sessionId, firmId) | allSessions() contains entry |
| `should_unregisterDcSession_when_logout` | unregister(sessionId, firmId) | allSessions() does not contain entry |
| `should_fanOutToSingleFirm_when_oneFirmInvolved` | fill for firmId=1; one DC session for firm 1 | message offered to that session's queue |
| `should_fanOutToBothFirms_when_crossFirmTrade` | aggressiveFirmId=1; passiveFirmId=2; each with DC | both sessions receive message |
| `should_deduplicate_when_selfTrade_sameFirm` | aggressiveFirmId == passiveFirmId; one DC session | message offered exactly once |
| `should_dropReport_when_queueFull` | offer returns false | method returns without blocking; drop counter incremented |
| `should_notSendToUnregisteredFirm` | fanOut for firmId not in registry | no queue offer |
| `should_notSendToDisconnectedSession_when_unregistered` | register then unregister then fanOut | no offer after unregister |
| `should_sendToAllDcSessions_when_firmHasMultipleSessions` | firm 1 has 2 DC sessions | both queues receive message |
| `should_allowConcurrentFanOutFromMultipleSessionThreads` | 2 threads call fanOut concurrently | no exception; correct offers |
| `should_allSessions_reflect_current_connected_state` | register 2, unregister 1 | allSessions size = 1 |
| `should_notSendToWrongFirm` | fill for firm 1 only; DC session for firm 2 exists | firm 2 queue not touched |
| `should_handleNegativeFirmId_as_noFirmAssociated` | passiveFirmId=-1 (no firm) | only aggressor firm receives report |
| `should_returnNonBlockingAfterOffer` | normal call | method completes without blocking |

### `KillSwitchRegistryTest`

**Tests:** `KillSwitchRegistry`
**Mocks:** Micrometer `MeterRegistry` stub

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_blockSession_when_sessionScopeKillSwitch` | block(SESSION, ...) | isBlocked returns BlockResult.SESSION |
| `should_blockFirm_when_firmScopeKillSwitch` | block(FIRM, ...) | isBlocked returns BlockResult.FIRM |
| `should_blockAccount_when_accountScopeKillSwitch` | block(ACCOUNT, ...) | isBlocked returns BlockResult.ACCOUNT |
| `should_returnNotBlocked_when_noneBlockedAndOrderFromDifferentTarget` | different session/firm/account | BlockResult.NONE |
| `should_unblockSession_when_unblockCalled` | block then unblock | isBlocked returns NONE |
| `should_beIdempotent_when_blockingAlreadyBlockedTarget` | double block | BlockResult unchanged |
| `should_maintainIndependence_when_firmAndSessionBlockedSeparately` | session blocked; unblock session | firm still blocked |
| `should_notAutoUnblock_firm_when_sessionUnblocked` | firm and session blocked; unblock session only | firm still blocked |
| `should_startEmpty_when_constructed` | new registry | queryBlocked() returns empty sets |
| `should_blockOtherAccounts_but_notAll_when_oneAccountBlocked` | account A blocked; order for account B | account B accepted |
| `should_updateGauges_when_entitiesBlocked` | block 1 session, 2 firms | gauge values = 1 and 2 |
| `should_decrementGauges_when_unblocked` | block then unblock | gauge back to 0 |

### `PendingCancelAllRegistryTest`

**Tests:** `PendingCancelAllRegistry`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_blockLogon_when_pendingCancelAllRegistered` | register(sessionId, sender, target, 3) | contains(sender, target) = true |
| `should_unblockLogon_when_pendingCountReachesZero` | register with 1; decrementAndClearIfZero | contains = false |
| `should_notUnblock_when_pendingCountAboveZero` | register with 3; decrement twice | contains = true (count=1) |
| `should_returnFalse_when_noEntryForSession` | query unknown sender/target | false |
| `should_containsSessionId_when_registered` | register sessionId=7 | containsSessionId(7) = true |
| `should_notContainSessionId_when_drainComplete` | register, drain to zero | containsSessionId(7) = false |
| `should_handleMultipleSessions_simultaneously` | 2 sessions registered | each tracked independently |
| `should_beThreadSafe_for_concurrent_decrements` | 3 threads decrement same entry of count 3 | clears exactly once; no exception |
| `should_returnFalse_for_containsSessionId_when_neverRegistered` | unknown sessionId | false |
| `should_clearEntryOnce_when_multipleDecrements_from_zero` | count reaches 0; extra decrement | no NPE; remains clear |

---

## Integration Tests

### `MarketAcceptorLogonTest`

**Scope:** `MarketAcceptor` + `ParticipantRegistry` + `PendingCancelAllRegistry`
**Setup:** Embedded QFJ `SocketAcceptor` on ephemeral port; QuickFIX/J MemoryStoreFactory; recoveryComplete flag controlled by test

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_rejectLogon_when_recoveryIncomplete` | recoveryComplete=false | Client Logon → MarketAcceptor.onLogon() returns RejectLogon → Client receives Logout (AC-FS-01) |
| `should_acceptLogon_when_recoveryComplete` | recoveryComplete=true | Logon sequence completes; SessionHandler created |
| `should_rejectLogon_when_pendingCancelAllExists` | PendingCancelAllRegistry has entry for session | Logon rejected (AC-FS-02) |
| `should_acceptLogon_after_pendingCancelAllClears` | entry removed | Second Logon attempt succeeds |
| `should_useServerHeartBtInt_when_serverWinsPolicy` | HeartBtInt negotiation; SERVER_WINS | Logon response has server's configured HeartBtInt (AC-FS-03) |
| `should_useClientHeartBtInt_when_clientWinsPolicy` | CLIENT_WINS | Logon response echoes client's HeartBtInt (AC-FS-04) |
| `should_rejectLogon_when_clientHeartBtIntBelowMin_serverWins` | client HeartBtInt < min-heartbeat-interval; SERVER_WINS | RejectLogon sent (AC-FS-05) |
| `should_forceLogoutOldSession_when_doubleLogon_forceLogoutPolicy` | FORCE_LOGOUT_OLD; second client connects | first session receives Logout; second proceeds (AC-FS-10) |
| `should_rejectNewSession_when_doubleLogon_rejectNewPolicy` | REJECT_NEW | second connection rejected; first undisturbed (AC-FS-11) |
| `should_rejectOrderEntryOnMarketDataPort_when_NOSReceived` | NOS on port B | BusinessMessageReject(j), BusinessRejectReason=3 (AC-FS-15) |
| `should_rejectMarketDataRequestOnOrderEntryPort_when_received` | MarketDataRequest on port A | BusinessMessageReject(j), BusinessRejectReason=3 (AC-FS-14) |
| `should_rejectOrderEntryMessages_on_dropCopyPort` | NOS on port C | BusinessMessageReject |
| `should_assignFreshSessionId_after_reconnect` | disconnect and reconnect | new sessionId assigned; upper bits differ |
| `should_allowLogon_when_sessionHasInstrumentAllowlist_and_itsAnAllowedInstrument` | session has allowlist; instrument in list | Logon proceeds |

### `CancelOnDisconnectIntegrationTest`

**Scope:** `MarketAcceptor` + `CancelOnDisconnectHandler` + `SessionDispatcher` + `PendingCancelAllRegistry`
**Setup:** Embedded QFJ acceptor; `FakeTransport` as matching transport; 2 orders placed before disconnect

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_sendCancelAll_when_cleanLogout_and_codEnabled` | Client sends Logout; CoD=true | onLogout() → CancelOnDisconnectHandler.onDisconnect() → CancelAll on FakeTransport (AC-COD-01) |
| `should_sendCancelAll_when_socketClose_and_codEnabled` | TCP FIN; CoD=true | QFJ detects disconnect → same CancelAll path (AC-COD-02a) |
| `should_notSendCancelAll_when_codDisabled` | CoD=false | onLogout() → no CancelAll on FakeTransport (AC-COD-03) |
| `should_rejectReconnect_when_pendingCancelAllActive` | CoD=true; CancelAll not yet acked | second Logon attempt → RejectLogon (AC-COD-04) |
| `should_allowReconnect_after_pendingCancelAllResolves` | pendingCount decremented to 0 | Logon accepted (AC-COD-05) |
| `should_assignFreshSessionId_to_reconnecting_client` | reconnect after CoD | new sessionId; orderId high bits change (AC-COD-08) |
| `should_handleConcurrentFillAndCancelAll_correctly` | fill arrives just before CancelAll processed | fill resolves order; pendingCount decremented; no duplicate cancel |
| `should_handleDoubleCancelAll_idempotently` | market close CancelAll + CoD CancelAll for same session | second finds no orders; no error (AC-COD-09) |
| `should_notSendCancelAll_when_noOpenOrders` | all orders terminal at disconnect | no CancelAll dispatched |
| `should_preserveGtcOrders_when_codFalseAndMarketClose` | CoD=false; market close CancelAll | GTC orders cancelled at market close (AC-COD-10) |

### `DropCopyIntegrationTest`

*T-0606: `DropCopyDispatcher` and `DropCopyConsumerThread` are gone (ADR 064); the system tests `DropCopySystemTest`, `TopologyCDropCopySystemTest` and `DropCopyRoleSystemTest` cover drop copy end to end.*

**Scope:** `SessionHandler` + `TradeCaptureReportBuilder` + `DropCopyDispatcher` + `DropCopyConsumerThread`
**Setup:** Embedded QFJ acceptor on 3 ports (order-entry, market-data, drop-copy); `FakeTransport` enqueues fill events

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_deliverTradeCaptureReport_when_fillOccurs_and_dcSessionConnected` | DC session connected; fill event pair processed | TradeCaptureReport(AE) sent via T-DC thread to DC session (DC-05) |
| `should_deliverToAllDcSessions_when_firmHasMultipleDcSessions` | firm 1 has 2 DC sessions | both receive report |
| `should_deliverToBothFirms_when_crossFirmTrade` | aggressor=firm1; passive=firm2 | each firm's DC session receives report (DC-21) |
| `should_notDeliverLifecycleEvents_to_dcSession` | Cancelled ExecReport for firm 1 | no TradeCaptureReport on DC session (DC-09) |
| `should_rejectOrderEntryFromDcSession` | NOS sent on DC session | BusinessMessageReject(j) (DC-02) |
| `should_gapFill_on_dcReconnect_when_sessionReconnects` | DC session disconnects; fill occurs; DC reconnects | ResendRequest causes TradeCaptureReport replay (DC-08) |
| `should_includeUniqueTradeReportId_on_each_report` | 3 fills in sequence | 3 unique TradeReportIDs (DC-15) |
| `should_setTransTypeNew_when_normalFillInReport` | normal fill | TradeReportTransType='0' (DC-16) |

### `SessionHaRecoveryTest`

**Scope:** `OrderContextStore` + `EventLogCatchUpReader` + `DuplicateEventFilter` + `MarketAcceptor`
**Setup:** Temporary Chronicle Queue directories; simulated event log replay; mock `RecoveryHealthIndicator`

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_rebuildOrderContextStore_from_appendLog_on_restart` | 5 orders written before crash | on restart, all 5 contexts retrievable from rebuilt store (AC-SL-01) |
| `should_notAcceptLogon_until_recovery_complete` | recovery in progress | Logon rejected; accepted after recoveryComplete set (AC-SL-04) |
| `should_processEventLog_from_watermark_on_startup` | watermark=50; event log has entries 51-100 | EventLogCatchUpReader processes entries 51-100; ExecutionReports stored (AC-SL-03) |
| `should_persistAndRecoverWatermark_across_restart` | watermark written; process restart simulated | watermark read on restart; catch-up starts from correct position (AC-SL-02) |
| `should_warnAndStartFromZero_when_watermarkFileCorrupt` | file is 3 bytes (corrupt) | WARN logged; catch-up from earliest log segment (AC-SL-02b) |
| `should_primeDedupeFilterAtEndOfCatchUp` | catch-up processes events up to seqNo=200 | DuplicateEventFilter.primeFromCatchUp(shard, 200) called |
| `should_discardDuplicateEvents_when_failoverReplaysEvents` | matching layer failover; same events replayed with same seqNos | DuplicateEventFilter rejects second delivery; no duplicate ExecReport (AC-SL-16) |
| `should_blockCatchUp_until_matchingLayerEmitsRecovered` | matching layer not yet RECOVERED | EventLogCatchUpReader waits; begins on RECOVERED signal (AC-SL-17) |
| `should_terminateProcess_when_watermarkFsyncFails` | FileChannel.force() throws IOException | FATAL logged; process terminates (AC-SL-02) |
| `should_completeOrderContextRebuild_from_beginning_of_log` | no partial replay | all entries from log start are processed (SL-01) |
| `should_rejectNewLogon_in_quiesenceWaitingMode` | operator signals update intent | Logon rejected; existing sessions undisturbed (AC-SL-07) |
| `should_grantQuiescence_when_allConditionsMet` | zero commands, zero RFQs, empty queues for min-quiet-seconds | QuiescenceMonitor fires (AC-SL-08) |

### `QuiescenceMonitorTest`

**Scope:** `QuiescenceMonitor` in isolation with fake command counters and queue depth providers
**Setup:** `QuiescenceMonitor` constructed with configurable `min-quiet-seconds`, `max-wait-seconds`, `timeout-action`

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_notFireQuiescence_when_commandsStillFlowing` | command rate > 0 | quiescence condition not met |
| `should_fireQuiescence_when_allConditionsHoldForMinSeconds` | zero commands + zero RFQs + empty queues for min-quiet-seconds | callback triggered (AC-SL-08) |
| `should_reportBlockingConditions_when_queuesNotEmpty` | outbound queue depth > 0 | metric `session.quiescence.outbound.depth` > 0 (AC-SL-09) |
| `should_alertAndContinueWaiting_when_maxWaitExpires_and_alertAction` | max-wait-seconds=1; ALERT | alert emitted; monitor continues (AC-SL-10) |
| `should_forceShutdown_when_maxWaitExpires_and_forceAction` | max-wait-seconds=1; FORCE | forced shutdown callback triggered (AC-SL-10) |
| `should_notFireQuiescence_when_activeRfqsExist` | active RFQ count > 0 | condition not met |
| `should_resetQuietTimer_when_conditionBreaksAndReforms` | condition holds 2s, breaks, holds 3s; min=5 | resets to 0 on break; 5s restarts count |
| `should_reportCommandRate_as_metric` | command rate = 5/s | `session.quiescence.command.rate` gauge = 5 (AC-SL-09) |

---

## Performance Tests (JMH)

### `WeightedTokenBucketBenchmark`

**Target:** `WeightedTokenBucket.tryConsume()`
**Metric:** throughput (ops/sec)
**Baseline:** >10M ops/sec (allocation-free after construction; runs on session thread at >100K msgs/sec)

```java
@Benchmark
public boolean benchmarkTryConsume(TokenBucketState state) {
    return state.bucket.tryConsume(1.0);
}
```

### `OrderToTradeMonitorBenchmark`

**Target:** `OrderToTradeMonitor.recordOrder()` / `recordTrade()` / `currentRatio()`
**Metric:** throughput (ops/sec)
**Baseline:** >5M recordOrder ops/sec (no allocation per call; circular buffer update only)

```java
@Benchmark
public void benchmarkRecordOrder(OtrMonitorState state) {
    state.monitor.recordOrder();
}

@Benchmark
public double benchmarkCurrentRatio(OtrMonitorState state) {
    return state.monitor.currentRatio();
}
```

### `PreTradeValidatorBenchmark`

**Target:** `PreTradeValidator.validate()` on happy path (all steps pass)
**Metric:** latency p99 (ns)
**Baseline:** <2 µs p99 (session thread budget is ~50 µs total; validator should not dominate)

```java
@Benchmark
public String benchmarkValidateNewOrder(ValidatorState state) {
    return state.validator.validate(
        state.ctx, state.instrumentId, state.rateLimitCtx, "D"
    );
}
```

---

## Acceptance Criteria Coverage

| AC ID | Test Class | Test Method(s) | Notes |
|-------|-----------|----------------|-------|
| AC-FS-01 | `MarketAcceptorLogonTest` | `should_rejectLogon_when_recoveryIncomplete` | Integration |
| AC-FS-02 | `MarketAcceptorLogonTest` | `should_rejectLogon_when_pendingCancelAllExists`, `should_acceptLogon_after_pendingCancelAllClears` | |
| AC-FS-03 | `MarketAcceptorLogonTest` | `should_useServerHeartBtInt_when_serverWinsPolicy` | |
| AC-FS-04 | `MarketAcceptorLogonTest` | `should_useClientHeartBtInt_when_clientWinsPolicy` | |
| AC-FS-05 | `MarketAcceptorLogonTest` | `should_rejectLogon_when_clientHeartBtIntBelowMin_serverWins` | |
| AC-FS-12 | `FIXTranslatorNewOrderTest` | `should_rejectUnknownSymbol_when_symbolNotInRegistry` | |
| AC-FS-13 | `FIXTranslatorNewOrderTest` | `should_rejectMissingHandlInst_when_tagAbsent`, `should_rejectHandlInstNot1_when_value2` | |
| AC-FS-14 | `MarketAcceptorLogonTest` | `should_rejectMarketDataRequestOnOrderEntryPort_when_received` | |
| AC-FS-15 | `MarketAcceptorLogonTest` | `should_rejectOrderEntryOnMarketDataPort_when_NOSReceived` | |
| AC-FS-16 | `OrderIdEncodingTest` | `should_encodeSessionIdInUpperBits_*`, `should_handleNegativeOrderId_correctly_*` | |
| AC-FS-17 | `PreTradeValidatorParticipantTest` | `should_rejectUnauthorizedSymbol_when_A2configured` | |
| AC-FS-18 | `PreTradeValidatorParticipantTest` | `should_acceptAllSymbols_when_noAllowlistConfigured` | |
| AC-COD-01 | `CancelOnDisconnectIntegrationTest` | `should_sendCancelAll_when_cleanLogout_and_codEnabled` | |
| AC-COD-02a | `CancelOnDisconnectIntegrationTest` | `should_sendCancelAll_when_socketClose_and_codEnabled` | |
| AC-COD-03 | `CancelOnDisconnectHandlerTest`, `CancelOnDisconnectIntegrationTest` | `shouldNotDispatchWhenCodDisabledForSession`, `should_notSendCancelAll_when_codDisabled` | |
| AC-COD-04 | `CancelOnDisconnectIntegrationTest` | `should_rejectReconnect_when_pendingCancelAllActive` | |
| AC-COD-05 | `CancelOnDisconnectIntegrationTest` | `should_allowReconnect_after_pendingCancelAllResolves` | |
| AC-COD-07 | `CancelOnDisconnectIntegrationTest` | `should_handleConcurrentFillAndCancelAll_correctly` | |
| AC-COD-08 | `SessionIdAllocatorTest`, `CancelOnDisconnectIntegrationTest` | `should_assignFreshSessionId_to_reconnecting_client` | |
| AC-COD-09 | `CancelOnDisconnectIntegrationTest` | `should_handleDoubleCancelAll_idempotently` | |
| AC-COD-10 | `CancelOnDisconnectIntegrationTest` | `should_preserveGtcOrders_when_codFalseAndMarketClose` | Requires TradingScheduler mock |
| AC-KS-02 | `PreTradeValidatorKillSwitchTest` | `shouldRejectNewOrderWhenSessionBlocked` | |
| AC-KS-03 | `PreTradeValidatorKillSwitchTest` | `shouldAcceptCancelRequestWhenSessionBlocked` | |
| AC-KS-07 | `PreTradeValidatorKillSwitchTest` | `shouldNotBlockOtherAccountsWhenOneAccountBlocked` | |
| AC-KS-09 | `KillSwitchRegistryTest` | `shouldRejectNewOrderWhenSessionBlocked` + text assertion | Text checked in integration |
| AC-KS-15 | `SessionDispatcherTest`, `CancelOnDisconnectHandlerTest` | command type constants verified | Unit |
| AC-KS-17 | `KillSwitchRegistryTest` | `should_beIdempotent_when_blockingAlreadyBlockedTarget` | |
| AC-KS-18 | `KillSwitchRegistryTest` | `should_maintainIndependence_when_firmAndSessionBlockedSeparately` | |
| AC-KS-24 | `PreTradeValidatorKillSwitchTest` | `shouldCheckKillSwitchBeforeInstrumentStateWhenBothFail` | |
| AC-RL-* | See [027-rate-limiting-tests.md](../features/027-rate-limiting-tests.md) | | Feature 027's coverage, as built in T-0375 |
| DC-01 | `DropCopyIntegrationTest` | `should_rejectOrderEntryFromDcSession` | AC ID = DC-01 per spec |
| DC-05 | `DropCopyIntegrationTest` | `should_deliverTradeCaptureReport_when_fillOccurs_and_dcSessionConnected` | |
| DC-06 | `TradeCaptureReportBuilderTest` | `should_buildNoSidesGroup_with_twoEntries` | Both sides in each report |
| DC-07 | `DropCopyServiceTest` (T-0606; `DropCopyDispatcherTest` before it) | the default subscription, a request's snapshot, `PossResend` | |
| DC-08 | `DropCopyIntegrationTest` | `should_gapFill_on_dcReconnect_when_sessionReconnects` | |
| DC-09 | `DropCopyIntegrationTest` | `should_notDeliverLifecycleEvents_to_dcSession` | |
| DC-15 | `DropCopyIntegrationTest` | `should_includeUniqueTradeReportId_on_each_report` | |
| DC-21 | `DropCopyIntegrationTest` | `should_deliverToBothFirms_when_crossFirmTrade` | |
| AC-SL-01 | `SessionHaRecoveryTest` | `should_rebuildOrderContextStore_from_appendLog_on_restart` | |
| AC-SL-02 | `SessionHaRecoveryTest` | `should_persistAndRecoverWatermark_across_restart`, `should_terminateProcess_when_watermarkFsyncFails` | |
| AC-SL-02b | `SessionHaRecoveryTest` | `should_warnAndStartFromZero_when_watermarkFileCorrupt` | |
| AC-SL-03 | `SessionHaRecoveryTest` | `should_processEventLog_from_watermark_on_startup` | |
| AC-SL-04 | `SessionHaRecoveryTest` | `should_notAcceptLogon_until_recovery_complete` | |
| AC-SL-06 | `QuiescenceMonitorTest`, `SessionHaRecoveryTest` | `should_rejectNewLogon_in_quiesenceWaitingMode` | |
| AC-SL-07 | `SessionHaRecoveryTest` | `should_rejectNewLogon_in_quiesenceWaitingMode` | |
| AC-SL-08 | `QuiescenceMonitorTest`, `SessionHaRecoveryTest` | `should_grantQuiescence_when_allConditionsMet` | |
| AC-SL-09 | `QuiescenceMonitorTest` | `should_reportBlockingConditions_when_queuesNotEmpty`, `should_reportCommandRate_as_metric` | |
| AC-SL-10 | `QuiescenceMonitorTest` | `should_alertAndContinueWaiting_*`, `should_forceShutdown_*` | |
| AC-SL-16 | `SessionHaRecoveryTest` | `should_discardDuplicateEvents_when_failoverReplaysEvents` | |
| AC-SL-17 | `SessionHaRecoveryTest` | `should_blockCatchUp_until_matchingLayerEmitsRecovered` | |

---

## Test Configuration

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
  order-entry:
    port: 0       # ephemeral; assigned at test startup
  market-data:
    port: 0
  drop-copy:
    port: 0
  sessions:
    heartbeat-policy: SERVER_WINS
    seq-num-reset-policy: CONTINUE
    double-logon-policy: FORCE_LOGOUT_OLD
    min-heartbeat-interval: 5
  session:
    store-type: MEMORY
    store-path: ./target/test-sessions
    log-path: ./target/test-session-logs
    reference-price:
      store-type: NONE
  pre-trade:
    transact-time-staleness-ms: 30000
    transact-time-future-skew-ms: 5000
    max-resting-orders: 1000
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
      lowest-price: "0.0001"
      highest-price: "999999"
      min-qty: 1
      max-qty: 1000000
      lot-size: 1
    - id: 2
      symbol: MSFT
      tick: "0.01"      # 0.01 = 10_000_000 at the venue scale (× 10⁹)
  sessions:
    - sender-comp-id: MARKET
      target-comp-id: TEST_CLIENT
      cancel-on-disconnect: true
      allowed-instruments: "*"
      firm-id: "FIRM_A"
    - sender-comp-id: MARKET
      target-comp-id: DC_CLIENT
      session-type: DROP_COPY
      firm-id: "FIRM_A"
```

**JUnit 5 tags:**
- `@Tag("unit")` — fast; no I/O; no Spring context; no QFJ socket
- `@Tag("integration")` — embedded QFJ acceptor; in-process transport; ephemeral ports
- `@Tag("perf")` — JMH benchmarks; run after `mvn package`
- `@Tag("concurrency")` — multi-threaded tests (e.g., `DropCopyDispatcherTest` concurrent path)

```xml
<!-- pom.xml — surefire to separate unit from integration -->
<plugin>
  <groupId>org.apache.maven.plugins</groupId>
  <artifactId>maven-surefire-plugin</artifactId>
  <configuration>
    <groups>unit,concurrency</groups>
    <excludedGroups>integration,perf</excludedGroups>
  </configuration>
</plugin>
<plugin>
  <groupId>org.apache.maven.plugins</groupId>
  <artifactId>maven-failsafe-plugin</artifactId>
  <configuration>
    <groups>integration</groups>
  </configuration>
</plugin>
```

---

## Gaps and Risks

| Area | Gap | Mitigation |
|------|-----|-----------|
| **QFJ heartbeat-timeout CoD** (AC-COD-02b) | Triggering a heartbeat timeout requires real wall-clock time (`2 × HeartBtInt`). With the default 30 s interval, this test would take >60 s. | Set `HeartBtInt` to the minimum (5 s, per `min-heartbeat-interval`) for this specific integration test. Use `@Timeout(15, unit=SECONDS)`. |
| **CONTINUE seq-num-reset policy ResendRequest** (AC-FS-06, AC-FS-07) | Full gap-fill round-trip with QFJ FileStore requires a restarting socket client. | Use a separate `SocketInitiator` (QFJ initiator) in the integration test; requires file system for QFJ store. Tag `@Tag("integration")` and run under failsafe. |
| **FILE store persistence across restart** (AC-FS-20) | Verifying QFJ FileStore survival across a simulated restart requires real file I/O and two sequential `SocketAcceptor` lifecycles. | Implemented in `SessionHaRecoveryTest` with a `@TempDir`-backed FileStore path. |
| **CancelOnDisconnect gap-fill for Cancelled reports** (AC-COD-06) | Requires reconnected client to issue `ResendRequest` and receive CoD Cancelled reports. | Covered by `CancelOnDisconnectIntegrationTest` using QFJ `FileStoreFactory` on `@TempDir`. |
| **Kill switch integration flow** (AC-KS-01 through AC-KS-16) | Full kill switch integration (admin API → sequencer → matching → session layer unblock) spans multiple modules. | AC-KS tests that are annotated `Integration` in the requirements are deferred to `market-app` integration tests. Unit tests in this module cover `KillSwitchRegistry` state, `PreTradeValidator` step 0 enforcement, and `KillSwitchNotifier` text. |
| **QuiescenceMonitor wall-clock timing** (AC-SL-08) | Quiescence requires `min-quiet-seconds` to elapse. | Use a small value (1 s) in test config; inject a `FakeClockSource` so the monitor's internal timer can be advanced without real sleep. |
| **CoD + RFQ PendingWithdrawAll independence** | Cross-gate independence is stated in the design but requires an RFQ session. | Defer to `market-app` integration tests which wire both order-entry and RFQ transports. |
| **JDBC-backed FirmConfigLoader** | `JdbcReferencePriceStoreTest` and JDBC config loading path tested with H2. | H2 is declared test-scope only. Production requires PostgreSQL; JDBC semantics are structurally identical so H2 coverage is sufficient for unit testing. |
| **Topology B/C Chronicle Queue log** | `OrderContextStore` Chronicle Queue persistence and `EventLogCatchUpReader` tailer require Chronicle Queue on the test classpath. | Both `SessionHaRecoveryTest` tests that exercise persistence must activate a `persistence=true` test profile with an in-memory Chronicle Queue backed by a `@TempDir`. In CI environments without Chronicle Queue, these tests are excluded by the `@Tag("integration")` failsafe profile. |
