# T-0121 handoff — Migrate market-data layer to Artio + validate perf (session 5+)

**Status when this file was written**: 2026-05-21. T-0121 is in `## In Progress` on branch `T-0121-marketdata-artio-migration` (pushed to origin, 9 commits ahead of master). The Artio outbound framer + writer skeletons are in place with full unit coverage; the bridge rewire (Step 3) hasn't started.

**User constraint**: "keep pushing through T-0121. do not stop." No decomposition — ship every acceptance checkbox in the BOARD.md task body. The CLAUDE.md "No unilateral decomposition" rule applies.

---

## 1. Goal (unchanged)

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
| `c9ed837` | `MdArtioLibraryConfiguration` Spring config scaffolding. |
| `b3cdb86` | `ArtioInfrastructureSmokeTest` — engine boots + accepts FIX 4.4 Logon. |
| `65d4049` | `ArtioPluginInboundOtfTest` — OTF-based plugin custom-tag walk. |
| `1a81cfe` | Library-acquire test (initially @Disabled). |
| `8103294` | Aeron 1.47.5 → 1.51.0; Artio 0.168 → 0.177. |
| `b4b803a` | Library session-acquire pattern (`sessionExistsHandler` → `requestSession`). |
| `58ce676` | Handoff notes (now superseded by this file). |
| **`4ab125c`** | **Step 1: `MdArtioSessionHandler`** — OTF-decodes 35=V, dispatches via `MdRequestReceiver`. Replaces `NoOpSessionHandler` in `MdArtioLibraryConfiguration`. `MdArtioSessionHandlerSmokeTest` exercises engine + library + handler over TCP, asserts subscribe captured. |
| **`801e3a5`** | **Step 2a: `MdArtioFixFramer` + `ArtioQfjFieldParityTest`** — assembles full FIX 4.4 wire bytes (header + body + checksum) for `Session.trySend(DirectBuffer, ...)`. Parity test proves byte-equivalent wire output to QFJ across `35=W/X/f/h` for fixed inputs (load-bearing for production swap in Step 4). |
| **`26d4b46`** | **Step 2b: `MdArtioFixWriter` + `ArtioSessionResolver`** — parallel writer that drains the same SPSC FrameSlot queue, frames via `MdArtioFixFramer`, calls `Session.trySend`. `ArtioSessionResolver` is the seam for Step 3 (bridge supplies `F-038 Session → Artio Session` mapping). 6 unit tests cover routing, splice, back-pressure, initial-snapshot state transition. |

**Locked design choices — do not revisit any of these:**

1. **Session-acquire pattern**: `sessionExistsHandler` → `library.requestSession(...)` → `sessionAcquireHandler.onSessionAcquired`. Implemented in `MdArtioLibraryConfiguration`.

2. **Engine persistence**: `logInboundMessages(false)` + `logOutboundMessages(false)` for the MD acceptor (per ADR 032 Q2 — no replay log needed).

3. **Aeron channels**: `aeron:ipc` for engine↔library (intra-process default). External MediaDriver supported via `market.artio.external-driver=true`.

4. **Inbound dialect tags via OTF, not codegen**: `OtfParser` + `OtfMessageAcceptor`. Locked by `ArtioPluginInboundOtfTest`. **Do not introduce per-plugin codegen.**

5. **Outbound via `Session.trySend(DirectBuffer, int, int, int, long)`**: the buffer-based variant. Buffer must contain a **fully-formed FIX 4.4 message** (`8=...10=...`) including the checksum trailer. The caller computes seqNum (= `session.lastSentMsgSeqNum() + 1`) and passes it both inside the wire bytes (`34=<seqNum>`) and as the `seqNum` argument to `trySend` — Artio uses the argument for its bookkeeping, not for rewriting the wire bytes.

6. **Header field ordering** (locked by parity test): `8, 9, 35, 34, 49, 52, 56`. QFJ emits in this order; the Artio framer matches for wire-byte parity. **Do not change** without re-running `ArtioQfjFieldParityTest`.

7. **`frameForSession` SPI retires**: under Artio, the plugin still emits bytes starting with `35=<MsgType><SOH>` followed by application fields; `MdArtioFixFramer` prepends the session-aware header (`34/49/52/56`) and appends the checksum. `PreEncodedRaw*Message` classes can be deleted in Step 5.

8. **In-process topology stays single-library** (per ADR 025).

---

## 3. Pending acceptance criteria

From BOARD.md T-0121 body. Items already ticked are crossed out.

