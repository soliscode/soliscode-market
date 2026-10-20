# Feature 013 — Market Data Layer High Availability: Design

> **Superseded in part (2026-10-20, T-0266)** by [ADR 042](../../system/decisions/042-scaled-out-market-data.md)
> in the orchestrated topologies on the matching cluster (C, D, E): there the layer is N active
> processes on slots with warm spares, not a primary and a standby with a lease, and a
> participant's FIX session survives a failover (its sequence numbers and subscriptions are
> recorded per participant and restored on the spare), so the "subscribers resubscribe" flow below
> does not apply. This document still describes Topologies A and B.

## Summary

The market data layer HA design relies entirely on the continuous `BookChanged` event stream to keep the standby's `DepthCache` current. No snapshot file transfer protocol is needed: because the standby tails the stream continuously, its `DepthCache` is always current at the moment of promotion. On failover, subscribers experience a standard FIX Logout/Logon cycle and receive an accurate first snapshot immediately after reconnect.

## Scope

**In scope:**
- `BookChanged` event stream tailing by primary and standby
- `DepthCache` rebuild mechanism and freshness guarantee
- Planned handoff protocol (subscriber Logout/Logon cycle)
- Unplanned failover protocol (etcd TTL expiry)
- Subscriber reconnect and resubscription flow
- Standby lag monitoring
- Stale snapshot risk assessment

**Out of scope:**
- Base market data delivery (depth calculation, `BookChanged` wire format) — see [Feature 006](../006-market-data/requirements.md)
- Matching layer HA — see [Feature 012](../012-matching-ha/requirements.md)
- `BookChanged` log format and Chronicle Queue configuration — see [Feature 009](../009-persistence/requirements.md)

## Derivation Notes

| Question | Decision | Rationale |
|----------|----------|-----------|
| Snapshot transfer mechanism | None — `DepthCache` is rebuilt from the continuous `BookChanged` stream | `DepthCache` is fully derived state; the standby tails the stream from startup and is always current; transferring a snapshot file would add operational complexity with no benefit |
| Stale snapshot risk | None — the first snapshot served after promotion is built from a continuously-updated `DepthCache` | Since there is no snapshot transfer and the standby's `DepthCache` reflects all events up to its current stream position, the only source of staleness is standby lag, which is bounded by the lag alert threshold |
| Subscriber reconnect protocol | Standard FIX Logout/Logon cycle; subscribers resubscribe via `MarketDataRequest` | Subscribers are not pre-connected to the standby; they must reconnect regardless of handoff type; standard FIX gap-fill is sufficient since market data snapshots are stateless (clients always request a full refresh) |
| SubscriptionRegistry replication | Not replicated; rebuilt organically via subscriber reconnect | Registry state is trivially rebuilt when subscribers reconnect; replicating it adds complexity and consistency risk with no latency benefit (reconnect time dominates) |
| Lag monitoring target | Chronicle Queue tail position offset (Topology B) or Aeron consumer position offset (Topology C) | Both transports provide native position counters; lag in positions corresponds directly to number of `BookChanged` events behind primary |
| Planned handoff subscriber experience | Primary sends FIX `Logout` to all subscribers before releasing lease | Subscribers get a clean session close with standard FIX sequence number resynchronisation; avoids TCP disconnect without Logout, which causes some FIX clients to treat the session as crashed |
| Unplanned failover subscriber experience | TCP disconnect; reconnect to new primary | Cannot be avoided without a pre-accepted standby FIX session, which is impossible since subscribers connect inbound; bounded by etcd lease TTL |
| `DepthCache` rebuild time after Topology C standby startup | Proportional to the number of BookChanged events in the Aeron stream backlog | Aeron maintains a bounded buffer; if the standby is newly deployed and the buffer is small, it must wait for new events to arrive; recommended: deploy standby during low-activity period; lag monitoring alerts operator |

## Implementation Approach

### BookChanged Event Stream Tailing

**Topology B (single machine):** The matching layer writes `BookChanged` events to a Chronicle Queue log (`market.market-data.book-changed-log-dir`). Both primary and standby market data processes instantiate an independent `BookChangedLogTransport` tailer. Each tailer maintains its own read position; there is no coordination or lock between them.

