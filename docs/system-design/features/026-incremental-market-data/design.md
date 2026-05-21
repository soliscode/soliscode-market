# Feature 026 — Incremental Market Data Feed: Design

## Summary

Feature 026 extends the existing market data subsystem (Feature 006) with a per-level incremental feed using the FIX 4.4 `MarketDataIncrementalRefresh (35=X)` message type. The matching layer, which already emits `BookChanged` events carrying a full depth snapshot onto the off-critical-path queue, is extended to instead emit `BookDelta` events carrying only the specific price levels that changed (ADD, MODIFY, or DELETE per level). Both event types share a single typed per-instrument queue distinguished by a one-byte type prefix, preserving strict emission order. The market-data layer is extended to apply `BookDelta` events to `DepthCache` in place, encode a `35=X` message body once per event, and fan it out to incremental subscribers with per-session FIX framing applied at write time — a direct extension of the serialize-once invariant from Feature 006 Rule D-06. Slow incremental subscribers degrade gracefully through a unified pending slot that upgrades from a `DELTA` frame to a `SNAPSHOT` frame on coalesce. The relay channel protocol gains a `DELTA` frame type (`0x05`) and each relay tracks a per-subscriber boolean flag to forward only the correct frame types. The standby market data process applies `BookDelta` events to its `DepthCache` identically to the primary, so that its book state is always current at the moment of promotion. The key design challenge is threading three independent concerns — off-critical-path queue multiplexing, serialize-once encoding for arbitrary subscriber counts, and coalescing semantics that preserve subscriber convergence — through a single coherent extension to the Feature 006 architecture without breaking any existing snapshot behavior.

## Scope

**In scope:**
- `BookDelta` event structure: fields, pool lifecycle, and emission triggers in the matching layer
- Per-instrument typed off-critical-path queue carrying both `BookDelta` and `BookChanged` events
- `MDUpdateType=1` subscription mode: initial snapshot baseline and subsequent delta stream
- Serialize-once `35=X` body encoding with per-session FIX framing at write time
- `DepthCache` in-place patching from `BookDelta` level entries (ADD, MODIFY, DELETE)
- Slow-subscriber coalescing degradation: unified pending slot upgrading from `DELTA` to `SNAPSHOT`
- `RptSeq` continuity, gap detection protocol, and subscriber re-subscription flow
- Relay channel extension: `DELTA` frame type (`0x05`), per-subscriber boolean flag, relay coalescing
- Standby `DepthCache` catch-up via `BookDelta` event application
- Phase interactions: halt (empty-snapshot broadcast), auction uncross, end-of-day
- HA failover: incremental subscribers receive fresh initial snapshot from new primary on reconnect
- Incremental feed enablement flag (`market.market-data.incremental.enabled`)
- `max-delta-entries` fallback to `BookChanged` when a single operation affects more levels than the limit
- Coexistence of snapshot (`MDUpdateType=0`) and incremental (`MDUpdateType=1`) subscriptions per session

