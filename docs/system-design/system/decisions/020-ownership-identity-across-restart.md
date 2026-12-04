# Decision 020 — Ownership Identity Across Restart

> **Changed on a matching cluster by [ADR 056](056-gateways-read-state-back.md) (ADR 054 step 3; built in T-0513, 2026-12-03).** On a matching cluster a session process (a gateway) does not replay an order-context log and does not catch up from an event log: at every start, and at a takeover, it reads its open orders, their `ClOrdID`s and each session's exposure back from an aggregation replica, which made them from the shards' logs. The order-context log, its replay and the catch-up described here hold for **Topologies B and C**, unchanged, until ADR 054's step 9 (T-0526). The second face (a report is routed to the participant's live session by `senderCompID`) holds everywhere.

## Decision

Two related production gaps surfaced during T-0025 system testing — both flow from the same root: **participant identity is `senderCompID` (stable, FIX-spec), not `sessionId` (ephemeral, server-assigned at logon)**. Chunk 3 of T-0025 / [Feature 035](../../features/035-auction-tifs-and-order-types/_index.md) re-keyed `OrderContextStore` ownership lookups by `senderCompID`, but two downstream paths were left incomplete: the durable replay of `OrderContextStore` across a process restart, and the routing of outbound `ExecutionReport`s to participants who reconnect on a fresh `sessionId`.

This ADR resolves both as one decision with two faces:

1. **Durable session-context replay**. `OrderContextLogWriter` is wired as a Spring bean under `@ConditionalOnProperty(market.persistence.enabled=true)` and attached to `OrderContextStore` via `setLogWriter(...)` before any FIX session can accept logon. The writer's PUT records (which already carry `senderCompID`) are durable across restart; `OrderContextStore.replay()` rebuilds in-memory state on startup; `EventLogCatchUpReader.catchUp()` then runs over the matching event log to bring fill state forward to the current event-log tail. No new replay machinery is introduced.

2. **Live-sessionId routing for restart-survivor orders**. `SessionResponsePoller.routeToSession(...)` is extended with a single fallback step: when the orderId-encoded `sessionId` is no longer present in `activeSessions`, look up the participant's stable identity via `OrderContextStore.findByOrderId(orderId).senderCompID()`, resolve the live `sessionId` via `SessionRegistry.sessionIdForCompId(senderCompID)`, and dispatch to that handler. The encoded `sessionId` remains the fast path for in-process orders; only restart-survivors pay the indirection.

## Consequences

### For participants

- A participant who submits an order, observes a venue restart, and logs back in on a fresh `sessionId` resumes ownership of their orders and receives the corresponding fill `ExecutionReport`s without participant-visible behaviour change.
- Cancel-by-`ClOrdID` for a pre-restart order succeeds end-to-end (`ExecType=Canceled`) instead of returning `OrderCancelReject Text="Unknown OrigClOrdID"`.
- The wire format and FIX message semantics are unchanged. The fix is purely in the venue's recovery and routing internals.

### For venue operators

- Persistence is now end-to-end for the session layer (matching had it via `MatchingRecoveryCoordinator`; session has it via `OrderContextLogWriter`). Operators can rely on cross-process recovery without a separate "wait for participant reconnect, then they'll figure it out" caveat.
- The Chronicle-Queue context log lives at `${market.persistence.event-log-path}-context` (parallel to the matching command log and the session event-log watermark). Disk usage is bounded by the daily roll cycle inherited from the existing `LegacyRollCycles.DAILY` configuration.
- A startup INFO log records the count of contexts replayed; an absent or empty context log is a normal first-boot condition (no warn).

### For the matching layer

- **No change.** This decision deliberately keeps the fix on the session side. The matching layer's outbound event shape is unchanged; the matching thread does not read `OrderContextStore`. Layer isolation (`market-matching` depends only on `market-api`) is preserved.

### For the session layer

