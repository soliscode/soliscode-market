# Dive: T2-22 — Market Data HA Fencing Token Mechanism

> Review: 2026-03-18
> Issue: T2-22 — Market data HA fencing token mechanism has no rule ID or specification in Feature 013

---

## Issue Summary

The edge-case tables in Feature 013 (`requirements.md` and `design.md`) reference a "fencing token check" that prevents split-brain publishing when both primary and standby briefly hold the lease during a network partition. The component overview (`components/market-data/overview.md`) confirms that `SnapshotPublisher` calls `isHeld()` before each write, and `MarketDataLeaseHolder` exposes this method. But no formal rule governs the mechanism. Four things are unspecified:

1. What the "fencing token" is and how it is sourced
2. The precise check-before-write semantics (where in the call path does the check happen?)
3. What the stale-token holder does on detection (stop silently? send FIX Logout? close socket?)
4. The residual risk window and its accepted mitigation

---

## What Actually Exists (Current State)

From `components/market-data/overview.md`:

> `SnapshotPublisher` — checks `isHeld()` before each write in Topology B/C
> `MarketDataLeaseHolder` — owns `LeaseManager`; exposes `isHeld()`

From `design.md` edge cases:

> "Fencing token prevents both from writing to subscriber connections; the process with the stale token stops producing FIX messages"

From `requirements.md` edge cases:

> "Fencing token check prevents both from publishing; the stale-token holder stops sending FIX messages"

The implementation intent is clear: `SnapshotPublisher` calls `isHeld()` per write. This is a **lease-check-on-write** pattern, not a classical distributed fencing token. The terminology "fencing token" is used loosely; the actual mechanism is simpler and more appropriate for this context.

---

## How Similar Systems Handle This

### 1. Sequencer in this project (ADR-010)

The sequencer uses `market.sequencer.lease-check-on-write` (boolean, default true). Before each `appender.writeDocument()`, the sequencer calls `LeaseManager.isHeld()`. The residual risk — a GC pause or OS delay between the check and the actual socket/appender write — is accepted, mitigated by requiring ZGC on the sequencer process. ADR-010 formalised this in architecture §3.9 ("Known Residual Risks"). The market data HA equivalent is not yet formalised.

### 2. Chronicle/low-latency active-passive pairs

In Chronicle Queue-based active-passive pairs (the reference architecture this system derives from), the pattern is consistently: (a) lease held in etcd/ZooKeeper, (b) writer calls `lease.isHeld()` before writing, (c) writer stops on `false`. No monotonically-increasing fencing token number is threaded through the data messages, because the writer is both the token holder and the resource writer — there is no third party to check the token against.

### 3. Classical distributed fencing tokens (Kleppmann / ZooKeeper STONITH)

Martin Kleppmann's "fencing token" pattern (*Designing Data-Intensive Applications*, Chapter 8) applies when the protected resource is a **shared external service** (e.g., a database that can reject stale writes by checking the token against the latest grant epoch). The resource server rejects writes from the old primary once it has seen the new primary's higher-epoch token. This pattern **does not apply here**: each market data process has its own exclusive outbound subscriber TCP connections; there is no shared FIX session endpoint to check a token against.

### 4. Bloomberg / CME / Nasdaq market data HA

Production exchange market data HA typically prevents split-brain at a different layer:

- **Bloomberg B-PIPE**: A separate arbitration process controls which feed handler publishes; the old primary is forcibly disconnected by the arbitration service, not by self-detection.
- **CME MDP 3.0**: Uses sequence-number continuity. The new primary issues a `ChannelReset` message; subscribers detect old-primary stale messages because the sequence number jumps backward.
- **Nasdaq ITCH**: Gaps in sequence numbers indicate failover; subscribers use a gap-fill mechanism (SOUP) to resynchronise.

These approaches embed the fencing signal *in the protocol stream*. However, they are all snapshot + incremental-feed designs. This system is **snapshot-only** (Feature 006): every `MarketDataSnapshotFullRefresh` is a complete book state, so a subscriber receiving a stale snapshot followed by a fresh snapshot in rapid succession is not harmful — the later one supersedes the former. With the sequence number added in T1-1, subscribers can detect any gap. The fencing risk is therefore mild: at worst, one extra snapshot from the old primary before it detects `isHeld() == false`.