**Out of scope:**
- Base subscription lifecycle, `DepthCache` structure, and `BookChanged` event format — unchanged from [Feature 006](../006-market-data/requirements.md)
- Warm-standby lease protocol and planned handoff — unchanged from [Feature 013](../013-marketdata-ha/requirements.md)
- FIX session-level acceptor details for the market data port — unchanged from [Feature 005](../005-fix-session/requirements.md)
- Market phase and auction state machine — defined in [Feature 016](../016-market-phases-auctions/requirements.md)
- Persistence of `BookDelta` events — they are derived state, fully rebuildable from the command log; no persistence dependency
- Time-series database capture of incremental events — out of scope for v1; the sink receives `BookChanged`-derived data points unchanged
- Per-subscriber depth filtering
- Replay of missed deltas on gap recovery (recovery is always a full snapshot)

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| How should the `BookDelta` buffer pool be structured relative to the existing `BookChanged` pool? | Dedicated per-instrument `DirectBuffer` pool for `BookDelta` events, mirroring the `BookChanged` pool model exactly. Each instrument has an independent pool sized by `max-delta-entries`. Pool exhaustion is independently observable per event type via a dedicated counter. | The `BookChanged` pool model (ADR-007) was designed to preserve FIFO ordering for a future incremental feed; `BookDelta` events have the same lifecycle requirements and the same single-producer / single-consumer ownership contract. Mirroring the model adds no new concepts and reuses the proven pool-and-queue pattern. Independent pools per event type allow each to be tuned and monitored separately without cross-event interference. |
| How should the standby handle `BookDelta` events to stay current for promotion? | Standby applies `BookDelta` events to its `DepthCache` using the same per-level ADD/MODIFY/DELETE logic as the primary. `DepthCache` is always accurate at the moment of promotion. No continuity guarantee is provided to incremental subscribers across failover (Rule IMD-13). | The standby's correctness guarantee for Feature 013 rests on tailing the same event stream as the primary. Extending that guarantee to cover `BookDelta` events is the minimal-change path: apply deltas exactly as the primary does, keep `DepthCache` current, and rely on the standard re-subscription flow to re-establish subscriber baselines after failover. Attempting to preserve delta continuity across failover would require replicating per-subscriber sequence numbers, which conflicts with the stateless registry model (Feature 013 MDA-05). |
| How should `BookDelta` level entries be applied to `DepthCache`? | Apply `BookDelta` level entries directly in place: ADD inserts a new level (shifting others in the sorted array as necessary), MODIFY updates the quantity at the matching price level, DELETE removes the level. O(depth) per delta entry. | This is consistent with all industry practice for in-memory depth cache maintenance. The sorted level array is small (bounded by `market.market-data.depth`, typically 1–10 entries), so O(depth) linear scan is negligible. The alternative — rebuilding `DepthCache` from a full snapshot on every `BookDelta` — would require the market-data layer to carry the full book state in each delta event, defeating the purpose of a delta feed. |
| How should the `35=X` message body be encoded relative to subscriber count? | Encode the `MarketDataIncrementalRefresh (35=X)` body once per `BookDelta` event. Fan out pre-encoded bytes to all incremental subscribers with per-session FIX framing applied at write time. O(1) encoding cost regardless of subscriber count. | This is a direct extension of Feature 006 Rule D-06 (serialize-once invariant). The `35=X` body is identical for all subscribers of the same instrument; only `BeginString`, `BodyLength`, `MsgSeqNum`, `SenderCompID`, `TargetCompID`, `SendingTime`, `CheckSum`, and `MDReqID` vary per session. Encoding once and re-framing per session is the only approach consistent with the serialize-once invariant and with bounded encoding cost as subscriber count grows. |
| How should events be ordered on the off-critical-path queue when both `BookDelta` and `BookChanged` events must be emitted for the same instrument? | Single shared per-instrument queue carrying both `BookDelta` and `BookChanged` events, distinguished by a one-byte type prefix. Strict emission order is preserved automatically. Both pool types enqueue buffer references onto the same queue. No merge step is needed. | The matching layer's `InstrumentProcessor` emits exactly one event per book-changing operation (Rule IMD-02). A single queue eliminates any ordering ambiguity: the market-data consumer processes events in the order they were enqueued, applying `DepthCache` patches and fan-out decisions based on the type byte. Two queues per instrument would require a merge step in the consumer, adding complexity and the risk of ordering violations. The one-byte type extension reuses the existing channel framing precedent from the relay protocol (Feature 006, AC-MD-49). |
| How should the relay's pending slot behave for incremental subscribers? | Single unified pending slot per subscriber per instrument in the relay, holding either a `DELTA` or `SNAPSHOT` frame. Coalescing upgrades the slot from `DELTA` to `SNAPSHOT` per Rule IMD-12. Unambiguous delivery order; mirrors the primary's coalescing model. | A unified slot is the minimal-state model: one slot per subscriber per instrument, as in Feature 006. The upgrade rule (DELTA → SNAPSHOT on second arrival) mirrors exactly how the primary handles slow incremental subscribers (Rule IMD-08). Two slots — one for `DELTA` and one for `SNAPSHOT` — would allow a subscriber to receive a stale delta followed by a newer snapshot in indeterminate order, which violates convergence. A single unified slot eliminates that ambiguity. |

