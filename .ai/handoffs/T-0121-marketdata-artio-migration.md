# T-0121 handoff — Migrate market-data layer to Artio + validate perf (session 4+)

**Status when this file was written**: 2026-05-21. T-0121 is in `## In Progress` on branch `T-0121-marketdata-artio-migration` (pushed to origin, 6 commits ahead of master). Aeron + Artio versions are aligned, the engine-side Logon round-trip is proven, and the FixLibrary session-acquire path is solved. The bulk of the QFJ→Artio code rewrite in `market-marketdata` has not started yet.

**User constraint**: "proceed with T-0121. keep pushing through T-0121. do not stop." No decomposition — ship every acceptance checkbox in the BOARD.md task body. The CLAUDE.md "No unilateral decomposition" rule applies.

---

## 1. Goal

Replace QuickFIX/J with Artio on the market-data acceptor path end-to-end, while preserving:
- The F-038 plugin SPI surface (semantically — `frameForSession` retires; OTF replaces it for inbound dialect tags).
- The allocation-free hot path (< 1.0 B/op floor in `HotPathAllocationProfilingIT`).
- The MD snapshot RTT floor (`MarketDataLatencyIT.md.snapshot-rtt` p99 ≤ 1.0 ms — **load-bearing perf claim; stop-and-report if missed**).
- All ~70 `market-marketdata` unit tests + `ChronicleRelayTopologyIntegrationTest`.

The acceptance list is the BOARD.md T-0121 body. Ship all of it.

---

## 2. What's already landed on the branch (do NOT re-do)

| Commit | What it locks in |
|---|---|
| `8441a07` | T-0121 promoted Planned → In Progress on this branch. |
| `c9ed837` | `MdArtioLibraryConfiguration` Spring config scaffolding (FixLibrary bean + LibraryPoller + `market.artio.market-data.*` properties, gated `enabled=false`). |
| `b3cdb86` | `ArtioInfrastructureSmokeTest` — engine boots + accepts FIX 4.4 Logon over raw TCP. |
| `65d4049` | `ArtioPluginInboundOtfTest` — validates ADR 032 appendix claim that external plugins can walk custom tags (10000+) via Artio's `OtfParser` without per-plugin codegen. **Locks the SPI contract for plugin-dialect inbound under Artio.** |
| `1a81cfe` | `MdArtioLibrarySmokeTest` added (the `inboundLogonIsAcquiredByLibrary` case was @Disabled at this commit). |
| `8103294` | **Aeron 1.47.5 → 1.51.0; Artio 0.168 → 0.177.** Unblocks `ArchivingMediaDriver.launch` (Aeron 1.47.5 had a versionCheck NPE in `MarkFile.mapNewOrExistingMarkFile`). Artio 0.177 targets Aeron 1.51.0 upstream. |
| `b4b803a` | **Library session-acquire solved.** Pattern documented + applied in production config + smoke test. @Disabled removed. |

**Locked design choices — do not revisit any of these:**

1. **Session-acquire pattern**: `SessionExistsHandler.onSessionExists` fires on inbound Logon → library calls `library.requestSession(sessionId, NO_MESSAGE_REPLAY, NO_MESSAGE_REPLAY, 5000L)` → `SessionAcquireHandler.onSessionAcquired` fires when the `Reply<SessionReplyStatus>` completes OK. **`sessionAcquireHandler` does NOT fire automatically on inbound Logon — this was the session 2 blocker.** `MdArtioLibraryConfiguration.mdArtioFixLibrary` already issues `requestSession` from inside `sessionExistsHandler` so all inbound MD sessions land at the MD library by default. Reference: Artio's `AbstractGatewayToGatewaySystemTest.acquireAcceptingSession` in `artio-system-tests`.

2. **Engine persistence**: `logInboundMessages(false)` + `logOutboundMessages(false)` (in-memory, no Archive). Per ADR 032 Q2: MD acceptor does NOT need replay log. Removing it removed the Archive control-channel requirement from the engine init path and saves disk + GC pressure. Session layer (T-0122) will keep replay on.

3. **Aeron channels**: `aeron:ipc` for engine↔library (intra-process default). External MediaDriver via `market.artio.external-driver=true` is supported in config but not on the smoke-test path. Archive control/replication channels (`aeron:udp?endpoint=localhost:8010` etc.) are the canonical Artio sample-server pattern — referenced in `MdArtioLibrarySmokeTest`.

4. **Inbound dialect tags via OTF, not codegen**: `OtfParser(OtfMessageAcceptor, LongDictionary)` walks every tag (standard and custom) and surfaces them through `onField(int tag, AsciiBuffer, int offset, int length)`. External plugins implement `parseDialectMdReqExtensions(...)` against this contract — no per-plugin Artio compile-time decoder. Locked in `ArtioPluginInboundOtfTest`. **Do not introduce per-plugin codegen.**

