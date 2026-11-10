# Implementation Gap Plan

Follow-on to [docs/test-coverage-plan.md](test-coverage-plan.md). The test
coverage plan was written test-first: pick a feature, write the missing unit
and system tests. Working through phases 1–10 surfaced a different problem:
**a large fraction of the planned system tests are blocked not on test work
but on missing or broken production code**. Roughly half the deferral notes
in [docs/progress.md](progress.md) name a stub bean, an absent class, or a
silently-broken end-to-end path. Two of those notes name regulatory bugs in
shipped code.

This plan re-orders the remaining work around the implementation gaps. The
goal is to land the smallest amount of production code that lets each
deferred system test become writable, in priority order. Every phase here
unblocks one or more deferred test scenarios from the original plan and
updates the same set of design documents.

## Relationship to the test coverage plan

| Aspect | [test-coverage-plan.md](test-coverage-plan.md) | This plan |
|--------|-------------------------------------------|-----------|
| Direction | Test-first | Implementation-first |
| Unit | Per-feature | Per gap |
| Scope | All untested behavior | Only the gaps that block deferred tests + two known prod bugs |
| Status | Phases 1–10 complete or formally deferred | New work, sequenced by severity then dependency |
| Lifetime | Historical record, do not delete | Active until each phase moves a deferred test to "passing" |

When a phase here lands, the corresponding deferred section of the test
coverage plan should be reopened: write the system tests, promote the AC
rows, and append a one-line completion entry to `progress.md` referencing
both plans.

## Status snapshot — where the deferrals are

Severity legend:

- **REG** — regulatory or safety bug in shipped production code; the unit
  tests pass but the end-to-end behavior is wrong.
- **DEAD** — feature has full unit-test coverage of components that are
  never wired together at runtime; toggling the YAML flag exercises only
  no-op paths.
- **STUB** — class or bean exists in name only; methods return empty
  results, null, or hard-coded constants.
- **MISSING** — production class does not exist at all; the design doc
  describes it, but `grep` finds zero matches in `**/*.java`.

