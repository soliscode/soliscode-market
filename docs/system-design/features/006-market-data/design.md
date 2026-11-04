# Feature 006 — Market Data: Design

## Summary

The market data layer consumes `BookChanged` events from the matching layer and publishes `MarketDataSnapshotFullRefresh` (MsgType=W) to FIX subscribers on a dedicated port. The architecture has three stages: (1) a per-instrument buffer pool transfers book snapshots from matching threads to a single market-data consumer thread without allocation; (2) the market-data thread updates the `DepthCache` and encodes the FIX snapshot body once into a shared buffer; (3) a configurable I/O thread pool fans out the pre-encoded snapshot to subscribers, with per-subscriber coalescing to handle slow consumers gracefully.

## Scope

**In scope:**
- Buffer pool ownership protocol (matching thread -> market-data thread)
- `BookChanged` trigger conditions and depth traversal
- `DepthCache` update logic
- Subscription lifecycle (`MarketDataRequest` V, subscribe/unsubscribe)
- Serialize-once snapshot encoding
- I/O thread pool fan-out with configurable thread count
- Subscriber-level coalescing for slow consumers
- Snapshot publishing -- `MarketDataSnapshotFullRefresh` (W) construction
- Slow consumer / pool-exhaustion handling
- Reconnect snapshot on re-subscribe
- Configurable field groups (`market.market-data.fields`)
- Incremental feed compatibility rationale
- Multi-process scaling via fan-out relay tree (Topology B/C only)
- Time-series database capture via pluggable `TimeSeriesSink` with three implementations (QuestDB, TimescaleDB, InfluxDB)

**Out of scope:**
- Warm-standby lease protocol for the market-data layer (see [../013-marketdata-ha/](../013-marketdata-ha/))
- FIX session-level details for the market-data acceptor (see [../005-fix-session/](../005-fix-session/))
- Per-subscriber depth filtering (not supported -- depth is server-wide per ADR-007)

## Derivation Notes

| Question | Decision | Rationale |
|----------|----------|-----------|
| Buffer ownership model | Pool of pre-allocated `DirectBuffer`s per instrument; matching thread claims, market-data thread releases | Eliminates allocation on matching thread; preserves every event in FIFO order; required for future incremental feed |
| Single-slot vs pool | Pool -- not single-slot | A single-slot (swap-pointer) model coalesces consecutive updates, making it impossible to reconstruct the sequence of book changes needed for a delta/incremental feed |
| Pool size | `market.market-data.pool-size` (default: 4, minimum: 2) | Typical latency between publish and release is sub-millisecond; 4 buffers absorbs bursts without wasting memory |
| Overflow policy | Non-blocking `offer`; if pool exhausted -> drop event, increment counter, log rate-limited warning | Matching thread must never block; slow consumers degrade gracefully; DepthCache is always current on next successful event |

**Pool-size vs. queue-capacity:** `market.market-data.pool-size` is the effective backpressure limit for the market-data subsystem; events are dropped at pool exhaustion (pool.poll() returns null), not at the BookChanged queue capacity. The BookChanged queue capacity (`market.market-data.queue-capacity`) bounds how many events can accumulate between matching thread publishes and market-data consumer polls; a full queue causes matching thread drops immediately at pool-claim time. In practice, pool exhaustion occurs before queue overflow because pool claims are more frequent than queue drains. Operators should size the pool to absorb the expected burst depth: `pool-size ≥ max expected back-to-back BookChanged events before the market-data consumer drains one buffer`.

**Pool-size as the primary drop point:** The `pool-size` is the effective backpressure limit. Events are dropped at pool exhaustion — when `pool.poll()` returns `null` — not when the `queue-capacity` is reached. The `queue-capacity` only affects the dispatch queue between the matching thread and the publisher thread; pool exhaustion is the primary and typical drop point. When tuning for dropped-event alerts, operators should monitor `market.data.book_changed.dropped` (incremented on pool exhaustion) and size `pool-size` accordingly. Increasing only `queue-capacity` without also increasing `pool-size` will not reduce drop rate under sustained back-pressure.
| BookChanged trigger | After every book-changing operation on the `InstrumentProcessor` | New resting limit order, cancel, fill that removes or reduces a resting order, stop trigger. **Exception:** `CancelAll` coalesces -- individual cancels suppress `BookChanged`; a single `BookChanged` is emitted per instrument after all cancels complete (see [Feature 008 design](../008-cancel-on-disconnect/design.md)) |
| Depth traversal | Sequential iteration on `SortedLongKeyMap` -- top `depth` entries per side; O(depth) | Bounded and predictable; cache-line-friendly array layout; no iterator allocation |
| DepthCache location | Market-data layer only | Matching layer writes only into `BookChanged` buffers; `DepthCache` is updated by `BookChangeConsumer` |
| Subscriber snapshot on subscribe | Sent immediately from `DepthCache` on first subscription | No need to wait for the next book change |
| Reconnect behaviour | `SubscriptionRegistry` entry cleared on session disconnect; client re-sends `MarketDataRequest`; snapshot sent immediately from `DepthCache` | Standard FIX reconnect flow; no server-side session state retained |
| Fan-out strategy | Serialize-once + I/O thread pool -- encode snapshot body once, fan out pre-encoded bytes via a small fixed I/O thread pool | Eliminates redundant per-subscriber FIX encoding; I/O parallelism reduces tail latency for later subscribers; thread count is bounded and configurable |
| Thread-per-subscriber vs pool | I/O thread pool (default: 1) -- not thread-per-subscriber | Thread-per-subscriber re-encodes N times, causes cross-core cache contention on `DepthCache`, and doesn't scale with subscriber count; a small pool achieves the same I/O parallelism without these costs |
| Subscription registry structure | Instrument-keyed: `Map<instrumentId, Session[]>` | The hot path is "iterate all subscribers for instrument X"; instrument-keyed optimises this at the expense of the cold subscribe/unsubscribe path |
| Subscriber coalescing | Copy-into-slot at the I/O thread level; each I/O thread maintains `pendingSnapshot[subscriberIndex][instrumentId]`; new snapshots overwrite unwritten previous ones | Eliminates wasted writes of stale snapshots; bounds memory per subscriber to one slot per instrument; avoids shared-buffer lifetime complexity |
| Coalescing vs reference counting | Copy into per-subscriber slot -- not reference counting on a shared buffer | A depth-10 snapshot is ~640 bytes; the copy cost is trivial; reference counting adds atomic operations and shared ownership complexity for negligible benefit at this message size |
| Multi-process scaling model | Fan-out relay tree -- primary encodes once, publishes to N relay processes via internal channel; each relay owns a subscriber partition, maintains a local read-only `DepthCache` copy (populated by periodic dump broadcasts), and handles FIX framing + socket I/O only | Encoding happens exactly once regardless of relay count; relays do not decode `BookChanged` events or re-encode snapshots; each relay's local `DepthCache` copy is necessary to serve subscription snapshots to newly connecting subscribers; avoids redundant encoding work across relay processes; standard fan-out pattern used by CME, LSE, Nasdaq |
| Relay initial state mechanism | Periodic primary-driven dump broadcast (`DUMP_BEGIN` / `DUMP_ENTRY*` / `DUMP_END`) on the existing unidirectional internal channel -- not an on-demand request/response | A request/response protocol requires a reverse channel (Chronicle Queue is append-only; adding a second queue adds complexity) and a relay-detection mechanism on the primary. A periodic broadcast keeps the channel strictly unidirectional, requires no primary-side state about relay connections, handles relay restarts transparently, and matches the CME MDP 3.0 snapshot-cycle pattern. Maximum subscriber wait equals one dump interval (default 5 s), which is acceptable for an infrastructure startup path. |
| Multi-process scaling vs alternatives | Relay tree -- not independent log-tailing consumers, not instrument sharding | Independent log-tailing consumers each redundantly decode events and perform full snapshot encoding; instrument sharding forces multi-homed subscribers and creates hot spots; relay tree scales subscriber count with encoding work done once on the primary, regardless of relay count |
| Relay internal channel | Chronicle Queue (shared memory) when co-located; TCP when cross-host | Chronicle Queue is already in the dependency set; provides zero-copy transfer between co-located processes; TCP fallback for geographic distribution |
| Relay topology applicability | Multi-process only (Topology B/C); not used in single-process mode (Topology A) | In Topology A, the I/O thread pool within a single process is sufficient; the relay layer adds no value when there is only one process |
| Configurable field groups | Startup-time configuration (`market.market-data.fields`); composed writer chain assembled once at initialization; no per-message branching | Field set is fixed for the lifetime of the process; the encoder writes the same fields in the same order on every invocation; zero runtime overhead vs. a hardcoded field set |
| Field group encoding strategy | Composed writer chain -- not strategy-per-combination | A list of field-writer functions assembled at startup; one indirect call per field per encode (~5 fields); avoids combinatorial explosion of strategy implementations; overhead is negligible compared to price formatting |
| Time-series sink placement | Off the market-data thread via SPSC queue to a dedicated sink thread | The market-data thread must not block on database writes; an async queue with drop-on-full policy guarantees zero impact on snapshot delivery latency |
| Sink backend pluggability | Spring Boot auto-configuration with `@ConditionalOnProperty` -- not a switch statement or service-loader | Only the selected database driver is loaded into memory; new backends are added as new Maven modules without modifying core code |
| Sink implementations | Three provided: QuestDB (ILP), TimescaleDB (JDBC), InfluxDB (HTTP) | Covers the three major open-source TSDB categories: JVM-native column store, PostgreSQL extension, purpose-built TSDB; QuestDB uniquely supports embedded in-process testing without Docker |
| Sink batching | `BatchingTimeSeriesSink` wrapper with count and time thresholds | Amortises per-write overhead (network round-trips, disk syncs); configurable trade-off between latency and throughput |

