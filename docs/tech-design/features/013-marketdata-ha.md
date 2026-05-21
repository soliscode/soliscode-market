# Feature Implementation Design: 013 — Market Data Layer High Availability

> Source: docs/system-design/features/013-marketdata-ha/
> Status: Design complete (requirements.md + design.md exist; no _index.md tech-design entry yet)

---

## Summary

Feature 013 makes the market data layer high-available under Topologies B and C. The mechanism is a warm-standby `DepthCacheStore` that is kept current in both primary and standby processes by continuous `BookChanged` event stream tailing. No snapshot transfer protocol is required. On promotion (planned or unplanned), the standby starts its FIX acceptor immediately with a fully current `DepthCacheStore`; subscribers reconnect, resubscribe, and receive an accurate first snapshot with no rebuild delay.

The Java implementation touches a tightly bounded set of classes, all within `market-marketdata` and `market-app`. The core structures (`BookChangeConsumer`, `MarketDataLeaseHolder`, `SnapshotPublisher`, `DepthCacheStore`) are already designed in `market-marketdata.md`; this feature fills in the HA-specific behaviour: lease lifecycle, standby role suppression, planned handoff gate, unplanned failover detection, lag monitoring, and the post-failover full-refresh invariant.

---

## Affected Modules

| Module | Nature of Change |
|--------|----------------|
| `market-marketdata` | New class `MarketDataStandbyLagMonitor`; modified `BookChangeConsumer` (standby stream position tracking), `MarketDataLeaseHolder` (lease acquisition + heartbeat thread), `SnapshotPublisher` (pre-publish `isHeld()` check + post-failover full-refresh burst), `MarketDataAcceptor` (lease-gated startup); new `MarketDataHandoffGate` helper class |
| `market-app` | Wiring changes only (no new public API): topology-B/C configuration registers `EtcdLeaseManager` for market-data lease, creates `MarketDataStandbyLagMonitor` bean, wires `MarketDataHandoffGate` into the admin API endpoint for Feature 021 |

No changes to `market-api`, `market-matching`, `market-session`, `market-transport`, `market-sequencer`, or `market-audit`.

---

## SBE Wire Format Changes

None. Feature 013 adds no new SBE message types and modifies no existing field layouts. All inter-process communication for this feature uses:

- **Chronicle Queue** (Topology B): existing `BookChanged` log written by `InstrumentProcessor` / `BookChangedLogWriter`; market data processes attach additional Chronicle Queue tailers.
- **Aeron multicast** (Topology C): existing Aeron stream; market data standby subscribes as an independent consumer.
- **etcd gRPC** (Topology B/C): jetcd `LeaseGrant` / `LeaseKeepAlive` / `LeaseRevoke` / watch — no custom wire format.

---

## New Classes

### `MarketDataStandbyLagMonitor`

**Package:** `com.soliscode.market.marketdata`

