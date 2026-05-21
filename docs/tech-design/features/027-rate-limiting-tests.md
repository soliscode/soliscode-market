# Test Design: Feature 027 — Rate Limiting

> Source: docs/system-design/features/027-rate-limiting/requirements.md, docs/system-design/features/027-rate-limiting/design.md, docs/tech-design/features/027-rate-limiting.md, docs/tech-design/reference/build-and-test.md, docs/tech-design/reference/java-conventions.md, docs/tech-design/reference/framework-patterns.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

All test classes live in `market-session` under `src/test/java/com/soliscode/market/session/`.

| Test Class | Category | Primary Subject | AC Coverage |
|-----------|----------|-----------------|-------------|
| `WeightedTokenBucketTest` | Unit | `WeightedTokenBucket` | AC-RL-01 through AC-RL-08, AC-RL-15, AC-RL-16, AC-RL-17, AC-RL-18 |
| `FirmTokenBucketTest` | Unit | `FirmTokenBucket` | AC-RL-10, AC-RL-11, AC-RL-12 |
| `FirmTokenBucketRegistryTest` | Unit | `FirmTokenBucketRegistry` | AC-RL-13, AC-RL-14, AC-RL-26 |
| `MessageWeightTableTest` | Unit | `MessageWeightTable` | AC-RL-05, AC-RL-06, AC-RL-07, AC-RL-08 |
| `OrderToTradeMonitorTest` | Unit | `OrderToTradeMonitor` | AC-RL-19 through AC-RL-24, AC-RL-28 |
| `RateLimitCheckerTest` | Unit | `RateLimitChecker` | AC-RL-01 through AC-RL-29 (orchestration paths) |
| `RateLimitCheckerConcurrencyTest` | Concurrency | `FirmTokenBucket` + `RateLimitChecker` | AC-RL-30 |
| `RateLimitIntegrationTest` | Integration | `SessionHandler` + `PreTradeValidator` + `RateLimitChecker` | AC-RL-25, AC-RL-26 |
| `RateLimitMetricsTest` | Unit | `RateLimitChecker` + Agrona counters | AC-RL-27, AC-RL-28 |
| `RateLimitSystemTest` | System | `RateLimitChecker` + `SessionRateLimitContextFactory` + `FirmTokenBucket` | AC-RL-02, AC-RL-03, AC-RL-13 |

---

## Fixtures and Builders

### `TokenBucketFixtures`

Shared factory methods for constructing `WeightedTokenBucket` and `FirmTokenBucket` instances in common test configurations:

```java
// Full bucket: capacity 100, refill 50/s
static WeightedTokenBucket fullBucket() { return new WeightedTokenBucket(100.0, 50.0); }

// Exhausted bucket: capacity 100, starts with 0 tokens
static WeightedTokenBucket emptyBucket() { ... }  // consume all tokens immediately

// Custom capacity bucket
static WeightedTokenBucket bucketWith(double capacity, double refillPerSecond) { ... }

// FirmTokenBucket equivalents
static FirmTokenBucket fullFirmBucket() { return new FirmTokenBucket(500.0, 200.0); }
static FirmTokenBucket emptyFirmBucket() { ... }
```

### `MessageWeightTableFixtures`

```java
// Default weights: all 1.0
static MessageWeightTable defaultWeights() { ... }

// Custom weights map
static MessageWeightTable withWeights(Map<String, Double> overrides) { ... }

// Cancel-discounted: cancel weight 0.5, all others 1.0
static MessageWeightTable cancelDiscounted() { ... }

// Zero-weight for a specific MsgType (effectively exempt)
static MessageWeightTable withZeroWeight(String msgType) { ... }
```

### `FirmTokenBucketRegistryBuilder`

```java
// Registry with one firm, full bucket
static FirmTokenBucketRegistry singleFirm(int firmId, double capacity, double refillPerSecond) { ... }

// Registry with multiple firms
static FirmTokenBucketRegistry multiFirm(Map<Integer, FirmTokenBucket> buckets) { ... }

// Empty registry (no firm buckets registered)
static FirmTokenBucketRegistry empty() { return new FirmTokenBucketRegistry(); }
```

### `OrderToTradeMonitorFixtures`

```java
// Monitor with 5-second window (short window enables time-sensitive tests)
static OrderToTradeMonitor shortWindow() { return new OrderToTradeMonitor(5); }

// Monitor with standard 300-second window
static OrderToTradeMonitor standardWindow() { return new OrderToTradeMonitor(300); }
```

### `SessionRateLimitContextFixtures`

```java
// Context with both bucket and OTR monitor active
static SessionRateLimitContext withBucketAndOtr(WeightedTokenBucket bucket, OrderToTradeMonitor otr) { ... }

// Context with bucket only (OTR disabled)
static SessionRateLimitContext bucketOnly(WeightedTokenBucket bucket) { ... }

// Null context (rate limiting fully disabled)
static SessionRateLimitContext disabled() { return new SessionRateLimitContext(null, null); }
```

### `RateLimitCheckerBuilder`

Provides fluent construction of `RateLimitChecker` for test scenarios:

