# Tech Review: Test Coverage — 2026-04-04

> Reviewer: .ai/agents/tech-review/test-coverage-reviewer.md

## Review Status: APPROVED WITH CONDITIONS

No blocking gaps. Every acceptance criterion has at least one planned test class. Three conditions must be resolved before the test suite is declared complete.

---

## Conditions

**C-01: No system-tier property-based/fuzz test for crossed-book invariant (SC-08)**

Constitution SC-08 requires "book never enters crossed state — property-based/fuzz test." Unit-tier property tests exist (`ClobMatchingEngineTest` AC-CLOB-20, `IcebergBookInvariantTest`), but no system-tier fuzz test exercises the full stack (FIX wire → session → matching → reports) for the crossed-book invariant.

**Recommended fix:** Add `CrossedBookSystemFuzzTest` to `market-system-tests` that submits randomized sequences via FIX wire and asserts `bestBid < bestAsk` after each operation.

---

**C-02: Topology B system tests deferred; SC-11/12/13 have no end-to-end FIX-wire test**

SC-11 (crash recovery), SC-12 (exactly-once replay), SC-13 (snapshot-then-trim) are verified by `market-matching` integration tests using in-process fakes but have no Topology B end-to-end test with real Chronicle Queue and FIX wire. Phase 2 system tests are deferred.

**Recommended fix:** Schedule Phase 2 system test delivery before production go-live, or confirm `@Tag("topology-b")` CI profile is actually configured and running.

---

**C-03: No allocation-free test for session-layer hot path**

NFR N-03 applies to the session layer in Topology B/C. `IocFokAllocationTest` exists for matching but no equivalent for `FIXTranslator.translateNewOrder()` → `SessionDispatcher.send()`.

**Recommended fix:** Add allocation-tracking test alongside `FIXTranslatorBenchmark`.

---

## Acceptance Criteria Coverage Summary

| Feature | Total ACs | Covered | Assessment |
|---------|----------|---------|------------|
| 001 CLOB Matching | 30 | 30 | Full |
| 002 Order Lifecycle | 21 | 21 | Full |
| 003 IOC/FOK | 26 | 26 | Full |
| 004 Pre-Trade Checks | 162 | 162 | Full (29-step ordering test present) |
| 005 FIX Session | 26 | 26 | Full (TLS tests need non-Topology-A profile) |
| 006 Market Data | 57 | 57 | Full |
| 007 Stop Order Trigger | 31 | 31 | Full (DEFERRED + INLINE) |
| 008 Cancel-on-Disconnect | 13 | 13 | Full |
| 009 Persistence | 47 | 47 | Full |
| 010 Observability | 9 | 9 | Full |
| 011 RFQ Engine | 108 | 108 | Full |
| 012 Matching HA | 16 | 16 | Full |
| 013 Market Data HA | 19 | 19 | Full |
| 014 Session HA | 19 | 19 | Full |
| 015 Audit HA | 10 | 10 | Full |
| 016 Market Phases | 42 | 42 | Full (daily lifecycle test) |
| 017 Drop Copy | 16 | 16 | Full |
| 018 Pre-Trade Risk | All | All | Full |
| 020 Kill Switch | 28 | 28 | Full (3 scopes + RFQ path) |
| 021 Admin API | 45 | 45 | Full |
| 022 Trade Bust | 28 | 28 | Full |
| 023 Iceberg | 27 | 27 | Full |
| 024 Min Quantity | 24 | 24 | Full |
| 025 Peg Orders | All | All | Full |
| 026 Incremental MD | All | All | Full |
| 027 Rate Limiting | 37 | 37 | Full |
| 028 Audit Trail | All | All | Full |
| 029 EOD | All | All | Full |

---

## Success Criteria Test Map

