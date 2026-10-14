# Feature 006 — Market Data: Requirements

> See [design.md](design.md) for design decisions and approach.
> For warm standby and rolling update requirements, see [../013-marketdata-ha/requirements.md](../013-marketdata-ha/requirements.md).

---

## Rules

### Rule D-01 — Separate Port

Market data is served on a **separate TCP port** from order entry.

### Rule D-02 — Snapshot Publication

Publish `MarketDataSnapshotFullRefresh` (MsgType=W) after each book change.

> **FOK zero-fill suppression:** A FOK order that produces zero fills does not generate a `BookChanged` event — the book was not modified (no resting order was placed and no resting order was consumed). Only operations that actually change the top-`depth` levels of the book trigger a `BookChanged` event.

**Subscriber liveness detection guidance:** Subscribers must use the FIX session-level heartbeat (`HeartBtInt`, tag 108) to detect market data feed liveness — not snapshot cadence. Instruments with no book changes produce no `MarketDataSnapshotFullRefresh` messages; an absence of snapshots for a given instrument does not indicate a feed failure. The FIX session heartbeat confirms the connection is alive regardless of instrument activity.

### Rule D-03 — Depth Levels

Snapshot includes up to `market.market-data.depth` price levels per side (bids descending, asks ascending) for the requested symbol; if fewer levels are available than `depth`, only the available levels are published. Depth levels are iterated via `SortedLongKeyMap` (Feature 001 data structure), not `TreeMap` — `SortedLongKeyMap` provides O(1) amortized iteration over price levels without the per-node allocation overhead of a standard `TreeMap`.

### Rule D-04 — Subscription Lifecycle

Subscribers request data via `MarketDataRequest` (MsgType=V); unsubscribe via `MarketDataRequest` with SubscriptionRequestType=Disable.

Subscriptions to instruments in any trading state — including HALTED and SUSPENDED — are accepted. The subscriber receives the current (frozen) `DepthCache` snapshot immediately per AC-MD-01. The snapshot carries book levels only. The subscriber learns the status from a `SecurityStatus (35=f)` message with `SecurityTradingStatus` (tag 326), sent directly after its first snapshot whenever the instrument is not in continuous trading (T-0215). `SecurityTradingStatus` is not a field of `35=W` in FIX 4.4. The `DepthCache` entry is never cleared on halt; it retains the last-known book state.

**DepthCache staleness caveat:** `DepthCache` reflects the last `BookChanged` event that was successfully delivered through the `BookChanged` buffer pool. When the pool is exhausted (all pre-allocated `DirectBuffer` entries are in use), incoming `BookChanged` events are dropped without updating `DepthCache`. During an exhaustion window, a subscribing client that (re)subscribes receives a snapshot reflecting the last pre-exhaustion book state, not the current book state. Exhaustion is signalled by the `market.data.book_changed.dropped` counter; an alert on this counter is the operator's signal that subscriber snapshots may be stale. The next successfully delivered `BookChanged` event after the pool drains returns `DepthCache` to an accurate state.

### Rule D-05 — Server-Wide Depth

Market depth is a server-wide setting (`market.market-data.depth`, positive integer, default 1); all subscribers receive the same depth; FIX tag 264 `MarketDepth` in inbound `MarketDataRequest` is acknowledged but ignored.

**Operator note (depth sizing):** Depth values greater than 5 are not recommended on the critical path without profiling. Each additional level adds latency to the BookChanged publish path proportional to the number of orders at that level, because the matching thread must traverse the `SortedLongKeyMap` to collect prices and quantities for each level before writing to the pre-allocated buffer. Measure matching-thread p99 latency at the target depth under peak order flow before setting depth above 5 in production.

### Rule D-06 — Serialize-Once Encoding

Snapshot body (`Symbol`, `NoMDEntries`, entry fields) is encoded once per book change; per-session FIX framing (`BeginString`, `BodyLength`, `MsgSeqNum`, `SenderCompID`, `TargetCompID`, `SendingTime`, `CheckSum`) is applied at write time.

### Rule D-07 — I/O Thread Pool Fan-Out

Snapshot fan-out to subscribers is performed by a configurable I/O thread pool (`market.market-data.io-threads`, default 1); subscribers are assigned to I/O threads using a least-loaded strategy (fewest current subscribers); if all threads have equal subscriber counts, the thread with the lowest index is selected.

### Rule D-08 — Slow Consumer Coalescing

If a subscriber's socket is not writable, the pending snapshot is retained; a newer snapshot for the same instrument overwrites (coalesces) the unwritten one; one slow subscriber must not delay delivery to other subscribers.

