# Feature 033 — Instrument Groups: Test Design

> Source: [implementation design](033-instrument-groups.md) and [system requirements](../../system-design/features/033-instrument-groups/requirements.md)

---

## 1. Test Strategy

The feature has three behaviorally distinct surfaces, each with its own test depth:

| Surface | Test depth | Tooling |
|---------|------------|---------|
| Pure domain types and `InMemoryInstrumentGroupService` | Unit (high; ≥ 90% line coverage of `InMemoryInstrumentGroupService`) | JUnit 5 + AssertJ |
| `InstrumentEffectiveConfigResolver` resolution algorithm and cache invalidation | Unit (≥ 95% line and branch coverage) | JUnit 5 + AssertJ |
| Admin REST + FIX surface | Unit (controller mutation tests + error tests) | JUnit 5 + AssertJ + Mockito + `@WebMvcTest`-style direct controller construction |
| Topology B/C cross-process broadcast | Integration (B2I) | `@SpringBootTest(classes = TopologyBSystemConfiguration)` with embedded H2 and Chronicle Queue, similar to `MembershipServiceB2ITest` |
| Topology C distributed RFQ engines | System | `market-system-tests` two-process harness, similar to `TopologyCRelaySystemTest` |
| Allocation-free hot path | Performance | JFR allocation profile in the existing latency benchmark suite |

Every requirements AC traces to at least one test below; the traceability matrix at the end of this document binds AC → test class.

---

## 2. Unit Tests

### `market-api`

#### `InstrumentGroupTest`
- Construction validates `groupId` non-blank and character set.
- All field withers preserve other fields and update only the targeted field.
- `equals` / `hashCode` are derived from the record contract.

#### `InstrumentTest` (existing — extend)
- Add cases for the new `groupId` field: non-blank validation, default-when-absent (`"DEFAULT"`), `withGroupId` updates `updatedAtNanos`.

#### `InMemoryInstrumentGroupServiceTest`
- `createGroup` happy path → `findGroup` returns the group; `allGroups` includes it; listener fires with `ChangeSource.REST`.
- `createGroup` duplicate → `CompletableFuture` fails with `IllegalArgumentException("DUPLICATE_GROUP_ID:...")`; `findGroup` still returns the original.
- `createGroup` missing-reason → fails ingress with `MISSING_REASON`.
- `createGroup` insufficient-role (`FIRM_ADMIN(7)`) → fails ingress with `FORBIDDEN`.
- `updateGroup` happy path → returns the post-update group; `onGroupUpdated` fires with old/new state; `findGroup` returns the new state.
- `updateGroup` non-existent group → fails with `UNKNOWN_GROUP_ID`.
- `updateGroup` partial (only `rfqQuoteWindow`) → other fields preserved; one listener call with old/new differing only in the changed field.
- `updateGroup` no-op (same values) → listener fires (per ADR 015 listener-on-every-mutation contract); resolver does nothing for instruments whose effective values are unchanged.
- `updateGroup` risk-only with `RISK_ADMIN` principal → succeeds.
- `updateGroup` non-risk with `RISK_ADMIN` principal → 403.
- `deleteGroup` empty group → succeeds; `findGroup` returns empty; listener fires.
- `deleteGroup` non-empty group → fails with `GROUP_NOT_EMPTY`; `findGroup` still returns the group.
- `deleteGroup` of `DEFAULT` → fails with `IMMUTABLE_GROUP`.
- Listener exception isolation: a listener that throws does not stop other listeners from firing; the mutation is considered applied.
- Concurrent `createGroup` of the same `groupId` from two threads → exactly one succeeds, the other gets `DUPLICATE_GROUP_ID`.
- `instrumentsInGroup` reflects assignments via the `InstrumentService.onInstrumentUpdated` listener.

#### `InstrumentEffectiveConfigResolverTest`
- Cold-path miss → `effective(id)` for an instrument never seen before triggers a synchronous rebuild and returns the resolved config.
- Three-tier resolution per `GroupableField`:
  - Tier-1 wins: instrument-level override + group-level value + venue default → returns instrument value.
  - Tier-2 wins: no instrument override, group-level value present → returns group value.
  - Tier-3 wins: no instrument override, no group-level value → returns venue default.
  - `sourceTier` records the tier each field came from.
