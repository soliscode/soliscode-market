# Test Design: Feature 027 — Rate Limiting

> Source: docs/system-design/features/027-rate-limiting/requirements.md, docs/system-design/features/027-rate-limiting/design.md, docs/tech-design/features/027-rate-limiting.md, docs/tech-design/reference/build-and-test.md
> Test framework: JUnit 5 + AssertJ (+ Mockito where a collaborator is mocked)
> State: as built in T-0375, and the throttle extension's criteria (AC-RL-68 to AC-RL-76) in T-0376; the OTR keying and market-maker criteria (AC-RL-22, AC-RL-33, AC-RL-34) for #377.

---

## Test Class Inventory

### Unit tests, `market-session` (`com.soliscode.market.session`)

| Test class | Subject | What it covers |
|-----------|---------|----------------|
| `WeightedTokenBucketTest` | `WeightedTokenBucket` | Starts full, consumes by weight, refuses short of it; continuous refill never above capacity (AC-RL-01, 03, 07); a change keeps the tokens, capped, and never refills (RL-19) |
| `MessageWeightTableTest` | `MessageWeightTable` | Each type's configured weight; defaults 0 for 35=F, q, Z and 1 for the others; every order-entry type counted and no other (AC-RL-05 to 08) |
| `ThrottleQueueTest` | `ThrottleQueue` | Copies in arrival order with type, weight and arrival times; grows keeping order; refuses a message longer than a slot |
| `BreachCounterTest` | `BreachCounter` | N throttled messages allowed, the (N+1)th passes the limit; spread messages never do; off never does; a window change keeps the recent seconds (AC-RL-54, 56, 59) |
| `RateLimitSettingsTest` | `RateLimitSettings` | The documented boot defaults; a change bumps only its own concern's generation |
| `SessionRateLimitContextFactoryTest` | `SessionRateLimitContextFactory` | Nothing configured: bucket of 100 refilling at 50 (AC-RL-43, 25); one field overridden, the others from the venue (AC-RL-41); each field, switch and extension included, applies to its session only (AC-RL-40, 42); OTR depends on `otr.max-ratio`, not the switch (RL-11) |
| `SessionRateLimitContextTest` | `SessionRateLimitContext` | Off to on: full bucket, empty breach count (AC-RL-64); test reset discards the queue and clears bucket, breach count and OTR window; a raised queue bound grows the ring, a lowered one removes nothing (AC-RL-65) |
| `RateLimitCheckerTest` | `RateLimitChecker` | Burst to capacity, capacity+1 rejected with the session text (AC-RL-01, 04); rejection consumes nothing (AC-RL-15); cancel types pass an empty bucket at weight 0 (AC-RL-35, 36, 38); cancel weight 0.5 (AC-RL-37); switch off (AC-RL-39); `DROP` (AC-RL-45); `QUEUE`, queue full, too large (AC-RL-46, 47); gate order (AC-RL-49, 50); a released message passes without a second deduction (RL-16); disconnection, under `DROP` too (AC-RL-54, 55, 59); OTR monitor, reject, zero trades, orders only (AC-RL-19, 20, 21, 23); warning once per cycle, never at 0 (AC-RL-16, 17, 18) |
| `ArtioThrottleTest` | `ArtioThrottle` with a recording `ThrottleHost` | An order, then a cancel and a replace for it, released in arrival order (AC-RL-46, 49, 50); expiry (AC-RL-48); switch-off releases everything in order, nothing expires (AC-RL-63); `QUEUE` to `REJECT` keeps the queue (AC-RL-62); the reject, the queued rejects, then the Logout (AC-RL-54); released messages do not count (AC-RL-57); venue logout rejects the queue, client disconnect discards it (AC-RL-53); `DROP` sends nothing (AC-RL-45); the warning goes through the host (AC-RL-16); a FIXP request is released and rejected with its protocol and number (Feature 042 THR-2) |
| `RateLimitKeysTest` | `RateLimitKeys` | Every venue key live, immediate, defaulting to its boot value; out-of-range values refused; a key per field for each configured session, default the boot override or `inherit`; no key for the weights or the extension (AC-RL-66) |
| `RateLimitConfigReloaderTest` | `RateLimitConfigReloader` | A venue capacity change reaches sessions without an override, keeping their tokens (AC-RL-60); a session override, then `inherit`, then RESET (AC-RL-61); each override field reaches its session only; each venue key reaches the settings and RESET restores it |
| `OrderToTradeMonitorTest` | `OrderToTradeMonitor` | Ratio, infinity with no trades, slot accumulation, the rolling window (AC-RL-19, 24, 28) |
| `PreTradeValidatorRateLimitTest` | `PreTradeValidator` step 11 | Within and over the limit; a cancel consumes no token at its default weight; no checker wired passes |