**Coalescing applicability:** the coalescing rule applies only to depth-of-book (MarketDepth) update events. Trade events (LastTrade), instrument status events (TradingStatus), and session-level events (Heartbeat, Logon) are not coalesced and are always delivered individually.

**Coalescing is reactive only:** there is no configurable maximum coalescing delay and no coalescing mode switch. Coalescing occurs exclusively when a subscriber's socket returns `EAGAIN` (not writable); the delay between a book change and that subscriber's receipt is bounded by the subscriber's socket drain time. There is no `market.market-data.coalescing.*` configuration key; operators cannot tune or disable coalescing independently.

> **Depth-range guard:** `BookChanged` events are only emitted for fills that affect price levels within the configured market depth. Fills at levels deeper than the configured depth do not produce `BookChanged` events. Implementors must add a depth-range guard in the `BookChanged` emission logic.

### Rule D-08a — Auction Accumulation Phase: No IEP Published

During auction order accumulation phases (`PRE_OPEN`, `INTRADAY_AUCTION` collection, `PRE_CLOSE`), no Indicative Equilibrium Price (IEP) is published. The market data feed continues to publish standard depth snapshots (`MarketDataSnapshotFullRefresh`, 35=W) reflecting current book state as orders arrive, but there is no indicative crossing price or volume message. IEP publication is not in scope for v1. See Feature 016 Rule PH-12 for the full scope statement and v2 rationale.

### Rule D-09 — Fan-Out Relay Tree

When a single market-data process is insufficient, the system scales via a fan-out relay tree: a primary process encodes snapshots once and publishes pre-encoded bodies to N stateless relay processes, each serving a partition of subscribers; relay processes handle only FIX framing and socket I/O.

### Rule D-09a — Relay Depth Limit

Relay depth is limited to one hop: primary → relay → subscribers. Multi-hop relay chains (relay → relay) are not supported. At startup, each relay process validates that its configured upstream (`market.market-data.relay.channel`) is a process running with `role=primary`; if the upstream identifies itself as `role=relay`, the connecting relay logs FATAL and exits. `MarketConfigValidator` rejects any configuration where a relay's upstream resolves to another relay role.

### Rule D-09b — Relay Upstream Connection Loss

When a relay loses its upstream connection to the primary (network partition or primary crash), its `DepthCache` state becomes stale. The relay must not continue serving FIX subscribers indefinitely from stale state. After the upstream connection has been unavailable for more than `market.market-data.relay.upstream-stale-timeout-ms` (default: 10,000 ms), the relay closes all active subscriber FIX sessions with a FIX `Logout` (Text: "Relay upstream unavailable") and reconnects to the upstream. On reconnect, the relay waits for a full `DUMP_BEGIN … DUMP_END` broadcast before accepting new subscriber connections or serving snapshots. While reconnecting, incoming `MarketDataRequest` messages are queued up to `relay.pre-ready-queue-capacity`; subscribers that arrive during the queue-full period receive `MarketDataRequestReject`. A value of `0` disables the timeout (relay waits indefinitely); operators should set a positive value in production.

### Rule D-10 — Relay Topology Applicability

The relay topology is used only in multi-process mode (Topology B/C); in single-process mode (Topology A) the in-process I/O thread pool handles all subscribers directly.

### Rule D-11 — Configurable Field Groups

The set of fields included in each snapshot is configurable at startup via `market.market-data.fields`; the field set is fixed for the lifetime of the process; no per-message branching occurs on the hot path.

### Rule D-12 — Available Field Groups

Available field groups: `DEPTH` (always enabled -- price, quantity, side per level), `ORDER_COUNT` (number of orders per level, tag 346), `LAST_TRADE` (last trade price and quantity, MDEntryType=2), `TRADING_STATUS` (current trading phase, tag 326), `SESSION_STATS` (session high, low, open, close prices and total traded volume).

### Rule D-12a — TRADING_STATUS Omission Warning

If `TRADING_STATUS` is not included in `market.market-data.fields`, `MarketConfigValidator` emits a WARN at startup:

> `"TRADING_STATUS field group not enabled: instrument halt, suspend, and phase-change events will not be broadcast to market data subscribers. Subscribers will receive depth-of-book snapshots with no halt indication. Include TRADING_STATUS in market.market-data.fields if halt notifications are required."`

This is a WARN (not a FATAL): omitting `TRADING_STATUS` is a valid operator choice (e.g., for depth-only feeds where clients obtain halt state via order-entry session messages). The warning exists to prevent accidental omission in deployments where halt notifications are expected.