```java
RateLimitCheckerBuilder builder = RateLimitCheckerBuilder.create()
    .withWeightTable(MessageWeightTableFixtures.defaultWeights())
    .withFirmBucketRegistry(FirmTokenBucketRegistryBuilder.empty())
    .firmBucketEnabled(false)
    .warningThresholdPct(null)        // disabled
    .otrMaxRatio(null)                 // disabled
    .otrAction(OtrAction.MONITOR);

RateLimitChecker checker = builder.build();
```

### `MockSessionNotifier`

A test double (implementing whatever interface `RateLimitChecker` uses to send `TradingSessionStatus` warnings) that records all notifications sent:

```java
class MockSessionNotifier {
    List<String> sentWarnings = new ArrayList<>();
    void sendWarning(String text) { sentWarnings.add(text); }
    int warningCount() { return sentWarnings.size(); }
    String lastWarningText() { return sentWarnings.get(sentWarnings.size() - 1); }
}
```

### Time Control

`WeightedTokenBucket` and `OrderToTradeMonitor` use `System.nanoTime()` and `System.currentTimeMillis()` respectively for refill calculations. Tests that need to control time use one of two approaches:

1. **Actual sleep** (`Thread.sleep(N)` for small intervals, ≤ 100 ms) — acceptable for unit tests that need real refill to occur.
2. **Backdating `lastRefillNanos` / `lastSlotEpochSecond`** via a package-private or test-only constructor overload that accepts the initial clock value. This allows deterministic time-advancement without sleeping.

The preferred approach for all refill-sensitive tests is option 2 (clock injection), with option 1 reserved for integration-style tests where real elapsed time is acceptable.

---

## Unit Tests

### `WeightedTokenBucketTest`

**Setup:** Each test constructs a fresh `WeightedTokenBucket` via `TokenBucketFixtures`.

#### Token consumption tests

| Method | Description | Assertion |
|--------|-------------|-----------|
| `messageWithinCapacity_isAccepted` | Bucket has 100 tokens; consume 1.0 | `tryConsume(1.0)` returns `true`; token count decreases by 1.0 |
| `messageExceedingTokens_isRejected` | Bucket has 0 tokens; consume 1.0 | `tryConsume(1.0)` returns `false`; token count unchanged |
| `exactCapacityBurst_isAccepted` | Bucket at capacity 100; submit 100 messages of weight 1.0 | All 100 return `true`; 101st returns `false` |
| `fractionalWeight_consumesPrecisely` | Bucket has 1.0 token; consume weight 0.5 | Returns `true`; remaining tokens ≈ 0.5 |
| `fractionalWeight_cancelDiscount` | Bucket has 0.6 tokens; consume weight 0.5 | Returns `true`; consume again with 0.5; returns `false` |
| `zeroWeight_neverConsumesTokens` | Bucket has 0 tokens; consume weight 0.0 | Returns `true`; token count unchanged |
| `rejectedMessage_doesNotConsumeTokens` | Bucket has 0.4 tokens; consume weight 1.0 | Returns `false`; token count still 0.4 (no deduction on rejection) |

#### Refill tests

| Method | Description | Assertion |
|--------|-------------|-----------|
| `refillOverTime_increasesTokens` | Bucket starts empty; advance clock by 1 second; refill rate 50/s | Token count ≈ 50.0 (within float tolerance 0.001) |
| `refillCappedAtCapacity` | Bucket starts empty; advance clock by 10 seconds; capacity 100, refill 50/s | Token count == 100.0 (capped, does not exceed capacity) |
| `previouslyRejected_acceptedAfterRefill` | Exhaust bucket; advance clock 1 second; send message weight 1.0 | `tryConsume(1.0)` returns `true` |
| `continuousRefill_isNotDiscreteBurst` | Advance clock 0.5 seconds; refill rate 100/s; capacity 200 | Tokens ≈ 50.0 (half-second refill; not a full-second burst at boundary) |

#### Refund tests

| Method | Description | Assertion |
|--------|-------------|-----------|
| `refund_restoresConsumedTokens` | Consume 1.0 token; refund(1.0) | Token count returns to pre-consume value (within float tolerance) |
| `refund_doesNotExceedCapacity` | Full bucket; refund(10.0) | Token count == capacity (capped) |

#### Warning threshold tests

| Method | Description | Assertion |
|--------|-------------|-----------|
| `warningFires_whenBucketBelowThreshold` | 100-token bucket; threshold 20%; consume 81 tokens | `shouldFireWarning(20.0)` returns `true` |
| `warningNotFired_whenBucketAboveThreshold` | 100-token bucket at 50 tokens; threshold 20% | `shouldFireWarning(20.0)` returns `false` |
| `warningFiredOnlyOnce_perDepletionCycle` | Bucket below threshold; call `shouldFireWarning` twice | Returns `true` first call; returns `false` second call |
| `warningResets_whenBucketRecoveries` | Bucket below threshold (warning fired); advance clock to refill above threshold; consume below threshold again | `shouldFireWarning` returns `true` (warning flag reset on recovery) |
| `noWarning_whenThresholdNotConfigured` | No threshold configured (pass `null` threshold) | No `TradingSessionStatus` sent; `shouldFireWarning` method not called (verified via `MockSessionNotifier`) |

---

### `FirmTokenBucketTest`

