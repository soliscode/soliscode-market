# Dive: T1-9 — Standby Event Log Write Path and Topology C Relay Server

## Issue Summary

The design contains two related gaps around what the standby matching process does with the event log and how the `EventLogRelayServer` in Topology C is supposed to work:

1. **The standby event log write path is unspecified.** The rules say the standby routes events to a null sink, but ADR-013 implies both primary and standby have "the full event log accessible locally." If the standby truly writes no events to disk, there is an event log gap on every failover — fills processed during the failover window vanish from the audit trail and the session layer can never deliver execution reports for them.

2. **The Topology C relay on the standby is a no-op.** `EventLogRelayServer` on the standby machine has no local event log to serve if the standby never writes events. The statement in ADR-013 that "there is no failover window during which the relay is unavailable" is only true if the standby has a live event log replica — which the current rules do not provide.

---

## The Contradiction in the Design Documents

**Documents saying the standby routes events to a null sink (no event log writes):**

- **Feature 009, Rule P-11**: *"routes all produced events to a null sink until it acquires the matching-layer lease"*
- **Feature 012, Rule 1 (HA-01)**: *"routes all produced events to a null sink until it acquires the matching-layer lease"*
- **Feature 009, Rule P-03** (second write site): *"The standby never writes WatermarkStore during standby operation — the disk watermark reflects the old primary's last write"*

**Documents implying both primary and standby have a live event log:**

- **ADR-013**: *"Both primary and standby run EventLogRelayServer on startup. Both have the full event log accessible locally (both tail the sequencer log from startup). On failover, the new primary writes its relay address… The relay is never dark during a failover window."*

The phrase "full event log accessible locally" in ADR-013 cannot be reconciled with "routes all produced events to a null sink" in the rules. If events go to a null sink, the event log on the standby host is either empty (fresh deployment) or stale (ending at whatever position the process last held the primary role). The relay on the standby serves a log that stops at the moment the process became a standby. The ADR-013 goal — *"the relay is never dark during a failover window"* — is **unreachable under the current null-sink rule** in multi-machine Topology C.

---

## The Event Log Gap on Failover

**Timeline of an unplanned failover:**

| Instant | Event |
|---------|-------|
| t=0 | Old primary running; last event log write = position X; last applied command = M |
| t=0 | Old primary CRASHES |
| t=0 to t=TTL | Sequencer continues appending commands M+1…M+K (submitted by session layer) |
| t=0 to t=TTL | Standby applies M+1…M+K in-memory; events routed to null sink; event log untouched |
| t=TTL | Standby acquires lease; writes `WatermarkStore = { lastApplied=M+K, safePos=X }`; opens SPSC endpoint |
| t=TTL+ | New primary processes M+K+1 onward; writes events to event log starting at position X+1 |

**What is in the event log after failover:**
- Positions 1…X: events from the old primary (commands 1…M)
- Events for commands M+1…M+K: **absent**
- Events for commands M+K+1+: written by new primary from position X+1 onward

Note: with `eventLogTail == X == safePos` at promotion time, Rule P-19b emits no RECOVERY_FENCE (only emitted when `tail > safePos`). The new primary simply starts writing new events at X+1. But events for commands M+1…M+K — applied in-memory by the standby and discarded to the null sink — are permanently absent.

**Impact on session layer catch-up:**

The session layer reconnects to the new primary's relay. Its watermark is ≤ X. It replays from that watermark position, processes events up to X, then sees events for command M+K+1 onward at positions X+1+. Events for commands M+1…M+K are absent from the log. The session layer cannot deliver execution reports for any fill, cancellation, or rejection that occurred during the failover window.

For any order matched during the failover window:
- The matching engine has the correct filled state in memory
- The session layer has no record of the fills
- The client receives no execution report
- The order appears stuck at New or PartiallyFilled status indefinitely

**Regulatory implication:** Under MiFID II and CAT, every matched trade must appear in the audit trail. Events for trades matched by the standby during the failover window are absent from the event log — a regulatory compliance gap for production deployments.

**HA-05 saves the RECOVERY_FENCE calculation but not the fill gap.** The promotion-time WatermarkStore write correctly sets `safePos = X` (the current event log tail), preventing RECOVERY_FENCE from misclassifying M+1…M+K events as orphans — but only because those events were never written in the first place. The guard works, but the fills are still missing.

---

## The Topology C Relay on the Standby

In Topology C, primary and standby are on **different machines** with independent filesystems. The standby machine's event log directory is either:

- **Empty** (process has always been a standby), or
- **Stale** (ending at whatever position it last wrote before it was demoted in a previous rotation)

In neither case does the standby have the full current event log. The `EventLogRelayServer` it starts has nothing current to serve.

**At failover in Topology C:**

1. Old primary (Host A) crashes. Its relay becomes unreachable.
2. New primary (Host B, formerly standby) writes its address to etcd key `/market/{shard}/relay-address` and opens its relay socket.
3. Session layer connects to Host B's relay. Sends its watermark position (≤ X).
4. Host B's relay has an event log that is either empty or ends before X.
5. The consumer gets either an empty stream or stale events — neither enables correct catch-up.
6. `RecoveryHealthIndicator` stays PENDING; the Logon gate stays closed; new FIX connections cannot be accepted.

The stated ADR-013 consequence — *"The relay is never dark during a failover window"* — is met only in the trivial sense that the relay socket is open. It cannot serve the content consumers need.

---

## How Similar Systems Handle This

**Active-passive matching engines with event log HA (LMAX, FX venues):** The standard production pattern is that the standby applies commands from the sequencer log and *also writes its own event log replica* to its local disk. The matching engine is deterministic; the same command sequence produces byte-identical events on both hosts. On promotion, the new primary's relay serves a complete local event log. No gap. This is the most common pattern at production venues.