5. **Outbound via `Session.trySend(DirectBuffer, offset, length)`**: Artio's outbound path. `MdFixWriter` + `MdFixWriterPool` must rewrite against this API. The current QFJ `Session.sendToTarget(Message)` allocates; `trySend(DirectBuffer)` does not. **Preserve allocation-free outbound.**

6. **`frameForSession` SPI retires**: under QFJ, plugins handed back a `PreEncodedRawXxxMessage` (a `quickfix.Message` subclass holding a pre-encoded byte[]) so QFJ would re-frame it with the right session sequence number. Under Artio, the plugin emits the pre-encoded body bytes into a `DirectBuffer`, and `Session.trySend(buffer, offset, length)` handles framing. The `MdFixFormatPlugin.frameForSession(...)` method retires; `PreEncodedRawSnapshotMessage` / `PreEncodedRawIncrementalRefreshMessage` / `PreEncodedRawSecurityStatusMessage` / `PreEncodedRawTradingSessionStatusMessage` delete entirely.

7. **In-process topology stays single-library**: one `FixLibrary` per market-data process, bound to that process's `FixEngine` over `aeron:ipc`. Scale-out is deferred (per existing ADR 025 on single-process session layer; same applies here).

8. **Compat shim for QFJ tests**: do NOT add a QFJ-to-Artio adapter. Tests rewrite to Artio's `FixLibrary` initiator (for client-side fixtures) or directly drive `OtfParser` for unit-level message-walking tests. `MarketDataTestClient` migrates to an Artio initiator.

---

## 3. Pending acceptance criteria

From BOARD.md T-0121 body. Items already ticked are crossed out.

- [ ] Zero `quickfix.*` references in `market-marketdata/src/main` (currently 14 files reference it — see §4).
- [ ] All `market-marketdata` unit tests pass under migrated path (7 test files reference `quickfix` — see §4).
- [ ] `ChronicleRelayTopologyIntegrationTest` passes.
- [ ] `MarketDataLatencyIT.md.snapshot-rtt` p99 ≤ 1.0 ms (**load-bearing**).
- [ ] `HotPathAllocationProfilingIT` < 1.0 B/op preserved.
- [x] Full reactor + `mvn test` green (currently true; preserve through migration).
- [ ] Dual-engine integration smoke test (production-shaped wiring: app boots, engine binds, library acquires inbound, plugin OTF decodes 35=V, plugin emits 35=W via `trySend`).
- [x] External-plugin OTF inbound test (`ArtioPluginInboundOtfTest`).
- [x] Resolve library session-acquire issue.
- [ ] Build real `MdArtioSessionHandler` that decodes 35=V.
- [ ] Rewrite `MarketDataFIXAcceptor` against Artio.
- [ ] Rewrite `MdFixWriter` + `MdFixWriterPool` against `Session.trySend(DirectBuffer)`.
- [ ] Rewire `MdFixAcceptorBridge` session callbacks.
- [ ] Migrate `MarketDataTestClient` to Artio initiator.
- [ ] Retire `frameForSession` from `MdFixFormatPlugin` SPI.
- [ ] Delete `PreEncodedRaw*Message` family (4 classes) + `Fix44StandardPluginWireParityTest`.
- [ ] Add `ArtioQfjFieldParityTest` (wire-byte equivalence between old QFJ encode path and new Artio `trySend` path for 35=W / 35=X / 35=f / 35=h).
- [ ] Rewire ~70 `market-marketdata` unit tests.
- [ ] Update `ChronicleRelayTopologyIntegrationTest`.

---

## 4. QFJ touchpoints to migrate

### Production (`market-marketdata/src/main/java`) — 14 files

```
fixmd/MdFixAcceptorBridge.java                          614 lines  — bridge contract; rewire session callbacks
MarketDataFIXAcceptor.java                              483 lines  — top-level acceptor; rewrite against Artio
fixmd/MdFixWriter.java                                  251 lines  — outbound writer; rewrite against trySend
PreEncodedRawSnapshotMessage.java                                  — delete (frameForSession retires)
PreEncodedRawIncrementalRefreshMessage.java                        — delete
PreEncodedRawSecurityStatusMessage.java                            — delete
PreEncodedRawTradingSessionStatusMessage.java                      — delete
sbe/MdSbeFixControlPlaneAcceptor.java                              — control-plane wiring; review for QFJ Session refs
sbe/FixControlPlane.java                                            — review for QFJ Session refs
fixmd/QfjMessageSink.java                                          — rewrite or delete (likely delete, replace with Artio-shaped sink)
fixmd/MdFixMessageSink.java                                         — sink interface; check signature for QFJ leakage
fixmd/QfjMergedFixDictionary.java                                  — replace with Artio's dictionary or keep wrapper neutral
fixmd/MdFixWriterPool.java                                         — implied; check for QFJ refs
fixmd/MdFixPluginRegistry.java                                     — review for QFJ leakage
fixmd/MergedDictionaryXml.java                                      — likely neutral; check
```

