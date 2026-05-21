# docs/features/013-marketdata-ha/

Market data layer high availability: warm-standby DepthCache via continuous BookChanged stream tailing, etcd lease arbitration, planned handoff with FIX Logout, and unplanned TTL-expiry failover.

| File | Contents |
|------|----------|
| [requirements.md](requirements.md) | Rules MDA-01..MDA-16 (warm standby, lease acquisition, planned handoff with Logout/Logon cycle, unplanned TTL-expiry failover, subscriber reconnect, standby lag monitoring); 16 acceptance criteria |
| [design.md](design.md) | Scope; derivation notes (snapshot transfer mechanism, stale snapshot risk, subscriber reconnect, SubscriptionRegistry replication, lag monitoring, planned handoff subscriber experience); BookChanged stream tailing by topology; DepthCache freshness guarantee; standby lag monitoring; planned handoff and unplanned failover protocols; subscriber reconnect flow; data flow diagram |