| Method | Description | Assertion |
|--------|-------------|-----------|
| `firmBucketAccepts_whenTokensAvailable` | Firm bucket with 100 tokens; `tryConsume(1.0)` | Returns `true`; token count decremented |
| `firmBucketRejects_whenExhausted` | Firm bucket at 0 tokens; `tryConsume(1.0)` | Returns `false` |
| `firmBucketRefund_restoresTokens` | Consume 1.0; refund(1.0) | Token count returns to pre-consume level |
| `firmBucketRefill_worksOverTime` | Empty firm bucket; advance clock 1 second; refill rate 200/s | Tokens ≈ 200.0 |
| `firmBucketAcceptsExactWeight_whenExactTokensRemain` | Firm bucket has exactly 1.5 tokens; consume weight 1.5 | Returns `true`; tokens == 0.0 |

---

### `FirmTokenBucketRegistryTest`

| Method | Description | Assertion |
|--------|-------------|-----------|
| `bucketFor_returnsCorrectBucket` | Register bucket for firmId=1; call `bucketFor(1)` | Returns the registered `FirmTokenBucket` instance |
| `bucketFor_returnsNull_whenFirmNotRegistered` | Registry is empty; call `bucketFor(99)` | Returns `null` |
| `register_multiplesFirms_allRetrievable` | Register buckets for firms 1, 2, 3 | Each `bucketFor(N)` returns the correct instance |
| `reconnect_doesNotResetFirmBucket` | Register bucket for firm 1; consume some tokens; re-register does not overwrite | Token count retained across re-registration (simulates AC-RL-26) |

---

### `MessageWeightTableTest`

| Method | Description | Assertion |
|--------|-------------|-----------|
| `newOrderSingle_defaultWeight_isOne` | Default weights; `weightFor("D")` | Returns `1.0` |
| `cancelRequest_customWeight_halfToken` | Weights configured with cancel=0.5; `weightFor("F")` | Returns `0.5` |
| `zeroWeightType_isExempt` | Weights configured with quote-cancel=0.0; `weightFor("Z")` | Returns `0.0` |
| `unknownMsgType_returnsZero` | `weightFor("0")` (Heartbeat, never registered) | Returns `0.0` (exempt by default) |
| `sessionLevelMessages_neverRegistered` | Table constructed with defaults; `weightFor("A")`, `weightFor("5")`, `weightFor("0")` | All return `0.0` |
| `allDefaultWeights_areOne` | Default weight table | `weightFor` returns 1.0 for each of: `D`, `F`, `G`, `R`, `S`, `AJ`, `Z` |

---

### `OrderToTradeMonitorTest`

**Clock control:** Tests use a subclass or constructor overload that accepts an initial epoch-second value, advanced by calling a `tick(seconds)` helper.

#### Rolling window slot management

| Method | Description | Assertion |
|--------|-------------|-----------|
| `initialRatio_withNoActivity_isInfinity` | Fresh monitor; `currentRatio()` | Returns `Double.POSITIVE_INFINITY` |
| `zeroTrades_ratioIsInfinity` | Record 5 orders; no trades; `currentRatio()` | Returns `Double.POSITIVE_INFINITY` (AC-RL-23) |
| `ratioCalculation_correctWithOrdersAndTrades` | 10 orders, 2 trades in window | `currentRatio()` == 5.0 |
| `ratioExact_tenOrders_tenTrades` | 10 orders, 10 trades | `currentRatio()` == 1.0 |
| `recordOrder_incrementsCount` | Record 3 orders; 1 trade | `currentRatio()` == 3.0 |
| `recordTrade_incrementsCount` | Record 1 order; 3 trades | `currentRatio()` ≈ 0.333 |

#### Sliding window expiry

| Method | Description | Assertion |
|--------|-------------|-----------|
| `oldOrders_expireFromWindow` | Record 10 orders at t=0; advance to t=window+1; `currentRatio()` | Returns `Double.POSITIVE_INFINITY` (old orders evicted; AC-RL-24) |
| `recentActivity_retained_afterWindowAdvances` | Record 5 orders at t=0; advance 2 seconds; record 2 more orders at t=2; advance to t=window+1 | Only the 2 recent orders remain; ratio computed against 2 |
| `partialWindowExpiry_correctSlotZeroing` | 5-second window; orders at seconds 1, 2, 3; advance to second 4 | Orders at second 1 expired; only seconds 2 and 3 count |
| `fullWindowExpiry_allSlotsZeroed` | Record orders in each second slot; advance by windowSeconds | All slots zeroed; ratio returns `POSITIVE_INFINITY` |
| `noActivityGap_thenResume_correctRatio` | Record 5 orders; advance window+1 seconds (all expire); record 2 new orders; 1 trade | Ratio == 2.0 (old orders not included) |

---

### `RateLimitCheckerTest`

The `RateLimitChecker` is the primary orchestrator. These tests exercise all check paths and their interactions.

**Setup:** Construct `RateLimitChecker` via `RateLimitCheckerBuilder`; use `SessionRateLimitContextFixtures` for per-session state.

#### Session bucket checks (AC-RL-01, AC-RL-02, AC-RL-29)

| Method | Description | Assertion |
|--------|-------------|-----------|
| `message_withinSessionLimit_isAccepted` | Full session bucket; `check("D", ctx, firmId)` | Returns `null` (pass) |
| `message_exceedingSessionLimit_isRejected` | Empty session bucket; `check("D", ctx, firmId)` | Returns non-null string containing `"Session message rate limit exceeded"` |
| `rateLimitDisabled_allMessagesAccepted` | Null token bucket in context; `check("D", ctx, 0)` | Returns `null` for any message type (AC-RL-29) |
| `noGlobalConfig_noPerSessionConfig_disabled` | `RateLimitChecker` constructed with no global config; context has null bucket | Returns `null` immediately without calling `tryConsume` |