### Tests (`market-marketdata/src/test/java`) — 7 files reference `quickfix`. Total ~70 tests overall in the module that need to pass under the migrated wiring.

### SPI surface to retire
131 occurrences across the codebase of: `MdFixFormatPlugin`, `frameForSession`, `PreEncodedRaw*`, `parseDialectMdReqExtensions`, `lastMdReqIdSpliceOffset`. After migration only `parseDialectMdReqExtensions` (now OTF-driven) survives in the SPI — the others retire entirely.

---

## 5. Concrete commit plan (suggested order — start small, lock each step)

Each step should leave the reactor green. Use the build gate (`mvn -DskipTests -Djacoco.check.skip=true install`) + targeted tests between steps.

### Step 1: `MdArtioSessionHandler` skeleton (NEXT)
Add `market-app/src/main/java/com/soliscode/market/app/config/MdArtioSessionHandler.java` (or `market-marketdata/.../fixmd/` once the bridge knows about Artio types — the cleanest split puts it in `market-marketdata` once `MdFixAcceptorBridge` is rewired). The handler implements `uk.co.real_logic.artio.library.SessionHandler`:

- `onMessage(DirectBuffer, offset, length, libraryId, Session, sequenceIndex, messageType, timestampInNs, position, OnMessageInfo)` — dispatch by `messageType`:
  - `'V' (86)` → walk via OTF, route through `MdFixAcceptorBridge.onMarketDataRequest(...)`.
  - `'A' (65)` → logon already handled by Artio session protocol; no-op application-side.
  - `'5' (53)` → logout; let Artio handle.
  - Everything else → log + skip.
- `onSessionStart`, `onTimeout`, `onSlowStatus`, `onDisconnect` → bridge through to existing acceptor lifecycle.

The OTF walk lives in a helper that calls `parser.onMessage(buffer, offset, length)` against a stateful `OtfMessageAcceptor` impl that accumulates fields needed for `MarketDataRequest` dispatch.

Replace the placeholder `NoOpSessionHandler` in `MdArtioLibraryConfiguration` with the real handler bean.

Test: extend `MdArtioLibrarySmokeTest` (or new `MdArtioSessionHandlerSmokeTest`) — send a 35=V over the smoke-test TCP path, assert the bridge sees it. Engine-only Logon test stays as the baseline.

### Step 2: `MdFixWriter` rewrite (outbound, allocation-free)
Replace the QFJ `Session.sendToTarget(Message)` with `Session.trySend(DirectBuffer, offset, length)`. Plugin emits bytes into a pooled `UnsafeBuffer` (already allocation-free; check pool semantics). Update `MdFixWriterPool` to hold Artio `Session` references instead of QFJ ones.

Test: `ArtioQfjFieldParityTest` — encode the same logical 35=W / 35=X / 35=f / 35=h via both old QFJ path and new Artio path, compare wire bytes (must be byte-identical modulo SendingTime/MsgSeqNum).

### Step 3: `MdFixAcceptorBridge` rewire
Session callback types change from QFJ `Session` / `SessionID` to Artio `Session` / sessionId (long). The bridge's downstream API (commands to the matching layer, status snapshots, etc.) stays put. Most of the 614 lines are behavior; only the QFJ adapter surface changes.

### Step 4: `MarketDataFIXAcceptor` rewrite
The top-level acceptor becomes thin — Artio's engine + library + session-acquire do most of the heavy lifting. The acceptor's job reduces to: own the writer pool, own the bridge instance, register the handler with the library, expose health/metrics. Likely ends up < 200 lines (down from 483).

### Step 5: Delete `PreEncodedRaw*` + `frameForSession`
After the writer is on `trySend`, the pre-encoded-message indirection is dead code. Remove the 4 message classes + the SPI method + `Fix44StandardPluginWireParityTest` (parity is now covered by `ArtioQfjFieldParityTest` while we still have QFJ; once QFJ is gone, parity is preserved by the regression-tested wire bytes).

