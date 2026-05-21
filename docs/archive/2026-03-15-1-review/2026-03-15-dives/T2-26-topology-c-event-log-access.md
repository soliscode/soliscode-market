# Dive: T2-26 — Event Log Access Mechanism for Topology C

**Synthesis issue:** T2-26
**Feature affected:** Feature 009 (Persistence), Feature 014 (Session HA), Feature 015 (Audit HA)
**Files:** `docs/system-design/features/009-persistence/requirements.md`, `design.md`, `docs/system-design/features/014-session-ha/requirements.md`, `design.md`, `docs/system-design/system/architecture.md`

---

## Issue Summary

In Topology C (multi-machine), the session layer runs on a different host from the matching layer. Features 009 and 014 both specify that the session layer reads the matching layer's durable event log (Chronicle Queue) during crash-recovery catch-up (SL-03 / P-08). Feature 015 specifies that the audit consumer tails the same log. Chronicle Queue is a memory-mapped local filesystem log — it cannot be opened from a remote host without additional infrastructure. Neither feature specifies what that infrastructure is, leaving a concrete implementation gap for Topology C.

---

## Expanded Explanation

### The gap

Chronicle Queue writes data to files in a directory on the local filesystem (e.g. `market.persistence.event-log-dir`). It exposes a `ChronicleQueueTailer` that opens those files via `FileChannel` with memory-mapped `MappedByteBuffer` backing. This works correctly when the reader process is on the same host. In Topology C the session layer is on a different host and cannot call `FileChannel.open()` on a path that does not exist locally.

Two specific consumers are affected:

1. **Session layer crash-recovery catch-up (SL-03 / Feature 014):** on restart, `ExecutionReportBuilder` opens a `ChronicleQueueTailer` at the `SessionEventLogWatermark` position and replays missed `MatchingEvent`s into the QFJ `MessageStore`. If the event log is on the matching layer's host, this tailer cannot be opened.

2. **Audit consumer (AU-01 / Feature 015):** `AuditEventConsumer` tails the event log via one `ChronicleQueueTailer` per shard. In Topology C the audit process may also run on a different host from the matching layer.

The live event delivery path (matching → session SPSC queues) already works in Topology C via the Aeron or socket transport. The gap is specifically the **catch-up / replay** path, which requires reading *historical* events from a specific log position.

### Why this matters

The catch-up path is not an edge case — it is exercised on every session layer restart (planned or crash). Without specifying how it works in Topology C, an implementor building a Topology C deployment has three outcomes:
1. They silently assume NFS and get production issues (NFS mount unavailability = recovery blocked).
2. They build their own relay ad hoc without any documented contract, making the implementation diverge from the design.
3. They discover the gap at integration time and delay the Topology C rollout.

---

## How Similar Systems Handle This

### Kafka — Remote Log / Offset Fetch Protocol

Kafka's consumer protocol is entirely network-based. The broker stores the log; consumers connect over TCP and issue `FetchRequest` messages with a start offset and max bytes. The broker streams records from its local storage to the consumer. This is the canonical "event log as a service" pattern. The consumer never needs filesystem access.

**Lesson:** the clean solution is to front the event log with a network endpoint that accepts (startPosition, maxRecords) requests and streams records back. The consumer is position-based and stateless with respect to the storage format.

### Aeron Archive — Persistent Replay over Aeron Transport

Aeron Archive records a publication to local storage and exposes a `ReplayRequest` API that streams the recorded data to a subscriber from any historical position. The subscriber uses a standard Aeron subscription; the Archive handles the I/O and retransmission. Multiple consumers can replay independently from different positions simultaneously.

**Lesson:** the combination of a persistent local store + Aeron replay endpoint is an existing, production-proven pattern. It eliminates the distinction between live delivery and catch-up replay: both use the same Aeron subscription mechanism.

### LMAX Disruptor / Journal-Based Systems

LMAX uses a journal that is only ever written locally. Remote consumers (audit, risk, reporting) subscribe to a replication channel (typically Aeron or a dedicated TCP stream) that publishes all entries as they are written. There is no concept of a remote consumer directly reading the journal file. Catch-up is handled by the journal service accepting position-keyed replay requests.

**Lesson:** journal files are local infrastructure; remote access is always mediated by a service layer.

### Chronicle Queue's Own Remote Tail (Enterprise)

Chronicle Software's enterprise version includes a Chronicle Map / Chronicle Replication component that replicates a Chronicle Queue from one host to another in near-real-time. The replicated copy on the consumer's host is a full Chronicle Queue that the consumer can tail locally.

**Lesson:** Chronicle's own solution is to replicate the entire log to the consumer host, not to expose the log directly. This is operationally heavier but preserves the simple local-tailer model.

### NFS Mount

The simplest operational approach: the matching host exports the event log directory over NFSv4; the session layer mounts it read-only and uses Chronicle Queue tailers as if local. Chronicle Queue memory-mapped I/O works over NFS (it does not depend on OS-specific advisory locks for readers). This requires no code changes.

**Risks:** NFS mount is a separate operational dependency; mount failure blocks recovery; NFS latency adds to catch-up time; Chronicle Queue does not explicitly document or test NFS support; mmap over NFS has historically had correctness issues on older NFS versions (NFSv2/v3) that were partially resolved in NFSv4.1 with pNFS.

---

## Design Options

### Option A — NFS Mount (zero code, operational risk)

