# ADR 042 — The market-data layer scales out: N active processes on slots, warm spares, sessions that survive a failover

**Status:** Accepted (2026-10-20), by the user, who set the requirements of T-0266 (#266). Built in
T-0266. It supersedes [ADR 041](041-aeron-cluster-matching.md)'s decided question 5 (market data
reads the output stream "with an etcd lease between its primary and standby") and, for the
orchestrated topologies on the matching cluster, [Feature 013](../../features/013-marketdata-ha/design.md)'s
primary/standby model. It amends [ADR 027](027-multi-machine-deployment-topology.md) (the
market-data roles of Topologies C, D and E). Topologies A and B are unchanged.

## Context

In an orchestrated deployment no matching event reached the market-data processes: the MD event
pump runs only inside a matching process, and the matching cluster's output stream (ADR 041 item 3)
carried order events only. ADR 041 planned one market-data primary and one standby, both reading
the output stream, an etcd lease saying which publishes. The constitution asks for more (N-07: the
session, matching and market-data layers scale independently), and the user set the requirements on
2026-10-20:

1. **Subscriber fan-out.** N active market-data processes; each reads every shard's output stream
   and holds every book. A process adds FIX subscriber capacity.
2. **N+1 shared warm spares**, following the streams all the time; a spare takes over a failed
   process's slot.
3. **One hostname, an L4 balancer, a port per slot**; participants are assigned slots in reference
   data.
4. **FIX market-data sessions survive a failover**, on the session layer's binding mechanism plus
   recorded state (the order-entry counterpart was T-0269, #269, ADR 043, which T-0513 removed: on a
   matching cluster an order-entry session now starts again at 1 after its gateway's loss,
   [ADR 056](056-gateways-read-state-back.md). Market-data sessions are as decided here).
5. **The SBE feed on lines A and B**, published by two of the actives, numbered from the stream.
6. **Automatic promotion** on process loss; an operator can bind by hand.
7. **The process counts in the manifest**, changed by a rolling apply; a scale-down that would
   leave a participant without its slot is refused.

## Decision

### 1. Market data in the output stream

Each member's processors write their market data — book snapshots and deltas, trades, trading
states, system events — to the shard's output stream as `OUT_MD` records (`ClusterMarketData`,
`MatchingEventCodec`'s encoding), on the service thread, allocation-free (a pooled buffer goes back
to its pool at once). A record carries its **market-data number**: the shard's own count of
market-data records, from 1, with no gaps, the same on every member, in the service snapshot. The
records are dropped while the stream is muted (start-up announcements, a migration's shadow), as
the events are.

A process that starts reads the stream from the record it first receives, not the stream's first,
and asks for the shard's books instead: `BOOK_REFRESH` (a token), in the log, makes every member
write each instrument's book and trading state, in instrument order, then an `OUT_REFRESHED` record
with the token. Until its own refresh has arrived from every shard, a process is not ready
(`MarketDataClusterFeed`, a condition of `VenueReadiness`).

A process the members were not started with (a scale-up) asks to be added to the output stream's
destinations first (`ADD_OUTPUT_DESTINATION`, in the log, in the service snapshot). The admin
broadcast does the same: a reader the writer does not reach registers its endpoint.

### 2. Slots and processes

The manifest's `marketData` section (`actives`, `spares`, `processBasePort`, `slotBasePort`, `sbe`)
gives `actives + spares` processes, numbered from 0 and placed on the hosts with the `market-data`
role in turn; process `n` is supervised as `market-data-<n>` and listens on `processBasePort + n`.
The layer replaces `market-data-primary` and `market-data-standby` (the validator refuses both
together) and needs a matching cluster.

The coordinator keeps each slot `0 … actives − 1` bound to a process (`MarketDataSlotBinder`, a tick
a second): a slot whose holder has stopped, restarted (its pid changed) or left the layer goes to a
ready process that holds none — its own number first, then the lowest — and never straight back to
the process just lost (a restarted one is a spare). Each binding is a compare-and-set in etcd
(`<prefix><region>/slots/<slot>`) and an audit record (`kind=market-data-slot-bind`). An operator
binds by hand: `POST /coordinator/v1/market-data/bind` or `orchestrator md-bind`; `GET
/coordinator/v1/market-data/slots` and `orchestrator md-slots` show them.

A process follows the bindings (`MarketDataSlots`) and serves its slot (`MarketDataSlotControl`):
its FIX acceptor is bound only while it holds one (unbound, its sessions disconnected, when it loses
it); it accepts a Logon only from a participant assigned to its slot (`market-data-slot` on the
participant's market-data session in reference data). A participant with no slot is refused.

### 3. The balancer

The venue ships no balancer. The operator's L4 balancer listens on `slotBasePort + s` for each slot
and forwards to the port of the process holding slot `s`. Only that process's port is open (the
others' acceptors are unbound), so a balancer that health-checks the backends' TCP ports and
forwards to the one that answers needs no knowledge of the bindings; one that is told them can read
`GET /coordinator/v1/market-data/slots`. A connection to a process that goes away is dropped; the
client connects again and reaches the slot's new holder. The system tests' `SlotForwarder` is such
a balancer.

### 4. Sessions that survive their process

Each participant's FIX session state is in etcd (`<prefix><region>/sessions/<CompID>`,
`MdSessionStates`): its last inbound sequence number, a checkpoint of its outbound one (every
second, from the live sessions; nothing is written per message), and its open `MarketDataRequest`s
(the raw messages, by `MDReqID`, written when one is made or cancelled). Every process keeps the
whole prefix in memory through a watch, so a spare has the record when the participant arrives.

The market-data engine runs in Artio's sole-library mode with outbound logging off. The engine
holds an accepted Logon until the library has acquired the session, so the library's acquire
handler (`MarketDataSlotControl.resume`) runs before the Logon is answered: a session recorded by
another process continues its inbound numbers from the record and its outbound ones from the
checkpoint plus `outbound-margin` (100 000 by default: above anything the old process can have
sent after its last checkpoint). The client, seeing the Logon above its expected number, asks for
the gap; Artio's `GapFiller` answers with a `SequenceReset-GapFill` (market-data messages are not
worth resending). When the session starts, the recorded requests are made again, each answered
with a snapshot. A Logon with `ResetSeqNumFlag=Y`, or one to the process that already holds the
session's numbers, starts afresh and drops what was recorded.

