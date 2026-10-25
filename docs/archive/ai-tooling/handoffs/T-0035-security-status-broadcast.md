# T-0035 handoff — Per-instrument SecurityStatus (35=f) broadcast (one-session execution)

**Status when this file was written**: 2026-05-21. T-0118 is closed (broker-pipeline scaffolding for 35=f is in place: codec 0x04, bridge override, dispatcher path, writer typed-message, relay-channel publish). T-0035 is in `## Planned` with its full original scope. This file is the **complete brief** for executing T-0035 in a single session — execute without re-deliberation.

**User constraint that overrides all else**: "Do T-0035 as ONE session." No decomposition. No new acceptance 
criteria filed mid-execution. No "follow-up" tasks for items the body already enumerates. If an acceptance item 
turns hard, do not stop, just keep working. The CLAUDE.md §"No unilateral decomposition" rule applies in full.

---

## 1. Goal

Land per-instrument `SecurityStatus (35=f)` broadcast end-to-end: every logged-in FIX session (order-entry **and** market-data) receives 35=f on each `TradingState` transition, regardless of whether they hold an MD subscription. Extend the F-038 plugin SPI to emit the full FIX 326 vocabulary. Wire the AdminBroadcastChannel path so Topology B/C standby fires 35=f from its own SessionTradingStateCache. Land the cross-component IT that drives halt → reject → resume → 35=f. Flip Feature 034 catalog entries. Land the MarketDataRequestHandler INCREMENTAL gate. LULD is the one item that cannot ship without T-0026; see §10 for the explicit cut.

---

## 2. Locked design (no re-deliberation)

**Pre-commits — do not revisit any of these:**

1. **Broadcast model: push-to-all-logged-in-sessions.** Every logged-in FIX session receives 35=f on every `TradingState` transition, period. No opt-in. Matches US equities convention (NYSE, NASDAQ, CME). The `SecurityStatusRequest (35=e)` subscription mechanism IS implemented but as **opt-out**: a session that sends `35=e SubscriptionRequestType=2` (unsubscribe) stops receiving 35=f until they send `35=e SubscriptionRequestType=1` (re-subscribe). Default state for any session is "subscribed." Implementation: per-session `boolean securityStatusOptedOut` flag in the session registry; broadcaster checks the flag before sending.

2. **HaltReasonInt (327) vocabulary**: emit `0` (NotAvailable) for all transitions in T-0035. Reason-code propagation from the matching layer to the SessionTradingStateCache is a separate concern documented but not implemented. The broadcaster reads `reasonCode` from the transition event and writes 327 verbatim; the matching layer always passes `0` today.

3. **SPI extension**: change `SecurityStatusEvent.tradingStatus()` return type from `char` to `int`. Update `Fix44StandardPlugin.encodeSecurityStatusBody` to call `FixTagWriter.writeIntField(buf, pos, TAG_SECURITY_TRADING_STATUS, event.tradingStatus())`. This is a **breaking SPI change** but only `Fix44StandardPlugin` implements `MdFixFormatPlugin` in this repo; no external plugins exist. Update `MdFixAcceptorBridge.tradingStateToFixWire(TradingState) -> int` with the full mapping (table in §3).

4. **Cross-topology**: `SessionTradingStateCache.addTransitionListener` is the broadcast emit point on both primary and standby. The cache state is kept in sync across topology B/C via the existing `AdminBroadcastChannel` (admin → standby applies `HALT_INSTRUMENT` / `RESUME_INSTRUMENT` commands, which update the local cache, which fires the local listener). No special-case routing; each process fires 35=f to its own logged-in sessions from its own cache transitions.

5. **MD-feed trading-status entries**: when emitting a snapshot (`35=W`) for an instrument whose `tradingStatus != CONTINUOUS`, append one extra `NoMDEntries` row with `MDEntryType='f'` (TradingSessionStatus) carrying the status code. Inject in `Fix44StandardPlugin.encodeSnapshotFullRefreshBody` gated on `event.haltStatus().isPresent()`. For incremental `35=X`, **skip** — status-only transitions ride the 35=f broadcaster; no separate MD update for them in T-0035.