- Group reassignment: instrument moves from group A (window 30s) to group B (window 60s) → resolver returns 30s before reassign, 60s after; `onEffectiveConfigChanged` fires for `RFQ_QUOTE_WINDOW` with old=30s, new=60s.
- Group field change: `updateGroup(A, rfqQuoteWindow=45s)` → every instrument in group A without an instrument-level override sees `onEffectiveConfigChanged` fire with old=30s, new=45s; instruments with their own override see no event (effective value unchanged).
- Venue default change: `SystemConfigService.set(RFQ_QUOTE_WINDOW, 90s)` → every instrument resolving via tier-3 sees an event; instruments resolving via tier-1 or tier-2 see none.
- DEFAULT group: an instrument with `groupId = "DEFAULT"` and no instrument-level override resolves every field to the venue default; the in-memory DEFAULT view is never queried from the catalog.
- Atomicity: under a concurrent reader, `effectiveValue` returns either the pre-rebuild or post-rebuild value — never a torn `InstrumentEffectiveConfig` instance. (Uses `ConcurrentHashMap.put` semantics; verified with a stress test that interleaves rebuild and read.)
- Allocation-free hot path: 1M `effectiveValue` calls allocate ≤ 0 bytes (verified via `JmhBlackhole` + JFR `TLABs allocated` counter; threshold proven below noise floor).
- `warmCache()` populates entries for every instrument known to `instrumentService.allInstruments()`.
- Listener subscriber that itself unregisters mid-fire does not throw.

#### `MarketConfigValidatorInstrumentGroupsTest`
- YAML with duplicate `groupId` → FATAL with code `DUPLICATE_GROUP_ID`.
- YAML with `instruments[].groupId` referring to a missing group → FATAL with code `UNKNOWN_GROUP_REFERENCE`.
- YAML with an unknown field inside a group entry → FATAL with code `UNKNOWN_GROUP_FIELD`.
- YAML with explicit `DEFAULT` group whose values match venue defaults → no warning.
- YAML with explicit `DEFAULT` group whose values differ from venue defaults → WARN, not FATAL.
- YAML with no `instrument-groups` block → no fatals; the implicit DEFAULT view is auto-materialized.

### `market-admin`

#### `AdminInstrumentGroupRestControllerMutationTest`
- Mirrors `AdminMembershipRestControllerMutationTest` shape (`InMemoryInstrumentGroupService` + `VENUE_OPERATOR` principal in the mocked request):
  - `createGroup` happy path → 200 + body containing the new group.
  - `createGroup` missing reason → 400 `MISSING_REASON`.
  - `createGroup` missing groupId / name → 400 `INVALID_REQUEST`.
  - `createGroup` duplicate → 409 `DUPLICATE_GROUP_ID`.
  - `updateGroup` happy path → 200.
  - `updateGroup` missing reason → 400.
  - `updateGroup` empty update body → 400 (or 200 no-op — pick at controller level, document in the controller Javadoc).
  - `updateGroup` unknown groupId → 404.
  - `deleteGroup` empty group → 200.
  - `deleteGroup` non-empty → 409 `GROUP_NOT_EMPTY` with body listing instrument IDs.
  - `deleteGroup` of DEFAULT → 409 `IMMUTABLE_GROUP`.
- Read endpoints:
  - `listGroups` returns sorted-by-groupId list.
  - `getGroup` known → 200; unknown → 404.
  - `listInstruments` returns sorted instrument IDs.

