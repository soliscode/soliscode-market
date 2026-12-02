# Decision 013 — Event Log Relay for Topology C Session-Layer Recovery

> **To be changed by [ADR 054](054-shard-log-only-truth.md) (accepted 2026-12-01, not built).** It changes the event-log relay of Topology C, which goes with the event log (step 9, T-0526). Until that merges, this ADR describes the venue as it is.

## Decision

In Topology C (multi-machine), the matching layer's event log files reside on the matching host and are not directly accessible by session-layer and audit-consumer processes on remote hosts. Access is mediated by a stateless TCP relay server (`EventLogRelayServer`) hosted by the matching layer process, with relay host discovery via etcd rather than a static config key.

Both the primary and standby matching processes run `EventLogRelayServer` on startup. Consumers discover the active relay address through etcd (`/market/{shard}/relay-address`), the same etcd cluster used for matching-layer lease management (ADR-011).

## Options Considered

| Option | Description | Rejected reason |
|--------|-------------|-----------------|
| **NFS mount** | Mount the matching layer's filesystem on the session layer host | NFS introduces a distributed filesystem dependency with its own failure modes (split-brain, stale file handle, performance variability); Chronicle Queue file locking behaviour over NFS is undefined |
| **Aeron MDC multicast** | Deliver live events to all consumers simultaneously via Aeron multicast | Cannot serve different consumers from different historical positions simultaneously; catch-up replay requires per-consumer positioning at each consumer's watermark |
| **Aeron Archive** | Store events in an Aeron Archive; consumers replay from any position via subscription | Correct long-term solution; deferred to v2 to avoid introducing a new Aeron Archive process in v1 scope; v1 TCP relay is a defined migration target (see Consequences) |
| **gRPC stream** | Expose event log as a gRPC streaming RPC | Adds a protobuf/gRPC dependency; length-prefixed SBE over raw TCP is simpler and allocation-free on the server side; consistent with existing SBE transport conventions |
| **TCP relay (chosen)** | Stateless server that wraps a local Chronicle Queue tailer and streams SBE-encoded `MatchingEvent` entries per-consumer from any start position | Correct semantics; simple implementation; stateless (no consumer state on server); consistent with existing transport patterns; bounded failure modes |

## Consequences

**Protocol:** Consumer sends a `(shardId: int, startPosition: long)` handshake; server streams length-prefixed SBE-encoded `MatchingEvent` entries from that position in live-tail mode until disconnect. Server is stateless — each connection is independent. Multiple concurrent consumers at different positions are supported.

**HA posture:** Both primary and standby run `EventLogRelayServer` on startup. The standby writes events to its own local event log while in standby role (null SPSC sink — no session-layer delivery, but active event log writes). Because the matching engine is deterministic, the standby's local event log is a byte-identical replica of the primary's, maintained without any replication protocol. On failover, the new primary writes its relay address to `/market/{shard}/relay-address` in etcd before opening its listen socket. Consumers that lose their connection reconnect by reading the etcd key; no static host reconfiguration is required. The relay is never dark during a failover window — the new primary's relay immediately serves a complete, current event log covering all commands including those applied during the standby window.

**Backoff:** Consumer reconnects use bounded exponential backoff (`backoff-initial-ms` doubling to `backoff-max-ms`). The cap prevents unbounded retry intervals that could cause session-layer recovery to time out before achieving sufficient retry attempts.

**Mid-stream partitions:** A relay connection that drops after recovery is complete (Logon gate open) reconnects silently; the Logon gate stays open and FIX clients are not disconnected. `eventSeqNo` dedup (Rule P-17) handles any re-delivered events from the reconnect handshake.

**Migration path to Aeron Archive (v2):** `EventLogRelayTransport` implements the same `EventLogTailer` interface as the local `ChronicleQueueTailer`. Replacing the TCP relay with an Aeron Archive subscription requires only a new `AeronArchiveTailer` implementation injected by `market-app` — no changes to `ExecutionReportBuilder` or `AuditEventConsumer`. This is the recommended v2 path, as Aeron Archive provides the same per-consumer positioned replay semantics with lower implementation complexity and native integration with Aeron transport.

**Topology B unaffected:** In Topology B (single-machine multi-process), the session layer and audit consumer use a local `ChronicleQueueTailer` directly. `EventLogRelayServer` is not started. No relay dependency.

## Implementation

- `EventLogRelayServer` in `market-matching`: background thread; `Runnable`; started by `ApplicationContext` on topology=`multi-machine`; writes relay address to etcd on bind.
- `EventLogRelayTransport` in `market-transport`: implements `EventLogTailer`; reads relay address from etcd at connection time; bounded exponential backoff on reconnect.
- `EtcdRelayAddressStore` in `market-transport`: thin wrapper around etcd client for relay address read/write.
- Injected by `market-app` via `@ConditionalOnProperty(market.topology=multi-machine)`.