#### Message weight routing (AC-RL-05 through AC-RL-08)

| Method | Description | Assertion |
|--------|-------------|-----------|
| `newOrderSingle_weight1_consumesOneToken` | Full bucket with 1.5 tokens; `check("D", ctx, 0)` | Returns `null`; bucket has ≈ 0.5 tokens remaining |
| `cancelRequest_weight0point5_consumesHalfToken` | Weight table has cancel=0.5; bucket has 0.6 tokens | `check("F", ctx, 0)` passes; 0.1 tokens remain |
| `zeroWeightMsgType_doesNotConsume` | Zero-weight for `"Z"` (QuoteCancel); bucket has 0 tokens | `check("Z", ctx, 0)` returns `null` (exempt) |
| `customWeight_consumesCorrectAmount` | Weight table has `"G"` (CancelReplace) = 2.0; bucket has 2.5 tokens | `check("G", ctx, 0)` passes; 0.5 tokens remain |

#### Firm bucket interaction (AC-RL-10 through AC-RL-14)

| Method | Description | Assertion |
|--------|-------------|-----------|
| `firmBucketEnabled_bothPass_messageAccepted` | Session and firm buckets both full; `firmBucketEnabled=true` | `check("D", ctx, firmId)` returns `null` |
| `firmBucketExhausted_sessionHasTokens_rejectedWithFirmText` | Session bucket full; firm bucket empty; `firmBucketEnabled=true` | Returns string containing `"Firm message rate limit exceeded"` (AC-RL-11) |
| `sessionBucketExhausted_firmHasTokens_rejectedWithSessionText` | Session bucket empty; firm bucket full | Returns string containing `"Session message rate limit exceeded"` (AC-RL-12) |
| `firmRejection_refundsSessionBucket` | Session bucket has 5.0 tokens; firm bucket empty; `check("D", ctx, firmId)` | Session bucket returns to 5.0 after firm rejection (session not penalized) |
| `firmBucketDisabled_onlySessionBucketChecked` | `firmBucketEnabled=false`; firm bucket in registry is empty | `check("D", ctx, firmId)` returns `null` (firm not checked; AC-RL-14) |
| `firmIdZero_noFirmBucketLookup` | `firmBucketEnabled=true`; `firmId=0` | No `NullPointerException`; check proceeds without firm bucket deduction |

#### Per-session override (AC-RL-09)

| Method | Description | Assertion |
|--------|-------------|-----------|
| `perSessionOverride_usesSessionCapacity_notGlobal` | Global capacity=100; session override capacity=500; session bucket constructed with 500 | After 200 messages of weight 1.0, bucket not exhausted (uses override) |
| `noPerSessionOverride_fallsBackToGlobal` | Global capacity=100; no override for this session | Session bucket capacity == 100 |

#### Rejection text by message type (AC-RL-02, Rule RL-6)

| Method | Description | Assertion |
|--------|-------------|-----------|
| `newOrderSingle_rejectionText` | Session bucket empty; `check("D", ctx, 0)` | Rejection string reflects NOS rejection message text |
| `cancelRequest_rejectionText` | Session bucket empty; `check("F", ctx, 0)` | Rejection string reflects cancel rejection text |
| `cancelReplace_rejectionText` | Session bucket empty; `check("G", ctx, 0)` | Rejection string reflects cancel-replace rejection text |
| `quoteRequest_rejectionText` | Session bucket empty; `check("R", ctx, 0)` | Rejection string reflects quote-request rejection text |

#### Rejected message does not consume tokens (AC-RL-15, Rule RL-7)

| Method | Description | Assertion |
|--------|-------------|-----------|
| `rejectedMessage_tokenCountUnchanged` | Bucket has 0.4 tokens; weight 1.0; `tryConsume` returns false | Token count stays at 0.4 after rejection |
| `firmRejection_sessionBucketRefunded_noNetDeduction` | Session bucket has 2.0 tokens; firm empty; message weight 1.0 | Session bucket has 2.0 tokens after firm rejection |

#### Warning notification (AC-RL-16, AC-RL-17, AC-RL-18)

| Method | Description | Assertion |
|--------|-------------|-----------|
| `warningThresholdConfigured_warningFired` | Session bucket drops below threshold; `MockSessionNotifier` injected | Notifier receives one `TradingSessionStatus` with correct text |
| `warningTextContainsTokenCounts` | Bucket has 15 tokens of 100 capacity; threshold 20% | Warning text contains `"15/100"` and percentage value |
| `warningNotRepeatd_untilBucketRecovers` | Bucket drops below threshold; warning fires; send two more messages | Notifier still has only 1 warning (not repeated) |
| `warningResets_afterBucketRecovery` | Bucket recovers above threshold; drops again below | Second warning fires (flag was reset) |
| `noWarningThreshold_noNotificationSent` | `warningThresholdPct=null`; bucket exhausted | Notifier receives no warnings (AC-RL-18) |
| `warningFiredAfterSessionBucketPass_notBeforeRejection` | Bucket below threshold but has enough tokens; message passes | Warning fires after pass, not before |