The matching host exports `market.persistence.event-log-dir` over NFSv4. The session and audit hosts mount it read-only. Chronicle Queue tailers open files via the mounted path. No code changes required.

**Pros:** zero implementation cost; consistent with existing Chronicle Queue tailer code paths.

**Cons:** adds an NFS mount as a production dependency; mount unavailability blocks session recovery; NFSv4 is required; performance degrades on high-latency network links; Chronicle Queue's NFS behaviour is undocumented and may have corner cases with mmap; couples storage infrastructure of the matching host to the availability of the session host's recovery path.

### Option B — EventLogRelayServer (recommended for v1)

The matching layer hosts a dedicated `EventLogRelayServer` component (a light background thread) that:
1. Opens a Chronicle Queue tailer on the local event log.
2. Accepts point-to-point TCP or Aeron connections from session/audit consumers.
3. On connection, receives a (shardId, startPosition) request.
4. Streams `MatchingEvent` entries from `startPosition` to current tail, then optionally transitions to live-tail mode.
5. The consumer (session catch-up or audit) reads entries from this stream using a transport abstraction identical to `ChronicleQueueTailer` at the interface level.

This follows the same architectural pattern as the `BookChangedLogTransport` relay used for market data in Topology B.

**Transport choice for the relay:** TCP socket (already in the tech stack as `SocketTransport`) is simpler for point-to-point catch-up than Aeron MDC. Each consumer connects individually and specifies its own start position, so multicast is not useful here — replay positions differ per consumer. Aeron IPC/unicast could also be used if Aeron is already deployed for live event delivery.

**Configuration:**
- `market.persistence.event-log-relay.host` — hostname of the matching layer host (Topology C only)
- `market.persistence.event-log-relay.port` — TCP port the `EventLogRelayServer` listens on
- `market.persistence.event-log-relay.connect-timeout-ms` — connection timeout for consumers

**Failure behaviour:**
- If the relay is unavailable at session restart: session layer logs WARN and retries with exponential backoff; `RecoveryHealthIndicator` stays PENDING; Logon requests remain gated.
- If the relay stream is interrupted mid-catch-up: consumer reconnects, re-sends startPosition (its watermark value), and resumes. The relay is stateless — it serves from any position on reconnect.

**Why not Aeron MDC (synthesis suggestion)?** Aeron MDC (Multi-Destination Cast) is designed for one-to-many broadcast at a single position. Catch-up replay inherently needs per-consumer positioning: each consumer has a different `startPosition` (its watermark). Point-to-point TCP or Aeron unicast is the correct topology for this use case.

### Option C — Aeron Archive (cleanest, requires new dependency)

Replace the Chronicle Queue event log with an Aeron publication backed by Aeron Archive. Aeron Archive persists the publication on the matching host and serves replay requests via the Aeron Archive protocol to any subscriber, at any historical position, over the network.

**Pros:** solves the problem completely; live delivery and catch-up are the same Aeron subscription (different start positions); battle-tested at high throughput; multiple consumers with independent positions natively supported.

**Cons:** requires adding Aeron Archive as a production dependency (`io.aeron:aeron-archive`); Aeron Archive has a dedicated Archive Conductor thread, a recording descriptor store, and its own configuration surface; it replaces Chronicle Queue for the event log (migration or dual-write path required); implementation complexity is materially higher than Option B; v1 scope is unclear since Chronicle Queue is already chosen for all other logs.

---

## Recommendation

**Adopt Option B for v1.** The `EventLogRelayServer` is the correct architectural choice because:

1. It follows the existing design pattern: the matching layer already acts as a relay for `BookChanged` events (both primary and standby tail the same Chronicle Queue or Aeron stream). Adding an `EventLogRelayServer` is consistent with this pattern.
2. It requires no new major dependencies (TCP transport is already in the stack).
3. It is stateless on the server side — the relay simply reads from the Chronicle Queue and forwards; it carries no consumer state.
4. It works cleanly with multiple session layer instances (important for Topology C where multiple session processes may run in parallel on different hosts, each needing to catch up independently).

**Option A (NFS)** may be used as a Topology C deployment shortcut if the operational team is comfortable managing NFS mounts, but it should be documented explicitly as an unsupported configuration rather than as the default.

**Option C (Aeron Archive)** is the ideal long-term architecture if the system moves to Aeron-first persistence, but it is out of scope for v1.

### Concrete changes needed

| File | Change |
|------|--------|
| `feature/009-persistence/requirements.md` | Add Rule P-18: in Topology C, the matching layer hosts an `EventLogRelayServer` that serves event log entries over point-to-point TCP (or Aeron unicast); session layer and audit consumer use `EventLogRelayTransport` instead of a local `ChronicleQueueTailer`; add config keys |
| `feature/009-persistence/requirements.md` | Add AC-P-18a (relay serves from arbitrary start position), AC-P-18b (relay reconnect resumes from consumer watermark), AC-P-18c (relay unavailability blocks recovery, not bypasses it) |
| `feature/009-persistence/design.md` | Add "Topology C: Event Log Relay" section to the Event Log Lifecycle section documenting the relay server design |
| `feature/014-session-ha/requirements.md` | Update SL-03 to note: "In Topology C, catch-up reads from `EventLogRelayServer` via `EventLogRelayTransport`; in Topology B catch-up reads the local Chronicle Queue tailer directly" |
| `docs/system-design/system/architecture.md` | Add a note to §3.12 (Session Layer Recovery) that in Topology C the event log catch-up uses `EventLogRelayServer` |