- `SessionConfiguration` gains an `OrderContextLogWriter` bean and an init step that calls `OrderContextStore.setLogWriter(writer)` then `OrderContextStore.replay()` before `EventLogCatchUpReader.catchUp()`.
- `SessionResponsePoller.routeToSession(...)` adds a fallback branch: if `activeSessions.get(sessionId) == null` and the event is not a CancelAll terminal, attempt the senderCompID-keyed re-resolution before falling through to the existing handler-not-found path.

### For tests

- `TopologyCGtcPersistenceSystemTest.shouldPreserveGtcOwnershipAcrossProcessRestartByOriginalCompId` flips assertion from `OrderCancelReject Text="Unknown OrigClOrdID"` to `ExecType=Canceled`.
- `TopologyCStagedAuctionRecoverySystemTest.shouldRecoverStagedMocInAuctionPendingQueueAcrossProcessRestart` flips the same way.
- `TopologyCStagedAuctionRecoverySystemTest.shouldDrainStagedMocAtPreCloseTransitionAfterRecovery` is strengthened to require the MOC owner's own fill ER reaches the reconnected client (currently only the contra-side print is asserted).
- New edge-case system tests cover (a) submit-restart-no-reconnect (replay is harmless and idempotent); (b) two `senderCompID`s with overlapping `clOrdID` values (disambiguated by the senderCompID-keyed lookup); (c) restart with both `AuctionPendingQueue` and `OrderBook` orders.
- The corresponding scenarios are also exercised under Topology B (in-JVM restart-equivalent harness).

## Rationale

### Why one ADR for two gaps

Both gaps are consequences of the same architectural decision: that participant identity is `senderCompID`, not `sessionId`. T-0025 chunk 3 already adopted this for in-memory ownership lookups; this ADR carries the same decision through to the durable rail (PUT records key by `senderCompID`) and the outbound routing rail (fallback resolves to the live `sessionId` via `senderCompID`). Splitting into two ADRs would force redundant rationale for the same underlying decision.

### Gap 1 — wire up the existing rail rather than build a parallel one

The handoff that originated this work proposed extending `EventLogCatchUpReader.catchUp()` with a `NEW_ORDER` seeding path that would synthesise `MutableOrderContext` entries from the matching event log on replay. Reading the code revealed that this path is unnecessary: the durable rail (`OrderContextLogWriter`) is fully implemented, the on-disk PUT format already carries `senderCompID` (chunk 3, F-035 T1-5), `OrderContextStore.put()` already invokes `appendPut(...)` when a writer is attached, and `setLogWriter(...)` already triggers `replayInto(...)`. The only missing piece is Spring wiring: `SessionConfiguration` does not create the writer bean and does not call `setLogWriter(...)`.