**Topology C (multi-machine):** The matching layer publishes `BookChanged` events via an Aeron multicast publisher. Both primary and standby subscribe to the same Aeron stream. Each is a fully independent subscriber receiving every event in publication order.

Neither topology requires coordination between the two market data processes; the transport layer handles fan-out transparently.

### DepthCache Freshness Guarantee

`DepthCache` is the in-memory bid/ask depth structure updated on every `BookChanged` event. Because the standby tails the event stream continuously from startup:

- At the moment of lease acquisition, the standby's `DepthCache` reflects all `BookChanged` events up to its current stream position.
- The first `MarketDataSnapshotFullRefresh` served after promotion is built directly from this `DepthCache`.
- Any `BookChanged` events that arrived between the standby's last-applied position and the lease acquisition point are applied as the standby processes the remaining stream entries in real time (within milliseconds).

The subscriber's first snapshot is accurate within the `DepthCache` update latency — no rebuild phase, no warmup period.

**Important:** this guarantee holds only if standby lag is within a reasonable bound. An extreme lag (standby many minutes behind) would result in a first snapshot reflecting stale book state. The lag alert threshold (`market.market-data.ha.standby-lag-alert-threshold`) is the operator's signal that this risk is growing.

### Pre-Publish Lease Check (Rule 4)

`SnapshotPublisher` calls `MarketDataLeaseHolder.isHeld()` immediately before writing each `MarketDataSnapshotFullRefresh` to any subscriber session. `isHeld()` reflects the cached state of the etcd lease keepalive maintained by `MarketDataLeaseHolder`; it is updated asynchronously by the lease heartbeat thread.

If `isHeld()` returns `false`, `SnapshotPublisher`:
1. Suppresses the write (does not send the FIX message)
2. Logs a WARN: `"SnapshotPublisher: lease no longer held — suspending FIX publication"`
3. Does **not** send FIX `Logout` — FIX session termination is handled by the FIX session layer on TCP/keepalive failure, independently of this check

This is directly analogous to the sequencer's `lease-check-on-write` (ADR-010, architecture §3.9 Known Residual Risks). The residual risk — a JVM GC pause between `isHeld()` and the socket write — is accepted, mitigated by running the market data process with ZGC.

In Topology A (single process, no lease), the `isHeld()` check is skipped entirely by `SnapshotPublisher`.

### Standby Lag Monitoring

`MarketDataStandbyLagMonitor` reads the stream's current tail position (Chronicle Queue: `SequenceStore.lastIndex()` on the log; Aeron: publication position) and the standby's last-applied event position every second. Lag is recorded as `marketdata.ha.standby.lag.events`. If it exceeds `market.market-data.ha.standby-lag-alert-threshold`, a WARN is emitted and `marketdata.ha.standby.lag.alert.total` is incremented.

For planned handoff, the admin API checks lag against `market.market-data.ha.handoff-max-lag-events` and rejects if exceeded.

### Planned Handoff Protocol

1. Operator signals handoff via admin API (Feature 021).
2. Admin API checks `marketdata.ha.standby.lag.events` against `market.market-data.ha.handoff-max-lag-events`. Rejects if exceeded.
3. Primary `SnapshotPublisher` completes all in-flight `MarketDataSnapshotFullRefresh` publications to all active subscriber sessions.
4. Primary sends FIX `Logout` to all subscriber sessions and waits for all connections to close.
5. Primary calls `LeaseManager.release()`.
6. Standby acquires lease.
7. Standby starts FIX acceptor; begins accepting subscriber connections.
8. Subscribers reconnect and send `MarketDataRequest`; standby sends `MarketDataSnapshotFullRefresh` from its current `DepthCache`.
9. Old primary shuts down. Operator deploys updated binary as new standby.

### Unplanned Failover Protocol

1. Primary crashes. etcd TTL expires (within `market.market-data.lease.etcd.ttl-seconds`).
2. Standby acquires lease.
3. Standby starts FIX acceptor.
4. Subscribers detect TCP disconnect (no FIX Logout received).
5. Subscribers reconnect to new primary address (requires DNS or VIP failover at the network layer — not in scope).
6. Subscribers send `MarketDataRequest`; standby serves accurate `DepthCache`-based snapshot.