**Responsibility:** Periodically computes lag between the `BookChanged` stream's current tail position and the standby's (or primary's) last-applied event position. Emits a WARN log entry and increments a metric counter when lag exceeds the configured alert threshold. Also exposes the current lag value for the handoff gate check.

```java
public class MarketDataStandbyLagMonitor {

    private final BookChangedStreamPositionProvider streamPositionProvider;
    private final BookChangeConsumer bookChangeConsumer; // read lastAppliedPosition()
    private final long alertThreshold;   // market.market-data.ha.standby-lag-alert-threshold
    private final long[] lagCounter;     // Agrona off-heap slot index

    /**
     * Called by the md-consumer thread (or a lightweight scheduler) once per second.
     * Returns the computed lag in BookChanged events.
     */
    public long checkLag() {
        long tailPosition = streamPositionProvider.tailPosition();
        long lastApplied  = bookChangeConsumer.lastAppliedPosition();
        long lag = tailPosition - lastApplied;
        if (lag > alertThreshold) {
            // log WARN via async logger; increment Agrona counter
        }
        return lag;
    }

    /**
     * Returns the current lag without side effects.
     * Called by MarketDataHandoffGate before a planned handoff.
     */
    public long currentLag() { ... }
}
```

**Threading:** `checkLag()` is called from within the `BookChangeConsumer` event loop (single md-consumer thread) at ~1-second intervals via a simple timestamp check, avoiding a separate scheduler thread.

**Interface `BookChangedStreamPositionProvider`** (package-private): abstracts the topology-specific tail position source.

- Topology B implementation: wraps `net.openhft.chronicle.queue.ChronicleQueue.lastIndex()` on the BookChanged log handle.
- Topology C implementation: wraps an Aeron `Publication.position()` obtained from the matching layer's publication or a separate admin endpoint.

---

### `MarketDataHandoffGate`

**Package:** `com.soliscode.market.marketdata`

**Responsibility:** Validates preconditions for a planned handoff and executes the primary-side handoff sequence (complete in-flight publications, send FIX Logout to all subscribers, release lease). Callable from the operator admin API (Feature 021).

```java
public class MarketDataHandoffGate {

    private final MarketDataStandbyLagMonitor lagMonitor;
    private final long handoffMaxLagEvents;  // market.market-data.ha.handoff-max-lag-events
    private final SnapshotPublisher snapshotPublisher;
    private final MarketDataAcceptor marketDataAcceptor;
    private final MarketDataLeaseHolder leaseHolder;

    /**
     * Attempts a planned handoff.
     *
     * @return HandoffResult.OK on success, HandoffResult.LAG_TOO_HIGH if lag exceeds bound,
     *         HandoffResult.NOT_PRIMARY if this process does not hold the lease.
     */
    public HandoffResult tryHandoff() {
        if (!leaseHolder.isHeld()) {
            return HandoffResult.NOT_PRIMARY;
        }
        if (lagMonitor.currentLag() > handoffMaxLagEvents) {
            return HandoffResult.LAG_TOO_HIGH;
        }
        // 1. Complete in-flight publications (IoDispatcher.awaitDrained())
        // 2. Send FIX Logout to all subscribers via MarketDataAcceptor
        // 3. Await all FIX sessions closed
        // 4. Release lease
        leaseHolder.release();
        return HandoffResult.OK;
    }

    public enum HandoffResult { OK, LAG_TOO_HIGH, NOT_PRIMARY }
}
```

**Threading:** Called from the admin API request thread (Feature 021). All subordinate calls are either thread-safe or serialised through the `MarketDataAcceptor` / `IoDispatcher` event loop.

---

## Modified Classes

### `BookChangeConsumer`

**Package:** `com.soliscode.market.marketdata`

**Changes:**

1. Add a `long lastAppliedPosition` field. Incremented on every successfully processed `BookChanged` event. Exposed via `lastAppliedPosition()` for `MarketDataStandbyLagMonitor`.

2. Add periodic lag-check invocation within `processEvents()`:

```java
public int processEvents() {
    int processed = 0;
    processed += drainFillEvents();
    processed += drainPhaseChangeEvents();
    processed += drainBookChangedEvents();
    checkLagIfDue();   // calls lagMonitor.checkLag() at ~1s intervals
    return processed;
}

private void checkLagIfDue() {
    long now = System.currentTimeMillis();
    if (now - lastLagCheckMs >= LAG_CHECK_INTERVAL_MS) {
        lagMonitor.checkLag();
        lastLagCheckMs = now;
    }
}
```

3. The `encodeAndDispatch` method already performs `leaseHolder.isHeld()` suppression; no changes required there.

4. **Post-failover full-refresh burst.** When `leaseHolder.isHeld()` transitions from `false` to `true` (lease acquisition detected), `BookChangeConsumer` enqueues a synthetic "send initial snapshot" event for every active subscription. This is processed in the normal event loop to preserve single-threaded `DepthCacheStore` access. The detection is by polling `leaseHolder.isHeld()` once per `processEvents()` call and comparing to a locally cached `wasHeld` boolean:

```java
private boolean wasHeld = false;

private void checkLeaseTransition() {
    boolean nowHeld = leaseHolder.isHeld();
    if (nowHeld && !wasHeld) {
        // Lease just acquired -- start FIX acceptor, trigger post-failover snapshots
        onLeaseAcquired();
    }
    wasHeld = nowHeld;
}

private void onLeaseAcquired() {
    marketDataAcceptor.startAcceptor();
    // SubscriptionRegistry is empty on first acquisition (standby had no subscribers).
    // No initial snapshot burst required here; subscribers will reconnect and resubscribe.
    // Post-failover snapshot guarantee (design.md §Unplanned Failover) is met:
    // each MarketDataRequest handled by MarketDataAcceptor triggers SnapshotPublisher
    // which reads the current DepthCacheEntry -- always accurate.
}
```

**Note:** The post-failover full-refresh invariant from `design.md` ("Before resuming market data publication, the new primary sends a `MarketDataSnapshotFullRefresh` for each active subscription") is trivially satisfied for both planned and unplanned failover because the `SubscriptionRegistry` is empty on the standby at the time of promotion. All snapshots are new-subscriber snapshots, and `MarketDataAcceptor.onMessage()` already sends an immediate snapshot from `DepthCacheStore` on subscribe (per `market-marketdata.md` §5.7).

---

### `MarketDataLeaseHolder`

**Package:** `com.soliscode.market.marketdata`

**Changes:**

1. Add a background heartbeat thread (`md-lease-heartbeat`, T16 in concurrency.md — already inventoried). The thread calls `heartbeat()` at `heartbeat-interval-seconds` intervals. On failure it logs WARN and increments `marketdata.ha.heartbeat.miss.total`.

2. Add a background lease-acquisition polling thread for the standby role. In standby mode (`isHeld()` == false), a low-frequency background task (default 1 s poll interval) calls `leaseManager.tryAcquire()`. On success, sets `fencingToken` and flips the internal `leaseHeld` volatile to `true`. The `BookChangeConsumer` detects the transition via `checkLeaseTransition()` in its event loop.

3. Expose `release()` for `MarketDataHandoffGate`.

The class skeleton already exists in `market-marketdata.md` §5.8; these changes complete the background-thread responsibilities. The existing `tryAcquire()` and `heartbeat()` methods are unchanged in signature.

**Topology A:** `InMemoryLeaseManager` is wired. `isHeld()` always returns `true`. No heartbeat thread. No polling thread. `MarketDataLeaseHolder` is effectively a no-op wrapper.

---

### `SnapshotPublisher`

**Package:** `com.soliscode.market.marketdata`

**Changes:**

The pre-publish `isHeld()` check is already specified in `market-marketdata.md` §5.9. This feature implementation design confirms:

1. `isHeld()` is called **inside the write loop** on every invocation of `publishSnapshot()`, not only at startup. This is already reflected in the class detail as of the 2026-03-18 change log entry.

2. On `isHeld()` returning `false`:
   - Suppress the FIX write (do not send the message).
   - Log `WARN "SnapshotPublisher: lease no longer held — suspending FIX publication"`.
   - Do **not** send FIX `Logout`. FIX session termination is handled independently by the FIX session layer on TCP/keepalive failure.

3. No structural code changes are required beyond what is already in `market-marketdata.md`. This feature implementation design confirms that the existing sketch is correct and complete.

---

### `MarketDataAcceptor`

**Package:** `com.soliscode.market.marketdata`

**Changes:**

1. Add a `startAcceptor()` method that starts the QuickFIX/J `SocketAcceptor` on the market data port. In the existing design the acceptor is "started only when the lease is held"; this method is the trigger called by `BookChangeConsumer.onLeaseAcquired()`. In Topology A it is called unconditionally at startup wiring time.

2. Add a `sendLogoutToAllSessions()` method used by `MarketDataHandoffGate` during planned handoff. Iterates all active QFJ session IDs in the acceptor and calls `Session.lookupSession(sessionId).logout("Planned handoff")`.

3. Add an `awaitAllSessionsClosed(long timeoutMs)` method that blocks until all QFJ sessions are in the LOGOUT state or the timeout expires, for use by the handoff gate.

No changes to `onMessage()` (MarketDataRequest handling) or `onLogout()` (cleanup).

---

## Data Flow

### Steady-State (Both Topologies B and C)

```
Matching Layer
    |
    | BookChanged events
    v
BookChangedLogWriter (Chronicle Queue, Topo B) / Aeron publisher (Topo C)
    |
    | independent tailers / subscribers
    +---> BookChangeConsumer [primary md process]
    |         |
    |         | updates DepthCacheStore, encodes, dispatches to IoThreads
    |         | (leaseHolder.isHeld() == true)
    |
    +---> BookChangeConsumer [standby md process]
              |
              | updates DepthCacheStore only
              | (leaseHolder.isHeld() == false -- publishing suppressed)
              | lastAppliedPosition incremented per event
              | lagMonitor.checkLag() called every ~1 s
```

### Planned Handoff

```
Operator admin API
    --> MarketDataHandoffGate.tryHandoff()
        1. lagMonitor.currentLag() <= handoffMaxLagEvents? (else reject)
        2. IoDispatcher.awaitDrained()          [complete in-flight publishes]
        3. MarketDataAcceptor.sendLogoutToAllSessions()
        4. MarketDataAcceptor.awaitAllSessionsClosed(timeoutMs)
        5. MarketDataLeaseHolder.release()      [etcd lease released]

standby BookChangeConsumer event loop:
    leaseHolder.isHeld() transitions false -> true
    --> onLeaseAcquired()
        --> MarketDataAcceptor.startAcceptor()  [FIX acceptor now open]

Subscribers:
    FIX Logout received (from step 3)
    --> reconnect -> FIX Logon -> MarketDataRequest
    --> MarketDataAcceptor.onMessage() -> SnapshotPublisher.publishSnapshot()
        [DepthCacheStore already current -- no rebuild delay]
```

### Unplanned Failover (Primary Crash)

```
Primary process crashes
    etcd TTL expires (within market.market-data.lease.etcd.ttl-seconds)

standby MarketDataLeaseHolder background polling thread:
    leaseManager.tryAcquire() succeeds
    fencingToken updated, leaseHeld volatile set to true

standby BookChangeConsumer event loop (next processEvents() cycle):
    checkLeaseTransition(): wasHeld=false, nowHeld=true
    --> onLeaseAcquired()
        --> MarketDataAcceptor.startAcceptor()

Subscribers:
    TCP disconnect (no FIX Logout)
    --> reconnect to new primary address (VIP / DNS failover -- infrastructure concern)
    --> FIX Logon -> MarketDataRequest
    --> snapshot served from current DepthCacheStore
```

---

## Configuration

All new configuration keys follow the existing `market.market-data.*` namespace. Three keys come from `requirements.md` and are new additions to `MarketProperties.MarketData`:

| Config Key | Type | Default | Description |
|-----------|------|---------|-------------|
| `market.market-data.lease.etcd.lease-key` | string | `market/market-data/lease` | etcd key for the market data primary/standby lease |
| `market.market-data.lease.etcd.ttl-seconds` | integer | 10 | Lease TTL; governs unplanned failover detection window |
| `market.market-data.lease.etcd.heartbeat-interval-seconds` | integer | 3 | Primary heartbeat renewal interval; must be `<= ttl-seconds / 2`; validated at startup by `MarketConfigValidator` |
| `market.market-data.ha.standby-lag-alert-threshold` | integer | 1000 | Standby lag (BookChanged events) above which WARN is emitted |
| `market.market-data.ha.handoff-max-lag-events` | integer | 100 | Maximum standby lag allowed for a planned handoff to proceed |
| `market.market-data.book-changed-log-dir` | path | (required Topology B) | Chronicle Queue directory; shared between matching writer and both md-process tailers |
| `market.market-data.aeron.channel` | string | (required Topology C) | Aeron channel URI for BookChanged multicast stream |
| `market.market-data.aeron.stream-id` | integer | 1001 | Aeron stream ID for BookChanged publication |
| `market.market-data.aeron.term-buffer-length` | integer (bytes) | 33554432 | Aeron term buffer length; must be power of 2 |
| `market.market-data.aeron.publication-linger-timeout-ns` | long (ns) | 5000000000 | Aeron linger timeout after last subscriber |

**Validation rules added to `MarketConfigValidator`:**

- `heartbeat-interval-seconds <= ttl-seconds / 2` — fail startup if violated.
- `handoff-max-lag-events < standby-lag-alert-threshold` — warn if violated (alert threshold must fire before handoff is blocked at the gate).
- `book-changed-log-dir` is set and the directory exists when `market.topology` is `B` (fail startup if absent).

**`MarketProperties` nested record extension:**

```java
public record MarketData(
    int port,
    int depth,
    int poolSize,
    int queueCapacity,
    int ioThreads,
    List<FieldGroup> fields,
    Relay relay,
    Sink sink,
    LeaseConfig lease,   // new
    HaConfig ha,         // new
    String bookChangedLogDir,  // new (Topology B)
    AeronConfig aeron    // new (Topology C)
) { ... }

public record LeaseConfig(
    String leaseKey,
    int ttlSeconds,
    int heartbeatIntervalSeconds
) { ... }

public record HaConfig(
    long standbyLagAlertThreshold,
    long handoffMaxLagEvents
) { ... }
```

---

## Error Handling

| Condition | Handling | Location |
|-----------|----------|---------|
| Standby lag > `handoff-max-lag-events` at handoff time | `MarketDataHandoffGate.tryHandoff()` returns `LAG_TOO_HIGH`; admin API returns HTTP 409 / FIX rejection | `MarketDataHandoffGate` |
| `heartbeat-interval-seconds > ttl-seconds / 2` in config | Startup fails with `MarketConfigValidator` error message naming both keys | `MarketConfigValidator` |
| etcd unreachable during heartbeat | Log WARN; increment `marketdata.ha.heartbeat.miss.total`; continue; after two missed keepalives within TTL etcd revokes lease automatically | `MarketDataLeaseHolder` heartbeat thread |
| `isHeld()` returns `false` inside `publishSnapshot()` | Suppress write; log WARN (see above); no FIX Logout sent | `SnapshotPublisher` |
| Chronicle Queue log segment deleted before standby tailer reaches it (Topology B) | Standby tailer starts from current log tail; `DepthCacheStore` starts empty and accumulates from present; lag alert fires immediately; planned handoff blocked until lag drops | `BookChangeConsumer` + `MarketDataStandbyLagMonitor` |
| Chronicle Queue tailer encounters unrecoverable read error | Log FATAL; process exits; operator deploys fresh standby | `BookChangeConsumer` |
| Aeron term buffer overflow (Topology C) — events lost | `DepthCacheStore` becomes stale; lag alert fires; operator must increase `aeron.term-buffer-length` or increase standby replica count | `MarketDataStandbyLagMonitor` |
| Subscriber reconnects before standby FIX acceptor opens | TCP connection refused; subscriber retries on reconnect timer (typically 5–30 s); no state loss | External (standard FIX client behaviour) |
| Primary crashes during multi-part snapshot transmission | Subscriber receives partial snapshot then TCP disconnect; subscriber discards partial and requests fresh snapshot on reconnect | External |
| Both primary and standby briefly hold the lease (network partition) | Pre-publish `isHeld()` check suppresses stale-primary writes; at most one extra FIX message during residual GC-pause window (ZGC < 1 ms mitigates); subscriber receives a brief gap at worst, not duplicated/corrupt snapshots | `SnapshotPublisher` |
| Planned handoff: `awaitAllSessionsClosed` times out | Log ERROR; proceed with lease release anyway (FIX sessions will close on TCP keepalive failure); increment `marketdata.ha.handoff.timeout.total` | `MarketDataHandoffGate` |

---

## Acceptance Criteria Mapping

| AC ID | Criterion | Java Mechanism |
|-------|-----------|---------------|
| AC-MDA-01 | Topology B: `BookChanged` events written to Chronicle Queue; no fsync | `BookChangedLogWriter` (existing; no change) |
| AC-MDA-02 | Topology C: both primary and standby subscribe to same Aeron stream independently | Aeron `Subscription` per process on same multicast channel; both created independently by `market-app` wiring |
| AC-MDA-03 | Standby continuously tails stream and maintains up-to-date `DepthCacheStore` without publishing | `BookChangeConsumer` runs in both roles; `encodeAndDispatch` guarded by `leaseHolder.isHeld()` |
| AC-MDA-04 | On lease acquisition, standby starts FIX acceptor and serves accurate snapshots with no rebuild delay | `BookChangeConsumer.checkLeaseTransition()` → `onLeaseAcquired()` → `MarketDataAcceptor.startAcceptor()`; `DepthCacheStore` already current |
| AC-MDA-05 | `SubscriptionRegistry` rebuilt organically via subscriber reconnect | Registry is empty on standby; not replicated; subscribers re-send `MarketDataRequest` after Logon |
| AC-MDA-06 | Standby lag metric exposed and alertable threshold configurable | `MarketDataStandbyLagMonitor.checkLag()` emits metric `marketdata.ha.standby.lag.events`; threshold = `market.market-data.ha.standby-lag-alert-threshold` |
| AC-MDA-07 | Planned handoff blocked if standby lagging beyond configured bound | `MarketDataHandoffGate.tryHandoff()` checks `lagMonitor.currentLag() <= handoffMaxLagEvents` |
| AC-MDA-08 | On planned handoff, primary completes in-flight publications then sends FIX Logout | `IoDispatcher.awaitDrained()` then `MarketDataAcceptor.sendLogoutToAllSessions()` in `MarketDataHandoffGate` |
| AC-MDA-09 | Primary releases market data lease on planned handoff | `MarketDataLeaseHolder.release()` called by `MarketDataHandoffGate` after logout |
| AC-MDA-10 | Standby acquires lease and serves accurate first snapshots | `onLeaseAcquired()` starts acceptor; first snapshot from current `DepthCacheStore` |
| AC-MDA-11 | Subscriber sessions experience Logout/Logon cycle with FIX sequence number resync | QFJ handles sequence number negotiation on Logon; standard FIX behaviour |
| AC-MDA-12 | After lease release, old primary shuts down; updated binary starts as new standby | Shutdown sequence in `market-marketdata.md` §10; new process starts in standby mode (no lease) |
| AC-MDA-13 | On primary crash, standby continues tailing events during lease TTL window | `BookChangeConsumer` runs independently; tailing continues regardless of primary state |
| AC-MDA-14 | After crash failover, standby starts FIX acceptor with current `DepthCacheStore` | Same path as AC-MDA-04 |
| AC-MDA-15 | Subscribers reconnect to new primary and receive accurate first snapshot | `MarketDataAcceptor.onMessage()` → `SnapshotPublisher.publishSnapshot()` from `DepthCacheStore` |
| AC-MDA-16 | Failed primary deployed as new standby; system returns to steady state | New process starts, tails stream, does not hold lease; steady-state re-established |
| AC-MDA-17 | Standby joining stream mid-stream does not duplicate or drop events; position monotonically advanced | Chronicle Queue tailer / Aeron subscriber each maintain a single monotonic read position; `lastAppliedPosition` incremented exactly once per `BookChanged` event; no re-processing of old positions |
| AC-MDA-18 | `SnapshotPublisher` calls `isHeld()` before each FIX write; false suppresses write, logs WARN, no Logout | Confirmed in `market-marketdata.md` §5.9 (2026-03-18 change log entry); see Modified Classes above |
| AC-MDA-19 | Under network partition, former primary stops publishing within one etcd keepalive check; subscriber receives no duplicate book state | `isHeld()` is updated by the watcher thread within one keepalive interval; `SnapshotPublisher` checks on every write; at most one extra write in residual GC-pause window |

---

## Concurrency Notes

### Lease State as a Volatile Boolean

`MarketDataLeaseHolder.isHeld()` returns a cached `volatile boolean` updated by the lease heartbeat/watcher thread (T16). The `BookChangeConsumer` thread (T6) and `IoDispatcher` / `IoThread` all read this flag. No lock is required: volatile guarantees visibility; the only consequence of a stale read is one extra suppressed or unsuppressed FIX write, which is the accepted residual risk (see Rule 4 / AC-MDA-18).

### Thread Ownership Invariant

`DepthCacheStore` and `SubscriptionRegistry` are owned exclusively by the `BookChangeConsumer` thread (T6). The lease-transition detection (`checkLeaseTransition`) and the `MarketDataAcceptor.startAcceptor()` call from `onLeaseAcquired()` happen within the T6 event loop, preserving single-threaded ownership. The only cross-thread interaction is the volatile `isHeld()` read.

`MarketDataAcceptor.startAcceptor()` starts the QFJ `SocketAcceptor`. QFJ manages its own threads for FIX sessions (T2). `subscribe` / `unsubscribe` events from QFJ session threads are enqueued as events for the T6 loop to process (existing design, `market-marketdata.md` §5.7 note on thread safety).

### Handoff Gate Thread Safety

`MarketDataHandoffGate.tryHandoff()` is called from the admin API request thread. It calls:
- `lagMonitor.currentLag()` — reads a `long` computed by T6 via a volatile field.
- `IoDispatcher.awaitDrained()` — blocks until the I/O thread pool has no pending writes; uses a countdown mechanism signalled by I/O threads.
- `MarketDataAcceptor.sendLogoutToAllSessions()` — QFJ `Session.logout()` is thread-safe per QFJ docs.
- `leaseHolder.release()` — thread-safe; single write to etcd.

No contention with T6 because the handoff is an operator action with sub-second execution time and T6 is always processing event-loop work; the handoff does not require T6 to pause.

### Standby Lag Monitor

`MarketDataStandbyLagMonitor.checkLag()` is called from within the T6 event loop at ~1-second intervals. `lastAppliedPosition()` is a simple `long` field read from the same thread (no synchronisation needed). `streamPositionProvider.tailPosition()` reads from Chronicle Queue / Aeron position counters, which are concurrency-safe per their respective library contracts.

---

## Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| Feature 006 — Market Data | Base market data implementation; `BookChangeConsumer`, `DepthCacheStore`, `SnapshotPublisher`, `MarketDataLeaseHolder`, `MarketDataAcceptor` are all designed there. Feature 013 extends this with HA behaviour. |
| Feature 009 — Persistence | Chronicle Queue `BookChanged` log is written by the matching layer as part of Feature 009's event log infrastructure. Feature 013 attaches additional tailers to this log in Topology B. |
| Feature 012 — Matching HA | The matching layer continues writing `BookChanged` events to the Chronicle Queue / Aeron stream uninterrupted during a market data failover. These two HA protocols are independent; no coordination between them is required. |
| Feature 021 — Operator Admin API | `MarketDataHandoffGate.tryHandoff()` is the server-side handler for the planned handoff admin command. Feature 021 defines the wire protocol (REST or FIX admin session) for triggering it. |
| ADR 011 — Lease Management | `EtcdLeaseManager` (from `market-matching`) is reused for the market data lease. Wired by `market-app` with lease key `market/market-data/lease`. Same jetcd dependency already on the classpath in Topology B/C. |