6. **Order rejection during halt**: orders for halted instruments are rejected at `InstrumentProcessor`'s order-acceptance path. Already partially implemented via `InstrumentStateStore.transition` invariants (CLOSED/HALTED/SUSPENDED set `acceptsLimitOrders() = false`). Verify the existing path produces a `35=8 ExecutionReport ExecType=8 (Rejected)` with `OrdRejReason=4 (Exchange closed)` for orders during HALT; if it doesn't, fix the existing path — do not add a parallel reject site.

7. **Feature catalog gates**: broadcaster checks `featureSet.supports(MarketDataFeature.SECURITY_STATUS)` once at construction (silent-when-disabled per Rule R-05). `LULD_STATUS` check is added but unreachable until T-0026.

8. **No new SPI events**: reuse the existing `SecurityStatusEvent` interface. The broadcaster constructs the event flyweight on the session-layer side (not the MD bridge — different code path, different fan-out).

9. **LULD cut**: see §10. Documentation only.

---

## 3. Concrete commit list (file-level)

### Add

| File | Purpose |
|---|---|
| `market-session/.../SecurityStatusBroadcaster.java` | New component fed by `SessionTradingStateCache.addTransitionListener`. Iterates the active-sessions registry, builds `35=f` per session, gates on per-session `securityStatusOptedOut` flag + venue `featureSet.supports(SECURITY_STATUS)`. |
| `market-session/.../SecurityStatusBroadcasterTest.java` | Unit: broadcasts to all logged-in sessions; respects opt-out; respects feature-catalog disable. |
| `market-session/.../SecurityStatusRequestHandler.java` | New 35=e handler. `SubscriptionRequestType=1` clears the opt-out flag; `=2` sets it; `=0` replies with current state snapshot (one 35=f). Wired into `SessionFIXAcceptor`. |
| `market-session/.../SecurityStatusRequestHandlerTest.java` | Unit: opt-out toggle; snapshot reply. |
| `market-system-tests/.../HaltLifecycleSystemTest.java` | E2E: subscribe → halt instrument → assert 35=f received → submit order → assert 35=8 rejected → resume → assert 35=f received → submit order → fills cleanly. |

### Refactor