**Market-wide halt:** a market-wide halt (all instruments simultaneously halted via admin API) does not produce a dedicated system-level notification message. Each instrument emits its own TradingStatus=HALTED event individually. There is no aggregated "market-wide halt" wire message in v1. This is an intentional scope limitation; subscribers must monitor per-instrument TradingStatus events.

### Rule D-13 — Non-Depth Field Sources

`LAST_TRADE` and `SESSION_STATS` are sourced from fill events; `TRADING_STATUS` and `SESSION_STATS` reset/close logic are sourced from instrument state-change events; all are independent of the `BookChanged` event path.

### Rule D-14 — Session Statistics Lifecycle

Session statistics (`highPx`, `lowPx`, `totalVolume`) reset at the start of each trading session; `openPx` is set to the first fill price of the session; `closePx` is set at the closing auction or end of continuous trading.

### Rule D-15 — Time-Series Database Capture

Market data snapshots can be captured to a time-series database via a pluggable `TimeSeriesSink` interface; capture is off the critical path (async SPSC queue to a dedicated sink thread); the market-data thread never blocks on sink writes.

### Rule D-16 — Sink Auto-Configuration

Sink implementations are loaded via Spring Boot auto-configuration; only the module on the classpath is instantiated; no database-specific code in `market-marketdata` or `market-app`.

### Rule D-17 — Sink Implementations

Three sink implementations are provided: QuestDB (ILP, embedded-testable), TimescaleDB (JDBC, Testcontainers), InfluxDB OSS v2 (HTTP, Testcontainers).

### Rule D-18 — Sink Batching

The sink thread uses a `BatchingTimeSeriesSink` wrapper that flushes on count threshold (`batch-size`) or time threshold (`flush-interval-ms`), amortising per-write overhead.

### Rule D-19 — Sink Overflow Policy

When the sink SPSC queue is full, the data point is dropped and a counter incremented; when `sink.enabled=false`, no queue or thread is created (zero overhead).

### Rule D-20 — Subscription Count Limits (Optional)

If `market.market-data.max-subscriptions-per-session` is configured, a `MarketDataRequest` that would cause the session's active subscription count to exceed this limit is rejected with `MarketDataRequestReject (35=Y)`, `MDReqRejReason=2`, `Text="Subscription limit exceeded"`. The existing subscriptions for that session are unaffected.

If `market.market-data.max-symbols-per-request` is configured, a `MarketDataRequest` containing more `NoRelatedSym` entries than this limit is rejected immediately with `MarketDataRequestReject (35=Y)`, `MDReqRejReason=2`, `Text="Too many symbols in request"`. No subscriptions from that request are created.

Both limits are optional; unconfigured means no limit is enforced (default).

**Venue-wide limits (T-0259).** `market.market-data.max-subscriptions` limits the instrument subscriptions across all sessions: a request that would pass it is rejected with `MarketDataRequestReject (35=Y)`, `MDReqRejReason=2`, `Text="Venue subscription limit exceeded"`, and none of its symbols is subscribed. `market.market-data.max-sessions` limits the market-data sessions logged on at once: a Logon past it is refused (Artio answers with a Logout and disconnects; the venue logs the limit). A client logging on again while its old session is still active does not count against itself. Both default to 0, no limit. Without them, the venue was measured (T-0259) serving 400 sessions with 4,800 subscriptions over 100 instruments, every subscription answered within 4 s while trading.

### Rule D-20a — Conflation, Per Session (T-0259)

A market-data session's entry in `market.firms[].sessions[]` or `market.sessions.list[]` may set `conflation-interval-millis`, overriding the venue's `market.market-data.profile.conflation-interval-millis` (default 0) for that session, in either direction: 0 on a conflating venue means every update; an interval on a venue that does not conflate conflates that session only. A conflated session receives each book it subscribes to as a `35=W` at most once per interval, when the book has changed since the last one it was sent. Trade prints and `SecurityStatus (35=f)` are not conflated. It is not offered incremental refreshes: an incremental request is refused with `MDReqRejReason=6` under `update-type-mismatch=REJECT`, or served as full refresh under `VENUE_MODEL_WINS`. An unconflated session is served per event as before. The delivery contract is in `api-contracts.md` ("Market Data Delivery Contract").

