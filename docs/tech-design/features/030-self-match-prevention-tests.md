# Test Design — Feature 030: Self-Match Prevention

> Source: docs/system-design/features/030-self-match-prevention/requirements.md,
> docs/tech-design/features/030-self-match-prevention.md

## Test Class Inventory

| Test Class | Module | Category | Primary SUT |
|-----------|--------|----------|-------------|
| `ClobMatchingEngineSmpTest` | `market-matching` | Unit | `ClobMatchingEngine.isSmpBlocked`, `sweepOppositeBook` SMP branches, `processLimitOrder` aggressor-cancel emission |
| `OrderManagerSmpTest` | `market-matching` | Unit | `OrderManager.mergeAndUpdateState` aggressor + passive-side state release on SMP cancel events |
| `SelfMatchPreventionSystemTest` | `market-system-tests` | System | End-to-end FIX → matching → FIX wire round trip with SMP enabled (mode `CANCEL_BOTH`, key `ACCOUNT`) |

## Coverage by AC

| AC ID | Test Class | Test Method |
|-------|-----------|-------------|
| AC-SMP-01 | `ClobMatchingEngineSmpTest` | `cancelBoth_mode_cancels_both_sides` |
| AC-SMP-01 | `SelfMatchPreventionSystemTest` | `cancelBoth_sameAccount_cancelsBothSides` |
| AC-SMP-02 | `ClobMatchingEngineSmpTest` | `cancelResting_mode_cancels_resting_order_and_aggressor_proceeds_to_next_level` |
| AC-SMP-03 | `ClobMatchingEngineSmpTest` | `cancelAggressive_mode_cancels_aggressor_and_leaves_resting_intact` |
| AC-SMP-04 | `OrderManagerSmpTest` | `cancelBoth_releases_aggressor_and_resting_state` |
| AC-SMP-05 | `ClobMatchingEngineSmpTest` | `accountKey_does_not_block_same_firm_different_account` |
| AC-SMP-05 | `SelfMatchPreventionSystemTest` | `cancelBoth_differentAccount_fillsNormally` |
| AC-SMP-06 | `ClobMatchingEngineSmpTest` | `firmKey_blocks_same_firm_across_accounts` |
| AC-SMP-07 | `ClobMatchingEngineSmpTest` | `thirdParty_fills_normally_alongside_blocked_liquidity` |
| AC-SMP-07 | `OrderManagerSmpTest` | `cancelBoth_third_party_resting_unaffected` |
| AC-SMP-07 | `SelfMatchPreventionSystemTest` | `cancelBoth_thirdPartyRestingLiquidity_untouched` |
| AC-SMP-08 | `ClobMatchingEngineSmpTest` | `cancelAggressive_mode_partial_fill_then_cancel_when_self_match_at_next_level` |
| AC-SMP-09 | `ClobMatchingEngineSmpTest` | `cancelResting_mode_aggressor_rests_when_only_blocked_liquidity_present` |
| AC-SMP-10 | `ClobMatchingEngineSmpTest` | `none_mode_allows_self_match_at_account_level` (also covers zero-key implicit by mode=NONE) |
| AC-SMP-11 | (TODO — extend `IocFokMatchingTest`) | FOK dry-run with SMP-blocked liquidity returns `cancel` |
| AC-SMP-12 | `OrderManagerSmpTest` | `cancelBoth_releases_aggressor_and_resting_state` (verifies live order count drop and `OrderState` released) |

## Fixtures

| Fixture | Purpose |
|---------|---------|
| `EngineFixtures.engineWithSmp(mode, key)` | Construct a `ClobMatchingEngine` with the given SMP mode/key for unit tests |
| `MatchingCommandFixtures.limitBuyWithAccount(orderId, price, qty, accountId, firmId)` | Build a buy command with explicit account/firm ids |
| `MatchingCommandFixtures.limitSellWithAccount(orderId, price, qty, accountId, firmId)` | Build a sell command with explicit account/firm ids |

## System test wiring notes

`SelfMatchPreventionSystemTest` extends `TopologyASystemTest` and reuses the
shared `orderEntryClient` (CLIENT1) plus two additional clients (CLIENT2,
CLIENT3) created via `additionalOrderEntryClient`. The `topology-a` profile
sets `self-match-prevention: CANCEL_BOTH`. Other system tests are not
affected because they do not set FIX tag 1 (Account), so
`AccountRegistry.resolve(null)` returns `0` and SMP's
`aggressiveKey != 0 && aggressiveKey == restingKey` short-circuits to `false`.

The test uses `AccountRegistry.register("ACME", 1001)` (etc.) at
`@BeforeEach` to provide stable non-zero `accountId`s for the orders that
should be SMP-detectable.

## Open gaps (deferred)

- **AC-SMP-11**: extend an existing FOK unit test to assert that
  `computeFillableQty` excludes SMP-blocked orders.
- **System test for `CANCEL_RESTING` and `CANCEL_AGGRESSIVE` modes**:
  currently only `CANCEL_BOTH` is exercised end-to-end. The other two
  modes are covered exhaustively at the unit level. Adding system tests
  would require either runtime mode reconfiguration (currently
  unsupported) or a second Spring context (which conflicts with the
  shared QFJ client state in `TopologyASystemTest`). Tracked as an
  improvement; not blocking Phase 1 closure.
- **YAML-driven `self-match-prevention-key`**: currently hard-coded to
  `ACCOUNT` in `MatchingConfiguration`. A YAML key should be added so the
  FIRM-mode system test can be enabled without code changes.