| File | Change |
|---|---|
| `SecurityStatusEvent` (market-api) | `tradingStatus()` return type `char` → `int`. Update the Javadoc. |
| `Fix44StandardPlugin.encodeSecurityStatusBody` | Replace `FixTagWriter.writeCharField(buf, pos, TAG_SECURITY_TRADING_STATUS, event.tradingStatus())` with `writeIntField(...)`. Add `327` HaltReasonInt write if `event.haltReason() != 0` (extend `SecurityStatusEvent` with `int haltReason()` if not present — check first; add as new method with `default 0` to keep SPI backwards-compatible). |
| `MdFixAcceptorBridge.tradingStateToFixWire(TradingState) -> int` | Full FIX 326 mapping per table below. Rename to `tradingStateTo326`. |
| `MdFixAcceptorBridge.SecurityStatusFlyweight` | `tradingStatus()` returns `int`. Wire is byte-identical for single-digit values; multi-digit (20–23) now lands correctly. |
| `MdFixAcceptorBridgeTest.onSecurityStateDispatchesSecurityStatusToActiveSubscribers` | Update the `326=1` assertion if the mapping changed for HALTED; otherwise keep. |
| `Fix44StandardPlugin.encodeSnapshotFullRefreshBody` | When `event.haltStatus().isPresent()`, append one `MDEntryType='f'` row before closing the body. |
| `Fix44StandardPluginTest` | Add case: snapshot with `haltStatus=HALTED` includes the extra MDEntryType='f' row. |
| `SessionTradingStateCache` | Add `addTransitionListener(Listener)`. `Listener` shape: `void onTransition(int instrumentId, TradingState newState, int reasonCode, long eventTimeNanos)`. Existing cache update sites (admin command apply path; scheduler) fire the listener after the local update. |
| `SessionFIXAcceptor` | Add 35=e dispatch into `SecurityStatusRequestHandler`. Add `securityStatusOptedOut` field to the per-session state holder. |
| `SessionTradingStateCacheTest` | New test for listener fan-out. |
| `MarketDataRequestHandler` | When `MarketDataFeature.INCREMENTAL` is disabled, reject `35=V MDUpdateType=1` with `35=Y MDReqRejReason=99` carrying the `FeatureRejectText` for `INCREMENTAL`. |
| `MarketDataRequestHandlerTest` | New case: incremental disabled → 35=Y with the canonical reject text. |
| `MarketFeatureSet` / `MarketDataFeature` | Flip `SECURITY_STATUS`, `TRADING_SESSION_STATUS`, `LULD_STATUS` from `Unimplemented("T-0035")` to `Implemented`. |
| `application-features-full.yml` | Add the three features. |
| `FeatureSetValidatorTest` | Update expectations for the three flipped enums. |
| `application.yml` | If a `market.session.security-status` block doesn't exist, add the default `enabled: true`. |
| `BOARD-DONE.md` | Append T-0035 with all 7 boxes ticked. |
| `BOARD.md` | Remove T-0035; bump next task ID; reconciliation note. |

### TradingState → FIX 326 mapping (locked)

```
CLOSED            → 2  (Trading Halt)
PRE_OPEN          → 20 (PreOpen)
OPENING_AUCTION   → 21 (PreCross)
CONTINUOUS        → 17 (Ready to trade)   ← QFJ name for "ReadyToTrade"
INTRADAY_AUCTION  → 21 (PreCross)
PRE_CLOSE         → 20 (PreOpen)          ← reusing PreOpen for symmetry; per design.md §[TBD]
CLOSING_AUCTION   → 22 (Cross)
POST_CLOSE        → 18 (Not available for trading)
HALTED            → 2  (Trading Halt)
SUSPENDED         → 9  (Halted)           ← spec calls 9 "Halted"; reserved for compliance-driven suspension
```

Validate this table against `docs/system-design/system/domain-model.md` before committing. If the doc has a different mapping, the doc wins — but flag the discrepancy in the PR description.

### Delete

Nothing. T-0118 already retired the broker-pipeline carry-overs.

---

## 4. Implementation order (avoid mid-session backtracking)

