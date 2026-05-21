# Artio migration — test plan

How we keep the regression net intact through a multi-task, multi-phase migration. Per-task acceptance lives in each phase's tech-design doc; this is the cross-cutting strategy.

## Layers of regression coverage

| Layer | Coverage shape | Affected by migration |
|---|---|---|
| Unit tests (in-module) | Per-class behavior; mocks or local fixtures | Most rewired to use Artio fixtures; assertions unchanged |
| Integration tests (`*IT`) | Cross-module wiring; Spring contexts | A few QFJ-bound ITs need rewire; behavior unchanged |
| Perf-ITs | `MarketDataLatencyIT`, `BrokerPathLatencyIT`, `HotPathAllocationProfilingIT` | **Latency improves**; allocation stays at < 1.0 B/op |
| System tests (`*SystemTest`) | End-to-end FIX over wire; 115 tests | `FixTestClient` rewires once in T-0123; tests themselves don't change |
| Wire-parity tests | `Fix44StandardPluginWireParityTest` | **Retires** in T-0121 (ADR 032 Q4) |

## Phase-by-phase regression strategy

### T-0120 — infrastructure

No production FIX paths migrated. The smoke test only validates that Artio + Aeron + JVM coexistence doesn't break existing QFJ tests. Acceptance: all existing tests pass; the new `ArtioInfrastructureSmokeTest` passes.

### T-0121 — MD migration

Two parallel guards:

1. **Field-level parity vs. QFJ baseline.** `ArtioQfjFieldParityTest`: drives a fixed event stream through both QFJ and Artio MD acceptors, asserts every outbound `35=W`/`35=X`/`35=f`/`35=h` has identical FIX fields. Outbound field-order differences allowed within FIX standard-header rules.

2. **Perf-IT bar.** `MarketDataLatencyIT.md.snapshot-rtt` p99 ≤ 1.0 ms mandatory; stretch 200 µs. If missed, stop-and-report; the perf claim is the migration's load-bearing justification.

The wire-parity test (`Fix44StandardPluginWireParityTest`) **retires** in this task. Its job (keep F-026 and F-038 byte-equal within QFJ) was done when T-0110 closed; under Artio the byte-equality target is QFJ, which is itself going away.

### T-0122 — MD cleanup

Pure deletion task. Acceptance: all tests still pass; the deleted classes have no live callers (verified via IDE inspector or `mvn dependency:analyze`).

### T-0123 — session migration + HA topology

Three parallel guards:

1. **Field-level parity for every outbound type.** `ArtioDualEngineParityIT` covers every outbound message: `35=8`, `35=9`, `35=j`, `35=r`, `35=BQ`, `35=AE` (Drop Copy), plus the admin responses. Same shape as the T-0121 MD parity test.

2. **System-test suite.** All 115 system tests pass under Artio. The `FixTestClient` rewire is the load-bearing piece; if the test suite needs more than a few targeted fixes, it indicates a deeper Artio API mismatch that needs design re-deliberation.

3. **HA-topology smoke test.** `ArtioWarmStandbySystemTest`: stand up a primary + standby pair, kill the primary mid-flight, assert sub-second RTO with no participant TCP reconnect. **This is the load-bearing acceptance criterion** — the migration's primary justification (HA-topology trigger from ADR 024) is verified here.

### T-0124 — dependency drop

No new tests. Acceptance: all existing tests continue to pass after the QFJ jar is removed; `mvn dependency:tree` has no QFJ artifacts.

## Parity-test fixture data

Both `ArtioQfjFieldParityTest` (T-0121) and `ArtioDualEngineParityIT` (T-0123) use a shared, recorded fixture: a deterministic event stream that exercises every outbound message type with realistic field values. The fixture lives at `market-test-support/src/main/resources/parity-fixtures/`.

Updating the fixture requires regenerating the QFJ baseline once, before T-0121 starts — the baseline is checked in as the source of truth for the migration window.

## Stop-and-report triggers (cross-task)

- T-0121 p99 misses the 1.0 ms bar after honest tuning.
- T-0123 `FixTestClient` rewire looks like >6 sessions.
- T-0123 HA-topology smoke test fails for reasons other than infrastructure gaps (e.g., Artio API limitation).
- Any phase introduces an allocation regression in `HotPathAllocationProfilingIT`.
- Any phase introduces a participant-visible wire change that breaks the field-level parity guarantee from ADR 032 Q4.

Each trigger requires the executor to stop and surface the issue before continuing. No silent deferrals; no partial closure with mixed `[x]`/`[ ]` acceptance boxes.