- [ ] Zero `quickfix.*` references in `market-marketdata/src/main` (currently 14 files reference it).
- [ ] All `market-marketdata` unit tests pass under migrated path (7 test files reference `quickfix`).
- [ ] `ChronicleRelayTopologyIntegrationTest` passes (currently green pre-migration; preserve through Step 7).
- [ ] `MarketDataLatencyIT.md.snapshot-rtt` p99 ≤ 1.0 ms (**load-bearing**).
- [ ] `HotPathAllocationProfilingIT` < 1.0 B/op preserved.
- [x] Full reactor + `mvn test` green (currently true; preserve through migration).
- [ ] Dual-engine integration smoke test (production-shaped wiring).
- [x] External-plugin OTF inbound test (`ArtioPluginInboundOtfTest`).
- [x] Resolve library session-acquire issue.
- [x] Build real `MdArtioSessionHandler` that decodes 35=V.
- [ ] Rewrite `MarketDataFIXAcceptor` against Artio (Step 4).
- [x] Rewrite `MdFixWriter` against `Session.trySend(DirectBuffer)` (now `MdArtioFixWriter` — parallel).
- [ ] Rewrite `MdFixWriterPool` against Artio (deferred to Step 4 alongside acceptor wiring).
- [ ] Rewire `MdFixAcceptorBridge` session callbacks (Step 3 — biggest pending refactor).
- [ ] Migrate `MarketDataTestClient` to Artio initiator (Step 6).
- [ ] Retire `frameForSession` from `MdFixFormatPlugin` SPI (Step 5).
- [ ] Delete `PreEncodedRaw*Message` family (4 classes) (Step 5).
- [ ] Delete `Fix44StandardPluginWireParityTest` (Step 5 — the file no longer exists, but a comment reference in `Fix44StandardPlugin.java:36` still names it).
- [x] Add `ArtioQfjFieldParityTest` (wire-byte parity for 35=W/X/f/h).
- [ ] Rewire ~70 `market-marketdata` unit tests (Step 6).
- [ ] Update `ChronicleRelayTopologyIntegrationTest` (Step 7).

---

## 4. QFJ touchpoints remaining

### Production (`market-marketdata/src/main/java`) — 14 files still reference `quickfix.*`

```
fixmd/MdFixAcceptorBridge.java                          614 lines  — Step 3: rewire callbacks
MarketDataFIXAcceptor.java                              483 lines  — Step 4: rewrite against Artio
fixmd/MdFixWriter.java                                  251 lines  — Step 5: delete (replaced by MdArtioFixWriter)
PreEncodedRawSnapshotMessage.java                                  — Step 5: delete
PreEncodedRawIncrementalRefreshMessage.java                        — Step 5: delete
PreEncodedRawSecurityStatusMessage.java                            — Step 5: delete
PreEncodedRawTradingSessionStatusMessage.java                      — Step 5: delete
sbe/MdSbeFixControlPlaneAcceptor.java                              — Step 4: review control plane
sbe/FixControlPlane.java                                            — Step 4: review
fixmd/QfjMessageSink.java                                          — Step 5: delete
fixmd/MdFixMessageSink.java                                         — Step 5: retire interface (replaced by direct Session.trySend)
fixmd/QfjMergedFixDictionary.java                                  — Step 4: replace with Artio dictionary wrapper or keep neutral
fixmd/MdFixWriterPool.java                                         — Step 4: rewrite as MdArtioFixWriterPool
fixmd/MdFixPluginRegistry.java                                     — Step 4: review for QFJ leakage
fixmd/MergedDictionaryXml.java                                      — Step 4: check
```

### Tests (`market-marketdata/src/test/java`) — 7 files reference `quickfix`, plus ~70 tests overall need to pass under migrated wiring (Step 6).

---

## 5. Commit plan from this point — pick up at Step 3

### Step 3: `MdFixAcceptorBridge` rewire (NEXT — largest single refactor)
**Goal**: switch session callbacks from QFJ `SessionID` → Artio `Session` (long sessionId). Wire through to the F-038 subscription registry. The bridge's downstream API (matching-layer commands, status snapshots) stays put — only the QFJ adapter surface changes.

Concrete steps:
1. **SubscriberSnapshot** gets an optional `uk.co.real_logic.artio.session.Session` field (nullable for tests; populated by bridge at subscribe time). Update `MdFixSubscriber` and `MdFixSubscriptionRegistry` constructors.
2. **MdFixAcceptorBridge** sprouts new methods alongside the QFJ ones:
   - `boolean onSubscribeArtio(Session artioSession, byte[] symbolAscii, int symbolLen, byte[] mdReqIdAscii, int mdReqIdLen, boolean incremental)` — mirrors the QFJ `onSubscribe(SessionID, int, byte[])` but takes the Artio session directly.
   - `onUnsubscribeArtio(Session, byte[] symbolAscii, int symbolLen)`.
   - `onSessionDisconnectArtio(Session)`.
3. **MdRequestReceiver** in `market-app` becomes `MdFixAcceptorBridge` (or an adapter that delegates to it). The smoke test's `LoggingMdRequestReceiver` retires.
4. The `sessionByQfjId` cache becomes `sessionByArtioId` (keyed by `session.id()`). Same lookup pattern.
5. **`ArtioSessionResolver`** is implemented by the bridge: `subscriber -> subscriber.artioSession()`.