#### `AdminInstrumentGroupRestControllerErrorTest`
- Mirrors `AdminConfigRestControllerErrorTest`:
  - Service `CompletableFuture` never completes → 504 `TIMEOUT`.
  - Service fails with `ConfigValidationException(FORBIDDEN, ...)` → 403.
  - Service fails with `IllegalArgumentException("UNKNOWN_GROUP_ID:...")` → 404.
  - Service fails with `IllegalArgumentException("GROUP_NOT_EMPTY:...")` → 409.
  - Service fails with `IllegalArgumentException(other)` → 400.
  - Service fails with `RuntimeException` → 500.
  - No auth attribute → anonymous principal → 403 (anonymous has no `VENUE_OPERATOR`).

#### `InstrumentGroupMBeanTest`
- All getters delegate to the underlying service:
  - `getGroupCount` reflects `allGroups().size()`.
  - `getGroupSummary` returns sorted compact representation.
  - `findGroup(known)` / `findGroup(unknown)`.
  - `getInstrumentsInGroup` returns CSV of sorted IDs.

#### `AdminFIXHandlerInstrumentGroupTest` (extension to existing fixture)
- UserRequest with wire value 66 + valid JSON body + reason → routes to `InstrumentGroupService.createGroup`; `findGroup(groupId).isPresent()`.
- UserRequest with wire value 66 + missing reason → no service call (ingress reject).
- UserRequest with wire value 66 + duplicate groupId → service call returns failed future; UserResponse status = 7 (failure).
- UserRequest with wire value 67 (UPDATE) + unknown groupId → 7.
- UserRequest with wire value 68 (DELETE) + non-empty group → 7.

---

## 3. Integration Tests (B/C)

#### `InstrumentGroupBroadcastB2ITest`
Two `InstrumentGroupService` instances backed by the same `AdminBroadcastChannel`:

- Operator creates a group on instance A → instance B observes the group within 100ms.
- Operator updates a group on instance A → instance B observes; both instances' resolvers reflect the new effective config for affected instruments.
- Operator deletes a group on instance A → instance B observes the deletion.
- Both instances independently process an instrument-reassignment broadcast and converge on the same `instrumentsInGroup` membership.
- Replay-on-restart: instance B is shut down, three group commands are applied to instance A, instance B is restarted reading from queue start → instance B observes all three commands and converges with instance A.

#### `InstrumentGroupJdbcDualWriterTest`
- `set` / `update` / `delete` group via `InstrumentGroupJdbcDualWriter` → row appears / updates / deletes in the `instrument_groups` H2 table; `instrument_group_audit` (or `config_audit` per ADR open question) row written.
- Concurrent broadcast publish + JDBC write — log-first contract: a JDBC write failure leaves the broadcast intact (next retry back-fills); a broadcast publish failure means no JDBC write either.

#### `InstrumentGroupConfigurationProfileTest`
Spring profile test: `@SpringBootTest` with `topology-a` and `topology-b-primary` profiles. Each verifies:
- `InstrumentGroupService` bean is wired.
- `InstrumentEffectiveConfigResolver` bean is wired and has its cache warmed.
- `MarketConfigValidator` runs to completion without fatal.

---

## 4. System Tests (Topology C)

#### `InstrumentGroupTopologyCSystemTest`
Two RFQ engine processes on different simulated hosts (existing `market-system-tests` two-process harness):

- AC-9 verification: operator REST PUT against host 1 admin → both RFQ engines observe the new effective config; an RFQ submitted to either engine after observation uses the new value.
- AC-7 verification: instrument-to-group reassignment propagates to both engines.
- AC-14 verification: kill host 2's RFQ engine, apply two group commands against host 1, restart host 2 → host 2 replays from the broadcast queue and converges.

This test extends the existing topology-c primary test infrastructure (T-0001 work in progress); the test depends on T-0001's `TestResetService` plumbing being complete.

---

## 5. Performance Tests

#### `InstrumentEffectiveConfigResolverPerfTest`
- Microbenchmark: 100 instruments × 10 groups × 1M `effectiveValue` calls per thread × 4 threads. Asserts:
  - Mean call latency ≤ 30ns (single `ConcurrentHashMap.get` + record field read).
  - Total allocation per million calls ≤ 0 bytes (within JFR noise floor).
- Group-update fan-out: time to rebuild 100 instruments after a single `updateGroup` ≤ 1ms.

