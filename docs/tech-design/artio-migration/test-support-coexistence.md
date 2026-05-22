# Test-support migration — Artio TestKit ↔ FixTestClient mapping

**Origin:** T-0127, the first session-layer sub-task. Records the Artio TestKit spike findings and the stop-and-report decision T-0123's body required ("assess `FixTestClient` rewire in the first session and stop-and-report if it looks like >6 sessions on its own").

**Sibling doc:** [session-coexistence-shim.md](session-coexistence-shim.md) — production-side QFJ↔Artio coexistence strategy for T-0128 → T-0129.

## 1. `FixTestClient` public API surface (the contract to preserve)

`market-test-support/src/main/java/com/soliscode/market/test/fix/FixTestClient.java` is the QFJ-initiator wrapper exercised by the 84 system tests under `market-system-tests/`. Its full public surface today:

### Lifecycle

| Method | Behaviour |
|---|---|
| `FixTestClient(SessionSettings, sender, target)` | Ctor; no IO. |
| `start()` | Boots a QFJ `SocketInitiator`; blocks up to 20 s for `onLogon`. |
| `stop()` | `initiator.stop(true)` (sends Logout) + 1 s sleep so the acceptor settles. |
| `disconnect()` | `Session.disconnect("test-initiated", false)`; SocketInitiator auto-reconnects after `ReconnectInterval` (1 s). |
| `simulateDisconnect()` | Drops TCP without sending Logout — for cancel-on-disconnect tests. |
| `awaitLogon(Duration)` | Blocks on a `CountDownLatch` decremented in QFJ `onLogon`. |
| `awaitLogout(Duration)` | Blocks on the matching latch decremented in `onLogout`. |

### Send

| Method | Behaviour |
|---|---|
| `send(Message)` | Registers a `LinkedBlockingQueue<Message>` keyed on `ClOrdID` (tag 11) when present; `Session.sendToTarget(message, sessionId)`. |
| `sendTestRequest(testReqId)` | Builds `quickfix.fix44.TestRequest`; `Session.sendToTarget(...)`. |

### Await / correlate

| Method | Behaviour |
|---|---|
| `awaitExecReport(clOrdId, timeout)` | Polls the `clOrdId`-keyed queue with `LinkedBlockingQueue.poll`. |
| `awaitExecReportWithType(clOrdId, execType, timeout)` | Drains the queue and filters by `ExecType`. |
| `awaitOrderCancelReject(clOrdId, timeout)` | Alias of `awaitExecReport` (35=9 lands on the same queue). |
| `awaitReports(clOrdId, count, timeout)` | Multi-collector backed by a `CompletableFuture<List<Message>>`. |
| `awaitMessage(msgType, timeout)` | Polls `capturedMessages` every 50 ms for the first message with the given `MsgType`. |
| `awaitMessageOrNull(msgType, timeout)` | Same; returns `null` on timeout instead of throwing. |

### Inspection / state

| Method | Behaviour |
|---|---|
| `capturedMessages()` | `List.copyOf(capturedMessages)` — every `fromApp` + `35=3`/`35=j` admin message. |
| `clearCaptured()` | Resets `capturedMessages`. |
| `clearArrivalTimes()` | Resets `arrivalTimesNs` + `firstFillArrivalTimesNs`. |
| `clearLifecycleTaps()` | Resets all T-0072 lifecycle nanos. |
| `getSessionId()` / `getSenderCompId()` | Accessors. |

### Latency taps (T-0071/T-0072 work)

| Method | Behaviour |
|---|---|
| `arrivalTimeNs(clOrdId)` | First `35=8` or `35=9` arrival nanos for the order. |
| `firstFillArrivalNs(clOrdId)` | First `35=8 ExecType=F` arrival nanos. |
| `logonSendTimeNs()` / `logonArrivalTimeNs()` | `35=A` send + receive nanos (captured in `toAdmin`/`fromAdmin`). |
| `logoutSendTimeNs()` / `logoutArrivalTimeNs()` | Same for `35=5`. |
| `testRequestSendTimeNs(testReqId)` / `testRequestArrivalTimeNs(testReqId)` | TestRequest RTT taps. |
| `lastHeartbeatArrivalNs()` / `heartbeatArrivalCount()` | 32-slot ring of heartbeat arrival nanos. |

### Static factory

| Method | Behaviour |
|---|---|
| `buildInitiatorSettings(port, sender, target [, resetOnLogon])` | Constructs a QFJ `SessionSettings` for an initiator. |

## 2. Artio TestKit surface used in T-0121 (the reference)