### 5. Raft / etcd fencing revision

etcd's lease mechanism provides a `revision` counter that increments on every lease grant. A true fencing token approach would thread this revision number through FIX messages so subscribers could reject messages from the old primary. This would require a non-standard FIX tag and adds significant complexity with no correctness benefit given the snapshot-only delivery model. Not recommended.

---

## Root Cause: Terminology Mismatch

The reviewer used "fencing token" in the Kleppmann/distributed-systems sense. What this system actually implements is a **pre-publish lease check**: the publisher checks its own lease state before each write. There is no token number, no resource-side validation, and no protocol-level signal. The phrase "fencing token" is misleading in this context.

The correct terminology for this design is: **pre-publish lease check** — analogous to the sequencer's `lease-check-on-write`.

---

## Recommendation

**Do not add a classical fencing token number or modify the FIX message format.** The `isHeld()` pre-publish check is the correct and sufficient mechanism. Formalise it by adding Rule 4 to Feature 013, which specifies:

1. **Mechanism name and analogy**: "pre-publish lease check" (analogous to the sequencer's `lease-check-on-write` per ADR-010)
2. **Where the check occurs**: inside `SnapshotPublisher`, before each call that writes a FIX message to any subscriber session
3. **On `isHeld() == false`**: suppress the write; log WARN (`"SnapshotPublisher: lease no longer held — suspending FIX publication"`); do **not** send FIX Logout (the FIX session layer handles session termination on TCP/keepalive failure independently)
4. **Topology A**: no lease exists; check is skipped; not applicable
5. **Residual risk**: GC pause or OS scheduling delay between `isHeld()` call and socket write can allow one additional FIX message from the stale primary; accepted mitigation is ZGC on the market data process (same mitigation as ADR-010 for the sequencer)

### Rule text (Rule 4 — Pre-Publish Lease Check)

> In Topology B/C, `SnapshotPublisher` checks `MarketDataLeaseHolder.isHeld()` before writing each `MarketDataSnapshotFullRefresh` to any subscriber session (MDA-17). If the lease is no longer held, the write is suppressed and no FIX `Logout` is sent by `SnapshotPublisher`; FIX session termination is handled by the FIX session layer independently. A `WARN` is logged. Topology A has no lease; the check is skipped.
>
> **Residual risk:** A JVM GC pause or OS scheduling delay between the `isHeld()` check and the underlying socket write can allow one additional FIX message from a stale primary after the new primary has acquired the lease. The accepted mitigation is ZGC with sub-millisecond pause targets on the market data process (the same residual risk and mitigation as ADR-010 for the sequencer). A subscriber receiving a stale snapshot immediately followed by a current snapshot will see no data corruption — the later full-refresh supersedes the former. With the `RptSeq` sequence number added in T1-1, sophisticated subscribers can detect any gap.

### New ACs

- **AC-MDA-18**: In Topology B/C, `SnapshotPublisher` calls `isHeld()` before each FIX write; if false, write is suppressed, no FIX Logout sent by `SnapshotPublisher`, and WARN is logged | Unit
- **AC-MDA-19**: Under a network partition where both processes briefly hold the lease, the former primary stops publishing within one etcd keepalive check interval; subscriber receives no duplicate book state (at most one extra snapshot that is superseded by the next full-refresh) | Integration

### Edge-case table updates

Update both edge-case rows in `requirements.md` and `design.md` to replace the ambiguous "Fencing token check prevents both from publishing" with "Rule MDA-17 (pre-publish `isHeld()` check) prevents the stale-lease holder from publishing; at most one FIX message may be written during the residual GC-pause window; accepted (see Rule 4)".

### Component overview update

Update the `SnapshotPublisher` row in `components/market-data/overview.md` to reference Rule MDA-17 explicitly.

---

## Files to Modify

| File | Change |
|------|--------|
| `docs/system-design/features/013-marketdata-ha/requirements.md` | Add Rule 4; add AC-MDA-18, AC-MDA-19; update edge-case table row |
| `docs/system-design/features/013-marketdata-ha/design.md` | Update edge-case table row to reference Rule MDA-17; add residual-risk note to Implementation Approach |
| `docs/system-design/components/market-data/overview.md` | Update `SnapshotPublisher` row to reference Rule MDA-17 |
