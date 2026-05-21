# Component: Sequencer (market-sequencer)

> Sole authority on command ordering and durable command log ownership. Single-threaded per matching shard. No business logic — purely ordering, durability, and routing.

## Responsibilities

- Receive `MatchingCommand`s from the session layer via the inbound MPSC queue
- Assign a monotonically increasing sequence number to each command
- Append a `SequencedCommand` frame (sequence number header + original payload bytes, unmodified) to the durable Chronicle Queue log — the payload is treated as an opaque byte blob; no field is read from it
- In Topology A: embedded in-process; acts as a trivial counter with no separate thread and no durable log; `InProcessTransport` passes command references directly
- In Topology B/C: runs as a dedicated process; the log is the sole durable record of commands in arrival order

## What the Sequencer Does NOT Do

- **Inspect the command payload.** The sequencer is schema-agnostic. Command bytes are copied verbatim into the log frame; no field is read or interpreted. Changes to the `MatchingCommand` schema require no change to the sequencer.
- **Perform shard routing.** Routing to the correct sequencer instance is done by the session layer's `SessionDispatcher` at send time, based on the instrument-to-shard mapping in config. By the time a command arrives at a sequencer, it is already on the correct shard.
- Route events back to session threads (events flow directly from the matching layer to per-session SPSC queues)
- Participate in the matching-layer handoff protocol (it is not involved in lease acquisition or transfer)
- Buffer commands in memory beyond the log — the log itself is the buffer during handoff

## Component Breakdown

| Component | Responsibility |
|-----------|---------------|
| `SequencerProcessor` | Single-threaded event loop; drains inbound MPSC queue; assigns sequence numbers; appends to log |
| `SequencerLogWriter` | Wraps Chronicle Queue appender; writes `SequencedCommand` frames (header + original payload) |
| `SequencerLogTransport` | `Transport` implementation used by the matching layer to tail the sequencer log; both primary and standby instantiate one independently |
| `SequenceNumberStore` | Persists last-assigned sequence number to a metadata file; read on restart to resume from the correct position |

## Handoff Protocol (Topology B/C)

The sequencer is not involved in routing decisions. Both the active matching process and the standby tail `SequencerLogTransport` continuously. Which process is "active" (routes events to session SPSC queues) is determined by an external lease:

1. Operator (or watchdog) signals handoff at sequence N
2. Active matching process applies commands through N, releases lease, stops producing events
3. Standby matching process acquires lease, begins producing events from N+1
4. Old process restarts (after update) and resumes as standby from its log position

The sequencer continues appending during the entire handoff; there is no pause in command acceptance from the session layer's perspective beyond normal queue depth.

## Sequencer HA (Topology B/C)

If the sequencer process itself fails, its active-passive standby:
1. Reads `SequenceNumberStore` (or the log tail) to find the last assigned sequence number N
2. Resumes appending from N+1
3. Matching processes resume tailing from their last confirmed position

Because the sequencer has no order book state, failover is fast and straightforward.

## Key Classes

| Class | Package |
|-------|---------|
| `SequencerProcessor` | `com.soliscode.market.sequencer` |
| `SequencerLogWriter` | `com.soliscode.market.sequencer` |
| `SequencerLogTransport` | `com.soliscode.market.transport` |
| `SequenceNumberStore` | `com.soliscode.market.sequencer` |

## Module Dependencies

`market-sequencer` depends on `market-api` and `market-transport` only. It has no dependency on `market-session`, `market-matching`, or any Spring annotation. All Spring wiring is in `market-app`.
