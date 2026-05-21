# Feature 013 — Market Data Layer High Availability: Requirements

> See [../../system/architecture.md](../../system/architecture.md) §3.11 for the full three-phase rolling update sequence diagrams.
> See [../../system/decisions/007-market-data.md](../../system/decisions/007-market-data.md) for the base market data architectural decision.
> Related base market data requirements: [../006-market-data/requirements.md](../006-market-data/requirements.md).

---

## Warm Standby (Topology B/C)

| ID | Requirement |
|----|-------------|
| MDA-01 | In Topology B, the matching layer writes `BookChanged` events to a Chronicle Queue log co-located with the matching process; no fsync is required — page cache durability is sufficient because `BookChanged` events are fully derived state that is rebuildable from future events |
| MDA-02 | In Topology C, the matching layer publishes `BookChanged` events via Aeron multicast; both primary and standby market data processes subscribe to the same Aeron stream independently, receiving every event without coordination |
| MDA-03 | The standby market data process continuously tails the `BookChanged` event stream (via `BookChangedLogTransport` in Topology B, or Aeron subscriber in Topology C) and maintains a complete, up-to-date `DepthCache`; it holds the market data lease unacquired and does not start its FIX acceptor or publish snapshots until lease acquisition |
| MDA-04 | On lease acquisition, the standby starts its FIX acceptor and begins accepting subscriber connections; `DepthCache` is already current — first snapshots served are accurate with no rebuild delay |
| MDA-05 | The `SubscriptionRegistry` is rebuilt organically on failover: subscribers reconnect and resubscribe via standard `MarketDataRequest`; subscription state is not replicated between primary and standby |
| MDA-06 | Standby lag (distance behind the primary in the `BookChanged` event stream) is continuously monitored and exposed as a metric; an alertable threshold is configurable |

---

## Rolling Update — Planned Handoff (operator-initiated, minimal subscriber interruption)

| ID | Requirement |
|----|-------------|
| MDA-07 | Before a planned handoff can be initiated, a warm standby must be running and confirmed to be within the configured lag bound; the operator tooling must not allow handoff if the standby is absent or lagging beyond the bound |
| MDA-08 | On planned handoff, the primary completes all in-flight `MarketDataSnapshotFullRefresh` publications, then sends FIX Logout to all active subscriber sessions |
| MDA-09 | The primary releases the market data lease |
| MDA-10 | The standby acquires the lease, starts its FIX acceptor, and begins accepting subscriber connections; `DepthCache` is already current — the first snapshot served to each reconnecting subscriber is accurate with no data gap |
| MDA-11 | FIX subscriber sessions experience a Logout / Logon cycle with standard FIX sequence number resynchronisation; no order state is affected |
| MDA-12 | After lease release, the old primary shuts down cleanly; the operator deploys the updated binary; the updated process starts, tails the `BookChanged` event stream, rebuilds `DepthCache`, and registers as the new standby — re-entering steady-state warm-standby operation |

---

## Rolling Update — Unplanned Failover (primary crash)

| ID | Requirement |
|----|-------------|
| MDA-13 | When the primary crashes, the etcd lease TTL bounds the time before the standby detects expiry and acquires the lease; during this window the matching layer continues writing `BookChanged` events, which accumulate in the Chronicle Queue log (Topology B) or continue on the Aeron stream (Topology C), and the standby continues tailing them |
| MDA-14 | On lease acquisition after primary crash, the standby starts its FIX acceptor; `DepthCache` is already current because the standby has been continuously tailing the event stream |
| MDA-15 | Subscribers detect the primary crash via TCP disconnect; they reconnect to the new primary (former standby) and resubscribe; the first `MarketDataSnapshotFullRefresh` received is accurate |
| MDA-16 | After the failed primary is repaired or replaced, the operator deploys it as a new standby; the system returns to warm-standby steady state without requiring a second subscriber disruption |
