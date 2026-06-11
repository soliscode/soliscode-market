# Market Data (market-marketdata) — Overview

> Responsibilities, boundaries, and interfaces for Market Data.

---

## 1. Responsibility

Broadcasts configurable-depth order book snapshots to FIX subscribers on a separate port from order entry. In Topology B/C, runs in an active-passive warm-standby configuration with a current `DepthCache` at the time of promotion.

**Design goal — reference implementation.** Beyond being high-performance and configurable, the market-data FIX implementation has a stated goal to be a *reference implementation* of the protocol — correct and spec-conformant across the supported dialects (FIX 4.4 and FIXT.1.1 / FIX 5.0 SP2, the latter via the F-038 plugin SPI), including application-sequencing / REPLAY recovery. Pragmatic shortcuts (e.g. a venue-dialect `35=BW`) are acceptable as interim steps, but spec deviations are tracked as conformance tasks (e.g. strict FIX 5.0 SP2 application sequencing), not left as silent quirks (see [constitution.md §1](../../system/constitution.md)).

## 2. Interfaces

### Provided

| Interface | Description |
|-----------|-------------|
| FIX `MarketDataSnapshotFullRefresh` (MsgType=W) | Published to active subscribers with up to `depth` bid and ask `NoMDEntries` groups |
| FIX subscriber acceptor | Dedicated port (separate from order-entry sessions) for market data connections |

### Consumed

| Interface | Provider | Description |
|-----------|----------|-------------|
| `BookChanged` events | Matching layer | Tailed via Chronicle Queue (Topology B), Aeron multicast (Topology C), or in-memory queue (Topology A) |
| Market data lease | External lease service | In Topology B/C: determines primary vs standby role |

## 3. Boundaries

- **Owns:** `DepthCache` (live top-N bid and ask levels per instrument), subscription tracking, market data FIX acceptor, depth snapshot publishing
- **Does not own:** Order book state (owned by matching layer), order entry FIX sessions, matching logic

## 4. Internal Structure

| Component | Responsibility |
|-----------|---------------|
| `BookChangeConsumer` | Tails `BookChanged` events via `BookChangedLogTransport`; updates `DepthCache`; triggers `SnapshotPublisher`; active in both primary and standby roles |
| `BookChangedLogTransport` | Chronicle Queue tailer (Topology B) or Aeron subscriber (Topology C); delivers `BookChanged` events to `BookChangeConsumer` |
| `DepthCache` | Maintains top-N bid and ask levels per instrument; updated continuously in both primary and standby roles |
| `MarketDataAcceptor` | Separate QuickFIX/J acceptor on port `market.market-data.port`; started only when lease is acquired |
| `SubscriptionRegistry` | Tracks which instruments each subscriber session has requested; rebuilt organically on reconnect |
| `SnapshotPublisher` | Sends `MarketDataSnapshotFullRefresh` with up to `depth` bid and ask `NoMDEntries` groups; checks `MarketDataLeaseHolder.isHeld()` before each write in Topology B/C (Feature 013 Rule 4 / MDA-18); suppresses write and logs WARN if lease is no longer held |
| `MarketDataLeaseHolder` | In Topology B/C: owns `LeaseManager` (lease key `market/market-data/lease`); heartbeats; exposes `isHeld()` |

## 5. Key Invariants

- Market depth is a server-wide setting (`market.market-data.depth`); all subscribers receive the same depth view; FIX tag 264 (`MarketDepth`) in `MarketDataRequest` is acknowledged but ignored. See [../../system/decisions/007-market-data.md](../../system/decisions/007-market-data.md) for rationale.
- In standby role: `DepthCache` is kept current but publishing is suppressed; FIX acceptor is started only on lease acquisition
- Since `depth` is fixed at startup, each instrument maintains a pool of pre-allocated `DirectBuffer`s. Buffer size depends on the enabled field groups:
  - Max buffer size (ORDER_COUNT disabled): `16 + depth × 32` bytes. Per depth level: bid_price (8 bytes) + bid_qty (8 bytes) + ask_price (8 bytes) + ask_qty (8 bytes) = 32 bytes.
  - Max buffer size (ORDER_COUNT enabled): `16 + depth × 40` bytes. Per depth level: bid_price (8 bytes) + bid_qty (8 bytes) + ask_price (8 bytes) + ask_qty (8 bytes) + bid_order_count (4 bytes) + ask_order_count (4 bytes) = 40 bytes (plus 0–4 bytes alignment padding when total order-count entries is odd, at most 4 bytes total).
  - The fixed header is 16 bytes: 8-byte sequence number (FIX tag 83 RptSeq) + 4-byte instrument identity + 1-byte bid count + 1-byte ask count + 2-byte padding, as specified in api-contracts.md.

  No per-event allocation occurs on the matching thread. The matching thread claims a buffer, writes the depth snapshot, and enqueues the reference; `BookChangeConsumer` releases the buffer back to the pool after reading. See [../../system/api-contracts.md](../../system/api-contracts.md) for authoritative field encoding details and [../../features/006-market-data/design.md](../../features/006-market-data/design.md) for the full buffer pool ownership protocol.

## 6. Dependencies

| Dependency | Type | Notes |
|-----------|------|-------|
| `market-api` | Compile | Domain types and interfaces |
| QuickFIX/J | Runtime | FIX market data acceptor |
| Chronicle Queue | Runtime | Topology B: tails `BookChanged` event log |
| Aeron | Runtime | Topology C: multicast `BookChanged` events |

---

**Key Classes:** See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) §2 (market-marketdata).

**BookChanged Event Format:** See [../../system/api-contracts.md](../../system/api-contracts.md) §4 for the `BookChanged` event field table.