#### OTR checks (AC-RL-19 through AC-RL-24)

| Method | Description | Assertion |
|--------|-------------|-----------|
| `otrDisabled_allMessagesPass` | `otrMaxRatio=null`; high ratio in monitor | Returns `null` (OTR not evaluated) |
| `otrMonitorMode_ratioExceeded_messageAccepted` | `otrMaxRatio=5.0`, `otrAction=MONITOR`; monitor has ratio 10.0 | Returns `null`; breach counter incremented (AC-RL-19) |
| `otrRejectMode_nosRejected_whenRatioExceeded` | `otrMaxRatio=5.0`, `otrAction=REJECT`; ratio 10.0; `check("D", ctx, 0)` | Returns rejection string containing `"Order-to-trade ratio exceeded"` (AC-RL-20) |
| `otrRejectMode_cancelRequestAlwaysPasses` | `otrAction=REJECT`; ratio 100.0; `check("F", ctx, 0)` | Returns `null` (cancel exempt; AC-RL-21) |
| `otrRejectMode_cancelReplace_isRejected` | `otrAction=REJECT`; ratio 100.0; `check("G", ctx, 0)` | Returns rejection string (CancelReplace not exempt) |
| `otrMarketMaker_exempt_fromRejection` | `otrAction=REJECT`; ratio 100.0; context has `participantRole=MARKET_MAKER` | Returns `null` (market maker exempt; AC-RL-22) |
| `otrInfinityRatio_breachesMaxRatio` | Zero trades in OTR window; `otrMaxRatio=1.0` | `currentRatio()` == `POSITIVE_INFINITY`; breach detected (AC-RL-23) |

---

### `RateLimitCheckerConcurrencyTest`

Tests concurrent access to the `FirmTokenBucket` from multiple session threads. These tests verify AC-RL-30.

| Method | Description | Assertion |
|--------|-------------|-----------|
| `concurrentDeductions_fromMultipleSessions_correctTokenCount` | Firm bucket capacity 1000; 10 threads each deduct 1 token 100 times simultaneously | Final token count == 0 (no lost deductions, no negative balance) |
| `concurrentDeductionsAndRefunds_noRace` | Interleaved `tryConsume` and `refund` from 5 threads | Token count stays within `[0, capacity]` throughout; no exception thrown |
| `firmBucketExhaustion_underConcurrentLoad_allExcessRejected` | Firm bucket capacity 10; 20 threads each attempt one deduction | Exactly 10 return `true`; remaining 10 return `false`; total successful == capacity |

**Implementation note:** Use a `CountDownLatch` to synchronize thread start times, and `ExecutorService` with `Callable<Boolean>` tasks. Accumulate results in a `ConcurrentLinkedQueue` for assertion after all threads complete.

---

### `RateLimitIntegrationTest`

Integration tests exercise the `SessionHandler` Logon/Logout lifecycle interactions. These tests use Mockito to mock the QFJ `Session` and `FIXTranslator` dependencies, isolating session lifecycle from network concerns.

| Method | Description | Assertion |
|--------|-------------|-----------|
| `sessionReconnect_resetsBucketToFullCapacity` | Session logs on; exhausts bucket; logs out; logs on again | New session bucket at full capacity; messages accepted again (AC-RL-25) |
| `sessionReconnect_doesNotResetFirmBucket` | Firm-level limiting enabled; session logs on; firm bucket partially consumed; session reconnects | Firm bucket token count unchanged after reconnect (AC-RL-26) |
| `twoSessionsSameFirm_shareFirmBucket` | Two sessions for same firm registered; each sends messages; firm bucket deducted cumulatively | Combined deductions correct; when firm bucket exhausted, both sessions rejected (AC-RL-13) |
| `onLogout_sessionBucketDiscarded` | Session logs on, then out | `SessionRateLimitContext` reference nulled after logout; no NPE on subsequent operations |

---

### `RateLimitMetricsTest`

Tests that verify Agrona counter and Micrometer gauge updates are correct.

| Method | Description | Assertion |
|--------|-------------|-----------|
| `sessionRejectedCounter_incrementedOnRejection` | Empty bucket; message sent; counter read | `rate-limit.session.rejected` Agrona counter == 1 (AC-RL-27) |
| `sessionRejectedCounter_notIncrementedOnAcceptance` | Full bucket; message sent | Counter remains at 0 |
| `firmRejectedCounter_incrementedOnFirmRejection` | Session passes, firm exhausted; message sent | `rate-limit.firm.rejected` counter == 1 |
| `warningCounter_incrementedOnWarning` | Threshold fires | `rate-limit.warning.sent` counter == 1 |
| `otrBreachCounter_incrementedInMonitorMode` | OTR exceeded in MONITOR mode | `rate-limit.otr.breach` counter == 1 |
| `otrCurrentGauge_reflectsCurrentRatio` | OTR monitor has 10 orders, 2 trades; `MetricsReporter` reads gauge | `rate-limit.otr.current` gauge value == 5.0 (AC-RL-28) |
| `sessionUtilizationGauge_reflectsTokenPct` | Bucket at 50% capacity | `rate-limit.session.utilization` gauge == 50.0 |

