# Decision 007 — Market Data

## Decision

Market data is served on a **separate port** from order entry. Market depth is a **server-wide configuration setting** (`market.market-data.depth`); per-subscriber depth (FIX tag 264 `MarketDepth` in `MarketDataRequest`) is acknowledged but ignored.

## Consequences

- Market data subscribers connect to a different port than order entry participants; they are separate FIX sessions.
- The `BookChanged` event carries up to `depth` price levels per side. Since `depth` is fixed at startup, each instrument maintains a pool of pre-allocated `DirectBuffer`s sized to `16 + depth × 32` bytes (16-byte fixed header: 8-byte sequence number + 4-byte instrument identity + 1-byte bid count + 1-byte ask count + 2-byte padding) — no per-event allocation on the matching thread. The matching thread claims a buffer from the pool, writes the depth snapshot, and enqueues the buffer reference; the market-data consumer releases the buffer back to the pool after reading. Pool size is configurable (`market.market-data.pool-size`, default: 4).
- After each book-changing operation, the instrument processor iterates the top `depth` entries from both sides of the book (O(depth) traversal) and writes them into the claimed buffer before enqueuing to the off-critical-path queue.
- The pool (not a single-slot swap-pointer model) is used specifically to preserve every event in FIFO order, which is required by the incremental market data feed (Feature 026). The same per-instrument queue carries both `BookChanged` (full snapshot) and `BookDelta` (per-level delta) events distinguished by a one-byte type prefix; FIFO ordering ensures `RptSeq` continuity across both event types.
- All subscribers receive the same depth view; there is no per-subscriber filtering in the market-data layer.
- The depth cache maintains the current top-N bid and ask levels per instrument; updated on each `BookChanged` or `BookDelta` event; used to build snapshots for new subscribers and after reconnects.

## Rationale

A separate market data port decouples data consumers from order-entry sessions and aligns with common exchange practice. A single server-wide depth setting keeps the `BookChanged` wire format fixed-size, the matching thread's traversal bounded (O(depth) where depth is typically 1–10), and the depth cache uniform across all subscribers. Per-subscriber depth would require publishing full-book data and filtering per-subscriber in the market-data layer, increasing complexity and wasting bandwidth for large books.

## Implementation

- Market data acceptor: separate QuickFIX/J acceptor instance on port `market.market-data.port`
- Depth cache: `LongHashMap<DepthCache>` keyed on instrument identity; `DepthCache` holds N bid and N ask levels
- BookChanged buffer: pool of pre-allocated `DirectBuffer`s per instrument, sized at startup; pool and queue both `SpscArrayQueue` (JCTools)
- Snapshot body encoded once per book change; I/O thread pool fans out pre-encoded bytes with per-session FIX framing
- Subscriber-level coalescing at the I/O thread layer; copy-into-slot model with per-subscriber slow-consumer counter
- Multi-process scaling (Topology B/C only): fan-out relay tree; primary encodes once and publishes to stateless relay processes via Chronicle Queue (co-located) or TCP (cross-host); not used in Topology A
- See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) for class names (`BookChangeConsumer`, `DepthCache`, `MarketDataAcceptor`, `SubscriptionRegistry`, `SnapshotEncoder`).
- See [../../features/006-market-data/design.md](../../features/006-market-data/design.md) for full snapshot feed design details.
- See [../../features/026-incremental-market-data/design.md](../../features/026-incremental-market-data/design.md) for the incremental feed (`BookDelta` events, `35=X` encoding, typed queue, relay `DELTA` frame).