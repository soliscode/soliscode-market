# Decision 033 — Market-Data Fan-Out Off the Matching Thread (MD Event Pump)

## Decision

All `MatchingEventListener` fan-out in primary roles moves off the matching-dispatch thread onto a dedicated single-threaded **MD event pump**. The matching thread's market-data work shrinks to the ADR-007 model — *claim a pooled buffer/envelope, populate it, enqueue it* — for **all five** matching-event types (`BookChanged`, `BookDelta`, `Trade`, `SecurityState`, `SystemEvent`), not just depth snapshots. The pump drains a single SPSC event channel in emission order, drives the `MatchingEventBroker` as its **sole driver**, runs the FIX initial-snapshot drain, and recycles buffers back to their pools.

Layer Isolation Law #4 (*"Market data and audit layers are consumers of events only; they cannot affect the matching hot path"*) and anti-pattern #2 (*"Allow non-critical work to block or slow matching"*) stand **unamended**. The T-0110/T-0111 synchronous fan-out — which made every listener's latency part of matching latency — is reverted as an unsanctioned deviation; this ADR records the conforming design it is replaced with.

### Thread placement per listener

| Listener | Pre-T-0143 (T-0110/T-0111) | Post-T-0143 |
|----------|---------------------------|-------------|
| `DepthCacheUpdater` | matching-dispatch thread | MD event pump thread (primaries); relay-drain thread (B/C standby — unchanged) |
| `MdFixAcceptorBridge` | matching-dispatch thread **and** `md-snapshot-delivery` thread (two drivers — see Consequences) | MD event pump thread only (fan-out **and** initial-snapshot drain) |
| `MdSbeEventDispatcher` | matching-dispatch thread | MD event pump thread |
| `RelayMatchingEventPublisher` | matching-dispatch thread (Chronicle/Aeron publication writes on the matching thread) | MD event pump thread |

No listener remains on the matching-dispatch thread. The relay publisher was evaluated for an on-thread correctness requirement and none exists: durability in Topology B/C comes from the event log (`EventLogWriter`, Rule P-04, written by the matching thread before routing — unchanged), not from the relay channel. The relay is a live feed with catch-up (Chronicle `tailFromStart`, Aeron Archive replay per ADR-013/ADR-027); ordering is preserved by the single pump thread plus per-instrument sequence numbers; failover convergence is unaffected by the added single-queue hop.

## Options Considered