**Implementation note:** Use a dedicated `CountersManager` backed by in-memory `UnsafeBuffer` arrays (no external infrastructure). Pass the counter slots into `RateLimitChecker` via constructor; read and assert values after each operation.

---

## Integration Tests

### `RateLimitIntegrationTest` (extended)

Additional integration scenarios that verify end-to-end correctness within `market-session` without requiring a running FIX server:

| Method | Description | Assertion |
|--------|-------------|-----------|
| `preTradeValidatorStep11_rateLimitChecked` | `PreTradeValidator` constructed with `RateLimitChecker`; step 11 is the rate limit step | Rejection returned with correct `OrdRejReason` and `Text` when bucket exhausted |
| `preTradeValidatorStep11_otrCheckedAfterBucketPasses` | Session bucket passes; OTR ratio exceeded (REJECT mode) | NOS rejected; cancel accepted on same session |
| `preTradeValidator_earlyStepFailure_doesNotCallRateLimitChecker` | Step 5 validation fails (instrument not found) | `RateLimitChecker` never called (verified via Mockito `verify(checker, never()).check(...)`) |
| `executionReportBuilder_fillEvent_recordsTrade` | `ExecutionReportBuilder` processes `ExecType=Fill`; `OtrMonitor` mock injected | `otrMonitor.recordTrade()` called exactly once |
| `executionReportBuilder_partialFillEvent_recordsTrade` | `ExecType=PartialFill` processed | `otrMonitor.recordTrade()` called |
| `executionReportBuilder_rejectedEvent_doesNotRecordTrade` | `ExecType=Rejected` processed | `otrMonitor.recordTrade()` never called |

---

## Performance Tests (JMH)

### `WeightedTokenBucketBenchmark`

Measures the overhead of the hot-path `tryConsume` call on a single session thread.

```java
// BenchmarkMode: Throughput + AverageTime
// Warmup: 5 iterations x 1 second
// Measurement: 10 iterations x 1 second
// Fork: 1
@State(Scope.Thread)
public class WeightedTokenBucketBenchmark {

    private WeightedTokenBucket bucket;

    @Setup
    public void setup() {
        bucket = new WeightedTokenBucket(1_000_000, 1_000_000);  // effectively unlimited for steady-state bench
    }

    @Benchmark
    public boolean tryConsume_defaultWeight() {
        return bucket.tryConsume(1.0);
    }

    @Benchmark
    public boolean tryConsume_fractionalWeight() {
        return bucket.tryConsume(0.5);
    }
}
```

**Target:** `tryConsume` should complete in under 50 ns (single thread, no contention). Rate limiting runs in the session layer, not on the matching hot path — N-03 does not apply, but the overhead should be negligible relative to FIX message parsing cost.

### `FirmTokenBucketConcurrentBenchmark`

Measures throughput of `FirmTokenBucket.tryConsume` under contention from multiple threads, simulating multiple sessions for one firm.

```java
@State(Scope.Benchmark)
public class FirmTokenBucketConcurrentBenchmark {

    private FirmTokenBucket firmBucket;

    @Setup
    public void setup() {
        firmBucket = new FirmTokenBucket(1_000_000, 1_000_000);
    }

    @Benchmark
    @Threads(4)   // simulate 4 concurrent sessions
    public boolean tryConsume_4Sessions() {
        return firmBucket.tryConsume(1.0);
    }

    @Benchmark
    @Threads(8)   // simulate 8 concurrent sessions
    public boolean tryConsume_8Sessions() {
        return firmBucket.tryConsume(1.0);
    }
}
```

**Target:** Under 4 concurrent session threads, `tryConsume` throughput should not degrade to below 1M ops/sec. Contention on a `synchronized` block with a sub-microsecond critical section should be minimal for realistic session counts (< 20).

### `OrderToTradeMonitorBenchmark`

```java
@State(Scope.Thread)
public class OrderToTradeMonitorBenchmark {

    private OrderToTradeMonitor monitor;

    @Setup
    public void setup() {
        monitor = new OrderToTradeMonitor(300);
    }

    @Benchmark
    public void recordOrder() {
        monitor.recordOrder();
    }

    @Benchmark
    public double currentRatio() {
        return monitor.currentRatio();
    }
}
```

**Target:** `recordOrder()` under 100 ns; `currentRatio()` under 500 ns (requires summing 300 slots).

---

## Acceptance Criteria Coverage