Building a parallel event-log-driven seeding path would (i) duplicate machinery, (ii) require the seeding path to also reconstruct `UPDATE_CLORDID` and `REMOVE` semantics from event-log fills (which the event log doesn't model directly), and (iii) introduce a second source of truth for session-side state. Wiring the existing writer is strictly simpler and more correct.

The handoff's secondary concern — "the context-log writer hadn't flushed before the crash" — is addressed at the right layer: Chronicle Queue's daily roll cycle and per-record append semantics already guarantee per-record durability, and the existing `replayInto(...)` is robust to a half-written tail (the `DocumentContext` returns absent and the loop exits). No event-log fallback is needed.

### Gap 2 — consumer-side fallback, not producer-side

The handoff recommended producer-side resolution at emission time: the matching thread would read `OrderContextStore.findByOrderId(orderId).senderCompID()` and `SessionRegistry.sessionIdForCompId(...)` to encode the live `sessionId` into the orderId upper bits before publishing each `MatchingEvent`.

Reading the code surfaced a constitutional problem with that approach. `OrderContextStore` and `SessionRegistry` both live in `market-session`. The matching thread runs in `market-matching`, which by [the constitution's layer isolation rule](../../system/constitution.md) depends only on `market-api`. Producer-side resolution would require `market-matching` to depend on `market-session`, breaking layer isolation.

Consumer-side resolution in `SessionResponsePoller` is the only option that respects layer isolation:

- The poller already runs on a session thread (the same thread that mutates `OrderContextStore`), so reading the store does not introduce cross-thread visibility concerns.
- The fallback fires only when `activeSessions.get(encodedSessionId)` returns `null` — i.e. only for orders that survived a restart. In-process orders pay zero overhead.
- The redirect happens before fan-out to `tradePairingCoordinator`, `exposureReleaseHandler`, and `positionFillHandler`, so all downstream session-side handlers see the corrected dispatch consistently.
- The matching hot path is untouched; the producer-side approach would have added two `Long2ObjectHashMap.get(...)` calls per outbound event, which the constitution's allocation-free hot-path rule (N-03) tolerates but the consumer-side approach avoids entirely.

### Symmetric with the platform's other "preserve by default" defaults

The platform already preserves matching-side state across crash recovery via `MatchingRecoveryCoordinator` (default-on). [ADR 019](019-gtc-carry-over-default.md) extended this principle to GTC end-of-day preservation. This ADR completes the trio: session-side `OrderContext` is now durable and replays on every restart by default, so a participant who explicitly asked the venue to remember an order (any TIF, including GTC and STAGED auction orders) finds it remembered — across disconnect, across reconnect on a fresh `sessionId`, and across full process restart.

### Operationally low-risk

- Gap 1's fix is a small block of Spring configuration; the underlying writer is already covered by `OrderContextLogWriterTest` (5 unit tests).
- Gap 2's fix adds a single fallback branch in `SessionResponsePoller.routeToSession(...)`, gated on `handler == null`. The fast path is unchanged. The fallback is allocation-free (existing `Long2ObjectHashMap.get(...)` and existing `SessionRegistry.sessionIdForCompId(...)` are both `O(1)` and non-allocating).
- Both fixes are exercised by tests that already exist as pinning tests; flipping their assertions is the verification.

## Implementation

### Gap 1 — durable session-context replay

In `market-app/src/main/java/com/soliscode/market/app/config/SessionConfiguration.java`:

```java
@Bean(destroyMethod = "close")
@ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")
public OrderContextLogWriter orderContextLogWriter(MarketProperties props) {
    String path = props.persistence().eventLogPath() + "-context";
    return new OrderContextLogWriter(path);
}
```

Then attach the writer to the store and replay before the FIX acceptor starts. Two-step ordering:

1. Construct `OrderContextLogWriter`, call `OrderContextStore.setLogWriter(writer)`, then `OrderContextStore.replay()` — completes session-context state.
2. Call `EventLogCatchUpReader.catchUp()` — brings fill state forward over any events that landed in the matching event log after the last context-log write.

The wiring lives in a small `@Bean` that runs as an `ApplicationRunner` (or a `@PostConstruct` on a wiring-only bean) before the `@Bean(initMethod = "start")` for `OrderEntryFIXAcceptor`. Spring bean dependency ordering naturally enforces this — the FIX acceptor depends on `MarketAcceptor`, which is constructed independent of the recovery hook; the hook is wired with an explicit `@DependsOn("orderEntryFIXAcceptor")` reference inversion (the acceptor depends on the recovery completion, not the other way).

### Gap 2 — live-sessionId routing fallback

In `market-session/src/main/java/com/soliscode/market/session/SessionResponsePoller.java`:

```java
private void routeToSession(MatchingEvent event) {
    if (event.eventType() == EventType.PHASE_CHANGE.wireValue()) {
        handlePhaseChange(event);
        return;
    }
    int sessionId = (int) (event.orderId() >>> 48);
    SessionHandler handler = activeSessions.get(sessionId);
    if (handler == null) {
        // Restart-survivor path: the orderId-encoded sessionId is from
        // a previous process; resolve the participant's live sessionId
        // via senderCompID (Decision 020).
        handler = resolveLiveHandler(event.orderId());
    }
    if (handler != null) {
        handler.processExecReport(event);
    } else if (event.execType() == ExecType.CANCELLED.wireValue()) {
        pendingCancelAllRegistry.decrementBySessionId(sessionId);
    }
    // ... existing fan-out unchanged
}

private @Nullable SessionHandler resolveLiveHandler(long orderId) {
    MutableOrderContext ctx = orderContextStore.findByOrderId(orderId);
    if (ctx == null || ctx.senderCompID() == null) {
        return null;
    }
    int liveSessionId = sessionRegistry.sessionIdForCompId(ctx.senderCompID());
    if (liveSessionId < 0) {
        return null;  // participant has not yet reconnected; sentinel is -1
    }
    return activeSessions.get(liveSessionId);
}
```

`OrderContextStore` and `SessionRegistry` are added as constructor-injected dependencies to `SessionResponsePoller`; the poller already runs on a single session thread so no synchronisation is introduced.

### Recovery wiring ordering

The full session-side recovery sequence at startup:

1. `OrderContextLogWriter` constructed (Spring bean).
2. `OrderContextStore.setLogWriter(writer)` invoked (eager init in the wiring bean).
3. `OrderContextStore.replay()` invoked — rebuilds in-memory state from the durable context log.
4. `EventLogCatchUpReader.catchUp()` invoked — replays matching events from the watermark to the tail, updating fill tracking on the now-populated contexts; primes the duplicate-event filter; advances the watermark.
5. `OrderEntryFIXAcceptor.start()` runs — FIX listener begins accepting logons.

The wiring bean is `@DependsOn` referenced from `OrderEntryFIXAcceptor`'s factory method to enforce the order without coupling Spring lifecycle to it more invasively.

### Edge cases

- **First boot, no log present.** `OrderContextLogWriter`'s Chronicle Queue is created on first append; `replay()` returns 0 records; `catchUp()` returns empty. No-op.
- **Half-written context-log tail at crash.** Chronicle's `DocumentContext.isPresent()` returns `false` for partial writes; `replayInto(...)` exits the loop. State is recovered up to the last fully-written record.
- **Participant logged out at restart, reconnects later under same `senderCompID`.** Replay rebuilds their contexts; the live `sessionId` is unknown until they log on; outbound events for them queue under `pendingCancelAllRegistry` semantics or are dropped (existing behaviour for events to disconnected sessions). On logon, subsequent events resolve via the fallback.
- **Two participants with overlapping `clOrdID`.** Already disambiguated by the senderCompID-keyed lookup added in chunk 3; no change here.
- **STAGED MOC in `AuctionPendingQueue` at restart.** Matching layer's command-log replay restores the queue (existing F-014 / F-035 behaviour); session-side `OrderContextStore` replay restores the participant's ownership; the order is cancellable / drainable as if no restart had occurred.

## Deferred

- **Per-feature watermark optimisation.** The simple approach replays the entire context log on every startup. For very long-running venues with millions of accumulated PUT records, a watermark-gated replay would amortise startup time. Defer until benchmarks show the simple approach is operationally problematic.
- **Topology-A persistence.** Topology A (single-process, no transport) does not have a restart scenario in the operational model; persistence remains a Topology-B/C-only feature.
- **Multi-region / multi-machine HA.** This ADR fixes the single-machine restart case. Cross-machine recovery and quorum semantics are existing F-012 / F-014 territory.

## Implementation phasing

This ADR is delivered under [BOARD T-0056](https://gitlab.com/soliscode/soliscode-market/-/issues/56). The two gaps are tightly coupled at the system-test level: a successful cross-process cancel-by-ClOrdID requires Gap 1 (so the cancel command can be translated and dispatched) AND Gap 2 (so the matching layer's `ExecType=Canceled` reply reaches the reconnected client whose `sessionId` is fresh). Gap 1 alone would convert the pinning test failure mode from "OrderCancelReject Text=Unknown OrigClOrdID" to "timeout waiting for cancel ER" — strictly worse. Implementation therefore lands in three coherent chunks:

- **Chunk 1 — Gap 1 wiring.** `OrderContextLogWriter` Spring bean; `OrderContextStore.setLogWriter` + `replay()` invocation in a startup wiring bean ordered before `OrderEntryFIXAcceptor.start()`. Plus a wiring smoke test that asserts the writer is attached on context refresh under `market.persistence.enabled=true`. **Does not flip the Gap-1 pinning test assertion** (the test stays pinned at the existing failure mode until Gap 2 also lands; chunk 1 is verified by the smoke test).
- **Chunk 2 — Gap 2 fallback + assertion flips.** `SessionResponsePoller.resolveLiveHandler(...)` fallback. Constructor injection of `OrderContextStore` and `SessionRegistry`. Flip both pinning test assertions to `ExecType=Canceled` round-trip. Strengthen the staged-drain test to require the owner's fill ER reaches the reconnected client. (Both Gap-1 and Gap-2 fixes must be on main before either pinning test assertion flip can land green.)
- **Chunk 3 — edge-case + Topology-B coverage.** Three new system tests. Topology-B equivalents of the Topology-C tests. JMH/throughput verification of the consumer-side fallback (expected to be a no-op on the steady-state hot path, single hash lookup on restart-survivor events).

## As changed by T-0182 (2026-11-30)

The replay and the catch-up of §Gap 1 are now in `OrderContextRecovery`. It then checks for participants
with open orders who were moved to another FIX version (ADR 052). The order-entry and FIXP binds and
the outbound and RFQ pollers wait for it, so the order-entry port opens only after it.
`SessionContextRecoveryHook` no longer replays or catches up. It completes the catch-up once RFQ's
is done: it applies the last-trade updates the catch-up kept back, and lets the outbound poller read. Then
it recovers the good-till-date orders, seeds the order ids and opens the Logon gate, as before.

An order with its owner's CompID is now chosen by that alone, for `35=AF`, mass cancels and the count of
cancel-on-disconnect's gate. Before, the session number was enough. It can be another participant's after a
restart, so one participant's mass cancel could cancel another's orders. The number is used only for an
order saved with no CompID.

A cancel or replace also finds only its own participant's order, by the same rule, and another's is
answered as unknown. A cancel may not take the `ClOrdID` of another participant's order as its own. Before,
neither was checked. Once an order's context is released, its owner is not known. While a request is
pending, the `ClOrdID` its order had before it is reserved for its participant, live and after a restart,
since a refusal gives it back. (It was also reserved on a spare that followed its active, which T-0513
removed. A gateway that has read its state back on a matching cluster has no pending request: ADR 056,
section 4.)

## As changed by T-0513 (2026-12-03)

On a matching cluster, `OrderContextRecovery`'s replay and catch-up do not run. The gateway reads its
state back from an aggregation replica before either acceptor is bound (ADR 056, sections 4 and 5), at its
start and, for a cold spare, when the binding names its host. Its sessions start again at 1, and the
reports that a session may lack are sent again at its Logon. Topologies B and C recover as this ADR
describes.

## Cross-references

- [Feature 035 — Auction TIFs and Order Types](../../features/035-auction-tifs-and-order-types/_index.md) — owns the senderCompID-keyed `OrderContextStore` and the F-035 chunk 3 wiring this ADR completes.
- [Feature 014 — Session HA](../../features/014-session-ha/_index.md) — the session-layer recovery rails this ADR finishes wiring end-to-end.
- [Feature 009 — Persistence](../../features/009-persistence/_index.md) — owns `market.persistence.enabled` and the event-log-path config knob that this ADR's context-log path derives from.
- [ADR 010 — Sequencer](010-sequencer.md) — establishes the layer-isolation exception for direct Chronicle Queue use; this ADR consumes that exception (the context log is a Chronicle Queue) without extending it.
- [ADR 018 — Auction Pending Queue and Entry Policy](018-auction-pending-queue-and-entry-policy.md) — the paired ADR for F-035; this ADR finishes the F-035 cross-process recovery story for STAGED auction orders.
- [ADR 019 — GTC Carry-Over Default](019-gtc-carry-over-default.md) — the paired ADR establishing "preserve by default" for GTC; this ADR extends the same principle to the session-side context.
- [BOARD T-0056](https://gitlab.com/soliscode/soliscode-market/-/issues/56) — implementation task tracking this ADR.
