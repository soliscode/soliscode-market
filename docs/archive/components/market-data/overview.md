# Component: Market Data (market-marketdata)

> Broadcasts configurable-depth order book snapshots to FIX subscribers on a separate port from order entry. In Topology B/C, runs in an active-passive warm-standby configuration with a current `DepthCache` at the time of promotion.

## Responsibilities

- Accept FIX subscriber connections on a dedicated port (separate from order-entry sessions); acceptor started only when the market data lease is held
- Tail `BookChanged` events from the matching layer (Chronicle Queue in Topology B; Aeron multicast in Topology C; in-memory queue in Topology A)
- Maintain a live `DepthCache` of the current top-N bid and ask levels per instrument in both primary and standby roles
- Track which instruments each subscriber session has requested
- Publish `MarketDataSnapshotFullRefresh` (MsgType=W) to active subscribers; suppressed in standby role
- Participate in warm-standby lease protocol (Topology B/C): hold lease in primary, suppress publishing in standby, start FIX acceptor on lease acquisition

## Component Breakdown

| Component | Responsibility |
|-----------|---------------|
| `BookChangeConsumer` | Tails `BookChanged` events via `BookChangedLogTransport`; updates `DepthCache`; triggers `SnapshotPublisher`; active in both primary and standby roles |
| `BookChangedLogTransport` | Chronicle Queue tailer (Topology B) or Aeron subscriber (Topology C); delivers `BookChanged` events to `BookChangeConsumer` |
| `DepthCache` | Maintains top-N bid and ask levels per instrument; updated continuously in both primary and standby roles |
| `MarketDataAcceptor` | Separate QuickFIX/J acceptor on port `market.market-data.port`; started only when lease is acquired |
| `SubscriptionRegistry` | Tracks which instruments each subscriber session has requested; rebuilt organically on reconnect |
| `SnapshotPublisher` | Sends `MarketDataSnapshotFullRefresh` with up to `depth` bid and ask `NoMDEntries` groups; checks `isHeld()` before each write in Topology B/C |
| `MarketDataLeaseHolder` | In Topology B/C: owns `LeaseManager` (lease key `market/marketdata/lease`); heartbeats; exposes `isHeld()` |

## Key Classes

See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) §2 (market-marketdata).

## Depth Configuration

Market depth is a server-wide setting (`market.market-data.depth`). All subscribers receive the same depth view. FIX tag 264 (`MarketDepth`) in `MarketDataRequest` is acknowledged but ignored. See [../../system/decisions/007-market-data.md](../../system/decisions/007-market-data.md) for rationale.

## BookChanged Event Format

See [../../system/api-contracts.md](../../system/api-contracts.md) §4 for the `BookChanged` event field table. Since `depth` is fixed at startup, each instrument maintains a pool of pre-allocated `DirectBuffer`s sized to `8 + depth × 32` bytes — no per-event allocation on the matching thread. The matching thread claims a buffer, writes the depth snapshot, and enqueues the reference; `BookChangeConsumer` releases the buffer back to the pool after reading. See [../../features/006-market-data/design.md](../../features/006-market-data/design.md) for the full buffer pool ownership protocol.