**Snapshot-on-failover invariant:** Before resuming market data publication, the new primary (post-failover standby) sends a `MarketDataSnapshotFullRefresh` (35=W) for each active subscription to every reconnected subscriber. No subscriber receives incremental updates before receiving this post-failover full snapshot. This ensures all subscribers have a consistent book state before the new primary's incremental stream begins.

**Network layer failover:** subscribers must be able to discover the new primary's address after failover. The recommended approach is a virtual IP (VIP) or DNS TTL-based address that is updated when the standby acquires the lease. This is an infrastructure concern, not an application concern; it is outside the scope of this feature. Topology B (single machine) may use `localhost` with a shared port binding; Topology C requires an infrastructure-managed VIP or service discovery (e.g. etcd service record, Kubernetes Service).

### Subscriber Reconnect Flow

After connecting to the new primary (whether via planned or unplanned failover), each subscriber:

1. Sends FIX `Logon` (standard sequence number sync).
2. Sends `MarketDataRequest` (35=V, `SubscriptionRequestType=1 Snapshot+Updates`) for each symbol of interest.
3. Receives `MarketDataSnapshotFullRefresh` (35=W) with current depth from `DepthCache`.
4. Receives a new `MarketDataSnapshotFullRefresh` (35=W) for each subsequent `BookChanged` event (snapshot-only delivery model, per Feature 006).

No prior subscription state is restored by the server; the subscriber must re-send all `MarketDataRequest` messages. This is consistent with MDA-05 (registry rebuilt organically).

> **Note:** Incremental refresh (`MarketDataIncrementalRefresh`, 35=X) is not part of this feature or Feature 006. Incremental delivery is deferred to Feature 026.

## Data Flow

### Planned Handoff

```mermaid
sequenceDiagram
    participant ML as Matching Layer
    participant MDPRI as Market Data (primary)
    participant MDSBY as Market Data (standby)
    participant ETC as etcd
    participant SUB as Subscriber

    ML-->>MDSBY: BookChanged stream (continuous)
    Note over MDSBY: apply to DepthCache continuously
    Note over MDPRI: hold lease, serve snapshots
    Note over MDPRI: planned handoff triggered
    MDPRI->>SUB: FIX Logout
    MDPRI->>ETC: release lease
    MDSBY->>ETC: acquire lease
    Note over MDSBY: start FIX acceptor
    SUB->>MDSBY: Logon + MarketDataRequest
    MDSBY->>SUB: MarketDataSnapshotFullRefresh (from current DepthCache)
    ML-->>MDSBY: BookChanged (ongoing)
    MDSBY->>SUB: MarketDataSnapshotFullRefresh (per BookChanged event, 35=W)
```

> Incremental refresh (35=X) is deferred to Feature 026.

### Unplanned Failover (Primary Crash)

```mermaid
sequenceDiagram
    participant ML as Matching Layer
    participant MDPRI as Market Data (primary)
    participant MDSBY as Market Data (standby)
    participant ETC as etcd
    participant SUB as Subscriber

    Note over MDPRI: crash — no FIX Logout sent
    ML-->>MDSBY: BookChanged stream continues (standby tails uninterrupted)
    Note over MDSBY: apply to DepthCache continuously
    Note over ETC: lease TTL expires (within ttl-seconds)
    MDSBY->>ETC: acquire lease
    Note over MDSBY: start FIX acceptor
    Note over SUB: TCP disconnect detected
    SUB->>MDSBY: Logon + MarketDataRequest (via VIP or DNS failover)
    MDSBY->>SUB: MarketDataSnapshotFullRefresh (from current DepthCache)
    ML-->>MDSBY: BookChanged (ongoing)
    MDSBY->>SUB: MarketDataSnapshotFullRefresh (per BookChanged event, 35=W)
```

> Incremental refresh (35=X) is deferred to Feature 026.