`RateLimitTestContexts` builds the contexts these tests share.

### Unit tests, `market-app`

| Test class | Subject | What it covers |
|-----------|---------|----------------|
| `RateLimitSettingsValidatorTest` (`com.soliscode.market.app`) | `RateLimitSettingsValidator` | Defaults start; every `market.rate-limit.firm.*` key refused, with the switch on and off, naming the key (AC-RL-44); a venue default out of range refused, naming its key; a per-session override out of range refused, naming the session and the field (AC-RL-43) |

### System tests, `market-system-tests`

| Test class | Topology | What it covers |
|-----------|----------|----------------|
| `RateLimitSystemTest` | A (`topology-a` profile: throttle booted off, switched on at runtime by the test; extension switch on, to show it has no effect) | Burst rejected with `ExecutionReport`s and no extension field (AC-RL-02, 67); refill (AC-RL-03); switch off and on at runtime (AC-RL-39, 64); `DROP` with no sequence gap (AC-RL-45); `QUEUE` keeps arrival order, a cancel behind its order (AC-RL-46, 49); a released order checked again: kill switch, duplicate `ClOrdID` (AC-RL-51); disconnection, cancel-on-disconnect and re-logon (AC-RL-54, 58, 25); client logout discards the queue (AC-RL-53); runtime venue capacity and a per-session override, `inherit`, RESET (AC-RL-60, 61) |
| `TopologyCRateLimitSystemTest` | C | Burst rejected (AC-RL-01, 02); refill (AC-RL-03); the OTR monitor wired; two sessions of one firm have their own buckets (RL-1) |
| `OtrRejectSystemTest`, `TopologyCOtrRejectSystemTest` | A, C | OTR `REJECT` mode over the wire (AC-RL-20) |

Each system test is registered in a `ForkGroup*` suite.

---

## Acceptance Criteria Coverage