Tests:
- Extend `MdFixAcceptorBridgeTest` to cover the new Artio-shaped callbacks.
- Existing QFJ tests stay green until Step 5 deletes the QFJ methods.

### Step 4: `MarketDataFIXAcceptor` rewrite + Pool swap
The top-level acceptor becomes thin under Artio — engine + library + session-acquire do the heavy lifting. The acceptor's job reduces to: own the writer pool, own the bridge, register the handler with the library, expose health/metrics. Likely < 200 lines (down from 483).

Add `MdArtioFixWriterPool` parallel to `MdFixWriterPool` if needed; or modify `MdFixWriterPool` to hold `MdArtioFixWriter` instances.

Wire `MdArtioSessionHandler` against the bridge directly (retiring `LoggingMdRequestReceiver`).

### Step 5: Delete `PreEncodedRaw*` + `frameForSession` + `MdFixWriter` + `QfjMessageSink`
After the new acceptor wires only the Artio path, the QFJ classes are dead. Delete:
- `MdFixWriter` (251 LOC) → replaced by `MdArtioFixWriter`.
- `PreEncodedRawSnapshotMessage`, `PreEncodedRawIncrementalRefreshMessage`, `PreEncodedRawSecurityStatusMessage`, `PreEncodedRawTradingSessionStatusMessage`.
- `QfjMessageSink`, `MdFixMessageSink` (interface).
- `frameForSession` method on `MdFixFormatPlugin` SPI.
- Update the comment in `Fix44StandardPlugin.java:36` that mentions `Fix44StandardPluginWireParityTest` (file no longer exists).

### Step 6: Test migration
~70 unit tests + 7 QFJ-touching tests rewire. Most use `MarketDataTestClient` which migrates to an Artio `FixLibrary` initiator. Pattern: `LibraryConfiguration().libraryAeronChannels(...).initialAcceptors(...).sessionAcquireHandler(...)` → connect → send Logon → send 35=V → assert 35=W.

### Step 7: `ChronicleRelayTopologyIntegrationTest` update
Wire against the new Artio session output.

### Step 8: Perf validation
Run `MarketDataLatencyIT`. **Stop-and-report if p99 exceeds 1.0 ms** — do not paper over a regression.
Run `HotPathAllocationProfilingIT`. **Stop-and-report if any allocation > 1.0 B/op**.

### Step 9: Close
Tick every acceptance checkbox, move T-0121 to BOARD-DONE.md, reconciliation pass.

---

## 6. Build commands

```bash
git checkout T-0121-marketdata-artio-migration
git pull --ff-only

# Fast loop (compile + checkstyle + errorprone + nullaway, no tests)
mvn -DskipTests -Djacoco.check.skip=true install

# Module-targeted tests
mvn -pl market-marketdata test -Djacoco.check.skip=true
mvn -pl market-app test -Dtest='MdArtio*' -Djacoco.check.skip=true

# Full reactor
mvn test
```

---

## 7. Gotchas (still relevant)

- **Static-analysis gates**: never `-Dcheckstyle.skip=true` or `-Derrorprone.severity=WARN`. IDE diagnostics for SBE-generated classes (SnapshotEncoder, BookDeltaDecoder, etc.) are JDT-only noise — Maven compile sees them via codegen.
- **Record + @ConstructorBinding** on `ArtioProperties` — preserve when extending.
- **OTF custom-tag walking**: external plugins must not assume tag ordering; accumulate state and finalize in `onComplete()`.
- **`logInboundMessages(false)` required on the MD engine**: without it, `FixEngine.launch` demands the Archive control channel.
- **SOH byte literals in Java**: write `'\x01'` via a small Python script if Edit tool round-trips strip the byte — see `MdArtioSessionHandlerSmokeTest:57` / `ArtioQfjFieldParityTest:50` for the working pattern (a literal `0x01` byte between the single quotes).

---

## 8. Branch state (push-ready)

- Branch: `T-0121-marketdata-artio-migration` (origin)
- Commits ahead of master: 9 (was 6, +3 this session)
- Last commit: `26d4b46 T-0121: MdArtioFixWriter + ArtioSessionResolver`
- Build: green (`mvn -DskipTests -Djacoco.check.skip=true install` + `mvn -pl market-marketdata,market-app test` all pass)
- Static-analysis: green
- Test counts: market-marketdata 339 ✓, market-app Artio suite 5 ✓
- Disabled tests on this branch: zero

---

## 9. Resume command

```bash
cd /Users/evanbergstrom/aidev/market
git checkout T-0121-marketdata-artio-migration
git pull --ff-only
mvn -DskipTests -Djacoco.check.skip=true install   # confirm baseline green
```

Then start at **§5 Step 3: `MdFixAcceptorBridge` rewire**.

Per user directive: "do not stop" — execute the full acceptance list. If any item turns hard, fix the underlying issue rather than deferring. If something is genuinely impossible without external scope (a real ADR-amendment-level decision), stop and report.