| AC ID | Criterion (abbreviated) | Test Class | Test Method |
|-------|-------------------------|------------|-------------|
| AC-RL-01 | Messages within session limit accepted | `WeightedTokenBucketTest`, `RateLimitCheckerTest` | `messageWithinCapacity_isAccepted`, `message_withinSessionLimit_isAccepted` |
| AC-RL-02 | Exceeding limit rejected with correct Text | `RateLimitCheckerTest` | `message_exceedingSessionLimit_isRejected`, `newOrderSingle_rejectionText` |
| AC-RL-03 | Token bucket refills; previously rejected can send | `WeightedTokenBucketTest` | `previouslyRejected_acceptedAfterRefill` |
| AC-RL-04 | Burst up to capacity accepted; capacity+1 rejected | `WeightedTokenBucketTest` | `exactCapacityBurst_isAccepted` |
| AC-RL-05 | NOS weight 1.0 consumes 1 token | `MessageWeightTableTest`, `RateLimitCheckerTest` | `newOrderSingle_defaultWeight_isOne`, `newOrderSingle_weight1_consumesOneToken` |
| AC-RL-06 | Cancel weight 0.5 consumes 0.5 tokens | `MessageWeightTableTest`, `RateLimitCheckerTest` | `cancelRequest_customWeight_halfToken`, `cancelRequest_weight0point5_consumesHalfToken` |
| AC-RL-07 | Weight 0 does not consume tokens | `MessageWeightTableTest`, `RateLimitCheckerTest` | `zeroWeightType_isExempt`, `zeroWeightMsgType_doesNotConsume` |
| AC-RL-08 | Custom weight configured; correct tokens consumed | `MessageWeightTableTest`, `RateLimitCheckerTest` | `cancelRequest_customWeight_halfToken`, `customWeight_consumesCorrectAmount` |
| AC-RL-09 | Per-session override uses those values | `RateLimitCheckerTest` | `perSessionOverride_usesSessionCapacity_notGlobal` |
| AC-RL-10 | Firm enabled: deducts from both buckets | `RateLimitCheckerTest` | `firmBucketEnabled_bothPass_messageAccepted` |
| AC-RL-11 | Firm exhausted, session has tokens: "Firm" rejection | `RateLimitCheckerTest` | `firmBucketExhausted_sessionHasTokens_rejectedWithFirmText` |
| AC-RL-12 | Session exhausted, firm has tokens: "Session" rejection | `RateLimitCheckerTest` | `sessionBucketExhausted_firmHasTokens_rejectedWithSessionText` |
| AC-RL-13 | Multiple sessions same firm share firm bucket | `RateLimitIntegrationTest` | `twoSessionsSameFirm_shareFirmBucket` |
| AC-RL-14 | Firm not enabled: only session bucket checked | `RateLimitCheckerTest` | `firmBucketDisabled_onlySessionBucketChecked` |
| AC-RL-15 | Rejected message does not consume tokens | `WeightedTokenBucketTest`, `RateLimitCheckerTest` | `rejectedMessage_doesNotConsumeTokens`, `rejectedMessage_tokenCountUnchanged` |
| AC-RL-16 | Warning threshold fires TradingSessionStatus | `WeightedTokenBucketTest`, `RateLimitCheckerTest` | `warningFires_whenBucketBelowThreshold`, `warningThresholdConfigured_warningFired` |
| AC-RL-17 | Warning at most once per refill cycle | `WeightedTokenBucketTest`, `RateLimitCheckerTest` | `warningFiredOnlyOnce_perDepletionCycle`, `warningNotRepeatd_untilBucketRecovers` |
| AC-RL-18 | No threshold configured: no TradingSessionStatus | `WeightedTokenBucketTest`, `RateLimitCheckerTest` | `noWarning_whenThresholdNotConfigured`, `noWarningThreshold_noNotificationSent` |
| AC-RL-19 | OTR MONITOR mode: accepted, metric incremented | `RateLimitCheckerTest` | `otrMonitorMode_ratioExceeded_messageAccepted` |
| AC-RL-20 | OTR REJECT mode: NOS rejected | `RateLimitCheckerTest` | `otrRejectMode_nosRejected_whenRatioExceeded` |
| AC-RL-21 | OTR REJECT mode: Cancel accepted | `RateLimitCheckerTest` | `otrRejectMode_cancelRequestAlwaysPasses` |
| AC-RL-22 | OTR REJECT mode: market maker exempt | `RateLimitCheckerTest` | `otrMarketMaker_exempt_fromRejection` |
| AC-RL-23 | Zero trades: ratio is infinity, breaches max | `OrderToTradeMonitorTest`, `RateLimitCheckerTest` | `zeroTrades_ratioIsInfinity`, `otrInfinityRatio_breachesMaxRatio` |
| AC-RL-24 | OTR rolling window excludes outside-window messages | `OrderToTradeMonitorTest` | `oldOrders_expireFromWindow` |
| AC-RL-25 | Session reconnect resets session bucket | `RateLimitIntegrationTest` | `sessionReconnect_resetsBucketToFullCapacity` |
| AC-RL-26 | Session reconnect does not reset firm bucket | `RateLimitIntegrationTest` | `sessionReconnect_doesNotResetFirmBucket` |
| AC-RL-27 | `rate-limit.session.rejected` incremented | `RateLimitMetricsTest` | `sessionRejectedCounter_incrementedOnRejection` |
| AC-RL-28 | `rate-limit.otr.current` reflects correct ratio | `RateLimitMetricsTest` | `otrCurrentGauge_reflectsCurrentRatio` |
| AC-RL-29 | Rate limiting disabled: all messages pass | `RateLimitCheckerTest` | `rateLimitDisabled_allMessagesAccepted` |
| AC-RL-30 | Firm bucket concurrency: correct token count | `RateLimitCheckerConcurrencyTest` | `concurrentDeductions_fromMultipleSessions_correctTokenCount` |

---

## Test Configuration

### Maven module

All tests live in `market-session`. JMH benchmarks are in `market-session/src/jmh/java/`.

### JUnit 5 test tags

| Tag | Usage |
|-----|-------|
| `@Tag("unit")` | All `WeightedTokenBucketTest`, `FirmTokenBucketTest`, `MessageWeightTableTest`, `OrderToTradeMonitorTest`, `RateLimitCheckerTest`, `RateLimitMetricsTest` |
| `@Tag("integration")` | `RateLimitIntegrationTest` |
| `@Tag("concurrency")` | `RateLimitCheckerConcurrencyTest` |