| Gap | Severity | First documented | Blocks |
|-----|----------|------------------|--------|
| `MarketAcceptor.fromApp` propagates the acceptor's own CompID as `senderCompId` | **REG** | Phase 7.1 progress entry | `AdminApiSystemTest.admin_suspendParticipant_*`, all per-session participant guards in `PreTradeValidator` |
| `SessionHandler.processExecReport` pairs aggressor/passive fills with per-session state, so cross-session fills produce zero TCRs | **REG** | Phase 8.1 progress entry | All `DropCopySystemTest` scenarios + dropcopy in production |
| `PreTradeConfiguration.preTradeValidator` calls the no-tracker constructor; `PositionStore`/`OpenOrderTracker`/`FirmOpenOrderTracker`/`LimitResolver` beans absent from `market-app` | **DEAD** | Phase 5.1 progress entry | `PreTradeRiskLimitSystemTest` |
| `MarketAcceptor.onLogon` hard-codes `SessionRateLimitContext rateLimitCtx = null`; no per-session bucket factory | **DEAD** | Phase 5.3 progress entry | `RateLimitSystemTest` |
| `sequencerAdminTransport` and `matchingAdminTransport` are no-op stubs in topology A | **STUB** | Phase 7.1 progress entry | `AdminApiSystemTest.admin_haltInstrument_*`, `admin_resumeInstrument_*` |
| `AdminFIXAcceptor` only wired by standalone `AdminApplication`, not by `MarketApplication`; no admin FIX port in the trading app | **STUB** | Phase 7.1 progress entry | Admin path system tests |
| `AdminRestController` not reachable in topology A (`webEnvironment=NONE`); no Spring Security filter | **STUB** | Phase 7.1 progress entry | `adminUnauthorizedCallerRejected`, `adminRuntimeConfigReloadAppliesNewLimits` |
| `AdminCommandProcessor` for auction admin commands bypasses `InstrumentProcessor.handleStateTransition`; `STATE_TRANSITION` wire frame has no `AuctionSubPhase` slot | **STUB** | Phase 6.1 progress entry | `AuctionSystemTest` (all 5 methods) |
| `EodEventSource` is a no-op stub; `EodResetScheduler` does not exist; day-order cancel fan-out missing; `DailyVolumeStore` not in EOD path; `ClosingPriceStore` not driven by EOD | **STUB**/**MISSING** | Phase 6.2 progress entry | `EndOfDaySystemTest` (4 of 5 methods) |
| `market.drop-copy.enabled=false` in topology A; `DropCopyConfiguration` is `@ConditionalOnProperty(...,"true")` | **DEAD** | Phase 8.1 progress entry | All `DropCopySystemTest` scenarios |
| `SessionRegistryConfiguration.firmConfigLoader` only maps YAML sessions to `MARKET_DATA` or `ORDER_ENTRY`; no `DROP_COPY` path | **DEAD** | Phase 8.1 progress entry | All `DropCopySystemTest` scenarios |
| `DropCopyConsumerThread` class exists but is never instantiated or started in any production wiring | **DEAD** | Phase 8.1 progress entry | All `DropCopySystemTest` scenarios |
| No `DropCopyFIXAcceptor` bean; admin DC port C never opened | **MISSING** | Phase 8.1 progress entry | All `DropCopySystemTest` scenarios |
| `market.rfq.enabled` unset in topology A; entire `RfqConfiguration` and `rfqTransport` subsystem conditional and absent | **DEAD** | Phase 9 progress entry | All `RfqSystemTest` scenarios |
| `market-session` has no FIX→`RfqCommand` translator; QuoteRequest (35=R), Quote (35=S), QuoteCancel (35=Z), QuoteResponse (35=AJ) all unhandled | **MISSING** | Phase 9 progress entry | All `RfqSystemTest` scenarios |
| `RfqEventPublisher.publish` writes `transport.send(null)` and never serializes a real `RfqEvent`; inline comment admits the wiring is incomplete | **REG**-adjacent | Phase 9 progress entry | All `RfqSystemTest` scenarios |
| `DealerRouter` bean in topology A built with `Collections.emptyMap()` and `int[0]`; QuoteRequest broadcast reaches zero dealers | **DEAD** | Phase 9 progress entry | All `RfqSystemTest` scenarios |
| `RfqEngine.run()` is never started by any production code; the bean is functionally dead | **DEAD** | Phase 9 progress entry | All `RfqSystemTest` scenarios |
| `SequencerLogReplayer`, `SnapshotWriter`, `SnapshotLoader`, `WatermarkStore`, `EventLogWriter`, `BookChangedLogWriter`, `SequenceNumberStore` — none exist; `PersistenceConfiguration` is a stub | **MISSING** | Phase 10 progress entry | `PersistenceRecoverySystemTest`, `SessionHaFailoverSystemTest` |
| `TopologyBSystemTest` is a 38-line stub; no `application-topology-b.yml`; no Spring profile, no socket bridge, no concrete subclasses | **STUB** | Phase 10 progress entry | All four Topology B `*HaFailoverSystemTest` classes |

The two **REG** entries are the highest priority because they describe
production behavior that compiles, passes its unit tests, and is wrong.
Everything else is dead code or stubs whose absence is detectable from
configuration but does not violate documented invariants.

---

## Ordering principles (this plan)

1. **Regulatory bugs in shipped code first.** Production behavior that
   silently violates documented invariants is more damaging than a
   missing feature.
2. **Small focused fixes before large feature builds.** Phase A is two
   bug fixes; Phase G is a complete persistence subsystem. Land Phase A
   first regardless of what else is on the roadmap.
3. **Wiring before features.** A feature that compiles but is never
   reached at runtime (rate limiting, risk limits) costs less to fix
   than a feature that is structurally absent (RFQ FIX translator, HA
   replayer). Do the wiring fixes first.
4. **Group by component owner.** Phases are sized so that each phase
   touches at most three modules and re-uses one Spring context family
   for system tests.
5. **Defer HA until HA is on the roadmap.** Phase G is the largest
   single phase here and the only one that needs net-new modules. Skip
   it unless someone is actively building HA features.

---

## Phase A — Critical production bug fixes ✅ **COMPLETE (2026-04-09)**

Goal: stop the bleeding. Both items are isolated bugs in shipped code
whose unit tests pass but whose end-to-end behavior is wrong.

**Status.** Both A.1 and A.2 are landed. `mvn test -Dskip.system.tests=false`
green (118 system tests + all unit tests). See the
"Implementation Gap Plan — Phase A Complete" entry in
[`docs/progress.md`](progress.md) for the full change list.

### A.1 — `senderCompId` propagation in `MarketAcceptor.fromApp` ✅

**Bug.** [`MarketAcceptor.fromApp`](../market-session/src/main/java/com/soliscode/market/session/MarketAcceptor.java)
calls `sessionId.getSenderCompID()` and passes the result down through
`SessionHandler.onMessage(..., senderCompId)` →
`PreTradeValidator.validate` step A-1
(`participantSuspensionRegistry.isSuspended(senderCompId)`). On the
acceptor side of a QFJ session, `sessionId.getSenderCompID()` returns
the **server's own CompID** (`MARKET`), not the connecting client's
CompID. Operator running `SUSPEND_PARTICIPANT(sessionId=N)` ends up
adding the literal string `"MARKET"` to the suspension registry,
which then matches every inbound order from every client and
suspends the entire market in one shot.

**Fix.** Thread the *target* CompID through to the validator, or
derive `senderCompId` from the `ParticipantInfo` that
`MarketAcceptor.fromApp` already looks up at the participant-registry
call site. The change touches every existing `PreTradeValidator`
participant code path; do it once with all the per-step tests
re-asserted.

**Unblocks.** `AdminApiSystemTest.admin_suspendParticipant_blocksFurtherOrders`
(currently uses `"MARKET"` as a workaround in the existing test class
header, with an inline `@implNote` documenting the bug).

**Doc updates.** Remove the "Phase 7.1 production-bug note" footnote
from `docs/system-design/features/021-operator-admin-api/requirements.md`.
Update the existing `AdminApiSystemTest` workaround to use the real
client CompID and remove the inline comment.

### A.2 — Cross-session drop-copy pairing ✅

**Bug.** [`SessionHandler.processExecReport`](../market-session/src/main/java/com/soliscode/market/session/SessionHandler.java)
performs aggressor/passive pairing for drop copy using two
**per-session instance fields** (`pendingAggressorEvent`,
`pendingAggressorCtx`). Each `SessionHandler` runs per FIX session and
only sees its own outbound events, so a typical cross-session fill
(CLIENT1 buys, CLIENT2 sells) strands the first event indefinitely
in CLIENT1's handler while CLIENT2's handler does the same. **Neither
side ever produces a TCR.** Drop copy is silently dead in production
for cross-session trades.

**Fix.** Lift pairing out of `SessionHandler` and onto a single
matching-shard-scoped component that sees both sides of each fill.
The natural place is the matching layer itself, which already emits
both events into the outbound stream and could attach a `tradeId` /
sequence-pair tag the session layer can use to join. Two designs to
weigh:

1. **Build TCRs in the matching layer.** Add a `tradeBuilder` hook
   to `ClobMatchingEngine` that, on a paired emission, calls
   `TradeCaptureReportBuilder.build(...)` and pushes the resulting
   `quickfix.Message` onto the drop-copy dispatcher directly. Pro:
   smallest blast radius. Con: introduces a `quickfix.Message`
   dependency in `market-matching` (currently it has no FIX deps).

2. **Emit a paired-fill envelope.** Add a `MatchingEvent` subtype or
   header field that carries both order IDs and lets the session
   layer join them after the fact. Both `SessionHandler`s see the
   pair tag, route the event to a shared `TradePairingService` keyed
   on the pair tag, and the `TradeCaptureReportBuilder` runs in
   whichever thread completes the pair. Pro: keeps `market-matching`
   FIX-agnostic. Con: more moving parts.

Pick option 2 to preserve the layer isolation laws in
`docs/system-design/system/constitution.md`.

**Unblocks.** All four `DropCopySystemTest` scenarios from Phase 8.1,
plus drop copy in real production deployments.

**Doc updates.** Remove the "Phase 8.1 production-bug note" from
`docs/system-design/features/017-drop-copy/requirements.md`. Update
the AC mapping in `017-drop-copy.md` to point at the new pairing
service.

---

## Phase B — Activate dead validators (Features 018, 027) ✅ **COMPLETE (2026-04-10)**

Goal: turn dead validator paths into live ones. Both features have
full validator implementations and full unit test coverage but zero
runtime effect because their context objects are never constructed
for any session.

### B.1 — Wire pre-trade risk-limit beans

**Gap.** `PreTradeConfiguration.preTradeValidator` calls the
no-tracker constructor (positions/exposure/limit-resolver are all
`null`); `market-app` has no `PositionStore` /
`OpenOrderTracker` / `FirmOpenOrderTracker` / `LimitResolver` `@Bean`s.
Setting `market.risk.max-*` in YAML has no runtime effect.

**Implementation.**
1. Add a `RiskBeansConfiguration` to `market-app` constructing the
   four beans from `MarketProperties.Risk`. Lifecycle is per-shard
   for the trackers (one instance per `InstrumentProcessor`).
2. Inject the four beans into `PreTradeConfiguration.preTradeValidator`
   via the full constructor. Remove the no-tracker overload (or
   leave it for unit-test scaffolding only and mark `@VisibleForTesting`).
3. Plumb the lifecycle hooks: `OpenOrderTracker.add` on order
   entry, `release` on terminal events. The tracker classes already
   expose these methods; only the call sites in
   `PreTradeValidator.validate` and the matching-layer terminal
   event handler need hookups.

**Unblocks.** `PreTradeRiskLimitSystemTest` (5 scenarios from Phase 5.1).

**Doc updates.** Remove the Phase 5.1 deferral note from
`docs/system-design/features/018-pre-trade-risk-limits/requirements.md`.
Promote the existing `AC-018-12/13/14/15` rows from `Unit` to
`Unit + System` once the system tests land.

### B.2 — Wire per-session rate-limit context

**Gap.** [`MarketAcceptor.onLogon`](../market-session/src/main/java/com/soliscode/market/session/MarketAcceptor.java)
hard-codes `SessionRateLimitContext rateLimitCtx = null`. No production
code in `market-app` constructs a per-session
`WeightedTokenBucket` / `OrderToTradeMonitor` from
`MarketProperties.RateLimit`.

**Implementation.**
1. Add a `SessionRateLimitContextFactory` bean to `market-app`. The
   factory holds a reference to `MarketProperties.RateLimit` and
   exposes `create(int sessionId, int firmId)` returning a fresh
   `SessionRateLimitContext` with a configured `WeightedTokenBucket`
   and an `OrderToTradeMonitor`. Firms share an `FirmTokenBucket`
   keyed on firm id (so the firm-level rate limit is global across
   all sessions of that firm — already validated by the existing
   `FirmTokenBucketTest`). (Retired by T-0375: the firm bucket and
   its test are removed; the FIX session is the only throttle key.)
2. Inject the factory into `MarketAcceptor` via constructor. Replace
   `SessionRateLimitContext rateLimitCtx = null` with
   `factory.create(intSessionId, info.firmId())`.
3. Confirm `RateLimitChecker.check()` is called from
   `PreTradeValidator` step 0 (rate-limit gate) — it already is, so
   wiring the context is the only change.

**Unblocks.** `RateLimitSystemTest` (4 scenarios from Phase 5.3).

**Doc updates.** Remove the Phase 5.3 deferral header from
`docs/system-design/features/027-rate-limiting/requirements.md`. Promote
the existing message-rate, order-to-trade, and window-roll ACs to
`Unit + System` once the system tests land.

---

## Phase C — Operator admin path (Feature 021) ✅ **COMPLETE (2026-04-10)**

Goal: make the documented admin command set actually drive
matching-layer state. Today the admin transport is two no-op stubs
and the Spring Security path is absent.

### C.1 — Implement admin transport bridges

**Gap.** [`AdminConfiguration.sequencerAdminTransport`](../market-app/src/main/java/com/soliscode/market/app/config/AdminConfiguration.java)
and `matchingAdminTransport` always return `STATUS_OK` with
`sequenceNumber=0` and discard every command. Read-only queries
return empty `STATUS_OK` payloads. None of the six instrument
state-mutating admin command types ever reach
`AdminCommandProcessor.onCommand`.

**Implementation.** For topology A: replace each stub with an
in-process bridge that calls
`AdminCommandRouter.route(...)` directly on the calling thread
(blocking call, low expected throughput). For topology B/C the same
bridge writes to the sequencer admin queue. Each stub's class-level
javadoc notes the call sites that consume its return value — both
already handle real status payloads.

### C.2 — Wire `AdminFIXAcceptor` into `MarketApplication`

**Gap.** `AdminFIXAcceptor` is wired only by the standalone
[`AdminApplication`](../market-admin/src/main/java/com/soliscode/market/admin/AdminApplication.java)
Spring Boot main class in `market-admin`, not by `MarketApplication`.
There is no admin FIX port exposed by the in-process trading
application.

**Implementation.** Hoist the `AdminFIXAcceptor` `@Bean` definition
into `AdminConfiguration` (gated on `market.admin.enabled=true`) so
both `MarketApplication` and the standalone `AdminApplication`
construct it. Bind the FIX port to a YAML key
(`market.admin.fix.port`).

### C.3 — Optional: enable admin REST in test profile

**Gap.** `TopologyASystemTest` starts Spring with
`webEnvironment=NONE` so `AdminRestController` endpoints are not
reachable over HTTP. There is also no auth filter today.

**Implementation.** A new `application-topology-a-admin.yml` profile
that sets `webEnvironment=DEFINED_PORT`, plus a minimal Spring
Security configuration that gates `/admin/**` on a header
(`X-Admin-Key`) loaded from `market.admin.api-key`. This is enough
to exercise the unauthorized-caller AC without committing to a real
identity provider for v1.

### C.4 — Land the deferred system tests

After C.1–C.3:

- `adminHaltInstrumentBlocksFurtherOrders`
- `adminResumeInstrumentRestoresOrderEntry`
- `adminUnauthorizedCallerRejected` (depends on C.3)
- `adminRuntimeConfigReloadAppliesNewLimits` (depends on a
  separate runtime-reload mechanism — see runtime config note below)

**Doc updates.** Remove the Phase 7.1 wiring-gaps section from
`docs/system-design/features/021-operator-admin-api/requirements.md`.
Promote the four admin-command ACs to `Integration + System`.

**Runtime config reload.** `MarketProperties` is bound once at
startup; there is no `@RefreshScope` or admin-triggered reload entry
point in `market-app`. Implementing reload is a separate
deliverable; recommend a single
`AdminCommandProcessor.onCommand(RELOAD_CONFIG)` that re-reads YAML
and republishes the affected `MarketProperties.*` records via an
`@EventListener`-driven reload pattern. Schedule alongside C.4 if
the runtime-reload AC is in scope; otherwise leave the AC deferred
and document the gap.

---

## Phase D — Auctions and EOD wiring (Features 016, 029) ✅ **COMPLETE (2026-04-10)** (scoped down)

Goal: make admin-driven auctions and the end-of-day cut actually
fire. Builds on C.1 (admin transport must reach the matching layer
before any of this works).

### D.1 — Auction admin path

**Gap.** [`AdminCommandProcessor.resolveTargetState`](../market-matching/src/main/java/com/soliscode/market/matching/AdminCommandProcessor.java)
accepts `RESUME_INSTRUMENT_AUCTION` and `TRIGGER_INTRADAY_AUCTION`
and resolves them to `OPENING_AUCTION` / `INTRADAY_AUCTION`, but it
then calls `stateStores[instrumentId].transition(...)` directly,
bypassing `InstrumentProcessor.handleStateTransition` entirely. The
`AuctionManager` is therefore never invoked through the admin path.
The `STATE_TRANSITION` matching command's wire frame has no slot for
`AuctionSubPhase`.

**Implementation.**
1. Add a `subPhase` byte to the `STATE_TRANSITION` SBE message
   (currently the `quantity` field carries the `TradingState` ordinal).
2. Teach `AdminCommandProcessor` to emit a
   `MatchingCommand(STATE_TRANSITION, subPhase=UNCROSSING)` via the
   admin transport from C.1 instead of touching the state store
   directly.
3. Teach `InstrumentProcessor.processCommand` to read the sub-phase
   and call `handleStateTransition(target, subPhase)`. The existing
   handler already accepts the sub-phase parameter (`AuctionSubPhase`).
4. Confirm `AuctionManager.runAuction` is invoked end-to-end on the
   matching thread by adding a unit test
   (`InstrumentProcessorAuctionAdminPathTest`) before the system
   tests land.

### D.2 — EOD event source and reset scheduler

**Gap.**
- `EodConfiguration.eodEventSource()` returns a no-op stub:
  `hasNext` always returns false, `next` always returns null.
- `EodController.runNextDayInit` body is a comment that says
  "performed by market-app's `EodResetScheduler`" — and **no
  `EodResetScheduler` exists** in `market-app`.
- No production code calls `CancelAll(Day)` at the EOD cut.
- `DailyVolumeStore` lives in `market-session` and is reset only via
  Feature 018's market-open path.
- `ClosingPriceStore` updates are not driven by EOD (only by the
  auction path, which is itself blocked by D.1).

**Implementation.**
1. Replace `eodEventSource` with an implementation backed by the
   matching-layer event log (in topology B/C) or by a small in-memory
   shadow accumulator (in topology A). The accumulator records
   per-instrument cumulative volume and closing price as fills land,
   so that `EodProcessor` has real data to write into the settlement
   file.
2. Implement `EodResetScheduler` as a `market-app` `@Bean` that
   schedules `EodController.runAdminCut` at the configured cut time.
   On execution it: (a) fans `CancelAll(Day)` to every
   `InstrumentProcessor`; (b) calls `DailyVolumeStore.reset()`;
   (c) writes `ClosingPriceStore` from the auction result if a
   closing auction ran; (d) calls `runAdminCut` to write the
   settlement file.
3. Confirm settlement file lifecycle (`.tmp` → atomic rename) is
   exercised end-to-end with real data — the existing Phase 6.2
   system test exercises it with an empty file.

### D.3 — Land the deferred system tests

After D.1–D.2:

- `AuctionSystemTest`: `openingAuctionCollectsOrdersUncrossesAtOpeningPrice`,
  `openingAuction_rejectsAggressiveOrdersDuringUncrossing`,
  `closingAuction_withImbalance_publishesIndicator`,
  `postCloseWindDown_cancelsAllRestingOrders`,
  `auctionOnlyOrderTypes_acceptedDuringPreAuction`.
- `EndOfDaySystemTest` (Phase 6.2 deferred):
  `eodCutDayOrdersCancelledGtcSurvive`, `closingPriceStoreUpdated`,
  `dailyVolumeStoreResetAtResetTime`. The
  `correctionRecordPostSnapshotBust` scenario remains gated on
  trade bust/correction wiring (Phase 7.2 in the original plan).

**Doc updates.** Remove the Phase 6.1 deferral note from
`docs/system-design/features/016-market-phases-auctions/requirements.md`
and the Phase 6.2 deferral note from `029-end-of-day-processing/requirements.md`.

---

## Phase E — Drop copy (Feature 017) ✅ **COMPLETE (2026-04-10)**

Goal: turn drop copy from "dead in production" into a working
subsystem. Builds on A.2 (cross-session pairing fix) — without that
the dispatcher is unreachable and any system test would still pass
trivially because no fan-out ever happens.

### E.1 — YAML support for `SessionType.DROP_COPY`

**Gap.** [`SessionRegistryConfiguration.firmConfigLoader`](../market-app/src/main/java/com/soliscode/market/app/config/SessionRegistryConfiguration.java)
maps every YAML session to `MARKET_DATA` (when `targetCompId`
starts with `MD`) or `ORDER_ENTRY` otherwise. The YAML schema has
**no `session-type` field at all**, so `CODCLIENT*` sessions in
`application-topology-a.yml` are registered as plain `ORDER_ENTRY`.

**Implementation.** Add a `session-type` field to the
`MarketProperties.SessionConfig` record (`ORDER_ENTRY` /
`MARKET_DATA` / `DROP_COPY`, default `ORDER_ENTRY`). Update the
loader to honor it when present and fall back to the
prefix-based heuristic otherwise (preserving backwards
compatibility with topology-a.yml until every session entry has
been migrated).

### E.2 — Enable drop copy in topology A and start the consumer thread

**Gap.** `market.drop-copy.enabled=false` in
`application-topology-a.yml`; `DropCopyConfiguration` is gated by
`@ConditionalOnProperty(...,"true")`, so neither `DropCopyDispatcher`
nor `TradeCaptureReportBuilder` beans are created. Independently,
`DropCopyConsumerThread` is **never instantiated** anywhere in
production wiring — the class exists, no daemon thread runs it.

**Implementation.**
1. Set `market.drop-copy.enabled: true` in
   `application-topology-a.yml`. Mark the three CODCLIENT sessions
   as `session-type: DROP_COPY`.
2. Add a `dropCopyConsumerThread` `@Bean` to `DropCopyConfiguration`
   with `initMethod="start"` and `destroyMethod="stop"`. Have
   `MarketAcceptor` reference it via constructor (so Spring lifecycle
   guarantees the thread exists before the FIX acceptor opens its
   port).
3. Confirm the queue capacity binds to
   `MarketProperties.DropCopy.queueSize` (currently
   `DropCopyConfiguration` hard-codes 4096).

### E.3 — Open admin DC port

**Gap.** No `DropCopyFIXAcceptor` bean; admin DC port C never
opened. The drop-copy session entries in topology-a.yml today land
on the regular order-entry FIX port.

**Implementation.** Add a `DropCopyFIXAcceptor` (mirror of
`OrderEntryFIXAcceptor` and `MarketDataFIXAcceptor`) wired into
`SessionConfiguration` and started by `MarketApplication`. Bind the
port to `market.drop-copy.port`.

### E.4 — Land the deferred system tests

After A.2 + E.1–E.3:

- `dropCopy_receivesMirrorOfExecutionReports`
- `dropCopyPairedTcrForAggressorAndPassive`
- `dropCopyReconnectResendsRecentReports`
- `dropCopyIsolationNeverReceivesUnrelatedFirms`

**Doc updates.** Remove the Phase 8.1 wiring-gaps and production-bug
sections from `docs/system-design/features/017-drop-copy/requirements.md`.
Promote AC-DC-01, AC-DC-02, AC-DC-08, AC-DC-14, AC-DC-22 from
`Unit + System [^p81-deferred]` to `Unit + System` and remove the
footnote.

---

## Phase F — RFQ end-to-end wiring (Feature 011) ✅ **COMPLETE (2026-04-11)**

Goal: turn the RFQ engine from a dead bean into a real subsystem.
Largest scope of any single feature in this plan because five
distinct gaps must close at once before any system test can land.

### F.1 — Enable RFQ in topology A

**Gap.** `market.rfq.enabled` is unset in `application-topology-a.yml`.
Both [`RfqConfiguration`](../market-app/src/main/java/com/soliscode/market/app/config/RfqConfiguration.java)
and the `rfqTransport` / `rfqLeaseManager` beans are gated by
`@ConditionalOnProperty(...,"true")`, so the entire RFQ subsystem is
absent from the system-test Spring context.

**Implementation.** Add `market.rfq.enabled: true` and a minimal RFQ
config block to `application-topology-a.yml`. Add at least one
RFQ-mode instrument with a per-instrument dealer allowlist.

### F.2 — FIX→`RfqCommand` translator

**Gap.** `market-session` has no FIX QuoteRequest translator.
`SessionHandler` and `FIXTranslator` do not parse `QuoteRequest`
(35=R), `Quote` (35=S), `QuoteCancel` (35=Z), or `QuoteResponse`
(35=AJ). Nothing in `MarketAcceptor.fromApp` routes RFQ messages to
the `rfqTransport` queue.

**Implementation.**
1. Add `FIXTranslator.toRfqCommand(...)` overloads for each of the
   four MsgTypes. Return a populated `RfqCommand` with the correct
   `commandType` (1=QuoteRequest, 2=Quote, 3=QuoteCancel,
   4=QuoteResponse), `sessionId`, `rfqId`, `quoteId`, side,
   instrument, prices, and quantities.
2. Add the four MsgType branches to `MarketAcceptor.fromApp`. Look
   up the per-session `Transport<RfqCommand,RfqEvent>` from the
   transport map and call `transport.send(...)`.
3. Reject RFQ messages on order-entry sessions where the
   participant role does not include `REQUESTER` or `DEALER` (the
   `ParticipantRegistry` already exposes the role).
4. Add a `FIXTranslatorRfqTest` unit class for each of the four
   MsgType→command translations.

### F.3 — Fix `RfqEventPublisher.publish`

**Gap.** [`RfqEventPublisher.publish`](../market-rfq/src/main/java/com/soliscode/market/rfq/RfqEventPublisher.java)
calls `transport.send(null)` for every event. The inline comment
admits the wiring is incomplete: *"the actual direction semantics
are enforced by market-app wiring."* No `RfqEvent` is ever
serialized.

**Implementation.** Replace the lookup signature: instead of
`IntFunction<Transport<RfqCommand, RfqEvent>>`, the publisher should
hold an `IntFunction<MessagePassingQueue<RfqEvent>>` (or equivalent)
that resolves the per-session **outbound** event queue, and the
private `publish` method should `offer` the actual `SimpleRfqEvent`
record into that queue. The session-side translator that converts
`RfqEvent` → FIX message lives in `market-session` and is wired by
`market-app`.

### F.4 — Build a real `DealerRouter`

**Gap.** [`RfqConfiguration.dealerRouter`](../market-app/src/main/java/com/soliscode/market/app/config/RfqConfiguration.java)
constructs a `DealerRouter` with `Collections.emptyMap()` and
`int[0]`. A QuoteRequest broadcast resolves zero eligible dealers.

**Implementation.** Read `market.instruments[].rfq.dealers` (already
in the YAML schema per Feature 011 §17) and bind it to a
`Map<Integer, int[]>` keyed by `instrumentId`, with values resolved
through `ParticipantRegistry` to integer session ids of dealers
currently logged on. Refresh the map on every dealer logon/logout
(this is an `EventListener` on `MarketAcceptor.onLogon`/`onLogout`,
not a hot-path lookup).

### F.5 — Start `RfqEngine.run()`

**Gap.** The `rfqEngine` bean is created in `RfqConfiguration` but
no production code calls `rfqEngine.run()` or starts a daemon thread.
The bean is functionally dead.

**Implementation.** Add an `RfqEngineRunner` bean (mirror of
`OrderEntryFIXAcceptor`'s lifecycle pattern) with `initMethod="start"`
and `destroyMethod="stop"`. The `start()` method launches a single
daemon `Thread` that calls `rfqEngine.run()`; `stop()` interrupts it.

### F.6 — Land the deferred system tests

After F.1–F.5:

- `rfqCreateRespondSelectExecuteHappyPath`
- `rfqQuoteAnonymization`
- `rfqTimeoutWithNoResponsesExpired`
- `rfqCancellationByInitiator`
- `rfqMinDealerWindowStrategyPicksBestSubset`
- `rfqDoneAwayResponseHandled`

**Doc updates.** Remove the Phase 9 wiring-gaps section from
`docs/system-design/features/011-rfq-engine/requirements.md` and the
Phase 9 footnote on AC-RFQ-31..33, 39, 40, 87. Promote each to
`Unit + Integration + System`.

---

## ~~Phase G — Persistence and HA (Features 009, 012, 013, 014)~~ ✅ COMPLETE (2026-04-28)

All G.1 production classes implemented (`SequencerLogReplayer`, `EventLogWriter`,
`SnapshotWriter`, `SnapshotLoader`, `WatermarkStore`, `BookChangedLogWriter`,
`SequenceNumberStore`). G.2 Topology B harness fully wired
([`TopologyBSystemTest`](../market-test-support/src/main/java/com/soliscode/market/test/TopologyBSystemTest.java)
— 291 lines, single-context with persistence enabled). G.3 system tests landed:
`PersistenceRecoverySystemTest` (2 scenarios), `MatchingHaFailoverSystemTest` (4
scenarios including `standbyLagAlertEmittedAboveThreshold`),
`MarketDataHaFailoverSystemTest.marketDataPrimaryFailover_continuesSnapshotStream`,
`SessionHaFailoverSystemTest.inFlightOrderSurvivesSessionFailover`. Phase 10
deferral notes removed from all four feature requirements docs and test inventories.

**Remaining deferrals (tracked, not part of this plan):** `SequencerLogWriterReplayTest`
unit test (unblocked, not yet written); full context-restart recovery in
`PersistenceRecoverySystemTest`; true dual-process failover in HA system tests.

### ~~G.1 — Persistence production classes~~ ✅

### ~~G.2 — Topology B harness~~ ✅

### ~~G.3 — Land the deferred system tests~~ ✅

---

## Phase H — Out of scope for this plan

The following items remain deferred and are **not scheduled** by
this plan. Each is tracked here so future readers know they were
considered.

- **Feature 026 — Incremental market data.** Feature design exists,
  no production code. Original test plan §4.2 marks it as deferred
  pending implementation. Track separately.
- **Feature 025 — Peg orders.** `PegType` enum and `DormantPegList`
  exist; full peg-order processor not visible in code. Original
  test plan §11.1 marks it as deferred pending implementation
  audit. Re-verify implementation status before scheduling.
- **Backpressure / load testing.** Original test plan §11.2 belongs
  in a separate harness. Out of scope for the core suite.
- **Latency / throughput benchmarks.** Out of scope per the original
  plan's "Out of scope" section.
- **Property-based / fuzz tests.** Existing `CrossedBookFuzzTest`
  covers the highest-risk surface. Expand only on demand.

---

## How to use this plan

1. Pick a phase. Start with **Phase A** unless the team explicitly
   decides one of the regulatory bugs is acceptable to leave open
   (and document that decision in `progress.md`).
2. For the chosen phase, complete the work in this order:
   a. **Production code first.** No tests are landable until the
      gap is closed.
   b. **Unit tests for any new classes** added by step (a).
   c. **System tests** that were previously deferred and are now
      writable. The original test scenarios from
      `test-coverage-plan.md` are still valid; reuse them.
   d. **Design doc updates.** Remove the deferral note from the
      feature's `requirements.md`. Promote the AC rows to include
      `System` in the `Test Type` column. Update the `*-tests.md`
      inventory to flip the deferred row(s) to a real test class.
3. Append a one-line entry to `docs/progress.md` under a new heading
   `## Implementation Gap Plan — Phase X Complete`. Name the
   features whose AC tables and wiring were touched, and link back
   to the corresponding deferral entry that this phase closes.
4. Update **this** document by striking through the completed
   phases rather than deleting them, so future readers can see what
   was done and when.

When all phases A–F are done, drop copy, RFQ, admin, auctions, EOD,
risk, and rate limiting are all live in topology A; the system test
count should grow by roughly 25–30 tests (the deferred scenarios
across phases 5.1, 5.3, 6.1, 6.2, 7.1, 8.1, 9). At that point, the
only remaining test plan deferrals are HA-related (Phase G) and
out-of-scope items (Phase H).

## Cross-references

- [`docs/test-coverage-plan.md`](test-coverage-plan.md) — original
  test-first plan, phases 1–10.
- [`docs/progress.md`](progress.md) — historical record of what was
  done in each phase, including the deferral notes that this plan
  closes.
- Each Feature requirements doc under
  [`docs/system-design/features/`](system-design/features/) carries a
  Phase-N deferral note that names the gap; this plan's phases are
  the closure of each note.