**What a client sees under load.** Frames that cannot be queued for a subscriber, or that its connection pushes back, are dropped and handled by `market.market-data.profile.slow-consumer`: `RESYNC_AFTER_DROP` (default; one fresh `35=W`, then the normal stream), `DISCONNECT`, or `CLIENT_RECOVERS`. So the number of messages a subscriber receives for the same trading depends on how fast it reads: a slow reader gets fewer, later snapshots, never a stale book. Conflation makes that number fixed instead: at most one per interval per instrument.

### Rule D-21 — I/O Thread Crash Handling

If a market data I/O thread terminates abnormally (uncaught exception), the market data layer logs FATAL, closes all subscriber FIX sessions managed by that thread (clients receive a FIX `Logout`), and increments the `market.data.io.thread.crashes` counter. The remaining I/O threads (if `market.market-data.io-threads > 1`) continue serving their assigned subscribers; the crashed thread's subscribers are not redistributed and do not reconnect until the process is restarted. A process-level health check should alert on non-zero `io.thread.crashes`.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-MD-01 | `MarketDataRequest` (V) with `SubscriptionRequestType=1` receives a `MarketDataSnapshotFullRefresh` immediately from `DepthCache` | Unit + System[^md01] |
| AC-MD-02 | After a book-changing operation, all subscribed sessions receive `MarketDataSnapshotFullRefresh` on the next market-data thread cycle | Integration |
| AC-MD-03 | `MarketDataRequest` for an unknown symbol produces `MarketDataRequestReject` (Y), `MDReqRejReason=0` (Unknown symbol); the request creates no subscription state | Unit + System[^md03] |
| AC-MD-04 | Depth levels published bid-descending, ask-ascending, up to `depth` levels; fewer levels published when book has less liquidity | Unit |
| AC-MD-05 | Pool exhausted: event dropped; `market.data.book_changed.dropped` counter incremented; no exception; next successful event delivered normally | Unit |
| AC-MD-06 | `MarketDataRequest` with `SubscriptionRequestType=2` stops further snapshots for that session/symbol pair | Unit + System[^md06] |
| AC-MD-07 | Session disconnect: `SubscriptionRegistry` entry removed; no further snapshot delivery attempted | Integration |
| AC-MD-08 | On reconnect and re-subscribe: current `DepthCache` snapshot sent immediately | Integration |
| AC-MD-09 | Market-data thread suppresses dispatch when `isHeld()` is false (Topology B/C standby role) | Unit |
| AC-MD-10 | Two consecutive book changes produce two distinct `MarketDataSnapshotFullRefresh` messages when subscriber is keeping up (pool model; no coalescing at matching-to-marketdata boundary) | Integration |
| AC-MD-11 | Snapshot body is encoded once per book change; all subscribers receive identical body bytes (only per-session framing differs) | Unit |
| AC-MD-12 | With `io-threads=N`, new subscribers are assigned to the I/O thread with the fewest current subscribers (least-loaded); ties broken by lowest thread index; each thread writes only to its partition | Unit |
| AC-MD-13 | When a subscriber's socket write returns `EAGAIN`, the pending slot is retained; a subsequent snapshot for the same instrument overwrites the slot and increments `market.data.subscriber.coalesced`. The coalescing counter increments once per slot overwrite event — that is, once each time a newer `BookChanged` snapshot overwrites an unread pending snapshot for a subscriber. It does not increment per individual `EAGAIN` or per write attempt. | Unit |
| AC-MD-14 | A slow subscriber receiving coalesced updates sees only the latest book state; no stale intermediate snapshots are delivered | Integration |
| AC-MD-15 | One slow subscriber does not delay snapshot delivery to other subscribers (I/O thread isolation) | Integration |
| AC-MD-16 | I/O thread write order rotates per cycle (round-robin start offset); no subscriber consistently receives first or last write position | Unit |
| AC-MD-17 | In relay mode, primary writes pre-encoded snapshot body to the internal channel once per book change; relay processes receive and dispatch to their subscriber partitions | Integration |
| AC-MD-18 | Relay processes maintain a local read-only `DepthCache` copy, populated from the periodic `DUMP_BEGIN/DUMP_ENTRY/DUMP_END` broadcast and kept current by subsequent `SNAPSHOT` frames; relays do not decode `BookChanged` events directly and do not perform their own encoding | Integration |
| AC-MD-19 | On relay startup, the relay waits for the first `DUMP_END` frame on the internal channel before transitioning to ready state; `MarketDataRequest` messages received before ready state are queued and served immediately after the local DepthCache is populated | Integration |
| AC-MD-47 | The primary emits a `DUMP_BEGIN` / `DUMP_ENTRY` × N / `DUMP_END` sequence on the relay channel at the interval configured by `relay.dump-interval-ms`; the sequence covers all instruments in the DepthCache | Integration |
| AC-MD-48 | Each `SNAPSHOT` frame received by a relay updates the corresponding entry in the relay's local DepthCache copy, keeping it current between dump cycles | Unit |
| AC-MD-49 | Internal channel messages are distinguished by a one-byte type prefix: `0x01` = SNAPSHOT, `0x02` = DUMP_BEGIN, `0x03` = DUMP_ENTRY, `0x04` = DUMP_END; relays reject messages with unknown type bytes | Unit |
| AC-MD-20 | Relay failure: subscribers disconnect and reconnect to another relay; re-subscribe receives a fresh snapshot; no data loss | Integration |
| AC-MD-21 | With `relay.enabled=false` (Topology A), no relay channel is opened; the process operates as a standalone market-data server | Unit |
| AC-MD-22 | With `fields=[DEPTH]` (default), snapshots contain only Symbol, NoMDEntries, MDEntryType, MDEntryPx, MDEntrySize -- no additional tags | Unit |
| AC-MD-23 | With `fields=[DEPTH, ORDER_COUNT]`, each bid and ask entry includes NumberOfOrders (tag 346) | Unit |
| AC-MD-24 | With `fields=[DEPTH, LAST_TRADE]`, snapshots include an additional MDEntryType=2 (Trade) entry with last trade price and quantity after a fill occurs; omitted if no trade has occurred | Unit |
| AC-MD-25 | Superseded by T-0215: the FIX feed reports the trading phase in `35=f` (on change, and after a joiner's first snapshot), not inside `35=W`. See AC-MD-53 | Unit |
| AC-MD-26 | Field group configuration is resolved at startup; the composed writer chain has no conditional branches per encode invocation | Unit |
| AC-MD-27 | `LAST_TRADE` updates arrive via fill events independently of `BookChanged`; a fill with no book change still triggers a snapshot re-encode and dispatch | Integration |
| AC-MD-28 | `TRADING_STATUS` updates arrive via phase-change events independently of `BookChanged`; a phase transition with no book change still triggers a snapshot re-encode and dispatch | Integration |
| AC-MD-29 | If no enabled field group requires a given event source (fill or phase-change), the corresponding event queue is not created | Unit |
| AC-MD-30 | With `fields=[DEPTH, SESSION_STATS]`, snapshots include MDEntryType=7 (High), 8 (Low), 4 (Opening), 5 (Closing), and B (TradeVolume) entries after depth levels | Unit |
| AC-MD-31 | `SESSION_STATS` high/low/volume reset to zero at the start of each trading session (PRE_OPEN to OPENING_AUCTION or PRE_OPEN to CONTINUOUS transition) | Integration |
| AC-MD-32 | `SESSION_STATS` openPx is set to the first fill price of the session and does not change thereafter until the next session reset | Integration |
| AC-MD-33 | `SESSION_STATS` closePx is set to the closing auction uncrossing price (or last trade price if no closing auction) at the end of continuous/closing auction trading | Integration |
| AC-MD-34 | `SESSION_STATS` entries with zero price (no trades yet in session) are omitted from the snapshot | Unit |
| AC-MD-35 | `SESSION_STATS` shares fill event queue with `LAST_TRADE` and phase-change queue with `TRADING_STATUS`; enabling any sharing group creates the shared queue | Unit |
| AC-MD-36 | With `sink.enabled=true` and a configured `sink.type`, each snapshot encode results in a `MarketDataPoint` offered to the sink SPSC queue | Unit |
| AC-MD-37 | If the sink SPSC queue is full, the offer is dropped and `market.data.sink.dropped` counter is incremented; the market-data thread does not block | Unit |
| AC-MD-38 | The sink thread drains the SPSC queue and delegates to `TimeSeriesSink.writeBatch()` when batch-size or flush-interval threshold is reached | Unit |
| AC-MD-39 | `BatchingTimeSeriesSink` flushes on batch-size count threshold | Unit |
| AC-MD-40 | `BatchingTimeSeriesSink` flushes on flush-interval time threshold even if batch-size not reached | Unit |
| AC-MD-41 | With `sink.enabled=false`, no SPSC queue or sink thread is created; zero overhead | Unit |
| AC-MD-42 | `QuestDbTimeSeriesSink` writes data points via ILP and they are queryable via SQL (embedded engine test) | Unit |
| AC-MD-43 | `TimescaleDbTimeSeriesSink` creates the hypertable via Flyway migration and batch-inserts data points queryable via SQL (Testcontainers) | Integration |
| AC-MD-44 | `InfluxDbTimeSeriesSink` writes data points via Line Protocol and they are queryable via Flux (Testcontainers) | Integration |
| AC-MD-45 | Only the sink module on the classpath is instantiated; no other database drivers are loaded | Unit |
| AC-MD-46 | `MarketDataPoint` includes all fields from enabled field groups and omits fields from disabled groups | Unit |
| AC-MD-50 | Subscription request that would exceed `max-subscriptions-per-session` → `MarketDataRequestReject (Y)`, `MDReqRejReason=2`, Text contains "Subscription limit"; existing subscriptions for that session remain active | Unit |
| AC-MD-51 | `MarketDataRequest` with more `NoRelatedSym` entries than `max-symbols-per-request` → `MarketDataRequestReject (Y)`, `MDReqRejReason=2`, Text contains "Too many symbols"; no subscriptions created from that request | Unit |
| AC-MD-52 | Subscription to a HALTED or SUSPENDED instrument → accepted; current (frozen) DepthCache snapshot sent immediately; no further snapshots until a book-changing event occurs (behaviour is identical for HALTED and SUSPENDED — both states freeze the book from the market-data layer's perspective) | Integration |
| AC-MD-53 | Subscription to a HALTED instrument → the first snapshot is followed by a `35=f` whose `SecurityTradingStatus` reflects the halted state (T-0215, replaces the status-in-snapshot wording) | Unit + system |
| AC-MD-54 | Pool exhausted during a book change: `DepthCache` is **not** updated for the dropped event; a subscriber that (re)subscribes during the exhaustion window receives a snapshot reflecting the last pre-exhaustion book state, not the current state; `market.data.book_changed.dropped` counter is incremented | Unit |
| AC-MD-55 | `TRADING_STATUS` absent from configured field groups: WARN logged at startup with the standard message; no FATAL; process starts normally | Unit |
| AC-MD-56 | `TRADING_STATUS` present in configured field groups: no WARN emitted at startup | Unit |
| AC-MD-57 | I/O thread crash causes FIX Logout to all subscribers on that thread; FATAL logged; `market.data.io.thread.crashes` counter incremented; remaining threads unaffected | Unit |
| AC-MD-58 | Multiple symbols subscribed simultaneously by the same session each receive their own initial `MarketDataSnapshotFullRefresh` tagged with the correct `Symbol` (tag 55); per-subscription routing in `MarketDataFIXAcceptor.activeSubscriptions` is independent across symbols | Unit + System[^md58] |
| AC-MD-59 | A `MarketDataRequest` for a symbol whose `DepthCache` entry is empty (no resting orders) still produces an immediate initial `MarketDataSnapshotFullRefresh` with `NoMDEntries=0` | Unit + System[^md59] |
| AC-MD-60 | Multiple resting orders at the same price level on the same side are aggregated into a single depth entry whose `MDEntrySize` is the sum of the per-order display quantities (`OrderBook.depthSnapshot` aggregation) | System[^md60] |

[^md01]: Verified by `MarketDataFIXAcceptorRequestTest.shouldSendInitialSnapshot_whenSubscribingToKnownSymbol` and `MarketDataLifecycleSystemTest.subscribe_receivesInitialSnapshotImmediately`.
[^md03]: Verified by `MarketDataFIXAcceptorRequestTest.shouldRejectMarketDataRequest_whenSymbolIsUnknown` and `MarketDataLifecycleSystemTest.subscribeUnknownSymbol_marketDataRequestReject`.
[^md06]: Verified by `MarketDataFIXAcceptorRequestTest.shouldNotSendAnything_whenUnsubscribingFromKnownSymbol` and `MarketDataLifecycleSystemTest.unsubscribe_stopsFurtherSnapshots`.
[^md58]: Verified by `MarketDataFIXAcceptorRequestTest.shouldTrackSubscriptionsIndependently_acrossSymbols` and `MarketDataLifecycleSystemTest.multipleSymbolsSimultaneous_isolatedStreams`. The system test verifies per-subscription routing in `MarketDataFIXAcceptor`; per-instrument book isolation is not exercised because Topology A places both AAPL and MSFT on shard 0, sharing one `InstrumentProcessor` / `OrderBook`.
[^md59]: Verified by `MarketDataFIXAcceptorRequestTest.shouldSendEmptyBookSnapshot_whenSubscribingBeforeAnyOrders` and `MarketDataLifecycleSystemTest.emptyBookSnapshotPublished`.
[^md60]: Verified by `MarketDataLifecycleSystemTest.aggregationAcrossOrdersAtSamePriceLevel`. Aggregation is performed in `OrderBook.depthSnapshot` by summing per-order display quantities into a single per-price-level entry.

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.market-data.port` | integer | 9877 | FIX 4.4 acceptor port for market data subscribers; separate from the order-entry port (`market.order-entry.port`) |
| `market.market-data.depth` | positive integer | 1 | Number of price levels per side in snapshots |

**Operator guidance:** Depth values greater than 5 are not recommended on the critical path without profiling the matching-thread publish cost. Each increment adds `2 × 8` bytes to the BookChanged buffer traversal and `2` FIX tag-value pairs to the snapshot encode step. Measure matching-thread p99 latency at the target depth under expected subscriber load before production deployment.
| `market.market-data.pool-size` | integer (minimum: 2) | 4 | Pre-allocated `DirectBuffer` pool size per instrument |
| `market.market-data.queue-capacity` | integer | 16 | BookChanged SPSC queue capacity per instrument |
| `market.market-data.io-threads` | positive integer | 1 | Number of I/O threads in the fan-out pool |
| `market.market-data.fields` | ordered list of field groups | `[DEPTH]` | Field groups to include in snapshots |
| `market.market-data.relay.enabled` | boolean | `false` | Enable relay mode |
| `market.market-data.relay.role` | `primary`, `relay` | -- | Whether this process encodes snapshots or only fans out |
| `market.market-data.relay.channel` | URI string | -- | Internal channel URI (e.g. `chronicle:///var/data/md-relay` or `tcp://primary-host:9100`) |
| `market.market-data.relay.count` | integer | -- | Number of relay processes. Informational only — used for operator documentation and capacity planning; not enforced by the runtime and not referenced by any built-in metric or alert. Operators may omit this key. Setting an incorrect value (e.g. `count=3` when only 2 relays are deployed) has no runtime effect — the engine does not validate or act on this value. |
| `market.market-data.relay.dump-interval-ms` | positive integer | `5000` | Interval at which the primary broadcasts a full DepthCache dump to the relay channel |
| `market.market-data.relay.pre-ready-queue-capacity` | positive integer | `64` | Maximum number of `MarketDataRequest` messages queued while the relay is initializing (before `DepthCache` is populated from the dump broadcast). When the queue is full, further requests are rejected with `MarketDataRequestReject` (MDReqRejReason=2, Text='Relay not ready — queue full') and must be retried by the subscriber. |
| `market.market-data.relay.upstream-stale-timeout-ms` | non-negative integer | `10000` | Maximum milliseconds the relay tolerates an upstream connection outage before closing all subscriber FIX sessions and reconnecting (Rule D-09b). `0` = unlimited (relay waits indefinitely; not recommended in production). |
| `market.market-data.relay.port` | positive integer | -- | FIX port on which this relay process accepts subscriber connections; distinct per relay process; required when `role=relay` |
| `market.market-data.relay.upstream-host` | string | -- | Hostname or IP address of the upstream primary market-data process; required when `role=relay`; ignored when `role=primary` |
| `market.market-data.relay.upstream-port` | positive integer | -- | Port on which the upstream primary exposes its relay channel; required when `role=relay`; ignored when `role=primary` |
| `market.market-data.relay.max-subscribers` | positive integer | `50` | Maximum number of FIX subscriber sessions this relay process will accept; connections beyond this limit are rejected at the FIX session layer |
| `market.market-data.sink.enabled` | boolean | `false` | Enable time-series capture |
| `market.market-data.sink.type` | `questdb`, `timescaledb`, `influxdb` | -- | Selects the auto-configured sink implementation |
| `market.market-data.sink.batch-size` | integer | 1000 | Maximum data points per batch write |
| `market.market-data.sink.flush-interval-ms` | integer | 1000 | Maximum time between flushes (ms) |
| `market.market-data.sink.queue-capacity` | integer | 65536 | SPSC queue capacity between market-data thread and sink thread |
| `market.market-data.sink.retention-days` | positive integer | 7 | How many calendar days of time-series data the `TimeSeriesSink` retains; records older than this age are eligible for automatic purging by the sink (implementation-dependent: QuestDB uses TTL partition drop, TimescaleDB uses policy, InfluxDB uses bucket retention); `0` = unlimited (no automatic purge) |
| `market.market-data.max-subscriptions-per-session` | integer | (not configured) | Maximum concurrent active subscriptions per session; absent = unlimited |
| `market.market-data.max-symbols-per-request` | integer | (not configured) | Maximum `NoRelatedSym` entries per `MarketDataRequest`; absent = unlimited |
| `market.market-data.max-subscriptions` | integer ≥ 0 | `0` (no limit) | Maximum instrument subscriptions across all market-data sessions (T-0259, Rule D-20) |
| `market.market-data.max-sessions` | integer ≥ 0 | `0` (no limit) | Maximum market-data sessions logged on at once; a Logon past it is refused (T-0259, Rule D-20) |
| `market.market-data.profile.conflation-interval-millis` | milliseconds ≥ 0 | `0` (every update) | The venue's conflation interval, for sessions that set none of their own (Rule D-20a) |
| `market.firms[].sessions[].conflation-interval-millis`, `market.sessions.list[].conflation-interval-millis` | milliseconds ≥ 0 | (the venue's) | One market-data session's own conflation interval (T-0259, Rule D-20a); negative stops the venue at start-up naming the key |
| `market.market-data.book-changed-log-dir` | directory path | required (Topology B) | Directory for the Chronicle Queue `BookChanged` event log; written by the matching layer, tailed independently by the primary and standby market data processes; not applicable in Topology C (Aeron multicast) or Topology A (in-process transport) |
| `market.marketdata.heartbeat-interval-seconds` | Integer | 30 | HeartBtInt (tag 108) value advertised by the market data FIX acceptor to connecting subscribers. Subscribers should send Heartbeat (35=0) messages at this interval. |

## Named Counters

| Counter name | Incremented when |
|-------------|-----------------|
| `market.data.book_changed.dropped` | A `BookChanged` event is dropped because the per-instrument buffer pool is exhausted (pool.poll() returns null) or the `BookChanged` queue is full. Alert on sustained non-zero values — indicates the market-data consumer is lagging behind the matching thread. |

**Pool leak detection:** if a buffer is held for longer than `market.marketdata.max-buffer-hold-ms` (default 5000 ms) without being released, the pool emits a WARN log entry identifying the buffer slot and the last known holder thread. This aids diagnosis of pool exhaustion under subscriber back-pressure.

## Edge Cases

- Subscription to a HALTED or SUSPENDED instrument: subscription accepted; current (frozen) DepthCache snapshot delivered immediately; no further snapshots until a book-changing or phase-change event occurs; `TRADING_STATUS` in snapshot reflects halted state if field group is enabled
- TRADING_STATUS not in configured field groups: phase-change events do not trigger snapshot re-encode; subscribers receive no notification of phase transitions via the market data feed. Operators requiring halt notifications must include `TRADING_STATUS` in `market.market-data.fields`. This is a consequence of AC-MD-29 (no phase-change queue created when the field group is absent)

When the `TRADING_STATUS` field group is **disabled**: a market-wide or instrument-specific halt does not produce any additional `MarketDataSnapshotFullRefresh` message beyond what the normal book-change flow produces. Subscribers that do not configure `TRADING_STATUS` cannot detect halt state from the market data feed and must use the Admin API or a separate notification channel to detect trading halts.
- Pool exhausted (matching thread cannot claim a buffer): event dropped, counter incremented, no exception; DepthCache not updated for dropped event; next successful event delivers current book state
- Slow subscriber (socket not writable): pending snapshot retained and overwritten by newer snapshot; subscriber always receives latest state when socket drains; no consistency loss since every message is a full refresh
- Session disconnect: all subscription entries removed; no further snapshot delivery; on reconnect, client must re-subscribe and receives current DepthCache snapshot immediately
- Relay failure: subscribers disconnect and must reconnect to another relay; no state lost since subscribers re-subscribe and receive a fresh snapshot
- Primary failure (Topology B/C): handled by warm-standby mechanism (Feature 013); standby primary takes over; relays continue tailing the channel
- Relay lag: newer snapshots overwrite older unread ones via coalescing; relay subscribers see latest state when relay catches up
- No book change since relay started: relay requests full DepthCache dump from primary at startup; serves initial snapshots from local copy
- `SESSION_STATS` entries with zero price (no trades yet in session): omitted from the snapshot
- Sink SPSC queue full: data point dropped, counter incremented; market-data thread never blocks
- `sink.enabled=false`: no queue or thread created; zero overhead

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [005 -- FIX Session](../005-fix-session/) | Market data served on separate port B; cross-port messages rejected |
| [008 -- Cancel-on-Disconnect](../008-cancel-on-disconnect/) | CancelAll coalesces BookChanged events (single event per instrument after all cancels) |
| [013 -- Market Data HA](../013-marketdata-ha/) | Warm-standby lease protocol for market-data layer |