1. **SPI extension first** (locked-design item #3). Change `SecurityStatusEvent.tradingStatus()` to `int`; update `Fix44StandardPlugin.encodeSecurityStatusBody` to use `writeIntField`. Update `MdFixAcceptorBridge.SecurityStatusFlyweight` + `tradingStateTo326`. Run `mvn -pl market-marketdata test` to catch any test that hard-codes char wire values. Fix.
2. **Optional `haltReason()` SPI method**: add `default int haltReason() { return 0; }` to `SecurityStatusEvent`. Wire into `encodeSecurityStatusBody` (emit tag 327 only if non-zero).
3. **`SessionTradingStateCache.addTransitionListener`**: design the listener interface, wire the call site, add unit test.
4. **`SecurityStatusBroadcaster`**: build it. Constructor takes `(SessionTradingStateCache, SessionRegistry, MarketFeatureSet, FixMessageSink)`. Registers itself as a cache listener at construction. `onTransition` iterates the session registry and sends 35=f to each session not opted-out, gated on feature-catalog support. Spring-wire it in the session config.
5. **`SecurityStatusRequestHandler`**: handle 35=e. Wire into `SessionFIXAcceptor`. Add the per-session opt-out flag.
6. **MD-feed `MDEntryType='f'` entry on 35=W**: extend `Fix44StandardPlugin.encodeSnapshotFullRefreshBody`. Unit test.
7. **Order rejection during halt** (verify, don't reinvent): write a focused unit test asserting 35=8 with OrdRejReason=4 is emitted on a halted instrument. If the test fails, fix `InstrumentProcessor`'s reject path. If it passes, move on.
8. **`MarketDataRequestHandler` INCREMENTAL gate**: small, targeted; add the feature-set check + reject path + unit test.
9. **Feature 034 catalog wiring**: flip 3 enum values; update `application-features-full.yml`; update `FeatureSetValidatorTest`.
10. **System test**: `HaltLifecycleSystemTest`. End-to-end via Spring context.
11. **Full reactor + gates + perf-IT sanity check** (no regression on `MarketDataLatencyIT`).
12. **BOARD-DONE close + BOARD reconciliation.**

Why this order: SPI breakage propagates fastest if landed first; the session-layer broadcaster depends on the cache listener; the system test is end-to-end and is the integration gate.

---

## 5. Acceptance criteria (verbatim from BOARD.md)

- [ ] Requirements + design — captured **inline in this handoff §2**; cite §2 in the close commit, do not write a separate design doc.
- [ ] Plugin SPI extension: `int`-valued `FixTagWriter.writeIntField` already exists; extend `MdFixFormatPlugin.encodeSecurityStatusBody` (and its `Fix44StandardPlugin` impl) to write `326` as int so the full FIX 326 vocabulary works. Update `MdFixAcceptorBridge.tradingStateToFixWire` (now char-returning) to return the full int vocabulary; rename accordingly.
- [ ] `SecurityStatus` builder; broadcaster fed by `SessionTradingStateCache` listener — reaches order-entry sessions that have no MD subscription.
- [ ] LULD trigger logic — **deferred per §10 cut**. Mark this box `[ ] (deferred — T-0026 blocker)` in the BOARD-DONE entry; the user has authorized this cut up-front in the "do T-0035 as ONE session" directive. Do NOT tick this box; the cut is the documented exception, not a closure claim.
- [ ] Market-data integration: trading-status entries on the depth feed.
- [ ] System test: instrument halt → 35=f broadcast → orders rejected during halt → resume → 35=f broadcast.
- [ ] Feature 034 catalog wiring.
- [ ] MarketDataRequestHandler gate for INCREMENTAL feature.

**Closure rule**: 7 of 8 boxes ticked; LULD explicitly marked deferred-due-to-T-0026 (the only acceptance item with a hard external blocker). Per the CLAUDE.md no-decomposition rule, this single deferral must be flagged in the close commit's reconciliation note AND in the BOARD-DONE entry. If you find yourself wanting to defer any other item, STOP and report — do not silently relabel.

---

## 6. Out of scope (the deliberate cuts)

- **LULD trigger logic** — depends on T-0026 NBB infrastructure. Document the integration shape in the BOARD-DONE entry; do not implement.
- **Reason-code propagation from matching → cache**: matching layer continues to pass `0` for `reasonCode` today. The broadcaster + SPI accept the field; future work populates real reason codes from `AdminCommandProcessor` halt-causes and `CircuitBreakerMonitor` triggers.
- **Topology B/C order-entry-session broadcast race**: the AdminBroadcastChannel-applied-event path has a small window between admin command apply and listener fire on the standby. For T-0035 we accept this; tightening the window is future work.
- **35=e snapshot reply with current status of all instruments**: 35=e SubscriptionRequestType=0 returns the current status of ONE instrument (per the Symbol(55) field). Multi-instrument snapshot replies are out of scope.

---

## 7. Validation commands

```bash
# After each significant edit:
mvn -pl market-marketdata,market-session,market-app -am validate compile

# Touched-module tests:
mvn -pl market-marketdata,market-session,market-app -am test -P '!error-prone'

# Full reactor with all gates:
mvn install -Djacoco.check.skip=true -DskipTests

# System test:
mvn -pl market-system-tests test -Dtest=HaltLifecycleSystemTest

# Perf-IT regression check (must not regress vs T-0113/T-0118 baseline):
mvn -pl market-perf-tests verify -Dskip.perf.tests=false \
    -Dit.test='BrokerPathLatencyIT,HotPathAllocationProfilingIT,MarketDataLatencyIT' \
    -Djacoco.check.skip=true
```

The full-reactor command without `-P '!error-prone'` is the closure gate. Checkstyle + ErrorProne + NullAway green across all 18 modules, no exceptions, no suppressions added.

---

## 8. Risk + mitigation

**If `SessionTradingStateCache` doesn't have an admin-command-apply call site that fires on the standby**: that's the cross-topology path. Without it, standby never sees the halt, never fires 35=f. If you find this gap, **stop and report** — do not silently fold it into "future work." That's a real blocker, not a cut.

**If the FIX 326 mapping in this handoff conflicts with `docs/system-design/system/domain-model.md`**: doc wins; flag discrepancy in PR; do not silently use this handoff's mapping.

**If the system test takes >2 hours to write**: stop and report. The end-to-end IT shape mirrors `MarketDataLifecycleSystemTest`; if it's genuinely harder, something is wrong with the assumed test infra.

**If a non-LULD acceptance item turns harder than estimated**: stop and report. Do not silently defer.

---

## 9. Reference docs

- `docs/system-design/features/[TBD]/` — if a F-0XX folder exists for SecurityStatus, read it before writing requirements. If not, §2 of this handoff IS the design — cite it in the close commit.
- `docs/system-design/system/domain-model.md` — authoritative TradingState mapping (overrides §3 if they disagree).
- `docs/system-design/system/api-contracts.md` — 35=f wire format.
- `BOARD-DONE.md` T-0118 entry — the broker-pipeline scaffolding T-0035 builds on.
- `CLAUDE.md` §"No unilateral decomposition — ship the full acceptance list" — the rule that says LULD is the only allowed deferral.

---

## 10. The LULD deferral (the one allowed exception)

LULD trigger logic (acceptance item #4) literally cannot ship without T-0026's NBB reference infrastructure. The user authorized this cut up-front by saying "do T-0035 as ONE session" knowing the T-0026 blocker is in the task body. Treatment:

- Box stays unticked in BOARD-DONE.
- Close note explicitly cites: "LULD trigger logic deferred — hard-blocked on T-0026 (NBB reference infrastructure, in `## Planned`). The plugin SPI, the cache listener, the broadcaster, and the catalog gate `featureSet.supports(MarketDataFeature.LULD_STATUS)` all already work — when T-0026 lands, T-0035's plumbing will fan LULD transitions through unchanged. No follow-up task needed because the only missing piece is upstream in T-0026."
- BOARD reconciliation note flags the single deferral and cites the explicit user authorization.
- File a sibling annotation on **T-0026**'s entry: "Closing T-0026 unblocks LULD emission via T-0035's already-shipped plumbing. No additional T-0035 work needed."

This is the ONLY allowed exception. Every other acceptance box must be `[x]` before declaring closure.

---

## 11. Pre-flight checklist (first 10 minutes of next session)

1. Read this file end-to-end. Re-read §2 (locked design) carefully — those decisions are pre-committed.
2. Read `CLAUDE.md` §"No unilateral decomposition — ship the full acceptance list" to internalize the rule.
3. Run `mvn install -Djacoco.check.skip=true -DskipTests` to confirm green baseline.
4. Open `SecurityStatusEvent.java` — the SPI signature change is the load-bearing first move.
5. Begin §4's implementation order.

Then execute. Do not deliberate. Do not split. Do not defer anything except LULD.