| Option | Description | Rejected reason |
|--------|-------------|-----------------|
| **Keep sync fan-out, amend Law #4 with a latency budget** | Document a bounded per-listener budget and measure it | The on-thread work is not intrinsically bounded: `MdFixEventDispatcher` performs per-plugin FIX body encodes and per-subscriber frame offers — cost grows with plugin and subscriber count. A "budget" that scales with subscriber count is not a budget. Also leaves both pre-existing races (below) in place |
| **Hybrid: relay publisher on-thread, MD consumers off-thread** | Treat HA relay as latency-critical | Inverts the actual costs — the relay publisher does encode + Chronicle/Aeron publication writes, the most expensive single listener. No correctness requirement pins it to the matching thread (durability is the event log's job). A hybrid also needs two drivers for one broker, recreating the single-driver conflict T-0111 fixed |
| **Per-listener queues (one SPSC per listener)** | Each listener gets its own handoff queue | N copies of every event; cross-listener ordering lost (`DepthCacheUpdater` must apply before `MdFixAcceptorBridge` reads the cache — the broker's registration-order contract); N queues to size and monitor |
| **Reuse the two existing buffer queues + a third for primitives** | Keep `bookChangedQueue`/`bookDeltaQueue`, add a trade/state queue | Cross-queue draining loses total order between snapshots and deltas of the same instrument (DepthCache would need seq-guards) and between trades and the book events that reflect them. Three queues, three lifecycles |
| **Single MD event channel (chosen)** | One SPSC queue of pooled tagged envelopes; book events carry the pooled buffer by ownership transfer; primitive events ride in envelope fields | Exact emission order preserved end-to-end; one owner per buffer at any instant (fixes the recycle race); one queue to size; the matching thread's cost is one envelope claim + field writes + one `offer` per event |

## Consequences

**Matching-thread cost per MD event** drops from *fan-out cost (depth-cache apply + per-plugin FIX/SBE encodes + per-subscriber frame offers + relay-channel publication)* to *envelope claim + populate + SPSC offer* — constant, allocation-free, and independent of subscriber, plugin, and relay configuration. A slow or misbehaving listener can no longer stall matching; the failure domain becomes the MD channel's backpressure policy (below).

**Single-driver invariant restored, including the initial-snapshot drain.** Pre-T-0143 the single-threaded `MdFixEventDispatcher` was invoked from two threads: broker fan-out on the matching thread and `drainPendingInitialSnapshots` on the `md-snapshot-delivery` thread — the subscribe ↔ delivery race diagnosed under T-0140. Post-T-0143 the pump performs both on one thread; `MarketDataArtioAcceptor` no longer spawns a snapshot-delivery thread, and the bridge's pending-snapshot wakeup unparks the pump instead. This removes one of T-0140's two failure modes by construction (T-0140's convergence/sequencing design remains open and unchanged in scope).

**Two pre-existing defects fixed by construction:**

1. *Recycle-during-fan-out race*: the old code enqueued a `BookChangedBuffer` for recycling **before** handing the same buffer to listeners; the consumer thread could release and a subsequent emission repopulate it mid-read. With ownership transfer through the channel, exactly one thread touches a buffer at a time.
2. *Topology A/B MD starvation after `book-changed-pool-size` emissions*: post-T-0111 the in-process `BookChangeConsumer` was wired with a `() -> null` source and a no-op releaser, so nothing drained `bookChangedQueue` or recycled buffers — after 256 (default) book emissions per shard the pool was exhausted and market data went permanently silent. Masked in tests because each context emits fewer events. The pump always drains and recycles.

**Backpressure / overflow policy.** Book events keep today's semantics: the producer-side `Transport.send` returns `false` when the channel cannot accept, and `InstrumentProcessor` releases the buffer and rolls back the sequence number (emission skipped, next emission supersedes). Because in-flight book events are bounded by the buffer pools, the channel is sized to `bookChangedPoolSize + bookDeltaPoolSize + primitive-event headroom`, so book events can never be dropped by the channel itself — only by pool exhaustion, exactly as today. Trade/SecurityState/SystemEvent events arrive via the void-returning listener slot; on channel overflow they are dropped with a counter and a rate-limited WARN (pre-T-0143 they could not be dropped, but only because they ran synchronously; a venue where the pump is thousands of events behind has already lost its MD timeliness budget). The drop counter is exposed for observability.

**Ordering.** A single channel drained by a single thread preserves exact emission order across all five event types — strictly stronger than the rejected multi-queue options and identical to the pre-T-0143 listener-observed order. The relay frame stream and the FIX/SBE feeds therefore see the same inter-type ordering as before.

**Latency shape.** MD publication gains one SPSC hop (~hundreds of ns quiescent; bounded by pump backlog under burst). Market data is explicitly off the execution SLO (goals-and-constraints.md goal 6), so this trades MD propagation latency — still microseconds-scale — for matching determinism. The relay/standby path gains the same hop on the primary side only.

**Recovery replay.** During matching-layer recovery the replayed commands emit MD events into the channel exactly as live commands do; the pump (started at context wiring, before the matching threads) drains them and rebuilds the depth cache. If replay outruns the pump, book emissions skip via the existing pool-exhaustion path and the next live emission supersedes — the same behaviour the recycling consumer provided pre-T-0143.

**Standby unchanged.** In Topology B/C standby the relay-drain thread remains the broker's sole driver; there is no matching thread and no channel in that role.

## Implementation

- `MdEvent` + `MdEventChannel` in `market-marketdata`: pooled tagged envelopes over one `SpscArrayQueue`. The channel exposes (a) two `Transport` facades (`bookChangedTransport()`, `bookDeltaTransport()`) so `InstrumentProcessor`'s existing transport fields and send/rollback logic are reused unchanged, and (b) a producer-side `MatchingEventListener` for the trade/state/system bridges, so `InstrumentProcessor`'s listener slot wiring is also unchanged.
- `MdEventPump` in `market-marketdata` (replaces `BookChangeConsumer`): drains the channel → drives the broker → releases buffers/envelopes → runs `drainPendingInitialSnapshots()` (lease-gated) → observability sink offer + standby lag check. Sole broker driver in primaries; `PollIdle` idling with an unpark hook for subscribe wakes.
- `InstrumentProcessor` (`market-matching`): the two post-send synchronous listener invocations are deleted; emission sites end at the transport send. No other hot-path change.
- Wiring (`market-app`): `MdEventChannel` bean replaces the `bookChangedQueue`/`bookDeltaQueue` beans in `TopologyAConfiguration`/`TopologyBCConfiguration`; `MatchingConfiguration` backs the processor transports with the channel facades and sets the listener slot to the channel producer; `MarketDataConfiguration` (and the B/C-primary variants) replace the `BookChangeConsumer` bean/thread with the pump wired to the broker and bridge.
- Perf guard (`market-perf-tests`): `MdFanOutIsolationIT` registers a deliberately slow listener (≫ the old per-event budget) on the broker and asserts matching-path command latency is statistically unchanged versus the no-listener baseline.

## Relationship to other decisions

- **ADR-007** — this decision generalises ADR-007's buffer-claim + enqueue model from depth snapshots to all matching-event types; ADR-007 is unchanged.
- **ADR-013 / ADR-027** — relay durability and failover semantics unchanged; only the thread publishing relay frames moves.
- **ADR-030 / Rule PLG-5/PLG-6** — plugin callbacks keep their isolation rules; they now run on the pump thread, so a violating plugin degrades MD only, never matching.
- **T-0140** — the subscribe/delivery race's two-driver mode is removed here; T-0140 retains the convergence-substrate and sequencing scope.