T-0121 (market-data migration) already exercises Artio's `FixLibrary` on the acceptor side. The relevant API points from `MdArtioLibrarySmokeTest`, `MdArtioSessionHandlerSmokeTest`, `MdArtioProductionWiringIT`:

- **`FixLibrary.connect(LibraryConfiguration)`** — boots the library; non-blocking. Must be polled by a dedicated thread (`library.poll(workLimit)`).
- **`LibraryConfiguration`** — provides `sessionAcquireHandler`, `sessionExistsHandler`, `messageValidationStrategy`, `aeronContext().aeronDirectoryName(...)`.
- **`library.requestSession(sessionId, replayFrom, replayUntil, timeoutMs)`** — returns `Reply<SessionReplyStatus>` for acceptor-side acquisition.
- **`SessionHandler.onMessage(buffer, offset, length, libraryId, session, sequenceIndex, messageType, timestampNs, position, OnMessageInfo)`** — the inbound dispatch. `messageType` is the FIX msg-type as a `long` (e.g. `'D'` = 0x44 for NewOrderSingle; multi-char types like `"AB"` pack as a little-endian 16-bit value).
- **`SessionHandler.onTimeout / onSlowStatus / onDisconnect / onSessionStart`** — lifecycle callbacks.

For T-0127 the **initiator** side is what's needed. The same `FixLibrary` API supports both, with these additional initiator-specific calls:

- **`library.initiate(SessionConfiguration)`** — returns `Reply<Session>` that resolves when the FIX-level Logon round-trip completes. `SessionConfiguration` carries `host`, `port`, `senderCompId`, `targetCompId`, heartbeat interval, etc.
- **`session.send(Encoder)`** — outbound; sequence number management is automatic.
- **`session.logoutAndDisconnect()`** — clean shutdown.

## 3. Method-by-method mapping

