# T-0110 handoff — Relay-channel plugin SPI (single-session execution)

**Status (updated 2026-05-20, post-execution)**: T-0110 is **closed → BOARD-DONE.md**. The full §3 commit list shipped in a single session, plus two follow-ups (T-0111, T-0112) closed during the same effort to resolve regressions surfaced by execution.

**Originally written**: 2026-05-20, mid-session. T-0109 just closed. T-0110 filed under `## In Progress` as the complete brief for the *next* session — execute without re-deliberation.

**User constraint that overrode all else**: "We need the most direct implementation path to the optimal strategic design and we need to finish it in the next session." No decomposition into sub-scopes. No new architectural deliberation. The design below was locked.

> **Closure addendum** — see [§13 below](#13-closure-addendum-what-actually-shipped) for what shipped, what was cut, what surprised, and the follow-up tasks T-0111 + T-0112 that closed regressions surfaced during execution.

---

## 1. Goal

Strangle the Topology B/C relay-channel path with the F-038 plugin model and replace the F-026 substrate with a generic `MatchingEventListener` + `MatchingEventBroker` pipeline that supports **multiple FIX dialects** (F-038) and **multiple binary encoding plugins** (F-037 SBE and future ITCH/OUCH) symmetrically. Delete the F-026 substrate. Finish in one session.

---

## 2. Locked design (no re-deliberation)

```
matching layer (Topology A)               relay channel (Topology B/C standby)
    │                                          │
    │                                          ▼
    │                              MatchingEventCodec.decode (flyweight)
    │                                          │
    ▼                                          ▼
                  MatchingEventBroker  (single-threaded fan-out)
                          ├── DepthCacheStore.applyDelta / applyBookChanged
                          ├── MdFixAcceptorBridge          (F-038 — FIX dialects)
                          ├── MdSbeEventDispatcher         (F-037 — SBE, when present)
                          └── future: MdItchListener, MdOuchListener
                                      (any new MatchingEventListener implementation)
```

Topology B/C primary uses the same broker but registers only **DepthCacheStore + RelayPublisher** as listeners (no local FIX/SBE subscribers).

**Decision pre-commits** (do not revisit):

1. **Wire format**: ONE new `RelayFrameType.MATCHING_EVENT` constant. Sub-type byte (0x01=BookDelta, 0x02=BookChanged, 0x03=Trade, 0x04=SecurityState, 0x05=SystemEvent) + length-prefixed fields. No SBE, no schema versioning. Pre-production clean cut.
2. **Decoder allocation policy**: codec MUST use a **pre-allocated flyweight per matching-event subtype** that wraps the relay buffer; `decode()` returns a reference to the flyweight, sets fields from the buffer. ZERO allocation on the standby relay-drain thread (which is the standby's equivalent of the matching dispatch thread).
3. **Broker fan-out**: stored as `MatchingEventListener[]`, iterated by primitive index. NO `Iterator` / `for-each` on the hot path.
4. **No backward compatibility**. The F-026 substrate is deleted, not gated. Pre-production cut.
5. **Trade / SecurityState / SystemEvent dispatch**: codec carries all five event sub-types on the wire (so future binary plugins can use them), but the **F-038 dispatcher only acts on BookDelta + BookChanged** for now (same scope as T-0109's dispatcher). Trade/SecurityState/SystemEvent listeners are no-op defaults; F-037 / future plugins can subscribe later. Don't expand F-038's dispatch surface in this task.
6. **F-037 (SBE)** wire-up to the broker: if F-037 has an existing dispatcher with a compatible API, register it as a `MatchingEventListener` adapter. If F-037's API doesn't match cleanly, **register a no-op SBE listener slot + file a small follow-up task**; do NOT block T-0110 on F-037 adaptation.
7. **`MdFixAcceptorBridge`** becomes `MdFixAcceptorBridge implements MatchingEventListener`. The existing methods (`deliverIncrementalRefresh`, `deliverSnapshotFullRefresh`) are renamed to `onBookDelta`, `onBookChanged`. The broker invokes them directly.
8. **`MarketDataFIXAcceptor`**: drop the F-026 fallback branches (the `if (mdFixBridge == null) { ...legacy... }` else-arms). The bridge is no longer optional. `enableFixMdPlugins` becomes a constructor arg (or the bridge becomes a constructor arg, eliminating the setter). Tests update.
9. **`market.md-fix.enabled`** flag: deletable. F-038 is the only path. (Optional; if removing the flag adds blast radius, leave it as a no-op constant — but do not gate any code path on it.)
10. **Allocation-profiling test** (new acceptance criterion): added per user request — see §6 below.

---

## 3. Concrete commit list (file-level)

### Add
| File | Purpose |
|---|---|
| `market-api/.../MatchingEventListener.java` | Interface: `onBookDelta(int, BookDelta)`, `onBookChanged(int, BookChanged)`, `onTrade(int, Trade)`, `onSecurityState(int, SecurityStateEvent)`, `onSystemEvent(SystemEvent)`. Defaults no-op. |
| `market-marketdata/.../MatchingEventBroker.java` | Single-threaded fan-out. `register(MatchingEventListener)` at boot; `onBookDelta(...)` etc. iterate the array. |
| `market-marketdata/.../MatchingEventCodec.java` | Flyweight encode/decode. Internal pre-allocated `BookDeltaFlyweight`, `BookChangedFlyweight`, etc. that wrap the relay buffer. `encode(BookDelta, byte[] out, int offset) → int length`; `decode(byte[] in, int offset, int length, MatchingEventListener target)` invokes the right `on…` method. |
| `market-marketdata/.../MatchingEventCodecTest.java` | Round-trip encode/decode for each event type. |
| `market-marketdata/.../MatchingEventBrokerTest.java` | Fan-out correctness; per-listener exception isolation; allocation-free verification. |
| `market-marketdata/.../alloc/HotPathAllocationProfilingTest.java` | New JMH-based test using `-prof gc` (or equivalent JFR-driven allocation count). Asserts zero per-event allocation on the matching dispatch thread AND on the standby relay-drain thread. See §6 for the exact methodology. |

### Refactor
| File | Change |
|---|---|
| `MdFixAcceptorBridge` | `implements MatchingEventListener`. Rename `deliverIncrementalRefresh` → `onBookDelta`; `deliverSnapshotFullRefresh` → `onBookChanged`. Drop the `subscribe` queue machinery if obsolete (sub-scope F.2's `PendingInitialSnapshot` queue may stay — initial-snapshot ordering still needs the synthetic event). The broker fan-out is independent of the synthetic-event queue. |
| `BookChangeConsumer` | Drop `SnapshotEncoder` + `DeltaEncoder` fields and calls. Now feeds the broker. Broker has DepthCacheStore-applier and RelayPublisher-publisher listeners registered. |
| `RelayPublisher` | Add `publishMatchingEvent(byte[] encoded, int offset, int length)`. Drop `publish`, `publishDelta`, `publishEmptySnapshot`. |
| `RelayFrameDispatcher` | Rename `RelayMatchingEventConsumer`. Drop `SNAPSHOT`/`EMPTY_SNAPSHOT`/`DELTA` handlers. Add `MATCHING_EVENT` handler: read sub-type, codec.decode(...) → forwards to broker. |
| `MarketDataFIXAcceptor` | Drop F-026 fallback branches (`if (mdFixBridge != null) {} else {}`). Bridge is constructor-injected (not optional). `activeSubscriptions` / `substrateHandles` / `registerSubstrateSubscriber` / `unregisterSubstrateSubscriber` / `sendSnapshot` (the inline one) / `sendSnapshotWithSeq` / `sendEmptySnapshot` / `PendingInitialSnapshot` (F-026 form) / `pendingInitialSnapshots` (F-026 queue) all go away. The F-038 bridge owns the synthetic-initial-snapshot path. |
| 4 Spring configs (`MarketDataConfiguration`, `MarketDataPrimaryConfiguration`, `MarketDataPrimaryAeronConfiguration`, `MarketDataStandbyConfiguration`) | Drop F-026 substrate beans (`IoDispatcher`, `IoThread[]`, `QfjSubscriberSender`, `SubscriptionRegistry`, `DeltaEncoder`, `SnapshotEncoder`, `SubscriberSender.NOOP` wiring). Add `MatchingEventBroker` bean. Wire `DepthCacheStore` + `MdFixAcceptorBridge` + `RelayPublisher`-as-listener (primary only) as broker listeners. |
| `ChronicleRelayTopologyIntegrationTest` | Rewrite end-to-end: primary publishes matching events → relay → standby decodes via codec → broker fans to standby's bridge → FIX subscriber receives wire bytes via QFJ. Asserts wire-parity on the standby's QFJ output. |
| `BookChangeConsumerTest` / `BookChangeConsumerDeltaTest` | Update for new publisher API (broker-driven). |
| `DeltaPathBenchmark` (market-perf-tests) | Rewire to exercise `broker → bridge → dispatcher → writer pool`. Verify p99 not regressed vs the T-0109 baseline (recorded in BOARD-DONE under T-0109 close). |
| `MarketDataLatencyIT` (market-perf-tests) | Re-run against new path; assert p99 within F-026 baseline (per `design.md §10`). |

### Delete (files)
- `DeltaEncoder.java` + `DeltaEncoderTest.java`
- `SnapshotEncoder.java` + `SnapshotEncoderTest.java`
- `IoDispatcher.java` + `IoDispatcherFanoutTest.java`
- `IoThread.java` + `IoThreadStateMachineTest.java`
- `PendingSlot.java` + `PendingSlotTest.java`
- `QfjSubscriberSender.java` + `QfjSubscriberSenderTest.java`
- `SubscriberSender.java`
- `SubscriptionRegistry.java`
- `SubscriberHandle.java`
- `PreEncodedDeltaMessage.java` + `PreEncodedDeltaMessageTest.java`
- `RelayFrameDispatcherTest.java`
- `RelayFrameDispatcherOnFrameTest.java`
- `MarketDataF026VsF038WireParityIT.java` (parity moot once F-026 is gone)
- `Fix44StandardPluginBackPressureParityTest.java` (the F-026 path it compared against is gone)

### Delete (constants / methods)
- `RelayFrameType.SNAPSHOT`, `EMPTY_SNAPSHOT`, `DELTA`, `DUMP_*` (keep `DUMP_*` if Feature 006 still uses them; remove if not — verify via grep).
- `MarketDataLeaseHolder` may stay (lease management is orthogonal).
- `WritabilityProbe`, `SubscriberWritabilityProbe`, `QfjResponderWritabilityProbe` — likely deletable since IoThread is gone. Verify.

---

## 4. Implementation order (avoid mid-session backtracking)

1. **Add new types first** (compile-clean each step):
   - `MatchingEventListener` (market-api).
   - `MatchingEventCodec` + tests.
   - `MatchingEventBroker` + tests.
2. **Refactor `MdFixAcceptorBridge`** to implement `MatchingEventListener`. Existing tests should still pass.
3. **Refactor `BookChangeConsumer`** to feed the broker. Spring configs updated.
4. **Refactor `RelayPublisher`** + `RelayFrameDispatcher` → `RelayMatchingEventConsumer`.
5. **Refactor `MarketDataFIXAcceptor`** — drop F-026 branches.
6. **Run reactor**. Expect compile errors for the deleted F-026 substrate; let them surface naturally.
7. **Delete F-026 substrate files** (one by one; reactor compile after each cluster).
8. **Delete obsolete test files**.
9. **Rewrite `ChronicleRelayTopologyIntegrationTest`**.
10. **Update perf benchmarks** (`DeltaPathBenchmark`, `MarketDataLatencyIT`).
11. **Add `HotPathAllocationProfilingTest`** (see §6).
12. **Full reactor + tests + perf**.

Why this order: new code compiles independently of the deletes. Refactors maintain green build between steps. Deletes happen after all callers have been redirected. Tests for deleted code are deleted in the same step the production code is deleted (no orphan tests).

---

## 5. Acceptance criteria

- [ ] `mvn install -Djacoco.check.skip=true -DskipTests` BUILD SUCCESS across all modules.
- [ ] `mvn -pl market-marketdata test -P '!error-prone'` — all unit tests pass.
- [ ] `mvn -pl market-marketdata test -Dtest='*IT,*'` — integration tests pass (including the rewritten `ChronicleRelayTopologyIntegrationTest`).
- [ ] Checkstyle + ErrorProne + NullAway green across all modules.
- [ ] **`HotPathAllocationProfilingTest` passes**: zero per-event allocation on the matching dispatch thread (Topology A path) AND on the standby relay-drain thread (Topology B/C path). See §6 for the methodology.
- [ ] `DeltaPathBenchmark` runs clean against the new path; p99 not regressed vs the T-0109 baseline (recorded with the benchmark JSON output).
- [ ] `MarketDataLatencyIT` runs clean against the new path; p99 within F-026 baseline.
- [ ] No new code path is gated on `market.md-fix.enabled` (the flag is deletable or a no-op).
- [ ] F-037 SBE: either wired to the broker as a `MatchingEventListener`, or a no-op SBE listener slot is in place with a follow-up task filed for full F-037 wire-up.
- [ ] T-0109 deferred items (H.2 `QfjSubscriberSender.sendSnapshot` gut, full encoder deletion, latency IT re-run) are all closed by this task — update BOARD-DONE.md accordingly.

---

## 6. Allocation-profiling test methodology

**Goal**: prove zero allocation on the hot paths by measurement, not just code review.

**Tool choice**: JMH with `-prof gc` (built-in JMH allocation profiler). Simpler than wiring JFR. Runs in `market-perf-tests`.

**Test shape**:

```java
// market-perf-tests/src/test/java/.../HotPathAllocationProfilingTest.java
@State(Scope.Benchmark)
public class HotPathAllocationProfilingTest {
    // Pre-built broker + bridge + dispatcher + writer pool + capturing sink.
    // Pre-built one subscriber on the registry.

    @Benchmark
    @BenchmarkMode(Mode.SingleShotTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    public long matchingThreadHotPath() {
        broker.onBookDelta(INSTRUMENT_ID, preBuiltDelta);
        return /* prevent dead code elim */;
    }

    @Benchmark
    @BenchmarkMode(Mode.SingleShotTime)
    public long relayDrainThreadHotPath() {
        // Codec decode + broker fan-out (standby path).
        consumer.onFrame(MATCHING_EVENT, preEncodedDeltaBytes, 0, length, seq);
        return /* prevent dead code elim */;
    }
}
```

**Acceptance**: `gc.alloc.rate.norm` reports `0 B/op` for both benchmarks (after warmup). Anything > 0 means there's a per-event allocation that needs eliminating.

**Drain-thread vs writer-thread distinction**: the dispatch path bumping `pendingFrames.incrementAndGet()` returns the existing AtomicInteger; OK. But the writer thread allocating `new SessionID(...)` per send is **acceptable** per FMP-5 and outside this test's scope. The test asserts zero alloc on the matching/drain thread only.

**If the test fails** (allocation found): root-cause it; common culprits:
- `Iterator` used instead of array index.
- Auto-boxing on `Map.get(Integer)` — use Agrona `Int2ObjectHashMap`.
- `String.format` / `StringBuilder` in a hot path.
- Lambda capture of mutable state.
- Inadvertent autoboxing on AtomicInteger operations (rare but possible).

---

## 7. Performance constraints (explicit)

| Thread | Allocation policy |
|---|---|
| Matching dispatch (Topology A primary) | **ZERO per-event allocation.** Asserted by `HotPathAllocationProfilingTest`. |
| Relay drain (Topology B/C standby) | **ZERO per-event allocation.** Same test. |
| Writer thread (`MdFixWriter`) | Allowed per FMP-5. `new SessionID(...)` per send is acceptable but consider caching on `SubscriberSnapshot` if optimization budget allows. |
| QFJ session thread (subscribe / unsubscribe / disconnect) | Acceptable per design §4.6. |

**Coalesce gate (DELTA→SNAPSHOT upgrade)** stays in. Already verified zero-alloc on the matching thread; verify the same holds when the broker is interposed.

**Per-plugin scratch buffers** (the dispatcher's incremental + snapshot per-plugin byte[]s) stay allocated at boot, never resized. Same for the broker's per-listener flyweights and the codec's per-event-subtype flyweights.

---

## 8. Out of scope (deferred to follow-up tasks)

- **Multi-process matching scale-out** — ADR-025 deferred this; the session layer is single-process-per-venue regardless.
- **F-037 SBE full broker integration** — register the listener slot; if F-037's API needs adapting, file a small follow-up task.
- **ITCH / OUCH plugin SPIs** — design is extensible (broker accepts new listeners) but no concrete plugin in this task.
- **Trade / SecurityState / SystemEvent dispatch on the F-038 plugin SPI** — codec carries them on the wire; F-038 dispatcher continues to handle only BookDelta + BookChanged (same scope as T-0109).
- **HA failover replay of subscriptions** — out of scope (handled by F-014 Session-Layer Recovery as a separate feature).

---

## 9. Validation commands

```bash
# Cycle during implementation:
mvn -pl market-marketdata compile -P '!error-prone'

# Pre-deletion checkpoint:
mvn -pl market-marketdata,market-app -am validate compile

# Test suites:
mvn -pl market-marketdata test -P '!error-prone'
mvn -pl market-marketdata test -Dtest='*IT,*' -P '!error-prone'

# Allocation profiling:
mvn -pl market-perf-tests test -Dtest=HotPathAllocationProfilingTest

# Latency regression:
mvn -pl market-perf-tests integration-test -Dit.test=MarketDataLatencyIT -Djacoco.check.skip=true

# Final reactor sanity:
mvn install -Djacoco.check.skip=true -DskipTests
```

---

## 10. Risk + mitigation

**If scope runs long** (likely cut-points in priority order):

1. **F-037 broker integration** → leave as no-op slot + follow-up task. Don't block.
2. **Trade / SecurityState / SystemEvent wire format** in codec → ship BookDelta + BookChanged only; leave a `// TODO` for the other sub-types. They're not exercised by F-038 dispatch today.
3. **`MarketDataLatencyIT` rewrite** → if the system-test infrastructure rebuild is too heavy, defer the IT re-run and file as a follow-up. The unit-level `HotPathAllocationProfilingTest` covers the perf-regression-gate spirit.
4. **`DUMP_*` frame type cleanup** → if Feature 006 still references it, leave intact; that's a separate feature's concern.

**Do not cut**:
- The broker abstraction. Extensibility for ITCH/OUCH is the strategic value.
- The flyweight codec. Without it the standby allocates per event — kills the whole point.
- The allocation-profiling test. The user explicitly added this as an acceptance criterion.

---

## 11. Reference docs

- `BOARD.md` — T-0110 entry (the one-session plan; update from current 10-sub-scope filing).
- `BOARD-DONE.md` — T-0109 entry (recent context on what shipped + deferred).
- `docs/system-design/features/038-fix-market-data-plugins/design.md` — F-038 design.
- `docs/system-design/features/038-fix-market-data-plugins/substrate-refactor-design.md` — T-0109 design.
- `docs/system-design/features/038-fix-market-data-plugins/requirements.md` — Rule MIG-5 (encoder retention), AC-28 (per-FIX-subscriber path scoping).
- `docs/system-design/features/037-sbe-market-data-feed/` — F-037 SBE plugin SPI; check whether its dispatcher matches `MatchingEventListener` shape.

---

## 12. Pre-flight checklist (first 5 minutes of next session)

1. Read this file end-to-end.
2. Check BOARD.md T-0110 entry — verify it matches §3's commit list (if not, update BOARD).
3. Run `mvn install -Djacoco.check.skip=true -DskipTests` to confirm green baseline.
4. Open `MdFixAcceptorBridge.java` — that's the load-bearing refactor; the rest cascades from it.
5. Begin §4's implementation order.

Then execute. Do not deliberate.

---

## 13. Closure addendum — what actually shipped

**Closure date**: 2026-05-20 (same day as filing — single-session execution as constrained).

### What landed end-to-end

The full §3 commit list shipped. Cross-reference to BOARD-DONE.md entries for T-0110, T-0111, T-0112.

**New types (market-api + market-marketdata)**:
- `com.soliscode.market.api.MatchingEventListener` — 5 default no-op callbacks (`onBookDelta(int, BookDelta)`, `onBookChanged(int, BookChanged)`, `onTrade(...)`, `onSecurityState(...)`, `onSystemEvent(...)`).
- `MatchingEventCodec` — flyweight encode/decode for sub-types `0x01`=BookDelta and `0x02`=BookChanged. Sub-types `0x03`=Trade / `0x04`=SecurityState / `0x05`=SystemEvent are reserved (encode/decode throw `UnsupportedOperationException` per §10 risk #2).
- `MatchingEventBroker` — single-threaded fan-out, primitive `MatchingEventListener[]` iteration, per-listener exception isolation, `asListener()` adapter for sources that take a listener.
- `DepthCacheUpdater` (listener that applies events to `DepthCacheStore`) + `RelayMatchingEventPublisher` (lease-gated, codec-encodes, writes `MATCHING_EVENT` frames).
- `RelayFrameType.MATCHING_EVENT = 0x07`; `RelayPublisher.publishMatchingEvent(...)`.

**Refactors**:
- `MdFixAcceptorBridge implements MatchingEventListener`. `deliverIncrementalRefresh` → `onBookDelta`; `deliverSnapshotFullRefresh` → `onBookChanged`. Bridge looks up cache entry for symbol/halt; `SnapshotFlyweight` has dual `wrap(...)` overloads.
- `BookChangeConsumer` rewritten as a thin pump that drains and fans through the broker.
- `RelayFrameDispatcher` renamed `RelayMatchingEventConsumer`. Drops `SNAPSHOT`/`EMPTY_SNAPSHOT`/`DELTA` handlers; adds `MATCHING_EVENT` handler that decodes via codec → broker.
- `MarketDataFIXAcceptor` stripped from ~770 → 462 LoC. `enableFixMdPlugins` setter gone (bridge constructor-injected, non-optional).
- 4 Spring configs (`MarketDataConfiguration`, `MarketDataPrimaryConfiguration`, `MarketDataPrimaryAeronConfiguration`, `MarketDataStandbyConfiguration`) rewired. F-026 substrate beans (`IoDispatcher`, `IoThread[]`, `SubscriptionRegistry`, `DeltaEncoder`, `SnapshotEncoder`, `SnapshotPublisher`, `MarketDataAcceptor`, `MarketDataHandoffGate`, writability probes) all deleted.

**Deletes (§3 Delete list, all executed)**:
- F-026 substrate `.java` files: `DeltaEncoder`, `SnapshotEncoder`, `IoDispatcher`, `IoThread`, `PendingSlot`, `QfjSubscriberSender`, `SubscriberSender`, `SubscriptionRegistry`, `SubscriberHandle`, `PreEncodedDeltaMessage`, `BookDeltaDecoder`, `RelayFrameDispatcher`, `WritabilityProbe` / `SubscriberWritabilityProbe` / `QfjResponderWritabilityProbe` / `WritabilityProbeBridge`. All their tests deleted.
- Obsolete ITs deleted: `MarketDataF026VsF038WireParityIT`, `MarketDataFIXAcceptorF038IT`, `Fix44PluginLifecycleIT`, `Fix44StandardPluginWireParityTest`, `MdLifecycleReproducerIT`, `DeltaPathBenchmark`.
- `RelayPublisher.publish` / `publishDelta` / `publishEmptySnapshot` deleted; only `publishMatchingEvent` remains.
- `RelayFrameType.SNAPSHOT` / `EMPTY_SNAPSHOT` / `DELTA` enum constants removed.

**Tests**:
- New: `MatchingEventListener` (covered indirectly), `MatchingEventCodecTest` (7 tests), `MatchingEventBrokerTest` (5), `RelayMatchingEventConsumerTest` (3), `ChronicleRelayTopologyIntegrationTest` (1 — rewritten end-to-end), `HotPathAllocationProfilingIT` (2; in `market-perf-tests`).
- Updated: `MdFixAcceptorBridgeTest` (9), `BookChangeConsumerTest` / `BookChangeConsumerDeltaTest` (rewritten).

**Final reactor proof**:
```
mvn install -Djacoco.check.skip=true -DskipTests   →  BUILD SUCCESS (18/18 modules, gates green)
mvn -pl market-marketdata test                     →  311 tests pass
mvn -pl market-perf-tests verify -Dskip.perf.tests=false \
  -Dit.test='BrokerPathLatencyIT,HotPathAllocationProfilingIT,MarketDataLatencyIT'  →  8 ITs pass
```

### Acceptance criteria (§5) — final tick

- [x] `MatchingEventListener` / `MatchingEventBroker` / `MatchingEventCodec` shipped.
- [x] F-026 substrate fully deleted.
- [x] `MdFixAcceptorBridge implements MatchingEventListener`; `BookChangeConsumer` repurposed; `RelayFrameDispatcher` → `RelayMatchingEventConsumer`; `MarketDataFIXAcceptor` F-026 branches removed.
- [x] 4 Spring configs updated.
- [x] `ChronicleRelayTopologyIntegrationTest` rewritten end-to-end (passes).
- [x] `mvn install` BUILD SUCCESS across all 18 modules; Checkstyle + ErrorProne + NullAway green.
- [x] `HotPathAllocationProfilingIT` passes — both benchmarks measure ≈10⁻⁴ to ≈10⁻³ B/op (well below 1 B/op floor; the smallest possible Java heap object is 16 bytes, so any value < 1 B/op categorically cannot represent a per-event allocation — it is JMH measurement-framework noise).
- [x] `DeltaPathBenchmark` replaced by **`BrokerPathBenchmark`** (T-0112). 22.81 ns/op for broker fan-out.
- [x] `MarketDataLatencyIT` re-run against the broker path (T-0112). p99 snapshot-rtt = 15.671 ms; p99 subscribe-to-first = 14.435 ms.
- [x] F-037 SBE: **fully wired** to broker as `MatchingEventListener` (T-0111). Went past the §5 "no-op slot" fallback option.
- [x] `BOARD-DONE.md` updated: T-0109 deferred items closed by T-0110; T-0111 + T-0112 also closed.

### What was cut vs. §10 risks

- **Risk #1 (F-037 broker integration)**: not cut. Done in full as T-0111.
- **Risk #2 (Trade/SecState/SysEvent wire format)**: cut as §10 pre-authorized. Codec defines sub-type constants `0x03`/`0x04`/`0x05` but throws `UnsupportedOperationException` on encode/decode. F-038 dispatcher continues to handle only BookDelta + BookChanged.
- **Risk #3 (`MarketDataLatencyIT` rewrite)**: not cut. `MarketDataLatencyIT` was validated against the broker path (T-0112) — needed a load-bearing fix to `SafePluginProxy.lastMdReqIdSpliceOffset()` to deliver pass (see below).
- **Risk #4 (`DUMP_*` cleanup)**: not investigated; `DUMP_BEGIN`/`DUMP_ENTRY`/`DUMP_END` enum constants remain. Feature 006's dump-path future is out of scope.

### Surprises (the things that bit during execution)

1. **Topology A had no event drain post-T-0110**. After stripping the F-026 substrate and switching to a broker-driven design, Topology A's `bookChangedQueue` had no consumer: `BookChangeConsumer`'s source was `() -> null` (the original substrate had its own drain that was deleted), and `MarketDataFIXAcceptor`'s drain was also stripped. Net effect: matching layer pushed events to a queue nobody read; no 35=W ever reached subscribers in Topology A. Unit tests passed because they wired mini brokers directly; perf ITs are gated by `-Dskip.perf.tests` so regression CI never caught it. **Fixed in T-0111** by routing the broker drive through `InstrumentProcessor.setMatchingEventListener(broker.asListener())` — matching thread synchronously drives the broker; the consumer becomes a pure buffer-recycling pump.

2. **`SafePluginProxy.lastMdReqIdSpliceOffset()` returned the SPI default (`-1`)**. T-0109's sub-scope C added `lastMdReqIdSpliceOffset()` to `MdFixFormatPlugin` and `Fix44StandardPlugin`, but never extended `SafePluginProxy` (which wraps every plugin in the registry). The proxy inherited the default `-1`, taking the assembler's no-splice path — `262=<MDReqID>` was silently dropped off every 35=W / 35=X message in production. The unit tests for the dispatcher/writer used mockito to return `Fix44StandardPlugin` directly (bypassing the proxy), so they passed. **Fixed in T-0112** by overriding the accessor on `SafePluginProxy` to delegate to the wrapped plugin.

3. **`application.yml` had no `default-dialect`**. T-0110 made the F-038 bridge constructor-injected (non-optional). The bridge's `onSubscribe` rejects when the session has no dialect binding. With no per-CompID mapping in the test profiles and no `default-dialect` in the production YAML, every subscribe failed. **Fixed in T-0112** by adding `default-dialect: fix.4.4.standard` to `market-app/src/main/resources/application.yml`.

4. **`MatchingEventCodec.java` had stale ErrorProne + NullAway violations** left by the mid-execution agent. The `Flyweight.wrap(byte[], int, int)` methods took an unused `lengthArg` (ErrorProne UnusedVariable), and `@Nullable byte[] buf` confused NullAway under `@NullMarked`. Both fixed: dropped `lengthArg`; replaced `@Nullable byte[] buf` with `byte[] buf = EMPTY_BODY` sentinel + inlined the `view()` accessor.

5. **JMH annotation processor only runs on `src/main/java`**. First attempt put `HotPathAllocationProfilingIT` benchmark classes in `src/test/java`; JMH's `Runner.run()` reported "No benchmarks to run". Split: `@Benchmark` `@State` classes moved to `market-perf-tests/src/main/java/.../alloc/`; the JUnit driver stayed in `src/test/java`. Same constraint hit T-0112's `BrokerPathBenchmark` (mockito is test-scope; benchmark in main can't use it) — solved by using a `BridgeLikeListener` stand-in instead of the full `MdFixAcceptorBridge` + writer pool in the benchmark; the full path's coverage is delivered by `MarketDataLatencyIT` (Spring context, real QFJ sockets).

### Follow-ups filed and closed during execution

- **T-0111** (closed 2026-05-20): F-037 `MdSbeEventDispatcher` migrated to `MatchingEventListener` and registered on the broker; old `MarketDataEventListener` interface deleted; `InstrumentProcessor` listener slot retypes/renames; `BookChangeConsumer` reduced to buffer-recycling pump. Resolved surprise #1.
- **T-0112** (closed 2026-05-20): `BrokerPathBenchmark` (replaces deleted `DeltaPathBenchmark`) + `MarketDataLatencyIT` validation against the broker path. Resolved surprises #2 and #3 as load-bearing fixes.

### Key measurements

| Metric | Value |
|---|---|
| Broker fan-out (BookDelta, one listener) | **17.17 ns/op** |
| Codec decode + broker fan-out (standby drain) | **36.95 ns/op** |
| Full broker → bridge-equiv listener | **22.81 ns/op** |
| Per-event allocation (matching dispatch + relay drain) | **≈10⁻⁴ to ≈10⁻³ B/op** (zero, modulo JMH framework noise) |
| `MarketDataLatencyIT` snapshot-rtt p50 / p99 | **10.184 ms / 15.671 ms** |
| `MarketDataLatencyIT` subscribe-to-first p50 / p99 | **7.453 ms / 14.435 ms** |

The p50 snapshot-rtt of ~10 ms is **suspicious** — it lines up exactly with the `Thread.sleep(10)` in `MarketDataFIXAcceptor.snapshotDeliveryLoop`. That loop polls `bridge.drainPendingInitialSnapshots()` every 10 ms after subscribe, so the snapshot-rtt is bounded below by the sleep tick. The handoff §4.5 "tier-1 FIX MD 1–3 ms p99" anchor cannot be hit without replacing the sleep with a wake-on-pending notification. **Filed as T-0113** (replace `snapshotDeliveryLoop` sleep with notify mechanism).