**Active-active with synchronous commit (clearing/settlement systems):** Both primary and standby apply every command and must both acknowledge before the primary responds. Zero gap but ~2× latency. Used only where absolute consistency is required.

**Chronicle Queue documentation** explicitly recommends that replicas maintain independent queue files. The intended Chronicle Queue HA pattern for multi-machine deployments is: one process is the writer (primary), all replicas maintain their own independent queue file (by applying the same commands). The command log (sequencer's Chronicle Queue) is the shared read-many log; each host's event log is its own write-one read-many log.

**Exchanges with explicit RPO disclosure (e.g., CBOE, Euronext):** Acknowledge that fills matched during a failover window (bounded by lease TTL) may require manual reconciliation. This is an accepted trade-off explicitly disclosed in exchange rules. It is incompatible with CAT and MiFID II completeness requirements.

---

## Root Cause

ADR-013 was written with the assumption that both processes maintain a full event log — "both tail the sequencer log from startup" was likely intended to mean "both apply commands and write events." The feature rules (Feature 009 P-11, Feature 012 Rule 1) subsequently specified "null sink" to emphasize that the standby does not route events to the session layer, without explicitly preserving the event log write. The two specifications diverged silently, with the rules winning over the ADR in terms of implementation guidance.

The HA-05 promotion-time `WatermarkStore` write was added later to fix the `RECOVERY_FENCE` edge case, but it does not and cannot close the fill gap — it only ensures the fence calculation is correct for events that *were* written.

---

## Recommendations

### Option A (Recommended): Standby writes its own event log replica

Amend Rule P-11 (Feature 009) and Rule 1 (Feature 012) to distinguish SPSC routing (null sink) from event log writing (active):

> The standby applies each command from the sequencer log, writes the resulting events to its **local event log** (same Chronicle Queue directory as the primary, on its own host), and routes the events to a `NullEventSink` for SPSC delivery. Events are NOT sent to session-layer SPSC queues while in standby role. Events ARE appended to the local event log while in standby role.

**Why this works:**

- The matching engine is deterministic. Primary and standby applying the same sequencer log produce byte-identical events. The standby's event log is a complete replica without any coordination or replication protocol.
- Chronicle Queue writes are memory-mapped (nanosecond-range latency). The standby already runs a full in-memory order book. Adding event log writes is the same I/O the primary already does — no new bottleneck.
- The `EventLogRelayServer` on the standby machine now has a live, complete event log to serve. ADR-013's relay-never-dark guarantee holds.

**On promotion, the behavior changes:**

| Field | Current behavior | After Option A |
|-------|-----------------|----------------|
| `safePos` in HA-05 write | `currentEventLogTail` = old primary's last write = X | `currentEventLogTail` = standby's own log tail (includes M+1…M+K events) |
| Session layer catch-up | Finds gap for M+1…M+K | Finds complete log; delivers all fills |
| Relay content | Empty or stale | Complete and current |

**HA-05 still required and correct.** The standby writes events to its event log but does NOT write `WatermarkStore` per-command (only the primary does). On promotion, the HA-05 write sets `safePos = standby's own currentEventLogTail`, which is now the tail including M+1…M+K events. No change to HA-05 logic — it already reads `currentEventLogTail` and uses it as `safePos`.

**RECOVERY_FENCE implications:** The standby's event log tail equals its `inMemoryLastApplied`'s safe position (because the standby writes all events). The HA-05 write sets `safePos = tail`, so `tail == safePos`, and Rule P-19b emits no RECOVERY_FENCE (clean boundary). This is correct and clean.

**Required document changes:**

| Document | Change |
|----------|--------|
| Feature 009, Rule P-11 | Replace "null sink" with "null *SPSC sink*; events ARE written to the local event log" |
| Feature 012, Rule 1 (HA-01, HA-05) | Same amendment; the WatermarkStore promotion note should clarify `safePos = standby's own event log tail` |
| ADR-013, Consequences | Replace "both have the full event log accessible locally (both tail the sequencer log from startup)" with "the standby writes events to its own local event log in standby mode (null SPSC sink, active disk write); the EventLogRelayServer on both processes tails their respective local event log" |
| Feature 009, Rule P-03 (second write site note) | Clarify that the standby's `currentEventLogTail` at promotion is its own complete replica tail, not the old primary's last write |

---

### Option B (Documented gap): Null sink with explicit RPO disclaimer

If the deployment context permits a bounded fill gap on failover, document it explicitly and remove the false ADR-013 guarantee:

> During the failover window (≤ `market.lease.etcd.ttl-seconds`, default 10 seconds), execution reports for orders matched by the standby while in standby role are not written to the event log. Session layer catch-up after failover cannot deliver fill reports for those orders. These fills are absent from the audit trail. In Topology C, the relay on the newly promoted primary serves only events from before the old primary crashed. Manual reconciliation is required for trades matched during the failover window.

Also remove from ADR-013: the claim that "the relay is never dark during a failover window" — replace with the accurate statement that the relay is available but serves only pre-crash history.

**This option is incompatible with MiFID II transaction reporting or CAT audit completeness requirements.** Only appropriate for venues with no such mandate.

---

## Decision

Given that this system explicitly includes audit (Feature 028) targeting CAT/MiFID II compliance, **Option A is the correct choice**. The standby should write events to its local event log in standby mode. This closes both the fill-gap and the Topology C relay gap with no new dependencies and minimal additional implementation complexity.

The key rule change is narrow: `NullEventSink` becomes `NullSpscSink` — the sink discards the SPSC routing but the `EventLogWriter` step still executes. The matching thread already runs both steps sequentially; only the routing step needs a guard on the lease state.