### 5. The SBE feed's lines

Shard streams cannot be merged into one order that every process agrees on, so each shard is a
channel of its own (`ClusterLineChannelBinding`): line A on `live-a`'s URI and line B on `live-b`'s,
stream ids `live-a-stream-id + 100 × shard` and `live-b-stream-id + 100 × shard`. A message's
sequence number is the market-data number of the record it comes from (the default plugin writes
one message per record), so the two lines number alike and a spare that takes a line over
continues it. The holder of slot 0 publishes line A, of slot 1 line B; the snapshot channel is
published by line A's holder only. Retransmission is not served in this mode (the TCP service is
not wired in production in any mode).

While a line's publisher is down, the messages of that window are on the other line only: a
subscriber arbitrating between A and B, as the F-037 convention has it, sees no gap and no repeat,
and each line's numbers go on from the stream's when its new publisher starts.

### 6. Scaling

A manifest applied with `roles: [market-data]` resizes the layer without touching the rest: its new
processes are deployed (and only they), its dropped processes are stopped, and the binder binds new
slots and removes dropped ones. A manifest that removes a slot still assigned to a participant (the
coordinator reads the assignments from the deployment's config overlay) is refused with
`manifest_invalid`, naming the participants; they are assigned other slots first, and their session
state follows them, being per participant.

### 7. Each process's resources

Market data is on in the layer's processes only: the resolver turns it on in them
(`market.artio.market-data.enabled`, `market.md-fix.enabled`, `market.md-sbe.enabled` with `sbe`),
and the overlay leaves it off for the others. Two of the layer's processes on one host share its
media driver, so each gets its own Artio library streams (`6000 + 4n` …) and SBE control-plane port
(`processBasePort + 100 + n`), and its own Aeron endpoints (`aeronBasePort + 2000 + 20n`).

## Consequences

- The hot path stays allocation-free with market data in the stream:
  `MatchingClusterMarketDataTest` measures the leader's service thread as T-0092's migration test
  measures the tap. Two allocations that only escape analysis had removed, in some compilations, are
  gone: `OrderBook.depthSnapshot`'s deque iterators and the latency taps' `ClOrdID` string.
- A slot's participants lose their connection when its holder fails and reconnect through the
  balancer; the outage is the binder's tick plus the reconnect (seconds).
- Sessions do not survive a failover for order entry; that is T-0269 (#269), which needs real
  resends rather than gap fills. *(T-0269 built that, and T-0513 removed it: ADR 056.)*
- The output stream carries more records; session-side consumers skip the market-data ones. The
  members' default replay ring is 32768 records of up to 1024 bytes (its memory unchanged).
- The coordinator binds slots while it holds the coordinator lease, or, as the orchestrator runs
  its coordinators today (nothing starts their lease), always; its writes are compare-and-sets, so
  two coordinators never both bind a slot.

## Alternatives considered

- **One primary and one standby with a lease** (ADR 041's decided question 5): does not scale out.
- **Instrument partitions** (each process a subset of the books): rejected by the user for fan-out;
  it would need the balancer to route by instrument.
- **Active-active without spares, clients reconnecting anywhere**: rejected by the user for slots
  with warm spares and per-slot ports.
- **Replicating the Artio session archive to the spare** for exact resends: the user chose recorded
  state with gap-filled resends; replication is what T-0269 needs for order entry.
- **A single SBE channel across shards**: impossible to number identically on two publishers
  without a deterministic merge of the shards' streams, which would couple their latencies.

## References

- [ADR 041](041-aeron-cluster-matching.md) — the matching cluster and its output stream
- [ADR 033](033-md-fanout-off-matching-thread.md) — the MD event pump this replaces in a
  cluster-fed process
- [Feature 013](../../features/013-marketdata-ha/design.md), [Feature 037](../../features/037-sbe-market-data-feed/design.md)
- T-0266 (#266); `MarketDataLayerSystemTest`,
  `ChaosScenariosNightlyTest#aMarketDataProcessCrashesTheSpareTakesItsSlotAndItsSessionsResume`,
  `MatchingClusterMarketDataTest`; T-0269 (#269)