### Additional Design Decisions

| Question | Answer | Rationale |
|----------|--------|-----------|
| When a book-changing operation affects more levels than `max-delta-entries`, what does the matching layer emit? | The matching layer emits a `BookChanged` event (full snapshot) instead of a `BookDelta`. The market-data layer distributes this as a `35=W` to snapshot subscribers and as a `35=W` to incremental subscribers, acting as an implicit re-sync point. | Bounding the maximum delta size keeps buffer allocation fixed at startup and constrains the maximum `35=X` message size. The fallback to `BookChanged` ensures correctness: the next `35=X` received by an incremental subscriber will have a non-contiguous `RptSeq`, triggering gap detection and re-subscription. |
| Which component is responsible for gap detection? | Gap detection is exclusively the responsibility of the subscriber. The server takes no action in response to a gap. | The stateless server model (no per-subscriber book state on the server side) means the server has no way to know what the subscriber last received. Subscriber-side gap detection is standard practice for FIX incremental feeds and is consistent with the stateless relay design from Feature 006. |
| How are halt and end-of-day events delivered to incremental subscribers? | As a `MarketDataSnapshotFullRefresh (35=W)` broadcast to all subscribers (snapshot and incremental), consistent with Rule IMD-09. For halt, the snapshot carries the current (non-empty) frozen book state. For end-of-day, the snapshot carries zero depth. | A series of DELETE deltas for every level is functionally equivalent but more complex. A single full snapshot is unambiguous, easier to implement, and consistent with how new subscribers are initialized. |

## Implementation Approach

### BookDelta Event Structure

Each `BookDelta` event carries:

- **Instrument identity** — identifies the book that changed.
- **Sequence number** — the same per-instrument monotonic counter shared with `BookChanged`. The counter increments for every `BookDelta` or `BookChanged` event emitted for the instrument. It starts at 1 when the matching process starts and does not reset within a session.
- **Type byte** — the one-byte prefix on the shared queue distinguishing a `BookDelta` buffer from a `BookChanged` buffer.
- **One or more level entries**, each containing: side (buy or sell), price (fixed-point × 10,000), aggregate quantity after the operation (zero on DELETE), update action (ADD, MODIFY, or DELETE), and optionally order count (when the `ORDER_COUNT` field group is enabled).

The buffer is pre-allocated from a per-instrument `BookDelta` pool at startup. The pool is sized to hold `market.market-data.incremental.delta-buffer-size` bytes per buffer, computed from `max-delta-entries` at startup if not explicitly configured.

### Off-Critical-Path Queue: Single Typed Queue

The per-instrument off-critical-path queue carries both `BookDelta` and `BookChanged` buffer references as a single ordered stream. A one-byte type prefix at the head of each buffer distinguishes the event type. The market-data consumer reads the type byte first and branches:

- Type `DELTA`: patch `DepthCache`, encode `35=X` once, fan out to incremental subscribers, release buffer to `BookDelta` pool.
- Type `SNAPSHOT`: update `DepthCache` (full overwrite), encode `35=W` once, fan out to snapshot subscribers (and as a re-sync `35=W` to incremental subscribers if this was a `max-delta-entries` fallback), release buffer to `BookChanged` pool.

The matching layer's `InstrumentProcessor` emits exactly one event per book-changing operation and always onto the same queue. No merge, no coordination, no ordering ambiguity.