Runs as part of the existing latency benchmark suite, gated behind `-Pperformance` Maven profile.

---

## 6. Traceability — AC → Test Class

| AC | Test Class | Test Method |
|----|-----------|-------------|
| AC-1 | `InstrumentGroupBroadcastB2ITest` | `createGroup_propagatesToPeerProcess` |
| AC-2 | `InMemoryInstrumentGroupServiceTest` | `createGroup_duplicateId_returnsDuplicateGroupIdError` |
| AC-3 | `InstrumentEffectiveConfigResolverTest` | `resolve_noOverrideAtAnyTier_returnsVenueDefault` |
| AC-4 | `InstrumentEffectiveConfigResolverTest` | `resolve_groupOverrideOnly_returnsGroupValue` |
| AC-5 | `InstrumentEffectiveConfigResolverTest` | `resolve_instrumentAndGroupOverride_returnsInstrumentValue` |
| AC-6 | `InstrumentEffectiveConfigResolverTest` | `groupUpdate_firesOnlyForInstrumentsWithoutOwnOverride` |
| AC-7 | `InstrumentGroupTopologyCSystemTest` | `instrumentReassignment_switchesEffectiveWindow` (also `InstrumentEffectiveConfigResolverTest.reassignmentChangesEffectiveValues`) |
| AC-8 | `InstrumentGroupBroadcastB2ITest` | `replayFromStart_convergesWithRunningPeer` |
| AC-9 | `InstrumentGroupTopologyCSystemTest` | `groupUpdate_propagatesToBothRfqEngines` |
| AC-10 | `InMemoryInstrumentGroupServiceTest` | `deleteGroup_nonEmpty_returnsGroupNotEmpty` |
| AC-11 | `InMemoryInstrumentGroupServiceTest` | `deleteGroup_default_returnsImmutableGroup` |
| AC-12 | `AdminInstrumentGroupRestControllerMutationTest` | `createGroup_missingReason_returns400` |
| AC-13 | `AdminInstrumentGroupRestControllerErrorTest` | `createGroup_firmAdminPrincipal_returns403`, `updateGroup_riskAdmin_nonRiskField_returns403` |
| AC-14 | `InstrumentGroupBroadcastB2ITest` | `restartReplaysSurvivingCommands` |
| AC-15 | `InstrumentEffectiveConfigResolverPerfTest` | `effectiveValue_oneMillionCalls_zeroAllocation` |
| AC-16 | `MarketConfigValidatorInstrumentGroupsTest` | `unknownGroupReference_returnsFatal`, `duplicateGroupId_returnsFatal` |
| AC-17 | `MarketConfigValidatorInstrumentGroupsTest` | `unknownGroupField_returnsFatal` |
| AC-18 | `InstrumentEffectiveConfigResolverTest` | `concurrentRebuildAndRead_neverReturnsTornInstance` |
| AC-19 | `InMemoryInstrumentGroupServiceTest` | `listenerThrows_otherListenersStillFire`, `listenerInvocation_zeroAllocation` |

Every AC traces to at least one test; AC-7 and AC-13 trace to two each (one unit + one system / two unit).

---

## 7. Test Build & Run

```bash
# Unit tests only
mvn -pl market-api,market-admin test

# Unit + B/C integration
mvn -pl market-api,market-admin,market-app test

# System tests (slow; requires Chronicle Queue scratch dir)
mvn -pl market-system-tests test -Dskip.system.tests=false -Dtest=InstrumentGroupTopologyCSystemTest

# Performance benchmarks
mvn -pl market-api test -Pperformance -Dtest=InstrumentEffectiveConfigResolverPerfTest
```

---

## 8. Out-of-Scope for v1 Test Coverage

- Multi-axis grouping behaviour (deferred per requirements §Out of Scope).
- Group hierarchy / inheritance.
- Per-group authorization scoping (FIRM_ADMIN never sufficient; covered by a single negative test).
- Aeron-archive late-joiner replay (covered by F-013 / F-031 test infrastructure; this feature relies on it but does not re-test it).