**Key invariant:** the standby tails the `BookChanged` stream continuously and independently throughout the primary's lifetime. At the moment the standby acquires the lease, its `DepthCache` reflects every event up to its current stream position. No event is re-applied (no duplication) and no gap exists from the standby's tailer perspective — the tailer maintains an exact monotonic position in the Chronicle Queue (Topology B) or Aeron subscriber position (Topology C).

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Standby lag > handoff-max-lag-events at handoff time | Admin API rejects handoff; primary continues | Prevents stale first snapshot after promotion |
| Chronicle Queue tailer error (Topology B) | Log FATAL; process exits | Stream integrity is required to maintain DepthCache accuracy; operator deploys fresh standby |
| Aeron subscriber position behind publication (Topology C) | Aeron retains bounded history; tailer catches up naturally | Aeron pub-sub is flow-controlled; if buffer overflows and events are lost, DepthCache is stale; operator must monitor lag and deploy standby before overflow |
| Subscriber reconnects before standby starts FIX acceptor | TCP connection refused; subscriber retries on reconnect timer | Standby FIX acceptor startup is sub-second; retry timer typically 5-30 s; no subscriber-visible state loss |
| Primary crashes while serving snapshot to subscriber | Subscriber receives partial snapshot then TCP disconnect | Subscriber discards partial snapshot and requests a fresh one on reconnect; market data clients must handle partial snapshot gracefully (standard FIX behaviour) |
| VIP / DNS failover delayed (Topology C) | Subscriber cannot discover new primary; retries fail until VIP is updated | Infrastructure-layer SLA governs; application has no additional handling; lag monitoring alerts can trigger VIP update scripts |

## Configuration

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.market-data.lease.etcd.lease-key` | string | `market/market-data/lease` | etcd key for the market data primary/standby lease |
| `market.market-data.lease.etcd.ttl-seconds` | integer | 10 | Lease TTL for unplanned failover detection |
| `market.market-data.lease.etcd.heartbeat-interval-seconds` | integer | 3 | Primary heartbeat renewal interval; must be ≤ ttl-seconds / 2 |
| `market.market-data.ha.standby-lag-alert-threshold` | integer | 1000 | Standby lag (BookChanged events) above which a WARN is emitted |
| `market.market-data.ha.handoff-max-lag-events` | integer | 100 | Maximum standby lag allowed for a planned handoff to proceed |
| `market.market-data.book-changed-log-dir` | directory path | required (Topology B) | Chronicle Queue directory for `BookChanged` events; shared between matching layer writer and both primary and standby market data tailers; must be on a path accessible by all three processes (typically a local or NFS mount on the same machine in Topology B); not used in Topology C (Aeron multicast) |
| `market.market-data.aeron.channel` | string | required (Topology C) | Aeron channel URI for the `BookChanged` multicast stream (e.g., `aeron:udp?endpoint=239.1.1.1:20121`) |
| `market.market-data.aeron.stream-id` | integer | `1001` | Aeron stream ID for `BookChanged` publication |
| `market.market-data.aeron.term-buffer-length` | integer (bytes) | `33554432` (32 MiB) | Aeron term buffer length per subscription; must be a power of 2; sized to hold the burst of `BookChanged` events during peak throughput |
| `market.market-data.aeron.publication-linger-timeout-ns` | long (nanoseconds) | `5000000000` (5 seconds) | How long to linger after the last subscriber before tearing down the publication |

## Edge Cases

| Scenario | Handling |
|----------|---------|
| Standby starts with empty DepthCache (newly deployed) | Tails BookChanged stream from the current Chronicle Queue tail or Aeron stream position; DepthCache builds up as new events arrive; lag alert fires immediately; operator waits for DepthCache to warm up before initiating handoff |
| BookChanged log segment deleted before standby starts (Topology B) | Standby starts tailing from the current log tail (no historical backfill available); DepthCache starts empty and accumulates from present; same handling as newly deployed standby |
| Planned handoff while subscriber is mid-snapshot (large depth) | Primary completes the in-flight snapshot before Logout; all active subscriptions receive a complete snapshot before the session is closed |
| Both primary and standby briefly hold the lease (network partition) | Rule MDA-17 (pre-publish `isHeld()` check, Rule 4) prevents the stale-lease holder from publishing; at most one FIX message may be written during the residual GC-pause window (accepted — ZGC mitigates; see Rule 4); subscriber experiences a brief gap but no duplicate or corrupt snapshots |
| Subscriber subscribes to a symbol with no resting orders | DepthCache entry for that symbol has zero levels; `MarketDataSnapshotFullRefresh` with `NoMDEntries=0` is served; client handles empty book per FIX 4.4 specification |

## Open Questions

None