**BookDelta pool lifecycle:** the matching thread claims a `BookDelta` buffer before writing level entries. If the pool is exhausted, the event is dropped, the `market.data.book_changed.dropped` counter is incremented (shared counter, consistent with Feature 006 pool-exhaustion semantics), and the `DepthCache` is not updated for the dropped event. The buffer is released back to the pool by the market-data consumer after the `35=X` body has been encoded and fan-out has begun.

### MDUpdateType=1 Subscription Flow

When a subscriber sends `MarketDataRequest (35=V)` with `MDUpdateType=1` for an instrument:

1. The subscription is accepted and recorded with a flag indicating incremental mode.
2. The market-data layer immediately encodes and delivers a `MarketDataSnapshotFullRefresh (35=W)` from `DepthCache`, with `RptSeq` set to the most recent sequence number. This establishes the subscriber's baseline.
3. Subsequent `BookDelta` events for that instrument are forwarded as `MarketDataIncrementalRefresh (35=X)` with monotonically increasing `RptSeq` values.
4. No delta is delivered to the subscriber until the initial snapshot write has completed.

Subscription count limits from Feature 006 (Rule D-20) apply equally to incremental subscriptions. Each incremental subscription for one instrument counts as one subscription against the per-session limit.

### Serialize-Once 35=X Encoding