| `FixTestClient` (QFJ) | Artio replacement |
|---|---|
| `new FixTestClient(SessionSettings, ...)` | `new FixTestClient(host, port, sender, target, heartbeat)` — same constructor shape; `SessionSettings` retires. |
| `start()` | `FixLibrary.connect(libCfg)` + start poll thread + `library.initiate(sessionCfg)`, await `Reply<Session>` `hasCompleted()` (with 20 s timeout matching today's QFJ behaviour). |
| `stop()` | `session.logoutAndDisconnect()` → wait for `onDisconnect` callback → `library.close()`. The 1 s sleep retires (Artio's disconnect is synchronous via the poll thread). |
| `disconnect()` | `session.requestDisconnect()` (does not send Logout); library reconnect via fresh `library.initiate(...)`. The "auto-reconnect on ReconnectInterval" QFJ-ism does not apply — tests that relied on it call `start()` again explicitly. **System-test rewire impact** (Section 6). |
| `simulateDisconnect()` | `session.requestDisconnect()` (no Logout) — same primitive as `disconnect()`. |
| `awaitLogon(Duration)` | Reply state machine: `reply.hasCompleted()` polled until timeout. |
| `awaitLogout(Duration)` | `CountDownLatch` decremented in `SessionHandler.onDisconnect`. |
| `send(Message)` | Translate the QFJ `Message` to the Artio encoder for the type, call `session.send(encoder)`. ClOrdID extraction is identical (tag 11) but uses Artio's `getString(11)` on the encoder or the test-side message-builder API. |
| `sendTestRequest(testReqId)` | `new TestRequestEncoder().testReqID(testReqId.toCharArray())`; `session.send(encoder)`. |
| `awaitExecReport(clOrdId, timeout)` | **Unchanged public form**. Internally, `SessionHandler.onMessage` decodes `messageType == '8'` via `ExecutionReportDecoder.wrap(buffer, offset, length, blockLength, version)`, reads `clOrdID()`, completes the same `LinkedBlockingQueue`. |
| `awaitExecReportWithType(clOrdId, execType, timeout)` | Same, plus `decoder.execType()` filter. |
| `awaitOrderCancelReject(clOrdId, timeout)` | Symmetric — `OrderCancelRejectDecoder`. |
| `awaitReports(clOrdId, count, timeout)` | MultiReportCollector unchanged in shape. |
| `awaitMessage(msgType, timeout)` | Internally polls `capturedMessages` keyed by `messageType` (the long packed FIX type — `'A'`, `'5'`, `'8'`, `('A','J')`, …). Public API takes a `String` today; map at the call site (`MsgType.toLong("AJ")`). |
| `capturedMessages()` / `clearCaptured()` | Unchanged shape; element type changes — see Section 4. |
| All latency taps (T-0071/T-0072) | Unchanged shape — `System.nanoTime()` calls in the `SessionHandler.onMessage` / `onLogon` / `onDisconnect` callbacks (the Artio equivalents of QFJ's `fromApp`/`toAdmin`/`fromAdmin`). |
| `buildInitiatorSettings(...)` static factory | Retires. Replaced by direct constructor parameters (host, port, sender, target, heartbeat). |

## 4. The captured-message element type — the load-bearing question

Today `capturedMessages` is `CopyOnWriteArrayList<quickfix.Message>`. The 84 system tests read fields off these via `m.getString(ExecType.FIELD)` / `m.getInt(LeavesQty.FIELD)`, where `ExecType.FIELD` is a QFJ `int` constant (e.g. `150`).

T-0131's closure gate is **zero `quickfix.*` references in `market-test-support`** (and in `market-system-tests`). So the captured-message element type cannot stay `quickfix.Message`. Three options:

### Option A — Artio decoder per type (`ExecutionReportDecoder`, …)

`capturedMessages` becomes `List<Object>` (or per-type lists). Tests downcast to the expected decoder type:

```java
ExecutionReportDecoder m = (ExecutionReportDecoder) client.awaitExecReport(clOrdId, timeout);
assertThat(m.execTypeAsString()).isEqualTo("0");
assertThat(m.leavesQty()).isEqualTo(100);
```

- **Pro:** zero indirection; uses Artio's typed accessors directly.
- **Con:** every `getString(tag)` / `getInt(tag)` call site changes to a typed-accessor call. Estimated 500–800 call-site changes across 84 system tests.
- **Con:** Artio decoders are stateful wrappers over the `DirectBuffer` — the buffer can be reused by the next callback. Captured-messages must be **copied** at callback time, not held by reference. Forces an `ExecutionReportDecoder.copy()` (or per-type record snapshot) per captured message.

### Option B — `FixView` tag-based adapter over the decoded buffer

Define `FixView` in `market-test-support`:

```java
public interface FixView {
    long messageType();
    String getString(int tag);
    int getInt(int tag);
    char getChar(int tag);
    double getDouble(int tag);
    boolean isSetField(int tag);
}
```

Implemented by an `ArtioFixView` that wraps a captured byte[] + offset/length and uses Artio's `OtfParser` (the same on-the-fly tag parser the F-037 control-plane acceptor uses) for tag lookups. Tests change one type and shape:

```java
FixView m = client.awaitExecReport(clOrdId, timeout);
assertThat(m.getString(150)).isEqualTo("0");      // ExecType
assertThat(m.getInt(151)).isEqualTo(100);         // LeavesQty
```

- **Pro:** mechanical sed of `quickfix.Message` → `FixView` + replacement of QFJ tag constants (`ExecType.FIELD` → `150`) by their numeric values. Roughly two find-and-replace passes per file.
- **Pro:** keeps existing assertion patterns (`m.getString(...)`) intact.
- **Pro:** the captured byte[] is the natural snapshot — no decoder-copy boilerplate.
- **Con:** loses the named-constant readability of `ExecType.FIELD` unless we also introduce a `FixTags` constants class in `market-test-support` that re-exports the same tag values. Cheap to write; one class, ~30 constants.
- **Con:** `OtfParser`'s per-tag lookup is O(n) over the message body (~50 fields max). Negligible at test scale.

### Option C — neutral `FixMessage` value type with full typed accessors

Build a `FixMessage` record / class with first-class accessors for every common FIX message type used by the suite. Largest blast radius. Rejected without further analysis — Option B is strictly cheaper and reaches the same closure gate.

### Recommendation: Option B

Lowest blast radius, preserves test assertion patterns, reaches the T-0131 closure gate cleanly. Implementation strategy:

1. T-0129 commit 1: introduce `FixView` interface + `ArtioFixView` impl + `FixTags` constants class. New types only; no existing code changes.
2. T-0129 commit 2: rewrite `FixTestClient` against Artio. `capturedMessages` becomes `CopyOnWriteArrayList<FixView>`; await-method return types change from `quickfix.Message` to `FixView`. **Compiles green on its own** because nothing depends on the new internal type yet.
3. T-0129 commits 3..N: per-package sweep of system tests — `quickfix.Message` → `FixView`, `ExecType.FIELD` → `FixTags.EXEC_TYPE` (or the numeric literal `150`). Each sweep keeps `mvn -pl market-system-tests test` green or fails noisily on a small known group. Rough sweep batches: order-entry tests, mass-cancel tests, drop-copy tests, RFQ tests, lifecycle tests.

## 5. Side-effecting test patterns that need attention

A few patterns in the existing tests don't reduce to "swap the type":

- **`disconnect()` + auto-reconnect** (QFJ's `SocketInitiator` reconnects every `ReconnectInterval`). Artio does not auto-reconnect. Tests that relied on the auto-reconnect (mostly sequence-number recovery scenarios) need explicit `client.start()` calls. Inventory: search for `client.disconnect()` followed by `awaitLogon(...)` calls within the same test method. Expected ~5–8 sites.
- **`Thread.sleep(1000)` inside `stop()`** — removed under Artio; tests that lean on the implicit settle window may need an explicit `awaitDisconnect()` instead. Most tests don't, since `stop()` is in `@AfterEach` and JUnit's test isolation provides the same effect.
- **`SocketReuseAddress=Y`** in QFJ `buildInitiatorSettings` was added to handle TIME_WAIT churn between tests. Artio binds via Aeron channels, not TCP sockets, on the library side; this concern disappears for the engine-side too because Artio's `SessionPersistenceStrategy.alwaysTransient()` (already used in T-0121) avoids socket-state recovery.

## 6. PoC decision — skip with rationale

**Decision: no PoC lands under T-0127.** The optional-PoC criterion in T-0127's acceptance list is closed by this rationale.

The PoC's value would be to prove `FixLibrary.initiate(SessionConfiguration)` → `Reply<Session>` works end-to-end before T-0129 commits to it. That validation is already in place by other means:

1. **T-0121 exercises the same `FixLibrary` API on the acceptor side** in `MdArtioLibrarySmokeTest` + `MdArtioSessionHandlerSmokeTest` + `MdArtioProductionWiringIT`. The initiator-side API is symmetric — same `LibraryConfiguration`, same `SessionHandler`, same `Reply` state machine — and is exercised by Artio's own `artio-system-tests` jar (already on our test classpath per T-0120's dependency).
2. **The risks T-0127 set out to surface aren't PoC-able.** §4's `FixView` adapter choice is a design decision, not an API-existence question. §5's `disconnect()` + auto-reconnect difference is a behavioural delta documented from Artio's source, not something a smoke test would catch. ForceLogoutIoFilter's replacement (§6 of the sibling shim doc) is a strategy choice that depends on the `AuthenticationStrategy` API surface — already used in T-0121 and not in question.
3. **A PoC that only proves `library.initiate(...)` returns a completed `Reply` would duplicate coverage already in `artio-system-tests` itself.** The Artio project ships canonical examples (`ExampleServer` / `SampleSession`) that the team can refer to. T-0129's first commit will be against those examples, not against a one-off PoC.
4. **The 30–60 minute PoC build budget would not retire any of the risks T-0123 flagged.** The actionable T-0127 deliverable was the spike + mapping table + stop-and-report decision — all in this document and §7 below.

If `library.initiate(...)` proves to have unexpected friction during T-0129's first commit, that surfaces as a stop-and-report under the second trigger in §7 below ("Artio's `Reply<Session>` initiator API has unexpected friction"). The risk does not need a pre-emptive PoC.

## 7. Stop-and-report decision

**Decision: T-0123's >6-session test-support migration risk does NOT trip — proceed in T-0129 without a separate filed task.**

Cost breakdown:

| Sub-step | Estimated cost |
|---|---|
| `FixView` + `ArtioFixView` + `FixTags` skeleton | 0.5 session |
| `FixTestClient` Artio rewrite (lifecycle + send + await methods + latency taps) | 1.5 sessions |
| 84-system-test sweep (~5 batches, ~1 batch / 4 hours) | 2.5 sessions |
| Regression chase (T-0123 RISK guidance — assume 1 session) | 1 session |
| **Total** | **~5.5 sessions** |

This fits inside T-0129's ~6–8 session envelope alongside the production-side acceptor rewire. The driving simplification is **Option B (`FixView`)** — Option A would push the system-test sweep to ~5 sessions on its own and would have tripped the stop-and-report.

Triggers that would change this decision during T-0129:

- If a non-trivial fraction (>10%) of the 84 system tests use QFJ behaviour that doesn't have an Artio equivalent (e.g. introspecting the QFJ session state machine directly via `Session.lookupSession(...)`), stop and file a follow-up task before T-0129's regression chase.
- If Artio's `Reply<Session>` initiator API has unexpected friction (timeouts, races on disconnect+reconnect cycles) that T-0121's acceptor-side experience didn't surface, stop and reassess.

## 8. Links

- [phase-2-session.md](phase-2-session.md) — T-0123 umbrella file-level plan.
- [session-coexistence-shim.md](session-coexistence-shim.md) — production-side coexistence design that this test-support migration plugs into during T-0129.
- ADR 032 Q4 — "field-level parity, not byte parity" — the precedent for retiring QFJ-shape-specific assertions.