## Implementation Approach

### Buffer Pool Ownership Protocol

Each instrument has its own pair of queues:

- **BookChanged queue** (`SpscArrayQueue`): matching thread -> market-data thread; capacity = `market.market-data.queue-capacity` (default: 16)
- **Pool queue** (`SpscArrayQueue`): market-data thread -> matching thread (recycle path); capacity = `market.market-data.pool-size` (default: 4)

Pool queues in both directions are SPSC: there is exactly one matching thread and one market-data consumer thread per instrument.

#### Startup Initialisation

At startup, `market.market-data.pool-size` pre-allocated `DirectBuffer`s are created for each instrument and placed into the pool queue. Buffer size depends on enabled field groups: base size is `16 + depth × 32` bytes (DEPTH only); if `ORDER_COUNT` is enabled, each level adds 4 bytes per side for the order count (`16 + depth × 40`). The fixed 16-byte header comprises: 8-byte sequence number + 4-byte instrument identity + 1-byte bid count + 1-byte ask count + 2-byte padding. See [api-contracts.md](../../../../system/api-contracts.md) BookChanged format for the full field layout including alignment padding. The BookChanged queue starts empty.

#### Publish Path (Matching Thread)

After each book-changing operation on an `InstrumentProcessor`:

1. **Claim a buffer**: call `pool.poll()`.
   - If `null` (pool exhausted): increment the `market.data.book_changed.dropped` counter; log a rate-limited warning; **skip steps 2-3** (event is dropped).
2. **Write the depth snapshot** into the claimed buffer:
   - Instrument identity (int32)
   - Bid level count, ask level count (uint8 each)
   - 2 bytes padding
   - Bid prices and quantities (best-bid first, descending)
   - Ask prices and quantities (best-ask first, ascending)
   - The `InstrumentProcessor` traverses the `SortedLongKeyMap<PriceLevel>` using index-based iteration (no `Iterator` object allocated) to copy the top `depth` bid price levels (descending) and top `depth` ask price levels (ascending) into the pre-allocated `BookChanged` buffer.
3. **Enqueue the buffer reference**: call `bookChangedQueue.offer(buffer)`.
   - This is non-blocking; the queue capacity is large enough that this offer succeeds under normal conditions. If it fails (queue also full), call `pool.offer(buffer)` to return the buffer, increment the counter, and log as above.

#### Consume Path (Market-Data Thread)

On each iteration of the market-data event loop:

1. **Drain the BookChanged queue**: `while ((buf = bookChangedQueue.poll()) != null)`
2. For each buffer:
   a. Read instrument identity, bid count, ask count, bid levels, ask levels.
   b. Update `DepthCache` for this instrument.
   c. **Encode once**: call `snapshotEncoder.encode(instrumentId)` to serialize the `MarketDataSnapshotFullRefresh` body into a pre-allocated encode buffer (see Serialize-Once Encoding below).
   d. **Dispatch to I/O threads**: call `ioDispatcher.dispatch(instrumentId, encodedBody)` to copy the encoded bytes into each subscriber's pending slot (see I/O Thread Pool Fan-Out and Subscriber-Level Coalescing below).
   e. **Release the buffer**: call `pool.offer(buf)` to return it to the pool.

### BookChanged Trigger Conditions

The `InstrumentProcessor` publishes a `BookChanged` event after any operation that changes the top-`depth` levels of either side of the book:

| Operation | Always triggers? | Notes |
|-----------|-----------------|-------|
| New limit order resting in book | Yes | May add a new price level or increase aggregate quantity |
| Cancel of resting order | Yes | May remove a price level or reduce aggregate quantity |
| Fill (partial or full) on resting order | **Conditional** | Emitted only when the filled price level falls within the top-`depth` levels on that side. A fill exclusively at a level deeper than `depth` does not affect the published snapshot and does not produce a `BookChanged` event. Implementors must add a depth-range guard in the `BookChanged` emission logic (Rule D-08 depth-range guard). |
| Cancel/replace changing price or quantity | Yes | Equivalent to cancel + new order at matching layer |
| Stop order trigger (re-entry into book as market/limit) | Yes | Produces subsequent fill events which trigger separately |
| Market order fully matched (no residual) | Yes | Aggressive order consumes resting liquidity |
| IOC order (partial or full fill, then residual cancel) | Yes | Each fill triggers a `BookChanged`; if the IOC has a residual unfilled quantity after exhausting contra liquidity, the residual cancel triggers a further `BookChanged`. If the IOC fills completely with no residual, no cancel occurs and no additional `BookChanged` is emitted. |
| FOK order (full fill only) | Yes | All fill events trigger `BookChanged`; if no full fill is possible, no resting order is placed and no `BookChanged` is emitted (book unchanged) |
| SMP `CANCEL_RESTING` (same-firm wash trade prevention) | Yes | The resting order is removed from the book; triggers `BookChanged` as a regular cancel would |
| SMP `CANCEL_BOTH` | Yes | The resting order is removed from the book; triggers `BookChanged` as a regular cancel would. The aggressive order is also cancelled but the book is already changed by the resting removal — the `BookChanged` covers both effects |
| SMP `CANCEL_AGGRESSIVE` | No | Only the incoming aggressive order is cancelled; the book (resting orders) is unchanged, so no `BookChanged` is emitted |
| GTD/Day order expiry | Yes | A GTD order whose `ExpireDate`/`ExpireTime` has passed, or a Day order cancelled at market close, is removed from the book by the matching layer's expiry sweep. This removal changes the book's top-N levels identically to a cancel; a `BookChanged` is emitted. Cross-reference: Feature 002 Rule OT-4 (Day TIF expiry), Feature 009 Rule P-20 (GTD expiry on recovery). |

**CancelAll coalescing exception:** `CancelAll` does not appear in the trigger table above because it is not a simple per-cancel operation. Individual cancels within a `CancelAll` suppress their own `BookChanged` events; a single coalesced `BookChanged` is emitted per instrument after all cancels in the batch complete. This is the normative behaviour as stated in the Derivation Notes (see "BookChanged trigger" row) and architecture §3.5. See also [Feature 008 design](../008-cancel-on-disconnect/design.md) for the `CancelAll` lifecycle.