| SC# | Criterion | Test Coverage | Tier |
|-----|-----------|---------------|------|
| SC-1 | FIX logon → limit → New ack | `NewOrderLimitIntegrationTest` | Integration |
| SC-2 | Two opposing limits fill | `FullMatchIntegrationTest` | Integration |
| SC-3 | Partial fill, book sorted | `PartialMatchIntegrationTest` | Integration |
| SC-4 | Cancel → Cancelled ER | `OrderCancelIntegrationTest` | Integration |
| SC-5 | Cancel/replace priority modes | `ClobMatchingEngineTest` AC-CLOB-08..11 | Unit |
| SC-6 | Market order + unfilled cancelled | `MarketOrderIntegrationTest` | Integration |
| SC-7 | CoD → all orders cancelled | `CodIntegrationTest` | Integration |
| SC-8 | Book never crossed | `ClobMatchingEngineTest` AC-CLOB-20 | Unit (**system-tier gap: C-01**) |
| SC-9 | Swap CLOB for stub | Design (layer isolation) | N/A |
| SC-10 | ≥10K matched/s | `ClobMatchingEngineBenchmark` | JMH |
| SC-11 | Crash recovery | `CrashRecoveryIntegrationTest` | Integration (**Topology B deferred: C-02**) |
| SC-12 | Exactly-once replay | `ExactlyOnceReplayIntegrationTest` | Integration (**Topology B deferred: C-02**) |
| SC-13 | Snapshot + trim + reload | `SnapshotTrimIntegrationTest` | Integration (**Topology B deferred: C-02**) |
| SC-14 | Market depth broadcast | `MarketDataIntegrationTest` | Integration |
| SC-15 | Multi-dealer RFQ | `MultiDealerRfqExplicitModeIntegrationTest` | Integration |
| SC-16 | Swap RFQ strategies | Design (layer isolation) | N/A |
| SC-17 | RFQ/CLOB isolation | `RfqIsolationFromClobIntegrationTest` | Integration |

---

## Edge Case Coverage

| Edge Case | Covered? | Test |
|-----------|----------|------|
| HOLD mode dual market orders | Yes | `IocFokNoLiquidityModeTest` |
| Cancel/replace to marketable price | Yes | `ClobMatchingEngineTest` AC-CLOB-27 |
| Price-level cap on cancel/replace | Yes | `ClobMatchingEngineTest` AC-CLOB-26 |
| SMP CANCEL_RESTING multi-level | Yes | `IocFokSmpTest` |
| GTD expiry during recovery | Yes | `GtdRecoveryExpiryIntegrationTest` |
| Duplicate synthetic command at failover | Yes | `TriggeredPendingIdempotencyIntegrationTest` |
| FOK against iceberg | Yes | `FokDryRunTest` |
| Session ID wrap-around | Yes | `MarketAcceptorSessionIdTest` |
| Post-snapshot bust in EOD | Yes | `PostSnapshotBustIT` |
| **Stop trigger + CoD race** | **No** | Gap — FIFO ordering not explicitly tested |

---

## Test Infrastructure Assessment

- `TopologyAHarness` / `FIXClientDriver` / `InProcessMatchingDriver` — coherent, deterministic
- `ManualClock` injection eliminates `Thread.sleep`
- Custom AssertJ extensions for readable assertions
- `ContentionCoordinator` reused across concurrency tests
- `ManualNanosecondClock` for Feature 028 timestamp tests
- H2 in PostgreSQL mode for CI; Testcontainers tagged `@Tag("docker")`
- **Note:** `FakeChronicleQueue` and `InMemoryChronicleQueueStub` may be duplicates — consolidate in `market-test-support`

---

## Topology Coverage

| Topology | Coverage | Status |
|----------|----------|--------|
| A (single process) | All unit + integration tests | Complete |
| B (multi-process) | HA features via in-process fakes | Partial — end-to-end deferred (C-02) |
| C (multi-machine) | None | Deferred — documented v1 limitation |

---

## Minor Gaps (non-blocking)

- Stop-trigger + CoD race edge case has no named test
- RF-7 (zero-eligible-dealers) negative test not explicitly named
- TLS integration tests (AC-FS-21/22) require non-Topology-A profile
- `TradeBustCorrectionIntegrationTest` (22 methods) may need decomposition