### Step 6: Test migration
~70 unit tests + 7 QFJ-touching tests rewire. Most use `MarketDataTestClient` which migrates to an Artio initiator (`FixLibrary` initiator configuration: `LibraryConfiguration().libraryAeronChannels(...).initialAcceptors(...).sessionExistsHandler(...).sessionAcquireHandler(...)`). Then point initiator at engine + send logon + 35=V + assert 35=W.

### Step 7: `ChronicleRelayTopologyIntegrationTest` update
Wires the relay channel against the new Artio session output. Likely small change — relay channel itself is QFJ-neutral (already SBE-based on the relay side); only the acceptor-feeding-the-relay side moves.

### Step 8: Perf validation
Run `MarketDataLatencyIT` — assert `md.snapshot-rtt` p99 ≤ 1.0 ms. **If missed, stop and report — do not paper over a perf regression.** Run `HotPathAllocationProfilingIT` — assert < 1.0 B/op preserved.

### Step 9: Close
Tick every acceptance checkbox, move T-0121 to BOARD-DONE.md, reconciliation pass on BOARD.md `## Blocked`. PR/merge per repo convention.

---

## 6. Build + run commands (this branch)

```bash
# From repo root
git checkout T-0121-marketdata-artio-migration

# Full reactor with static-analysis gates (compile + checkstyle + errorprone + nullaway)
mvn -DskipTests -Djacoco.check.skip=true install

# Tests
mvn test                                                    # all 18 modules
mvn -pl market-marketdata test                              # MD only
mvn -pl market-app test -Dtest='MdArtio*'                   # Artio smoke
mvn -pl market-app test -P '!error-prone' -Dtest='...'      # skip errorprone if iterating fast

# System tests need install-first per memory feedback_install_before_system_tests
mvn install -Djacoco.check.skip=true -DskipTests
mvn verify -pl market-integration-test
```

---

## 7. Known gotchas

- **Static-analysis gates** (`feedback_never_skip_static_analysis_gates`): never `-Dcheckstyle.skip=true` or `-Derrorprone.severity=WARN`. Resource-leak warnings from the IDE on Spring's `@Bean(destroyMethod=close)` are false positives — Spring closes the bean, not the @Bean method's caller. Already triggered on `MdArtioLibrarySmokeTest`; ignore.
- **Record + @ConstructorBinding** (`feedback_record_constructor_binding`): any record under `MarketProperties` / `ArtioProperties` with multiple constructors silently binds to null without `@ConstructorBinding`. Already applied to `ArtioProperties`; preserve when extending.
- **Library reference cycle**: `LibraryConfiguration` is built before `FixLibrary` exists. The current code captures the library into a one-slot `FixLibrary[]` array, then mutates inside the lambda (see `MdArtioLibraryConfiguration.mdArtioFixLibrary`). If you refactor, preserve this — `requestSession` needs the library reference.
- **OTF custom-tag walking**: external plugins must not assume tag *ordering*. `OtfParser` walks tags in wire order; plugins that need tag-1-then-tag-2-then-tag-3 should accumulate state in their `OtfMessageAcceptor` impl and finalize in `onComplete()`. Locked in `ArtioPluginInboundOtfTest` — preserve the contract.
- **Artio `Session.compositeKey()`**: use `session.compositeKey().localCompId()` / `remoteCompId()`. There is no `session.senderCompId()` / `targetCompId()` (those are QFJ-shaped). Already fixed in production config + smoke test.
- **`logInboundMessages(false)` required on the engine**: without it, `FixEngine.launch` fails because the Archive client tries to init and demands `controlRequestChannel`. The MD path doesn't need replay (ADR 032 Q2); don't toggle these on without revisiting that ADR.

---

## 8. Branch state (push-ready)

- Branch: `T-0121-marketdata-artio-migration` (origin)
- Commits ahead of master: 6
- Last commit: `b4b803a T-0121: solve library session-acquire`
- Build: green (`mvn install -DskipTests -Djacoco.check.skip=true` + `mvn test` all 18 modules)
- Static-analysis: green (Checkstyle + ErrorProne + NullAway)
- Disabled tests on this branch: zero (the previously @Disabled `inboundLogonIsAcquiredByLibrary` is now enabled and passing)

---

## 9. Resume command

Next session opens:

```bash
cd /Users/evanbergstrom/aidev/market
git checkout T-0121-marketdata-artio-migration
git pull --ff-only
mvn -DskipTests -Djacoco.check.skip=true install   # confirm baseline green
```

Then start at **§5 Step 1: `MdArtioSessionHandler` skeleton**.

Per user directive: "do not stop" — execute the full acceptance list. If any item turns hard, fix the underlying issue rather than deferring. If something is genuinely impossible without external scope (a real ADR-amendment-level decision), stop and report — do not silently descope.