| AC | Covered by |
|----|-----------|
| AC-RL-01, 04 | `RateLimitCheckerTest`, `WeightedTokenBucketTest`, `TopologyCRateLimitSystemTest` |
| AC-RL-02 | `RateLimitSystemTest`, `TopologyCRateLimitSystemTest` |
| AC-RL-03 | `WeightedTokenBucketTest`, `RateLimitSystemTest`, `TopologyCRateLimitSystemTest` |
| AC-RL-05 to 08 | `MessageWeightTableTest`, `WeightedTokenBucketTest` |
| AC-RL-09, 40 to 43 | `SessionRateLimitContextFactoryTest`, `RateLimitSettingsValidatorTest` |
| AC-RL-15 | `RateLimitCheckerTest` |
| AC-RL-16 to 18 | `RateLimitCheckerTest`, `ArtioThrottleTest` |
| AC-RL-19 to 21, 23, 24, 28 | `RateLimitCheckerTest`, `OrderToTradeMonitorTest`, `OtrRejectSystemTest` |
| AC-RL-22, 33, 34 | Not built (#377) |
| AC-RL-25 | `SessionRateLimitContextFactoryTest`, `RateLimitSystemTest` (re-logon) |
| AC-RL-27 | The `RateLimitMetrics` calls in `RateLimitCheckerTest` and `ArtioThrottleTest` |
| AC-RL-29, 39 | `RateLimitCheckerTest`, `PreTradeValidatorRateLimitTest`, `RateLimitSystemTest` |
| AC-RL-35 to 38 | `RateLimitCheckerTest`, `PreTradeValidatorRateLimitTest` |
| AC-RL-44 | `RateLimitSettingsValidatorTest` |
| AC-RL-45 | `RateLimitCheckerTest`, `ArtioThrottleTest`, `RateLimitSystemTest` |
| AC-RL-46 to 50 | `RateLimitCheckerTest`, `ArtioThrottleTest`, `ThrottleQueueTest`, `RateLimitSystemTest` |
| AC-RL-51 | `RateLimitSystemTest` |
| AC-RL-53 | `ArtioThrottleTest`, `RateLimitSystemTest` |
| AC-RL-54 to 59 | `BreachCounterTest`, `RateLimitCheckerTest`, `ArtioThrottleTest`, `RateLimitSystemTest` |
| AC-RL-60, 61 | `RateLimitConfigReloaderTest`, `RateLimitSystemTest` |
| AC-RL-62, 63 | `ArtioThrottleTest` |
| AC-RL-64, 65 | `SessionRateLimitContextTest`, `RateLimitSystemTest` |
| AC-RL-66 | `RateLimitKeysTest` |
| AC-RL-67 | `RateLimitSystemTest` |
| AC-RL-68 | `FixThrottleExtensionTest`, `ArtioMarketAcceptorBranchesTest`, `Fix50Sp2ThrottleExtensionSystemTest` |
| AC-RL-69 | `FixThrottleExtensionTest`, `ArtioThrottleTest`, `ArtioMarketAcceptorBranchesTest`, `Fix50Sp2ThrottleExtensionSystemTest` |
| AC-RL-70, 71, 76 | `FixThrottleExtensionTest` (76 also `ArtioMarketAcceptorBranchesTest`) |
| AC-RL-72 | `ArtioThrottleTest`, `InboundOrderContextTest`, `ArtioMarketAcceptorBranchesTest` |
| AC-RL-73 | `FixThrottleExtensionTest`, `ReleasedRequestsTest`, `ArtioMarketAcceptorBranchesTest` |
| AC-RL-74 | `ArtioThrottleTest`, `FixThrottleExtensionTest`, `Fix50Sp2ThrottleExtensionSystemTest` |
| AC-RL-75 | `ArtioThrottleTest`, `Fix50Sp2ThrottleExtensionSystemTest` |
| AC-RL-10 to 14, 26, 30 | Removed with the firm bucket |

---

## Test Execution

```bash
# The rate-limit unit tests of market-session (tier 1 runs all of the module's tests)
mvn -pl market-session test -Djacoco.check.skip=true -Dtest="WeightedTokenBucketTest,MessageWeightTableTest,ThrottleQueueTest,BreachCounterTest,RateLimitSettingsTest,SessionRateLimitContextFactoryTest,SessionRateLimitContextTest,RateLimitCheckerTest,ArtioThrottleTest,FixThrottleExtensionTest,ReleasedRequestsTest,RateLimitKeysTest,RateLimitConfigReloaderTest,OrderToTradeMonitorTest,PreTradeValidatorRateLimitTest"

# The boot checks
mvn -pl market-app test -Djacoco.check.skip=true -Dtest=RateLimitSettingsValidatorTest

# The system tests, against the installed jars
mvn -pl market-system-tests test -Dskip.system.tests=false -Djacoco.skip=true -Dtest="RateLimitSystemTest,TopologyCRateLimitSystemTest,Fix50Sp2ThrottleExtensionSystemTest"
```

The `market-session` tests are plain JUnit, with no Spring context: the classes are annotation-free and built directly. Time-dependent tests (refill, expiry, the breach window) wait on the real clock for short intervals; `double` token counts are compared with a tolerance.

---

## Gaps

- OTR keying per `participantId`, the cancel types in the OTR count, and the market-maker exemption have no tests until #377.
- No test runs a session-layer failure with messages queued; Rule RL-17 says they are lost, and nothing in the venue keeps them.