For each `BookDelta` event consumed from the queue, the market-data consumer encodes the `MarketDataIncrementalRefresh (35=X)` body once: `MDReqID` (echoed from the session's subscription record), `RptSeq` (from the `BookDelta` sequence number), and the `NoMDEntries` repeating group (one entry per level change, with `MDUpdateAction`, `MDEntryType`, `MDEntryPx`, `MDEntrySize`, and optionally `NumberOfOrders`).

The encoded body is then fanned out to all incremental subscribers for that instrument. Per-session FIX framing (`BeginString`, `BodyLength`, `MsgSeqNum`, `SenderCompID`, `TargetCompID`, `SendingTime`, `CheckSum`) is applied at write time by the I/O thread, exactly as for snapshot fan-out. Since `MDReqID` varies per subscriber (each subscriber's request carries its own `MDReqID`), the per-session framing step must also substitute the correct `MDReqID` for each session.

### Slow-Subscriber Coalescing Degradation

The unified pending slot per subscriber per instrument holds either a `DELTA` frame (a `35=X` body) or a `SNAPSHOT` frame (a `35=W` body from `DepthCache`).

When a `BookDelta` event arrives and the subscriber's socket is not writable:
- If the slot is empty, the `35=X` body is placed in the slot.
- If the slot holds a `35=X` (DELTA), the pending delta is discarded, a fresh `35=W` is encoded from the current `DepthCache` state with the incoming `BookDelta`'s sequence number as `RptSeq`, and placed in the slot. The `market.data.subscriber.coalesced` counter is incremented.
- If the slot holds a `35=W` (SNAPSHOT), the snapshot is refreshed in place with the current `DepthCache` state and the incoming sequence number. The counter is incremented again.

When the subscriber's socket drains:
- A `35=X` slot is delivered normally; the subscriber's `RptSeq` sequence continues unbroken.
- A `35=W` slot is delivered; the subscriber detects a gap upon the next `35=X` (non-contiguous `RptSeq`) and re-subscribes with a fresh `MarketDataRequest`.

### DepthCache In-Place Patching

The market-data consumer applies each `BookDelta` to `DepthCache` before encoding the `35=X` body. Each level entry is applied independently in the order it appears in the event:

- **ADD**: insert a new level at the correct sorted position (bid levels descending by price, ask levels ascending). If the book is at its configured depth and a new level is added beyond the depth boundary, it is not inserted (invisible to subscribers and to `DepthCache`) — the delta entry carries the aggregate quantity at that level but the level itself is below the published depth.
- **MODIFY**: locate the entry matching the price level and update its quantity.
- **DELETE**: locate the entry matching the price level and remove it, compacting the array.

Each operation is O(depth) in the number of tracked levels. After all level entries for a `BookDelta` event are applied, `DepthCache` reflects the book state corresponding to the event's sequence number.

The `DepthCache` is also updated by `BookChanged` events (full overwrite, as in Feature 006). The invariant is: `DepthCache` always reflects the book state of the most recently processed event (delta or snapshot) on the queue.

### Relay DELTA Frame (0x05)

The relay channel protocol is extended with frame type `0x05` (`DELTA`), carrying the pre-encoded `35=X` body produced by the primary's market-data consumer. Existing frame types are unchanged: `0x01` (`SNAPSHOT`), `0x02` (`DUMP_BEGIN`), `0x03` (`DUMP_ENTRY`), `0x04` (`DUMP_END`).

At `MarketDataRequest` time, the relay records a boolean `incremental` flag per subscriber. On each incoming frame from the primary:

- `DELTA (0x05)` frames are forwarded only to subscribers whose flag is set.
- `SNAPSHOT (0x01)` frames for non-empty book states are forwarded only to subscribers whose flag is not set.
- `SNAPSHOT (0x01)` frames carrying the halt or end-of-day empty-depth event are forwarded to all subscribers regardless of flag (Rule IMD-12), because these events reset incremental subscriber state.

The relay does not decode the frame body. It maintains a local `DepthCache` copy updated by incoming `SNAPSHOT` and `DUMP_ENTRY` frames (unchanged from Feature 006). This local copy is used for relay-level coalescing.

**Relay coalescing:** the relay maintains a unified pending slot per subscriber per instrument (mirroring the primary's model). If a `DELTA` frame arrives for a subscriber with a pending `DELTA` in its slot, the slot is replaced with a `SNAPSHOT` frame encoded from the relay's local `DepthCache`, and the `market.data.subscriber.coalesced` counter is incremented.

### Standby DepthCache Catch-Up

The standby market-data process tails the same event stream as the primary. For each event on the queue:

- `BookChanged` events: apply the full depth overwrite to `DepthCache` (unchanged from Feature 013).
- `BookDelta` events: apply the level entries to `DepthCache` using the same ADD/MODIFY/DELETE logic as the primary.

The standby does not publish snapshots or deltas while it holds the lease unacquired (Feature 013 Rule 1, MDA-03). Its `DepthCache` is always current at the moment of promotion.

### Phase Interactions

| Event | Behavior |
|-------|---------|
| HALTED or SUSPENDED transition | Matching layer emits a `BookChanged` event for the current (non-empty) frozen book state. Market-data consumer encodes a `35=W` and broadcasts it to all subscribers (snapshot and incremental). No further deltas until trading resumes. |
| End-of-day cancellation (all resting orders cancelled) | Matching layer emits a `BookChanged` event with empty depth. Market-data consumer encodes a `35=W` with zero levels and broadcasts it to all subscribers. |
| Auction uncross | `BookDelta` events are emitted after uncross completion, carrying MODIFY or DELETE actions for each affected price level. Not interleaved with individual fill events. |
| PRE_OPEN, INTRADAY_AUCTION collection, PRE_CLOSE | `BookDelta` events emitted normally for limit order submissions and cancels. |
| Resume from HALTED or SUSPENDED | First book-changing operation emits a `BookDelta` normally. Sequence counter continues monotonically. |

### HA Failover

On failover (planned or unplanned), incremental subscribers experience a TCP disconnect identically to snapshot subscribers. On reconnect to the new primary:

1. The subscriber sends `MarketDataRequest (35=V)` with `MDUpdateType=1`.
2. The new primary treats this as a fresh incremental subscription: delivers an initial snapshot from `DepthCache` (which is current, having been maintained continuously by the standby) followed by subsequent deltas.
3. `RptSeq` is contiguous from the new subscription's initial snapshot forward. Subscribers must not rely on `RptSeq` continuity across a failover-induced reconnect — the reconnect resets the subscriber's baseline via the initial snapshot.

## Data Flow

The following sequence shows a single book-changing operation with one active incremental subscriber and one active snapshot subscriber in the primary (Topology A / Topology B primary role). The relay path is shown separately after the main sequence.

```mermaid
sequenceDiagram
    participant MP as Matching Layer (InstrumentProcessor)
    participant BP as BookDelta Pool
    participant Q as Off-Critical-Path Queue (typed)
    participant MD as Market Data Consumer
    participant DC as DepthCache
    participant ENC as Delta Encoder (serialize-once)
    participant IO as I/O Thread Pool
    participant IS as Incremental Subscriber
    participant SS as Snapshot Subscriber

    MP->>BP: claim BookDelta buffer
    BP-->>MP: buffer reference
    MP->>MP: write level entries into buffer (type=DELTA, seq=N)
    MP->>Q: enqueue buffer reference
    MD->>Q: dequeue buffer reference
    MD->>MD: read type byte = DELTA
    MD->>DC: apply level entries (ADD/MODIFY/DELETE)
    MD->>ENC: encode 35=X body once (RptSeq=N, NoMDEntries with all level changes)
    ENC-->>MD: pre-encoded body
    MD->>IO: dispatch encoded body to incremental subscriber partition
    MD->>BP: release buffer back to pool
    IO->>IS: apply per-session FIX framing, write 35=X to socket
    Note over SS: snapshot subscriber receives no message for this BookDelta event

    alt slow incremental subscriber (socket not writable)
        IO->>IO: check pending slot for IS
        IO->>IO: slot empty -- place 35=X in slot
        Note over IS: delivery deferred until socket drains
    end

    alt second BookDelta arrives while slot holds 35=X
        IO->>DC: read current DepthCache state
        IO->>IO: encode 35=W from DepthCache (RptSeq=N+1)
        IO->>IO: replace slot with 35=W (SNAPSHOT upgrade), increment coalesced counter
        Note over IS: subscriber will receive 35=W on drain, then detect gap, then re-subscribe
    end
```

### Relay DELTA Frame Propagation

```mermaid
sequenceDiagram
    participant MDPri as Market Data Primary
    participant RC as Relay Channel
    participant RLY as Relay Process
    participant RDC as Relay DepthCache
    participant IS as Incremental Subscriber (via relay)
    participant SS as Snapshot Subscriber (via relay)

    MDPri->>RC: emit DELTA frame (0x05) with pre-encoded 35=X body
    RC-->>RLY: DELTA frame received
    RLY->>RLY: check subscriber flags
    RLY->>IS: forward DELTA frame (flag=true), apply per-session framing
    Note over SS: DELTA frame not forwarded (flag=false)

    alt SNAPSHOT frame (book change triggers BookChanged fallback)
        MDPri->>RC: emit SNAPSHOT frame (0x01) with pre-encoded 35=W body
        RC-->>RLY: SNAPSHOT frame received
        RLY->>RDC: update relay DepthCache
        RLY->>SS: forward SNAPSHOT frame (flag=false), apply per-session framing
        Note over IS: SNAPSHOT frame not forwarded unless empty-depth (halt/EOD)
    end

    alt halt or end-of-day (empty-depth SNAPSHOT frame)
        MDPri->>RC: emit SNAPSHOT frame (0x01, zero depth levels)
        RC-->>RLY: SNAPSHOT frame received
        RLY->>RDC: update relay DepthCache (empty)
        RLY->>IS: forward to incremental subscriber (all subscribers regardless of flag)
        RLY->>SS: forward to snapshot subscriber
    end
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| `BookDelta` pool exhausted (all buffers in use) | Event dropped, `market.data.book_changed.dropped` counter incremented, `DepthCache` not updated for the dropped event. The next successfully delivered event returns `DepthCache` to an accurate state. | Consistent with Feature 006 Rule D-04 pool-exhaustion semantics. The alternative — blocking the matching thread — violates the allocation-free hot-path constraint. |
| Incremental subscriber detects `RptSeq` gap | Subscriber sends a new `MarketDataRequest (35=V)` with `SubscriptionRequestType=1` and `MDUpdateType=1`. The server cancels the existing subscription for that instrument on that session and immediately delivers a fresh initial snapshot from `DepthCache`, followed by subsequent deltas. | Server-side gap tracking is incompatible with the stateless server model. Subscriber-side detection and re-subscription is the standard pattern for FIX incremental feeds and requires no server-side state. |
| `max-delta-entries` exceeded for a single book-changing operation | Matching layer emits `BookChanged` instead of `BookDelta`. Market-data consumer distributes as `35=W` to both snapshot and incremental subscribers. Incremental subscriber detects a gap on the next `35=X` and re-subscribes. | Bounding the delta event size keeps buffer allocation fixed. The `BookChanged` fallback is the correct safety valve: it delivers a correct full snapshot at the cost of a subscriber re-subscription cycle. |
| Relay `DELTA` frame lost (relay failure) | Relay subscribers receive a TCP disconnect and must reconnect. On reconnect, the relay serves a fresh initial snapshot from its local `DepthCache` after the subscriber re-subscribes. | Consistent with Feature 006 relay failure handling (AC-MD-20). The relay's local `DepthCache` is maintained by incoming `SNAPSHOT` and `DUMP_ENTRY` frames and is current within the dump interval. |
| Slow incremental subscriber (socket not writable on delta arrival) | First coalesce: pending delta slot replaced with `35=W` from `DepthCache`; `market.data.subscriber.coalesced` counter incremented. Subsequent coalesces: snapshot refreshed in place with latest `DepthCache` state and updated `RptSeq`. On drain: subscriber receives `35=W`, detects non-contiguous `RptSeq` on next `35=X`, and re-subscribes. | Bounded memory (one slot per subscriber per instrument), subscriber convergence guaranteed, no forced disconnect for brief slowdowns. Consistent with Feature 006 coalescing model (Rule D-08). |
| Relay-level coalesce for slow incremental subscriber | Relay slot upgraded from `DELTA` to `SNAPSHOT` from relay's local `DepthCache`; counter incremented. Behavior is identical to primary-level coalescing. | Same rationale as primary-level coalescing. The relay maintains a local `DepthCache` for this purpose. |
| `market.market-data.incremental.enabled=false` with `MDUpdateType=1` request | `MarketDataRequestReject (35=Y)`, `MDReqRejReason=99`, `Text="Incremental feed not enabled"`. Matching layer still emits `BookDelta` events; market-data consumer discards them when the feature is disabled. | Disabling the feature at the market-data consumer rather than the matching layer avoids a configuration dependency between the two layers. The matching layer's event type selection is a local decision based on its own configuration. |
| `MarketDataRequest` with `MDUpdateType=1` exceeds `max-subscriptions-per-session` | `MarketDataRequestReject (35=Y)`, `MDReqRejReason=99`, `Text="Subscription limit exceeded"`. Existing subscriptions unaffected. | Consistent with Feature 006 Rule D-20 and Rule IMD-11. Incremental subscriptions count against the same limit as snapshot subscriptions. |
| `MarketDataRequest` with `MDUpdateType=1` for an unknown symbol | `MarketDataRequestReject (35=Y)`, `MDReqRejReason=0` (Unknown Symbol). | Consistent with Feature 006 AC-MD-03. Symbol validation occurs before subscription mode is evaluated. |
| Sequence number rollover | Subscriber observes an apparent gap (very large `RptSeq` followed by a small one) and re-subscribes. Server treats rollover as normal. The fresh initial snapshot carries the new sequence number as the baseline. | Standard handling; rollover is a rare but defined edge case. Re-subscription is the correct recovery path regardless of the gap source. |
| Session disconnect | All subscription entries (snapshot and incremental) for the session are removed. No further delivery attempted. | Consistent with Feature 006 AC-MD-07. No special handling needed for incremental subscriptions. |

## Open Questions

None. All design decisions have been resolved and are recorded in the Derivation Notes above.