### Test execution

```bash
# All rate-limiting tests
mvn test -Dtest="WeightedTokenBucketTest,FirmTokenBucketTest,FirmTokenBucketRegistryTest,MessageWeightTableTest,OrderToTradeMonitorTest,RateLimitCheckerTest,RateLimitMetricsTest,RateLimitIntegrationTest,RateLimitCheckerConcurrencyTest" -pl market-session

# Single class
mvn test -Dtest=WeightedTokenBucketTest -pl market-session

# Single method
mvn test -Dtest=WeightedTokenBucketTest#exactCapacityBurst_isAccepted -pl market-session

# JMH benchmarks (after mvn package)
java -jar market-session/target/benchmarks.jar -f 1 -wi 5 -i 10 ".*TokenBucket.*"
```

### Floating-point tolerance

All `double` comparisons use AssertJ `isCloseTo(expected, offset(0.001))` to account for floating-point arithmetic in token calculations. Do not use `isEqualTo` for `double` token counts.

### Thread safety test timeouts

`RateLimitCheckerConcurrencyTest` tests use `@Timeout(10)` (10-second JUnit timeout per test) to prevent deadlock scenarios from hanging the CI pipeline indefinitely.

### No Spring context required

All test classes in `market-session` are plain JUnit 5 tests — no `@SpringBootTest`. `RateLimitChecker`, `WeightedTokenBucket`, `FirmTokenBucket`, and related classes are annotation-free and constructed directly in tests. This satisfies the layer isolation law (market-session has no Spring dependency) and keeps tests fast.

---

## Gaps and Risks

### Gap: Clock injection strategy not yet specified in implementation

`WeightedTokenBucket` uses `System.nanoTime()` and `OrderToTradeMonitor` uses `System.currentTimeMillis()`. The tech design does not define a `Clock` abstraction or test-constructor overload. If neither is added, refill-sensitive unit tests will require actual `Thread.sleep()` calls (slow and flaky). **Recommendation:** Add a package-private constructor to both classes accepting an initial clock value, and a `tick(long nanos)` / `tick(long seconds)` helper method for test use only. This is a minor implementation addition that keeps tests fast and deterministic.

### Gap: Warning notification interface not yet specified

`RateLimitChecker` must notify the session when a warning threshold is breached (send `TradingSessionStatus`). The tech design names `MockSessionNotifier` as a test double but does not define the interface `RateLimitChecker` calls to send this notification. Before tests can be written, the interface (a `Consumer<String>` lambda, a `SessionWarningNotifier` interface, or passing the QFJ `Session` reference) must be decided. **Recommendation:** Define a `RateLimitWarningNotifier` functional interface in `market-session`; inject it into `RateLimitChecker`; tests inject `MockSessionNotifier`.

### Gap: `ParticipantRole` lookup for OTR market maker exemption

`RateLimitChecker` checks `participantRole == MARKET_MAKER` for the OTR exemption (AC-RL-22). The tech design describes the check but does not specify where the role is stored in `SessionRateLimitContext` or whether it is passed separately to `check()`. Tests for AC-RL-22 require this to be resolved. The simplest approach is to add a `boolean isMarketMaker` flag to `SessionRateLimitContext`, populated at Logon from `ParticipantRegistry`.

### Gap: `rate-limit.session.utilization` gauge update path

The tech design mentions this gauge but does not specify whether it is updated on each `tryConsume` call, each `MetricsReporter` cycle, or both. Tests in `RateLimitMetricsTest` assume `MetricsReporter`-cycle updates (pull model). If the implementation uses push on every call, the test setup changes. Clarify before implementing `RateLimitMetricsTest`.

### Risk: Concurrency tests are non-deterministic under heavy JVM load

`RateLimitCheckerConcurrencyTest` relies on thread scheduling to exercise concurrent paths. On a heavily loaded CI machine with few cores, threads may execute sequentially rather than truly concurrently. Use `@RepeatedTest(5)` for concurrency tests to increase the likelihood of exposing races, and document that a single clean run does not prove thread safety (the `synchronized` contract itself is the guarantee).

### Risk: Floating-point drift in long-running refill tests

Accumulated floating-point errors in `tokens += toAdd` across thousands of refill cycles may cause `isCloseTo(expected, offset(0.001))` assertions to fail for very long test windows. Keep refill-sensitive test scenarios to short durations (< 10 seconds simulated time) or assert with looser tolerances (`offset(0.01)`) for multi-second scenarios.

### Not tested: Dynamic reconfiguration

Feature 027 explicitly defers runtime reconfiguration to Feature 021. No tests for hot-reload of rate-limit parameters are needed in this test suite.

### Not tested: FIX wire format of rejection messages

The specific FIX fields (`OrdRejReason`, `CxlRejReason`, `BusinessRejectReason`, `Text`) are validated by `FIXTranslator` and `ExecutionReportBuilder`, not by `RateLimitChecker`. Those classes are tested in Feature 004 and Feature 005 test suites. `RateLimitChecker` returns a string reason; the translation to FIX rejection message format is covered in `PreTradeValidatorTest` (Feature 004).