**Heartbeat for idle instruments:** instruments that receive no `BookChanged` events produce no outbound FIX messages. Subscribers that subscribe to an idle instrument receive a `MarketDataSnapshotFullRefresh` immediately on subscription (from `DepthCache`) but no further updates until the next book change. This is correct FIX 4.4 behaviour — `MarketDataSnapshotFullRefresh` is not a periodic heartbeat; subscribers must rely on the FIX session heartbeat (tag 108) to detect session liveness. The market data layer does not emit synthetic `MarketDataIncrementalRefresh` heartbeats for instruments with no activity.

**Emission cost on deep books:** each `BookChanged` publish requires traversing up to `depth` price levels on each side of the book to populate the buffer. The matching-thread cost scales as O(`depth` × `fills/sec`): at 10,000 fills/second and `depth=20`, the matching thread performs up to 200,000 price-level traversals per second solely for market-data population. For instruments with a large configured depth (e.g. `market.market-data.depth=20`), this traversal dominates the matching-thread publish path. The matching thread's pool-claim and buffer-write cost scales linearly with `depth`; operators should set `depth` to the minimum required by downstream consumers. The market-data thread's encode step also scales with `depth` (one FIX tag-value pair per level per side), but this runs off the matching-thread critical path.

**v2 optimisation — skip if top-N unchanged:** a future optimisation could suppress the `BookChanged` publish if the top-`depth` levels are provably unchanged (e.g. a fill that only affects price levels deeper than `depth`, or a cancel of a non-top-of-book order in a thick book). This would reduce the O(`depth` × `fills/sec`) matching-thread cost for deep configurations. This optimisation is not required for correctness and is deferred to v2; the current design publishes a `BookChanged` on every qualifying event regardless of whether the top-N levels changed.

### DepthCache Update Logic

`DepthCache` is a value object held in a `LongHashMap<DepthCache>` keyed on instrument identity in the market-data layer.

Each `DepthCache` entry holds:
- `int bidCount`, `int askCount`
- `long[] bidPrices`, `long[] bidQtys` (length = `depth`)
- `long[] askPrices`, `long[] askQtys` (length = `depth`)
- `int[] bidOrderCounts`, `int[] askOrderCounts` (length = `depth`; populated only when `ORDER_COUNT` field group is enabled)
- `long lastPx`, `long lastQty` (populated only when `LAST_TRADE` field group is enabled; updated from fill events, not `BookChanged`)
- `int tradingStatus` (populated only when `TRADING_STATUS` field group is enabled; updated from `InstrumentStateStore` phase-change events)
- `long highPx`, `long lowPx`, `long openPx`, `long closePx`, `long totalVolume` (populated only when `SESSION_STATS` field group is enabled; updated from fill events and phase-change events)

On each `BookChanged` event, `BookChangeConsumer` overwrites the depth arrays in-place (no allocation; arrays are pre-sized to `depth` at startup). Non-depth fields (`lastPx`, `lastQty`, `tradingStatus`, session statistics) are updated from their respective event sources on the same market-data thread. This is safe because `DepthCache` is accessed only by the single market-data consumer thread.

Session statistics reset rules:
- `highPx`, `lowPx`, `totalVolume`: reset to zero at the `PRE_OPEN` -> `OPENING_AUCTION` or `PRE_OPEN` -> `CONTINUOUS` transition (start of trading session)
- `openPx`: set to the price of the first fill of the trading session (opening auction uncrossing price or first continuous trade); zero until the first fill
- `closePx`: set to the closing auction uncrossing price at the `CLOSING_AUCTION` -> `POST_CLOSE` transition; if no closing auction, set to the last trade price at `CONTINUOUS` -> `PRE_CLOSE` or `CONTINUOUS` -> `CLOSED`; carries over from the previous session until updated

### Serialize-Once Encoding

The market-data thread encodes the `MarketDataSnapshotFullRefresh` body exactly once per `BookChanged` event. The encoded bytes are written into a pre-allocated `encodeBuffer` (one per instrument, sized at startup).

The encode buffer contains the FIX body fields only -- everything between `BeginString` and `CheckSum`. The exact field set is determined at startup by `market.market-data.fields` (see Configurable Field Groups below).

Per-session FIX framing fields (`BeginString`, `BodyLength`, `MsgSeqNum`, `SenderCompID`, `TargetCompID`, `SendingTime`, `CheckSum`) are prepended/appended by each I/O thread at write time. These fields are small and fast to compute; the expensive part -- price formatting and repeating-group encoding -- is done once.

For a depth-10 book with both sides populated and `DEPTH` only, the shared body is approximately 20 entries x ~32 bytes = ~640 bytes. With all field groups enabled (adding order counts, last trade, trading status, and 5 session statistics entries), this grows to ~1100 bytes. The per-session framing adds ~80 bytes.

### Configurable Field Groups

The set of fields included in each `MarketDataSnapshotFullRefresh` is configured at startup via `market.market-data.fields`. The field set is fixed for the lifetime of the process -- no per-message branching occurs.

#### Available Field Groups

| Group | FIX Tags | Source | DepthCache Fields | BookChanged Impact |
|-------|----------|--------|-------------------|-------------------|
| `DEPTH` (always enabled) | Symbol (55), NoMDEntries (268), MDEntryType (269), MDEntryPx (270), MDEntrySize (271) | `BookChanged` event | `bidPrices`, `bidQtys`, `askPrices`, `askQtys` | None -- this is the base payload |
| `ORDER_COUNT` | NumberOfOrders (346) per depth level | `BookChanged` event (matching layer tracks order count per price level) | `bidOrderCounts`, `askOrderCounts` | Each level adds 4 bytes per side (int32 order count); total buffer adds `depth × 8` bytes |
| `LAST_TRADE` | MDEntryType=2 (Trade) with MDEntryPx (270), MDEntrySize (271). On the FIX feed this is the final entry of a `35=W`, written for a subscriber whose request listed `MDEntryType=2` (T-0216), not a venue-wide field group | Fill events from matching layer | `lastPx`, `lastQty` | None -- sourced from fill events, not `BookChanged` |
| `TRADING_STATUS` | SecurityTradingStatus (326), delivered in `SecurityStatus (35=f)`, never inside `35=W` (T-0215) | `InstrumentStateStore` phase-change events | `tradingStatus` | None -- sourced from state-change events, not `BookChanged` |
| `SESSION_STATS` | MDEntryType=7 (High), 8 (Low), 4 (Opening), 5 (Closing), B (TradingSessionVWAP / total volume) | Fill events + phase-change events | `highPx`, `lowPx`, `openPx`, `closePx`, `totalVolume` | None -- sourced from fill and phase events, not `BookChanged` |

#### Composed Writer Chain

At startup, `SnapshotEncoder` assembles an ordered list of field-writer functions based on the configured field groups:

```
Startup:
  writers = []
  writers.add(DepthWriter)               // always present
  if ORDER_COUNT in fields:
    writers.add(OrderCountWriter)
  if LAST_TRADE in fields:
    writers.add(LastTradeWriter)
  if TRADING_STATUS in fields:
    writers.add(TradingStatusWriter)
  if SESSION_STATS in fields:
    writers.add(SessionStatsWriter)

Hot path (per book change):
  for writer in writers:
    writer.write(encodeBuffer, depthCache)
```

Each writer is a stateless function that reads from the `DepthCache` and appends FIX tag-value pairs to the encode buffer. The list is traversed once per encode with one indirect call per field group (~4 groups). The overhead of the indirect calls is negligible compared to the cost of formatting prices into ASCII decimal strings.

#### Event Sources for Non-Depth Fields

Fields not sourced from `BookChanged` require separate event paths into the market-data thread:

| Field Group | Event Source | Delivery Mechanism |
|-------------|-------------|-------------------|
| `LAST_TRADE` | `MatchingEvent` fills (CLOB) + `RfqTradeEvent` (RFQ) | *As built (T-0307): RFQ trades are printed, not cached; see §RFQ Trade Print Delivery.* CLOB fills: market-data thread consumes from a SPSC queue (matching thread → market-data thread); maps `fillPx` → `lastPx`, `fillQty` → `lastQty`. RFQ fills: market-data thread consumes from a **separate** SPSC queue (RFQ engine → market-data thread); maps `RfqTradeEvent.price` → `lastPx`, `RfqTradeEvent.qty` → `lastQty`. See §RFQ Trade Print Delivery below. |
| `TRADING_STATUS` | `InstrumentStateStore` phase transitions | Phase-change events delivered to market-data thread via a lightweight SPSC queue; updates `DepthCache.tradingStatus` |
| `SESSION_STATS` | `MatchingEvent` fills (CLOB) + `RfqTradeEvent` (RFQ) + `InstrumentStateStore` phase transitions | Consumes from both the CLOB fill SPSC queue and the RFQ fill SPSC queue. On each fill (CLOB or RFQ): updates `highPx` (if fill price > current), `lowPx` (if fill price < current or zero), `totalVolume` (cumulative), `openPx` (if still zero). On phase transitions: resets statistics per session reset rules. |

These events trigger a snapshot re-encode and dispatch only if a subscriber is subscribed to the affected instrument. If a field group is not in the configured field list and no other group requires the same event source, the corresponding event queue is not created. `SESSION_STATS` shares the CLOB fill event queue with `LAST_TRADE` and the phase-change queue with `TRADING_STATUS`; a queue is created if any sharing group is enabled.

#### RFQ Trade Print Delivery

When `market.rfq.enabled=true` and `LAST_TRADE` or `SESSION_STATS` is in the configured field list, a dedicated SPSC queue is created between the RFQ engine and the market-data consumer thread. This is a **separate** queue from the CLOB fill SPSC queue; the two sources are consumed independently on the same market-data thread, so no ordering dependency exists between them.

**Field mapping — `RfqTradeEvent` → `DepthCache`:**

| `RfqTradeEvent` field | `DepthCache` field | Condition |
|-----------------------|--------------------|-----------|
| `price` | `lastPx` | `LAST_TRADE` enabled |
| `qty` | `lastQty` | `LAST_TRADE` enabled |
| `price` | `highPx` (if > current), `lowPx` (if < current or zero), `openPx` (if still zero) | `SESSION_STATS` enabled |
| `qty` | `totalVolume` (cumulative addition) | `SESSION_STATS` enabled |

An RFQ fill does not produce a `BookChanged` event (the CLOB order book is unaffected). A snapshot re-encode and dispatch is triggered by the `DepthCache` update from the `RfqTradeEvent` alone — the same mechanism used for CLOB fill events.

The RFQ fill SPSC queue is not created when `market.rfq.enabled=false`; the CLOB fill queue is still created whenever `LAST_TRADE` or `SESSION_STATS` is enabled.

See Feature 011, Rules MD-1 and MD-3 for the RFQ engine's responsibilities in emitting `RfqTradeEvent`.

*As built (T-0307, ADR 049 §5, §8).* The design above was not built; RFQ prints reach market data
as follows, whatever the configured field groups:

- **The channel.** The RFQ engine, once per trade and only while it holds its lease, writes the
  print into a pre-allocated single-producer ring (sized by
  `market.market-data.rfq-fill-queue-capacity`, rounded up to a power of two, 1,024 when unset).
  The MD event pump of the engine's process drains it after its event channel each iteration and
  hands each print to the event broker, as a trade of its own kind (`onRfqTrade`: instrument, RFQ
  trade id, price, quantity, the requester's side as aggressor, time). A full ring drops the print,
  counts it and logs a WARN at most once a second; the trade stands. A print is told once, live:
  it is not replayed after a restart.
- **The depth cache is not updated.** Its last-trade and session-statistics fields are untouched by
  either mechanism's trades; session statistics are not published on the live path.
- **FIX.** A trade print (35=X, 269=2, 278 the RFQ trade id, 270, 271) with the RFQ mark after 271:
  `market.market-data.rfq-trade-mark.field` (`MD_MKT` 275 by default, `TRADING_SESSION_SUB_ID` 625,
  `TRADE_CONDITION` 277, `NONE`) set to `.value` (default `RFQ`). The print becomes the
  instrument's last trade for snapshots, whose last-trade entry carries the mark; a full-refresh
  subscriber that listed Trade is sent a snapshot (an RFQ trade changes no book). Order-book prints
  carry no mark.
- **SBE.** A `TradeReport` with `mechanism` RFQ (Feature 037, schema version 3).
- **Relay (Topologies B and C).** The primary's relay publisher sends RFQ trades in a frame type of
  their own, decoded by the relay into the same call. A relay of the previous release does not
  know the type and skips the frame with a WARN, so it omits RFQ prints rather than show them as
  order-book trades.
- **Nothing of the quotes** (Feature 011 Rule MD-2): no quote, quote id, dealer or requester.

#### Interaction with Relay Architecture

The relay architecture is field-group agnostic. The primary encodes the snapshot body (including all configured fields) and publishes the pre-encoded bytes to the relay channel. Relays receive and fan out the bytes without parsing. All processes in a relay tree must be configured with the same `market.market-data.fields` value -- the primary's encoding determines the content; relays have no ability to add or remove fields.

### I/O Thread Pool Fan-Out

A fixed-size I/O thread pool handles the network write fan-out from the market-data thread to subscribers. This decouples the single-threaded DepthCache update and encoding path from the O(N) socket write cost.

#### Architecture

```
[Market-Data Thread]  -- single thread
  1. Drain BookChanged queue
  2. Update DepthCache
  3. Encode snapshot body once
  4. Copy encoded body into each subscriber's pending slot
       |
       v
[I/O Thread 0]          [I/O Thread 1]          ...  [I/O Thread K-1]
  Owns subscribers       Owns subscribers              Owns subscribers
  assigned at            assigned at                   assigned at
  subscribe time         subscribe time                subscribe time
  (least-loaded)         (least-loaded)                (least-loaded)
  Write pending slots    Write pending slots            Write pending slots
  to sockets             to sockets                     to sockets
```

#### Subscriber Partitioning

Subscribers are assigned to I/O threads using a least-loaded strategy: a new subscriber is assigned to the thread with the fewest current subscribers; ties are broken by lowest thread index. The assignment is stable for the lifetime of the subscription — a subscriber never moves to a different thread after being assigned. On subscribe, the chosen thread's subscriber count is incremented; on unsubscribe or disconnect, it is decremented. No rebalancing of existing subscribers is performed.

Each I/O thread owns a disjoint partition of subscribers. There is no contention between I/O threads -- each thread reads only from its own partition's pending slots.

#### Write Cycle

Each I/O thread runs a busy-spin or park/unpark event loop:

1. The market-data thread copies encoded bytes into **all** subscriber pending slots for the instrument.
2. **Only after all copies are complete**, the market-data thread signals I/O threads via `AtomicInteger.set(sequenceNo)` (a `volatile` write). This establishes a happens-before relationship: all slot writes precede the signal write, and every I/O thread that reads the signal is guaranteed to observe all prior slot writes. Using `AtomicInteger.set()` (or `volatile` field assignment) is required; a plain non-volatile write would not establish happens-before.
3. Each I/O thread observes the signal via `AtomicInteger.get()` (a `volatile` read). The volatile read establishes the happens-before with the signal write, ensuring the I/O thread sees all slot data written before the signal. The I/O thread must not read any pending slot before performing this volatile read.
4. Each I/O thread iterates its subscriber partition.
5. For each subscriber with a non-empty pending slot for any instrument, write the FIX message (per-session header + shared body + checksum) to the socket using a non-blocking write.
6. On successful write: clear the pending slot.
7. On `EAGAIN` (send buffer full): leave the slot populated; it will be overwritten by the next snapshot or retried on the next cycle.

**Memory visibility guarantee:** The volatile write in step 2 followed by the volatile read in step 3 is sufficient to guarantee visibility of all slot data without additional fences or locks. This is the standard Java Memory Model happens-before chain: market-data thread writes slots → volatile write → volatile read by I/O thread → I/O thread reads slots. A missing or non-volatile signal would allow an I/O thread to read a partially-written slot (the only correctness risk in this design).

#### Latency Improvement

With K I/O threads and N subscribers, the worst-case write latency for any subscriber is O(N/K) socket writes instead of O(N). With `io-threads=4` and 50 subscribers, the last subscriber in any partition waits for ~12 writes instead of 49 -- a ~75% reduction in tail latency.

#### Fairness

Within each I/O thread's partition, the write order rotates on each cycle (round-robin start offset). This prevents systematic bias where the first subscriber in a partition consistently receives lower latency than the last.

### Subscriber-Level Coalescing

Coalescing occurs at the I/O thread level -- not at the matching-to-marketdata boundary (which preserves every event for incremental feed compatibility) and not at the DepthCache layer (which must process every event for correctness).

#### Mechanism

Each I/O thread maintains a pending-slot array: `pendingSnapshot[subscriberIndex][instrumentId]`. Each slot holds a byte-array copy of the encoded snapshot body.

When the market-data thread dispatches a new snapshot:

1. For each subscriber subscribed to the instrument, copy the encoded body into `pendingSnapshot[sub][inst]`.
2. If the slot already contains an unwritten previous snapshot, the copy **overwrites** it. The previous snapshot is silently discarded.
3. Increment the `market.data.subscriber.coalesced` Agrona counter for the subscriber.

When the I/O thread writes:

1. For each subscriber in its partition, iterate all instruments with non-empty pending slots.
2. Write the FIX message to the socket (non-blocking).
3. On success: clear the slot, freeing it for the next snapshot.
4. On failure (`EAGAIN`): leave the slot. It will be overwritten by the next dispatch or retried on the next write cycle.

#### Properties

- **Bounded memory**: one slot per (subscriber, instrument) pair. With 50 subscribers and 100 instruments, the maximum pending state is 50 x 100 x ~640 bytes = ~3 MB.
- **No wasted bandwidth**: stale full-refresh snapshots that would be immediately superseded are never written to the network.
- **Graceful degradation**: a slow subscriber misses intermediate updates but always receives the latest book state when its socket drains. Since every message is a full refresh, no state is lost.
- **Operational signal**: the `market.data.subscriber.coalesced` counter provides a per-subscriber slow-consumer metric. Persistent coalescing indicates the subscriber cannot keep up and may need a faster connection or reduced subscription set.

#### Buffer Lifetime

The copy-into-slot model eliminates shared-buffer lifetime concerns. The market-data thread's encode buffer is owned exclusively by the market-data thread and can be reused immediately after dispatch. Each I/O thread's pending slots are owned exclusively by that I/O thread (written by the market-data thread only when the I/O thread is not reading -- coordinated by the signal flag). No reference counting or atomic ownership transfer is required.

### Subscription Lifecycle

#### Subscribe

A market data subscriber sends `MarketDataRequest` (V) with `SubscriptionRequestType=1` (Snapshot + Updates) and one or more `NoRelatedSym` entries.

`MarketDataAcceptor.onMessage()` processes each symbol:
1. Resolve the symbol to an instrument identity via `InstrumentRegistry`.
2. If unrecognised: send `MarketDataRequestReject` (Y) with `MDReqRejReason=0` (Unknown Symbol).
3. Add the session to `SubscriptionRegistry` for this instrument. The registry is instrument-keyed (`Map<instrumentId, Session[]>`) to optimise the hot path: iterating all subscribers for a given instrument on each book change. A secondary index (`Map<sessionId, Set<instrumentId>>`) supports efficient cleanup on disconnect.
4. Assign the subscriber to the least-loaded I/O thread (fewest current subscribers; lowest-index tie-break); increment that thread's subscriber count.
5. Immediately send a `MarketDataSnapshotFullRefresh` (W) built from the current `DepthCache` entry.

#### Receive Updates

After each `BookChanged` event is processed (DepthCache updated, snapshot encoded once), the market-data thread copies the encoded body into the pending slot of every subscriber subscribed to that instrument, then signals the I/O thread pool. Each I/O thread writes the pending snapshots to its subscriber partition's sockets.

The market-data thread checks `isHeld()` before dispatching in Topology B/C (warm-standby); publishing is suppressed in the standby role.

#### Unsubscribe

A subscriber sends `MarketDataRequest` (V) with `SubscriptionRequestType=2` (Disable) and the `MDReqID` from the original subscription request.

`MarketDataAcceptor` removes the `(sessionId, instrumentId)` entries from `SubscriptionRegistry` and decrements the owning I/O thread's subscriber count. No further snapshots are sent to that session for those instruments.

#### Session Disconnect

`MarketDataAcceptor.onLogout()` removes all entries for the disconnected `sessionId` from `SubscriptionRegistry` and decrements the owning I/O thread's subscriber count. No teardown command is sent to the matching layer (market data subscribers have no open orders).

On reconnect, the client must re-subscribe with a new `MarketDataRequest`. On the first re-subscription, `SnapshotPublisher` sends the current `DepthCache` snapshot immediately, which reflects all book changes that occurred during the disconnect.

**Subscriber integration note — idle instruments:** For idle instruments (no book changes), the market data feed produces no `MarketDataSnapshotFullRefresh` updates beyond the initial snapshot sent on subscription. Subscribers must use FIX session heartbeats (`HeartBtInt`, tag 108) — not snapshot cadence — as the liveness signal to distinguish "no book change" from "disconnected feed". An absence of `MarketDataSnapshotFullRefresh` messages for a given instrument does not indicate a feed failure; it indicates that the instrument's order book has not changed since the last snapshot was delivered.

### Snapshot Publishing -- MarketDataSnapshotFullRefresh Construction

#### Shared Body (encoded once by market-data thread)

`SnapshotEncoder` builds the FIX body of `MarketDataSnapshotFullRefresh` (MsgType=W) from a `DepthCache` entry using the composed writer chain (see Configurable Field Groups). The fields included depend on the configured field groups.

**DEPTH group (always present):**

| FIX Tag | Field | Value |
|---------|-------|-------|
| 55 | Symbol | Instrument symbol string |
| 83 | RptSeq | Per-instrument monotonic sequence number from the `BookChanged` buffer (starts at 1, increments on every published event). Subscribers use this field to detect gaps: a discontinuity in `RptSeq` values for the same symbol indicates that one or more `BookChanged` events were dropped during pool exhaustion. A full snapshot on reconnect implicitly resets the subscriber's baseline. |
| 268 | NoMDEntries | Total entry count (depth entries + optional trade entry) |
| 269 | MDEntryType | 0 = Bid, 1 = Offer |
| 270 | MDEntryPx | Price (fixed-point ÷ 10⁹ → decimal string at full precision, trailing zeros dropped) |
| 271 | MDEntrySize | Aggregate quantity at this level |

Bid levels are published first (descending price), then ask levels (ascending price). If `bidCount = 0` or `askCount = 0` for a given instrument, those sides are omitted from `NoMDEntries`.

**ORDER_COUNT group (optional):**

| FIX Tag | Field | Value |
|---------|-------|-------|
| 346 | NumberOfOrders | Number of individual orders at this price level |

Appended to each bid and ask depth entry.

**LAST_TRADE group (optional):**

| FIX Tag | Field | Value |
|---------|-------|-------|
| 269 | MDEntryType | 2 = Trade |
| 270 | MDEntryPx | Last trade price |
| 271 | MDEntrySize | Last trade quantity |

Added as an additional entry in `NoMDEntries` after bid and ask levels. Omitted if no trade has occurred for this instrument.

**TRADING_STATUS group (optional):**

| FIX Tag | Field | Value |
|---------|-------|-------|
| 326 | SecurityTradingStatus | Current trading phase, mapped as in Feature 016 ("TradingState to FIX SecurityTradingStatus"): 17=Ready to trade, 21=Pre-open, 18=Closed (not available for trading), 2=Halt, etc. |

Added as a top-level field (not within `NoMDEntries`).

**When TRADING_STATUS is disabled:** When `TRADING_STATUS` is not included in the configured field groups, market halts produce no market data message. The market-data feed contains no halt indication — snapshots continue to reflect depth-of-book state only. Subscribers relying on market-data-only feeds must use an alternative mechanism to detect halt events, such as the FIX session-layer `TradingSessionStatus` (MsgType=h, 35=h) message received on the order-entry session, or an admin API endpoint. This limitation must be disclosed to subscribers of depth-only feeds. See also Rule D-12a in requirements.md for the startup warning emitted when `TRADING_STATUS` is omitted.

**SESSION_STATS group (optional):**

Each statistic is published as a separate entry in `NoMDEntries`:

| FIX Tag | MDEntryType | Field | Value |
|---------|-------------|-------|-------|
| 269=7 | SessionHighOffer | MDEntryPx (270) | Session high price; zero if no trades yet |
| 269=8 | SessionLowOffer | MDEntryPx (270) | Session low price; zero if no trades yet |
| 269=4 | OpeningPrice | MDEntryPx (270) | Opening price (first trade or auction uncrossing); zero if no trades yet |
| 269=5 | ClosingPrice | MDEntryPx (270) | Previous or current session closing price |
| 269=B | TradeVolume | MDEntrySize (271) | Cumulative session traded volume |

Session statistics entries are appended after depth and trade entries. Entries with a zero price (no trades yet in session) are omitted.

`avgPx` is **not included** in market data snapshots -- it is an execution report field and does not belong in depth-of-book messages.

#### Per-Session Framing (applied by I/O thread at write time)

Each I/O thread prepends and appends the per-session FIX fields when writing to the socket:

| FIX Tag | Field | Notes |
|---------|-------|-------|
| 8 | BeginString | `FIX.4.4` |
| 9 | BodyLength | Computed from shared body + per-session fields |
| 35 | MsgType | `W` |
| 49 | SenderCompID | Server's CompID |
| 56 | TargetCompID | Subscriber's CompID |
| 34 | MsgSeqNum | Per-session outbound sequence number |
| 52 | SendingTime | UTC timestamp at write time |
| 10 | CheckSum | Standard FIX checksum |

The shared body bytes are written verbatim between the header and trailer. No re-encoding of price or quantity fields occurs per subscriber.

### Slow Consumer and Pool Exhaustion

There are two levels of back-pressure, each handled independently:

#### Level 1 -- Matching thread to market-data thread (pool exhaustion)

If the market-data consumer thread falls behind the matching thread (e.g. due to GC pause):

1. The pool queue empties -- matching thread's `pool.poll()` returns `null`.
2. The matching thread drops the BookChanged event and increments the `market.data.book_changed.dropped` Agrona counter.
3. A rate-limited warning is logged (no more than once per second per instrument).
4. The DepthCache is **not** updated for dropped events; the next successfully delivered event will write the current state of the book at that point in time.

Pool exhaustion is a signal that the pool size or queue capacity needs tuning, not a correctness violation.

**Stale snapshot on re-subscribe during pool exhaustion:** A subscriber who disconnects and re-subscribes during a pool exhaustion window receives a snapshot that reflects the last successfully delivered `BookChanged` event, not the current book state. Book changes that were dropped during exhaustion are not indicated in the snapshot and are not retroactively delivered. This is an accepted trade-off against blocking the matching thread.

#### Level 2 -- Market-data thread to individual subscriber (subscriber coalescing)

If an individual subscriber's TCP send buffer is full (socket not writable):

1. The I/O thread's non-blocking write returns `EAGAIN`; the pending slot is left populated.
2. On the next dispatch from the market-data thread, the new encoded snapshot **overwrites** the unwritten slot. The `market.data.subscriber.coalesced` counter is incremented for that subscriber.
3. On the next I/O write cycle, the I/O thread retries the write with the latest snapshot.
4. The subscriber misses intermediate updates but always receives the most recent book state when its socket drains. Since every message is a full refresh, no consistency is lost.

This two-level design ensures that one slow subscriber never affects other subscribers (I/O threads own disjoint partitions) and never blocks the market-data thread or the matching thread.

### Multi-Process Scaling -- Fan-Out Relay Tree

When a single market-data process cannot serve all subscribers (Topology B/C only), the system scales horizontally via a fan-out relay tree. This is not used in single-process mode (Topology A), where the in-process I/O thread pool is sufficient.

#### Architecture

```
Matching Layer
       |
       v  (BookChanged -- buffer pool, same as single-process)
[Primary Market-Data Process]
  1. Drain BookChanged queue
  2. Update DepthCache
  3. Encode snapshot body once
  4. Publish pre-encoded body to relay channel
       |
       +-- [Internal Channel] --> [Relay 0]  -- I/O thread pool --> Subscribers 0..99
       +-- [Internal Channel] --> [Relay 1]  -- I/O thread pool --> Subscribers 100..199
       +-- [Internal Channel] --> [Relay 2]  -- I/O thread pool --> Subscribers 200..299
```

**Relay tree depth limit:** Relay depth is limited to one hop: primary → relay → subscribers. Multi-hop relay (relay → relay chains) is not supported. Attempting to connect a relay node as a subscriber to another relay node is a configuration error: at startup, each relay validates that its `upstream-host` and `upstream-port` resolve to a process running with `role=primary`, not `role=relay`. If the upstream process identifies itself as a relay, the connecting relay logs FATAL and exits. This simplifies the consistency model: all relays receive the same stream with identical latency characteristics and no additional processing delay.

#### Primary Process

The primary market-data process is identical to the single-process design up to the dispatch step. Instead of (or in addition to) copying the encoded body into local I/O thread pending slots, it writes the pre-encoded snapshot body to a relay channel -- one write per book change, regardless of relay count.

The primary maintains the `DepthCache` and performs all encoding. It may also serve a local partition of subscribers directly (via its own I/O thread pool) if configured to do so.

The primary runs a `DumpBroadcaster` that fires on the market-data thread at the interval configured by `market.market-data.relay.dump-interval-ms` (default: 5000). On each cycle, `DumpBroadcaster` iterates all instruments in `DepthCache` and writes a `DUMP_BEGIN`, one `DUMP_ENTRY` per instrument, and a `DUMP_END` frame to the relay channel. Because `DumpBroadcaster` runs on the same market-data thread that owns the `DepthCache`, no locking or cross-thread access is required. The dump is interleaved with normal `SNAPSHOT` frames -- relays distinguish them by the type byte.

#### Relay Processes

Each relay process is a lightweight, stateless fan-out node:

1. **Consume** pre-encoded snapshot bodies from the internal channel.
2. **Copy** the encoded body into each subscriber's pending slot (same coalescing mechanism as the in-process I/O thread pool).
3. **Write** per-session FIX framing + shared body to subscriber sockets via its own I/O thread pool.

Relays do **not** maintain a `DepthCache`, do not decode `BookChanged` events, and do not encode snapshots. Their only responsibilities are subscriber management (subscription lifecycle, FIX session handling) and socket I/O.

#### Internal Channel

| Deployment | Channel | Notes |
|-----------|---------|-------|
| Co-located (same host) | Chronicle Queue (shared memory) | Zero-copy; already in the dependency set; primary appends, relay tails |
| Cross-host | TCP socket | Primary writes pre-encoded body with a thin framing header (instrument ID, body length); relay reads and dispatches |

The internal channel carries both ongoing snapshot messages and periodic full-state dump messages. All messages are framed with a one-byte type prefix:

| Type | Value | Payload |
|------|-------|---------|
| `SNAPSHOT` | `0x01` | `[instrumentId: int32] [bodyLength: int32] [encodedBody: byte[]]` |
| `DUMP_BEGIN` | `0x02` | _(no payload)_ |
| `DUMP_ENTRY` | `0x03` | `[instrumentId: int32] [bodyLength: int32] [encodedBody: byte[]]` |
| `DUMP_END` | `0x04` | _(no payload)_ |

`SNAPSHOT` messages carry the same pre-encoded FIX body bytes that the in-process I/O dispatcher copies into pending slots. A `DUMP_BEGIN` / `DUMP_ENTRY` × N / `DUMP_END` sequence delivers the full current `DepthCache` state for all instruments as a single atomic block. `DUMP_ENTRY` frames use the same body encoding as `SNAPSHOT` frames -- relays process them identically when populating the local cache.

#### Subscriber Assignment

Subscribers are assigned to relay processes at connection time. The assignment strategy is configurable:

| Strategy | Description |
|----------|-------------|
| Round-robin (default) | Each new subscriber connection is assigned to the relay with the fewest current subscribers |
| Config-based | Subscriber-to-relay mapping defined in configuration; useful for geographic or client-tier partitioning |

The `MarketDataAcceptor` on each relay handles its own `SubscriptionRegistry` independently. Subscribers connect directly to their assigned relay's FIX port; they do not interact with the primary.

**Subscriber-to-relay routing configuration:** Subscriber-to-relay routing is operator-configured: each relay process listens on a distinct port (`market.market-data.relay.port`); the market data feed specification delivered to each subscriber client informs them of which relay endpoint to connect to. The relay capacity limit is bounded by `market.market-data.relay.max-subscribers` (default: 50).

**Relay routing mechanism:** Routing from a relay node to its upstream primary is configured statically — not via DNS or a load balancer. Each relay process specifies its upstream connection in configuration:

| Config key | Type | Description |
|------------|------|-------------|
| `market.market-data.relay.upstream-host` | string | Hostname or IP address of the upstream primary market-data process |
| `market.market-data.relay.upstream-port` | positive integer | Port on which the primary exposes its relay channel |
| `market.market-data.relay.max-subscribers` | positive integer | Maximum number of FIX subscriber sessions this relay will accept; connections beyond this limit are rejected at the FIX session layer |

These keys are required when `market.market-data.relay.role=relay` and are ignored when `role=primary`. The upstream connection is established once at relay startup; if the connection fails, the relay does not start.

#### Subscription Snapshot on Connect

When a subscriber connects to a relay and sends `MarketDataRequest`, the relay may not yet have received a snapshot for the requested instrument (e.g., no book changes since the relay started). To handle this, each relay maintains a local read-only `DepthCache` copy that is populated and kept current by the periodic dump broadcast from the primary.

**Relay startup sequence:**

1. The relay begins tailing the internal channel immediately on startup.
2. It receives `SNAPSHOT` frames normally but cannot serve subscriber snapshots yet.
3. When the relay sees a `DUMP_BEGIN` frame, it enters *dump-ingestion* state and buffers incoming `DUMP_ENTRY` frames.
4. On `DUMP_END`, the relay atomically replaces its local `DepthCache` copy with the buffered entries and transitions to *ready* state.
5. Any `MarketDataRequest` received before *ready* state is queued; once *ready*, these queued requests are served immediately from the local cache and the subscriber is added to the live feed.

> **Pre-ready queue implementation note:** The pre-ready request queue is a pre-allocated fixed-capacity `MpscArrayQueue` of size `relay.pre-ready-queue-capacity` (default 64). When the queue is full, the relay rejects the `MarketDataRequest` with `MarketDataRequestReject` (MDReqRejReason=2) and logs a WARN. Subscribers must retry after a brief delay. No dynamic resizing occurs; the fixed capacity ensures allocation-free operation after startup.

**LAST_TRADE accuracy:** a relay that has not yet received a complete DUMP (i.e., has not processed a `DUMP_END` event) may report a stale or missing `LAST_TRADE` value for new subscribers. Subscribers should treat `LAST_TRADE` from a relay as potentially absent until the first `DUMP_END` is received. This is an intentional v1 limitation.

**Ongoing operation:**

After the first dump, the local `DepthCache` copy stays current in two ways:
- Each `SNAPSHOT` frame updates the relevant instrument entry in the local cache (so the cache reflects book changes even between dump cycles).
- Each subsequent dump cycle re-synchronises the full state, providing a consistent baseline.

The maximum wait before a relay can serve subscribers is one dump interval (default 5 s). The dump interval is configurable via `market.market-data.relay.dump-interval-ms`.

#### Failure and Recovery

- **Relay failure**: subscribers connected to the failed relay disconnect and must reconnect. A load balancer or client-side failover directs them to another relay. No state is lost -- subscribers re-subscribe and receive a fresh snapshot.
- **Primary failure**: handled by the existing warm-standby mechanism (Feature 013). The standby primary takes over, begins producing snapshots, and relays continue tailing the channel.
- **Relay lag**: if a relay falls behind on the internal channel, the same coalescing logic applies -- newer snapshots overwrite older unread ones. The relay's subscribers see the latest state when the relay catches up.

### Future Incremental Feed Compatibility

The pool-based ownership model is chosen specifically because it preserves every `BookChanged` event in FIFO order. This is the same pattern used by CME MDP 3.0 and Nasdaq ITCH: a lossless bounded queue between the matching engine and the market-data handler. Coalescing occurs only at the I/O thread level (subscriber-to-network boundary), never at the matching-to-marketdata boundary.

When an incremental feed is added:
- The `BookChangeConsumer` will maintain a running sequence number and compute the delta (price level additions, modifications, removals) between consecutive `BookChanged` events.
- It will publish this delta on an incremental channel alongside the existing full-snapshot channel.
- No change to the buffer pool protocol is required.

A single-slot (swap-pointer) model would discard this historical sequence, making it impossible to produce a correct incremental feed without a separate book-state diff mechanism. The pool model avoids this architectural dead end.

### Time-Series Database Capture

Market data snapshots can be captured to a time-series database for historical analysis, replay, and dashboarding. The capture path is fully off the critical path -- it adds zero latency to snapshot delivery.

#### Capture Architecture

```
[Market-Data Thread]
  Encode snapshot body
  Dispatch to I/O threads (unchanged)
  Offer snapshot to SPSC queue --> [Sink Thread] --> [TimeSeriesSink impl] --> Database
```

The market-data thread offers a copy of the encoded snapshot data (instrument ID, timestamp, field values) to a dedicated SPSC queue after each encode. A single sink thread drains the queue and writes to the configured `TimeSeriesSink` implementation. If the SPSC queue is full (sink thread falling behind), the offer is dropped and a counter incremented -- the market-data thread never blocks.

#### TimeSeriesSink Interface

`TimeSeriesSink` is defined in `market-marketdata`. The sink modules depend on `market-marketdata` for this interface -- not on `market-api`. This keeps `market-api` free of time-series concerns and makes the entire capture feature optional:

```
interface TimeSeriesSink {
    void write(MarketDataPoint point);
    void writeBatch(List<MarketDataPoint> points);
    void flush();
    void close();
}
```

`MarketDataPoint` is a plain record carrying:
- `long instrumentId`
- `long timestampNanos` (epoch nanoseconds)
- `long[] bidPrices`, `long[] bidQtys`, `long[] askPrices`, `long[] askQtys` (depth arrays)
- Optional fields (present only when their field group is enabled): `int[] bidOrderCounts`, `int[] askOrderCounts`, `long lastPx`, `long lastQty`, `int tradingStatus`, `long highPx`, `long lowPx`, `long openPx`, `long closePx`, `long totalVolume`

#### Batching Wrapper

`BatchingTimeSeriesSink` wraps any `TimeSeriesSink` implementation and accumulates data points in a buffer, flushing when either:
- The buffer reaches `market.market-data.sink.batch-size` (default: 1000) data points, or
- `market.market-data.sink.flush-interval-ms` (default: 1000) milliseconds have elapsed since the last flush

This amortises per-write overhead (network round-trips, disk syncs) across many data points. The batching wrapper runs on the sink thread.

#### Spring Boot Auto-Configuration

Each database implementation lives in its own Maven module with a Spring Boot auto-configuration class. Only the module on the classpath is loaded -- no switch statements, no loading of unused database drivers.

```
market-sink-questdb/
  src/main/java/com/soliscode/market/sink/questdb/
    QuestDbTimeSeriesSink.java          -- TimeSeriesSink implementation
    QuestDbSinkAutoConfiguration.java   -- @Configuration + @ConditionalOnProperty
  src/main/resources/META-INF/spring/
    org.springframework.boot.autoconfigure.AutoConfiguration.imports
  src/test/java/
    QuestDbTimeSeriesSinkTest.java      -- embedded engine, no Docker

market-sink-timescaledb/
  src/main/java/com/soliscode/market/sink/timescaledb/
    TimescaleDbTimeSeriesSink.java
    TimescaleDbSinkAutoConfiguration.java
  src/test/java/
    TimescaleDbTimeSeriesSinkTest.java  -- Testcontainers

market-sink-influxdb/
  src/main/java/com/soliscode/market/sink/influxdb/
    InfluxDbTimeSeriesSink.java
    InfluxDbSinkAutoConfiguration.java
  src/test/java/
    InfluxDbTimeSeriesSinkTest.java     -- Testcontainers
```

Each auto-configuration class activates only when its property is set:

```
@Configuration
@ConditionalOnProperty(name = "market.market-data.sink.type", havingValue = "questdb")
public class QuestDbSinkAutoConfiguration {
    @Bean
    TimeSeriesSink timeSeriesSink(MarketProperties props) { ... }
}
```

Each sink module depends on `market-marketdata` (for the `TimeSeriesSink` interface and `MarketDataPoint` record) and its database-specific client library. To add a new database backend, create a new module with a `TimeSeriesSink` implementation and auto-configuration class. No changes to `market-marketdata` or `market-app` are required.

#### Sink Implementations

**QuestDB (`market-sink-questdb`):**

| Aspect | Detail |
|--------|--------|
| Protocol | ILP (InfluxDB Line Protocol) over TCP to QuestDB instance |
| Dependencies | `questdb` (Apache 2.0) -- Java client library |
| Write path | `Sender.table().symbol().longColumn().atNow()` -- batched ILP frames; QuestDB handles table auto-creation |
| Schema | Auto-created by QuestDB on first write; designated timestamp column; `instrumentId` as symbol for partitioning |
| Query | Standard SQL via QuestDB's PostgreSQL wire protocol (port 8812) or REST API |
| Grafana | Native QuestDB data source plugin |
| Testing | **Embedded engine** -- `CairoEngine` with in-memory configuration in unit tests; no Docker required; sub-second startup; same code path as production |

Configuration:
```yaml
market:
  market-data:
    sink:
      type: questdb
      questdb:
        host: localhost
        ilp-port: 9009
        http-port: 9000
```

**TimescaleDB (`market-sink-timescaledb`):**

| Aspect | Detail |
|--------|--------|
| Protocol | JDBC (PostgreSQL wire protocol) with `INSERT` batches via `PreparedStatement.addBatch()` |
| Dependencies | `postgresql` (JDBC driver), `timescaledb-jdbc` (optional -- standard PG driver works) |
| Write path | Batch `INSERT INTO market_data (time, instrument_id, bid_px_1, ...) VALUES (?, ?, ?, ...)` with `executeBatch()` |
| Schema | Flyway migration creates hypertable: `SELECT create_hypertable('market_data', 'time')` with configurable chunk interval |
| Query | Full PostgreSQL SQL -- `time_bucket()`, window functions, CTEs, JOINs with relational data |
| Grafana | Built-in PostgreSQL/TimescaleDB data source |
| Testing | **Testcontainers** -- `timescaledb/timescaledb:latest-pg16` container; ~5-10s startup; validates schema migration and batch insert correctness |

Configuration:
```yaml
market:
  market-data:
    sink:
      type: timescaledb
      timescaledb:
        jdbc-url: jdbc:postgresql://localhost:5432/marketdata
        username: market_user
        password: secret
        chunk-interval: 1h
```

**InfluxDB OSS (`market-sink-influxdb`):**

| Aspect | Detail |
|--------|--------|
| Protocol | InfluxDB v2 HTTP API (`/api/v2/write`) with Line Protocol body |
| Dependencies | `influxdb-client-java` (MIT) |
| Write path | `WriteApiBlocking.writeRecords()` with batched Line Protocol strings |
| Schema | Schema-on-write -- InfluxDB auto-creates measurements, tags, and fields |
| Query | Flux query language; InfluxQL for basic queries |
| Grafana | Built-in InfluxDB data source |
| Testing | **Testcontainers** -- `influxdb:2.7` container; ~3-5s startup; validates write and query round-trip |

Configuration:
```yaml
market:
  market-data:
    sink:
      type: influxdb
      influxdb:
        url: http://localhost:8086
        token: my-token
        org: market
        bucket: marketdata
```

#### Testing Strategy

| Layer | What is tested | Approach |
|-------|---------------|----------|
| `TimeSeriesSink` interface contract | Market-data thread calls `sink.write()` with correct fields | Mock `TimeSeriesSink` in `market-marketdata` unit tests |
| SPSC queue pipeline | Data enqueued by market-data thread is consumed by sink thread in order; dropped on full queue | Unit test with real `SpscArrayQueue`; no database |
| `BatchingTimeSeriesSink` | Flush on count threshold; flush on time threshold; correct delegation to wrapped sink | Unit test with mock inner sink; `ScheduledExecutorService` with controllable clock |
| `QuestDbTimeSeriesSink` | Write and query round-trip; field mapping; batch correctness | Embedded `CairoEngine` -- no Docker, sub-second startup |
| `TimescaleDbTimeSeriesSink` | Schema migration; batch insert; query correctness; hypertable creation | Testcontainers with `timescaledb/timescaledb:latest-pg16` |
| `InfluxDbTimeSeriesSink` | Write and query round-trip; Line Protocol formatting; tag/field mapping | Testcontainers with `influxdb:2.7` |
| Integration (end-to-end) | Book change -> DepthCache update -> encode -> sink thread -> database row | `market-app` integration test with embedded QuestDB (no Docker); Testcontainers for TimescaleDB/InfluxDB variants |

The core pipeline tests (mock sink, SPSC queue, batching) run in every build. Database-specific tests run in their respective sink modules. CI requires Docker for TimescaleDB and InfluxDB sink module tests but not for the core pipeline or QuestDB tests.

## Data Flow

```mermaid
sequenceDiagram
    participant MT as Matching Thread
    participant BP as Buffer Pool
    participant MDT as Market-Data Thread
    participant DC as DepthCache
    participant SE as SnapshotEncoder
    participant IO as I/O Thread Pool
    participant S as FIX Subscriber

    MT->>BP: pool.poll() (claim buffer)
    MT->>BP: write depth snapshot
    MT->>MDT: bookChangedQueue.offer(buffer)
    MDT->>DC: update depth arrays
    MDT->>SE: encode(instrumentId)
    SE-->>MDT: encoded body bytes
    MDT->>IO: dispatch(instrumentId, encodedBody)
    IO->>S: FIX framing + shared body -> socket write
    MDT->>BP: pool.offer(buf) (release buffer)
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Pool exhausted (matching thread) | Drop event — `DepthCache` is not updated for that `BookChanged` event; `market.data.book_changed.dropped` counter incremented; rate-limited WARN logged | Matching thread must never block; next successful event delivers current book state |
| BookChanged queue full | Return buffer to pool, increment counter, log warning | Same as pool exhaustion; non-blocking policy |
| Serialization failure (SnapshotEncoder) | WARN logged; buffer returned to pool; snapshot not sent to subscribers for that event; counter incremented | Encoding failure is not fatal — the market-data thread continues processing subsequent events; subscribers receive the next successfully encoded snapshot |
| Unknown symbol in MarketDataRequest | Send `MarketDataRequestReject` (Y) with `MDReqRejReason=0` | Standard FIX rejection for unrecognised symbol |
| Subscriber socket not writable (EAGAIN) | Leave pending slot populated; newer snapshot overwrites stale one | Graceful degradation; subscriber receives latest state when socket drains |
| Sink SPSC queue full | Drop data point, increment `market.data.sink.dropped` counter | Market-data thread must never block on database writes |
| Sink write failure | Logged by sink thread; no impact on snapshot delivery | Capture is off the critical path |

## Open Questions

None
