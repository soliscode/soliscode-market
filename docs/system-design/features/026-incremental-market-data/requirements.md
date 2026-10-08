# Feature 026 — Incremental Market Data Feed: Requirements

> See [design.md](design.md) for design decisions and approach.
> This feature extends the base market data subscription model defined in [../006-market-data/requirements.md](../006-market-data/requirements.md).

---

## Derivation Notes

The following decisions were pre-confirmed and are recorded here for traceability.

| Decision | Choice | Rationale |
|----------|--------|-----------|
| Delta source | Matching layer emits `BookDelta` events carrying only changed price levels (ADD/MODIFY/DELETE per level) alongside the existing `BookChanged` (full snapshot) event | The matching layer already knows exactly what operation caused the book change and can annotate it at the source at zero incremental cost; no additional book traversal required for delta computation |
| FIX message type for incremental updates | `MarketDataIncrementalRefresh (35=X)` with `MDUpdateAction` (tag 279) and `RptSeq` (tag 83) | Standard FIX 4.4 message and entry layout, readable by a stock FIX 4.4 decoder (T-0215). `RptSeq` (tag 83) at message level is the one extension: FIX 4.4 does not define it on `35=W` / `35=X`, and a strictly validating client must allow it. See `api-contracts.md`, "Market Data Message Layouts" |
| Subscriber model | Honor FIX tag 265 (`MDUpdateType`) on `MarketDataRequest (35=V)`: `MDUpdateType=0` (or absent) = existing snapshot behavior; `MDUpdateType=1` = initial full snapshot followed by `35=X` deltas | Backward-compatible with all existing snapshot subscribers; single request field distinguishes the two modes |
| Per-subscriber delta baseline | Stateless server: deltas emitted in sequence order; subscribers use `RptSeq` (tag 83) to detect gaps; recovery is always a full snapshot from `DepthCache` | Avoids per-subscriber book-state tracking on the server; bounded memory; consistent with the stateless-relay design of Feature 006 |
| Coalescing behavior for slow incremental subscribers | Degrade slow incremental subscribers to snapshot mode on coalesce: when a pending delta would be overwritten, replace the pending slot with a full `MarketDataSnapshotFullRefresh (35=W)` | Subscriber stays connected and converges; bounded memory (one slot per subscriber per instrument); no forced disconnect for brief slowdowns |
| Relay channel propagation | Add a `DELTA` frame type (`0x05`) to the relay channel protocol; relays fan out delta frames to incremental subscribers and snapshot frames to snapshot subscribers; relay learns subscriber type at `MarketDataRequest` time and tracks a boolean flag per subscriber | Avoids broadcasting delta frames to snapshot-only subscribers; relay memory stays bounded; consistent with existing frame-type protocol |

---

## Rules

### Rule IMD-01 — BookDelta Event

The matching layer emits a `BookDelta` event whenever a book-changing operation modifies one or more price levels. Each `BookDelta` carries:

- **Instrument identity** — the instrument whose book changed.
- **Sequence number** — a per-instrument monotonic counter shared with `BookChanged`; the same counter increments for every `BookChanged` or `BookDelta` event emitted for the instrument. The counter starts at 1 when the matching process starts and does not reset within a session.
- **One or more level entries**, each containing:
  - **Side** — Buy or Sell.
  - **Price** — the affected price level (fixed-point × 10,000).
  - **New aggregate quantity** — the total quantity resting at this price level after the operation; zero means the level has been deleted entirely.
  - **Update action** — ADD (new level appearing), MODIFY (existing level quantity changed), or DELETE (level fully removed, quantity zero).
  - **Order count** (optional) — the number of resting orders at the level after the operation; present only when the `ORDER_COUNT` field group is enabled.

A single book-changing operation (e.g., a limit order that partially matches and then rests) may produce multiple level entries within one `BookDelta` if multiple price levels are affected.

### Rule IMD-02 — BookDelta Emission Triggers

The matching layer emits a `BookDelta` event in place of (not in addition to) a `BookChanged` event for every book-changing operation. Both event types are produced on the same off-critical-path queue. The market-data layer consumes both:

- `BookDelta` events update `DepthCache` and are forwarded as `MarketDataIncrementalRefresh (35=X)` to incremental subscribers.
- `BookChanged` events update `DepthCache` and are forwarded as `MarketDataSnapshotFullRefresh (35=W)` to snapshot subscribers.

The matching layer does not emit both a `BookDelta` and a `BookChanged` for the same book-changing operation. Every operation produces exactly one event on the off-critical-path queue.

**T-0216.** A subscriber's mode is fixed by its own request, not by which event the matching layer chose. When the matching layer publishes a `BookDelta`, an incremental subscriber receives the `35=X` and a snapshot subscriber receives a `35=W` of the book after the change, read from `DepthCache`. A snapshot subscriber never receives a `35=X`. A `BookChanged` event (delta emission off, a change wider than `max-delta-entries`, or a book reset) is sent as `35=W` to both kinds.

### Rule IMD-03 — MDUpdateType Subscription Mode

A subscriber requests incremental updates by including `MDUpdateType=1` (tag 265) in its `MarketDataRequest (35=V)`. The field is optional; absent or `MDUpdateType=0` selects existing snapshot behavior (Feature 006).

- A single `MarketDataRequest` that covers multiple symbols applies the same `MDUpdateType` to all symbols in that request.
- A session may hold snapshot subscriptions and incremental subscriptions simultaneously for different instruments. Subscriptions are independent per instrument.
- Subscription count limits defined in Feature 006 (`max-subscriptions-per-session`, `max-symbols-per-request`) apply equally to incremental subscriptions. Each incremental subscription for one instrument counts as one subscription against the session limit.

### Rule IMD-04 — Initial Snapshot on Incremental Subscribe

When a subscriber requests `MDUpdateType=1` for an instrument, the market-data layer:

1. Accepts the subscription.
2. Immediately delivers a `MarketDataSnapshotFullRefresh (35=W)` for that instrument from `DepthCache`, with `RptSeq` set to the most recent sequence number. This establishes the subscriber's baseline.
3. Begins forwarding subsequent `BookDelta` events for that instrument as `MarketDataIncrementalRefresh (35=X)` messages with monotonically increasing `RptSeq` values.

The initial snapshot is delivered before any deltas. No delta is delivered to a newly subscribed incremental subscriber until the initial snapshot has been sent.

### Rule IMD-05 — MarketDataIncrementalRefresh Structure

Each `MarketDataIncrementalRefresh (35=X)` message produced from a `BookDelta` event contains:

- `MDReqID` (tag 262) — echoed from the original `MarketDataRequest`.
- `RptSeq` (tag 83) — the per-instrument sequence number from the `BookDelta` event.
- A `NoMDEntries` repeating group (tag 268), one entry per level change in the `BookDelta`, each entry containing:
  - `MDUpdateAction` (tag 279): `0`=New (ADD), `1`=Change (MODIFY), `2`=Delete (DELETE).
  - `MDEntryType` (tag 269): `0`=Bid, `1`=Offer.
  - `MDEntryPx` (tag 270): the price level (fixed-point price).
  - `MDEntrySize` (tag 271): the aggregate quantity at this level after the change; `0` on Delete entries.
  - `NumberOfOrders` (tag 346): present only when the `ORDER_COUNT` field group is enabled.

### Rule IMD-06 — RptSeq Continuity and Gap Detection

`RptSeq` (tag 83) is a per-instrument monotonic counter. Its value in each `MarketDataIncrementalRefresh (35=X)` is the sequence number from the corresponding `BookDelta` event. Its value in each `MarketDataSnapshotFullRefresh (35=W)` is the sequence number from the corresponding `BookChanged` event (Feature 006, unchanged) or from the `BookDelta` event that triggered the coalesced snapshot (Rule IMD-11).

A subscriber detects a gap when the `RptSeq` of an incoming `35=X` message is not exactly one greater than the `RptSeq` of the last `35=X` or `35=W` received for that instrument.

Gap recovery: upon detecting a gap, the subscriber must re-subscribe by sending a new `MarketDataRequest (35=V)` with `SubscriptionRequestType=1` and `MDUpdateType=1`. The server treats this as a fresh incremental subscription: it cancels the existing subscription entry for that instrument on that session and immediately delivers a fresh initial snapshot (Rule IMD-04) followed by subsequent deltas. The server does not provide a replay of missed deltas.

The server takes no action in response to a subscriber gap. Gap detection is exclusively the responsibility of the subscriber.

### Rule IMD-07 — DepthCache Consistency

The market-data layer applies each `BookDelta` event to `DepthCache` using the per-level entries (ADD, MODIFY, DELETE) before forwarding the delta to incremental subscribers. This ensures that the `DepthCache` always reflects the book state corresponding to the latest sequence number, and that a subscriber re-subscribing after a gap receives an accurate baseline snapshot.

### Rule IMD-08 — Slow Incremental Subscriber Coalescing

If an incremental subscriber's socket is not writable when a `BookDelta` event arrives, the pending-slot behavior is:

- If the slot is empty, the `MarketDataIncrementalRefresh (35=X)` is placed in the slot.
- If the slot already holds a `MarketDataIncrementalRefresh (35=X)`, the pending delta is discarded and replaced with the current `DepthCache` snapshot for that instrument encoded as a `MarketDataSnapshotFullRefresh (35=W)`, with `RptSeq` set to the sequence number of the incoming `BookDelta`. The `market.data.subscriber.coalesced` counter is incremented once per slot overwrite event.
- If the slot already holds a `MarketDataSnapshotFullRefresh (35=W)` (from a prior coalesce), the snapshot is updated in place with the current `DepthCache` state and the `RptSeq` from the incoming `BookDelta`. The counter is incremented again.

When the subscriber's socket drains and the slot is flushed:
- If the slot contains a `MarketDataSnapshotFullRefresh (35=W)`, the subscriber receives a full snapshot. The subscriber detects a gap upon receiving the next `MarketDataIncrementalRefresh (35=X)` (whose `RptSeq` will not be contiguous with the snapshot's `RptSeq` plus one) and re-subscribes.
- If the slot contains a `MarketDataIncrementalRefresh (35=X)` (no coalesce occurred), the delta is delivered normally.

A slow incremental subscriber must not delay delivery to other subscribers (I/O thread isolation, inherited from Feature 006 Rule D-07).

**Superseded by T-0216.** The single pending slot described above was never what the Artio-based feed implements: frames for a subscriber are queued, not overwritten. The rule now is that a `35=X` is replaced by nothing while the subscriber keeps up, and that after a frame is actually dropped the venue's slow-consumer policy applies (`RESYNC_AFTER_DROP` by default: one `35=W`, then the stream resumes). See `api-contracts.md`, "Market Data Delivery Contract". The isolation requirement in the last paragraph stands.

### Rule IMD-09 — Book Clear via Full Snapshot

When a book-clearing event occurs — including instrument halt (transition to HALTED or SUSPENDED state), end-of-day cancellation, or any event that results in all resting orders being removed and no price-level ADD actions — the market-data layer publishes a `MarketDataSnapshotFullRefresh (35=W)` with empty depth (zero bid and ask levels) to all subscribers of that instrument, both snapshot and incremental. The sequence number in this empty snapshot is the sequence number of the triggering event.

Rationale: a series of DELETE deltas for every level is functionally equivalent but more complex to reconstruct. A single empty full snapshot is unambiguous and consistent with how new subscribers are initialized.

### Rule IMD-10 — Market Phase Interactions

The following phase-specific behaviors apply to the incremental feed:

| Phase transition or event | Delta behavior |
|---------------------------|----------------|
| PRE_OPEN, INTRADAY_AUCTION (collection), PRE_CLOSE: limit order accepted | `BookDelta` emitted normally (ADD or MODIFY on the relevant bid or ask level) |
| OPENING_AUCTION or INTRADAY_AUCTION uncross: each fill removes quantity from resting levels | One `BookDelta` per affected price level change, carrying MODIFY or DELETE actions as levels are consumed; emitted after the uncross completes, not interleaved with individual fill events |
| HALTED / SUSPENDED transition | One `MarketDataSnapshotFullRefresh (35=W)` with current (frozen) book state broadcast to all subscribers (snapshot and incremental); no further deltas until trading resumes |
| Resume from HALTED or SUSPENDED to CONTINUOUS or INTRADAY_AUCTION | Book changes from the resumed state produce `BookDelta` events normally; sequence counter continues monotonically |
| End-of-day close: all resting orders cancelled | One `MarketDataSnapshotFullRefresh (35=W)` with empty depth broadcast to all subscribers (Rule IMD-09) |

During auction collection phases (PRE_OPEN, INTRADAY_AUCTION collection, PRE_CLOSE), `BookDelta` events are emitted for limit order submissions and cancels exactly as in CONTINUOUS mode. No special handling is applied to the incremental feed during these phases.

### Rule IMD-11 — Subscription Limits

Incremental subscriptions count against the same per-session and per-request limits as snapshot subscriptions (Feature 006, Rule D-20). The limit is enforced by counting all active subscriptions for a session regardless of their `MDUpdateType`. A `MarketDataRequest` that would cause the total subscription count to exceed `max-subscriptions-per-session` is rejected with `MarketDataRequestReject (35=Y)`, `MDReqRejReason=99`, regardless of whether the request specifies `MDUpdateType=0` or `MDUpdateType=1`.

### Rule IMD-12 — Relay DELTA Frame Propagation

In relay topology (Feature 006, Rule D-09), the relay channel protocol is extended with a new frame type:

- Frame type `0x05` (`DELTA`): carries the pre-encoded body of a `MarketDataIncrementalRefresh (35=X)` message, analogous to how frame type `0x01` (`SNAPSHOT`) carries a `MarketDataSnapshotFullRefresh (35=W)` body.

At `MarketDataRequest` time, the relay learns whether each subscriber requested `MDUpdateType=0` (snapshot) or `MDUpdateType=1` (incremental) and tracks a boolean flag per subscriber. On each incoming frame:

- Relays forward `DELTA` (`0x05`) frames only to subscribers whose flag is set (incremental subscribers).
- Relays forward `SNAPSHOT` (`0x01`) frames only to subscribers whose flag is not set (snapshot subscribers).
- Relays forward both `SNAPSHOT` (`0x01`) and the empty-snapshot halt event (transmitted as a `SNAPSHOT` frame with zero depth levels) to all subscribers regardless of flag, because an empty snapshot resets incremental subscriber state (Rule IMD-09).

The relay does not decode the frame body; it applies the per-subscriber flag to decide which frames to forward.

Coalescing in the relay follows the same rule as in the primary (Rule IMD-08): if a `DELTA` frame arrives for a subscriber with a pending `DELTA` in its slot, the slot is replaced with a `SNAPSHOT` frame from the relay's local `DepthCache` copy, and the sequence number is updated.

### Rule IMD-13 — HA Failover Behavior

On unplanned failover (primary market-data process crash), incremental subscribers experience a TCP disconnect identically to snapshot subscribers. On reconnect to the new primary (former standby):

- Subscribers re-subscribe by sending a new `MarketDataRequest (35=V)`.
- If the subscriber sends `MDUpdateType=1`, the new primary treats this as a fresh incremental subscription: it delivers an initial snapshot from `DepthCache` followed by subsequent deltas. No gap detection is necessary from the point of the new subscription.
- The `RptSeq` counter of the new primary continues from where the standby left off, since the standby has been continuously tailing `BookDelta` events and its sequence numbers are current. However, subscribers must not rely on `RptSeq` continuity across a failover-induced reconnect — the reconnect itself resets the subscriber's baseline via the initial snapshot.

On planned failover (Rule 2 of Feature 013), incremental subscribers receive a FIX Logout, reconnect, and re-subscribe. The new primary's `DepthCache` is accurate; the first snapshot delivered to each reconnecting incremental subscriber is current.

### Rule IMD-14 — Incremental Feed Enablement

The incremental feed is an optional, per-deployment feature. When `market.market-data.incremental.enabled` is `false` (default), the market-data layer does not process `BookDelta` events and all `MarketDataRequest` messages with `MDUpdateType=1` are rejected with `MarketDataRequestReject (35=Y)`, `MDReqRejReason=99`, `Text="Incremental feed not enabled"`. When disabled, the matching layer still emits `BookDelta` events on the off-critical-path queue (since the choice of event type is made at the matching layer); but the market-data layer discards `BookDelta` events and only processes `BookChanged` events.

Alternatively, if `market.market-data.incremental.enabled=true` but a specific subscriber requests `MDUpdateType=0`, that subscriber receives only snapshot messages (existing behavior). Enabling the feature does not force all subscribers into incremental mode.

### Rule IMD-15 — Coexistence of Snapshot and Incremental Subscriptions

A session may hold active snapshot subscriptions (`MDUpdateType=0`) and active incremental subscriptions (`MDUpdateType=1`) simultaneously for different instruments. Each subscription is tracked independently. There is no constraint requiring a session to use one mode exclusively.

If a session sends a new `MarketDataRequest` for an instrument to which it already has an active subscription (of either type), the existing subscription is cancelled and replaced by the new subscription, consistent with Feature 006 idempotency semantics.

---

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-IMD-01 | `MarketDataRequest (35=V)` with `MDUpdateType=1` is accepted; the subscriber immediately receives a `MarketDataSnapshotFullRefresh (35=W)` from `DepthCache` with current `RptSeq` | Integration |
| AC-IMD-02 | After the initial snapshot, a book-changing operation produces a `MarketDataIncrementalRefresh (35=X)` delivered to the incremental subscriber with `RptSeq` = initial snapshot `RptSeq` + 1 | Integration |
| AC-IMD-03 | A `BookDelta` for a limit-order ADD produces a `35=X` with `MDUpdateAction=0 (New)`, correct side, price, and aggregate quantity | Unit |
| AC-IMD-04 | A `BookDelta` for a quantity change at an existing level produces a `35=X` with `MDUpdateAction=1 (Change)` | Unit |
| AC-IMD-05 | A `BookDelta` for a level fully removed produces a `35=X` with `MDUpdateAction=2 (Delete)` and `MDEntrySize=0` | Unit |
| AC-IMD-06 | A `35=X` that covers multiple level changes within one book-changing operation contains one `NoMDEntries` entry per affected level | Unit |
| AC-IMD-07 | Snapshot subscriber (`MDUpdateType=0`) continues to receive `35=W` snapshots; receives no `35=X` messages; coexists with an incremental subscriber on the same instrument from a different session | Integration |
| AC-IMD-08 | A session holds a snapshot subscription for instrument A and an incremental subscription for instrument B simultaneously; both deliver correctly | Integration |
| AC-IMD-09 | Subscriber detects a gap (`RptSeq` not contiguous) and re-subscribes with `MDUpdateType=1`; receives fresh `35=W` baseline then resumes `35=X` stream | Integration |
| AC-IMD-10 | Server delivers no replay of missed deltas; gap recovery is always via full snapshot | Unit |
| AC-IMD-11 | `DepthCache` updated from `BookDelta` event; a subscriber re-subscribing after a gap receives current book state, not a stale snapshot | Integration |
| AC-IMD-12 | Slow incremental subscriber: first coalesce replaces pending `35=X` with `35=W` from `DepthCache`; `market.data.subscriber.coalesced` counter incremented once | Unit |
| AC-IMD-13 | Second coalesce on same subscriber slot: snapshot `35=W` updated with latest `DepthCache` state; counter incremented again | Unit |
| AC-IMD-14 | Slow incremental subscriber does not delay delivery to other subscribers | Integration |
| AC-IMD-15 | After socket drains following coalesce, subscriber receives `35=W`; subsequent `35=X` has non-contiguous `RptSeq`; subscriber re-subscribes successfully | Integration |
| AC-IMD-16 | HALTED transition: all subscribers (snapshot and incremental) receive a single `35=W` with current (non-empty) book state; incremental subscriber `RptSeq` advances by 1 | Integration |
| AC-IMD-17 | End-of-day cancellation: all subscribers receive `35=W` with zero bid and ask levels; `RptSeq` advances to the sequence number of the clearing event | Integration |
| AC-IMD-18 | Auction uncross: `BookDelta` events emitted after uncross completion carry MODIFY or DELETE actions for each affected level; incremental subscriber receives one `35=X` per affected level change | Integration |
| AC-IMD-19 | During PRE_OPEN collection phase, limit order submission produces a `BookDelta` with ADD action; incremental subscriber receives `35=X` | Integration |
| AC-IMD-20 | Subscription that would exceed `max-subscriptions-per-session` with `MDUpdateType=1` → `MarketDataRequestReject (Y)`, `MDReqRejReason=99`, Text contains "Subscription limit" | Unit |
| AC-IMD-21 | `MarketDataRequest` with `MDUpdateType=1` for an unknown symbol → `MarketDataRequestReject (Y)`, `MDReqRejReason=0 (Unknown Symbol)` | Unit |
| AC-IMD-22 | When `market.market-data.incremental.enabled=false`, `MarketDataRequest` with `MDUpdateType=1` → `MarketDataRequestReject (Y)`, `MDReqRejReason=99`, Text contains "Incremental feed not enabled" | Unit |
| AC-IMD-23 | In relay topology: primary emits `DELTA (0x05)` frames on relay channel for `BookDelta` events | Integration |
| AC-IMD-24 | In relay topology: relay forwards `DELTA` frames only to incremental subscribers; snapshot subscribers receive no `DELTA` frames | Integration |
| AC-IMD-25 | In relay topology: coalescing at relay level replaces pending `DELTA` slot with `SNAPSHOT` from relay's local `DepthCache`; counter incremented | Unit |
| AC-IMD-26 | In relay topology: halt event (empty-depth `SNAPSHOT` frame) forwarded to all subscribers regardless of incremental flag | Integration |
| AC-IMD-27 | HA failover (unplanned): incremental subscriber reconnects to new primary, re-subscribes with `MDUpdateType=1`, receives fresh initial snapshot followed by deltas; `RptSeq` is contiguous from that point forward | Integration |
| AC-IMD-28 | HA planned handoff: incremental subscriber receives FIX Logout, reconnects to new primary, re-subscribes; behavior identical to AC-IMD-27 | Integration |
| AC-IMD-29 | `ORDER_COUNT` field group enabled: `35=X` entries include `NumberOfOrders` (tag 346); `ORDER_COUNT` disabled: field absent from `35=X` entries | Unit |
| AC-IMD-30 | `BookDelta` sequence number is the same per-instrument counter used for `BookChanged`; the counter increments monotonically across both event types; no gaps in counter values between `BookDelta` and `BookChanged` events for the same instrument | Unit |
| AC-IMD-31 | Session disconnect: all subscription entries (snapshot and incremental) for that session removed; no further delivery attempted | Integration |
| AC-IMD-32 | Resume from HALTED: first book-changing operation produces `BookDelta`; incremental subscriber receives `35=X` with `RptSeq` one greater than the halt event's sequence number | Integration |
| AC-IMD-33 | A session replaces an existing incremental subscription for an instrument by sending a new `MarketDataRequest (MDUpdateType=0)`: existing incremental subscription cancelled; subscriber now receives `35=W` snapshots | Integration |
| AC-IMD-34 | Relay subscriber connects before relay has received initial `DUMP_END`: `MarketDataRequest` with `MDUpdateType=1` is queued; initial snapshot and delta stream delivered after relay `DepthCache` is populated | Integration |

---

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.market-data.incremental.enabled` | `true`, `false` | `false` | Enable the incremental market data feed; when `false`, all `MDUpdateType=1` subscriptions are rejected; `BookDelta` events from the matching layer are discarded |
| `market.market-data.incremental.max-delta-entries` | positive integer | `32` | Maximum number of level-change entries in a single `BookDelta` event; if a book-changing operation affects more levels than this limit, the matching layer emits a `BookChanged` (full snapshot) event instead of a `BookDelta`. Bounds the size of a single `35=X` message and the pre-allocated delta buffer |
| `market.market-data.incremental.delta-buffer-size` | positive integer (bytes) | computed from `max-delta-entries` | Pre-allocated per-instrument buffer size for `BookDelta` events on the off-critical-path queue; sized to hold one `BookDelta` with `max-delta-entries` level entries including optional `ORDER_COUNT` fields; computed at startup if not specified |
| `market.market-data.incremental.relay.delta-queue-capacity` | positive integer | `64` | Capacity of the relay channel's delta frame queue per relay process; separate from the snapshot frame queue |

---

## Edge Cases

- **Subscription for an instrument with no resting orders:** Initial snapshot contains zero bid and ask levels. The incremental stream then carries ADD deltas as orders arrive. This is a valid and common startup scenario.
- **BookDelta with more level entries than `max-delta-entries`:** Matching layer falls back to emitting a `BookChanged` event (full snapshot). The market-data layer distributes this as a `35=W` to snapshot subscribers and as a `35=W` to incremental subscribers (acting as an implicit re-sync). The incremental subscriber detects a gap if the next `35=X` `RptSeq` is not contiguous with the fallback snapshot's `RptSeq`, and re-subscribes.
- **Order cancel during auction uncrossing phase (book frozen):** No `BookDelta` is emitted (no cancel is accepted during uncrossing); no delta is sent to incremental subscribers.
- **Halt while a delta is in flight:** The halt event (Rule IMD-09) is a `35=W` with current book state. If the delta was already written to the socket, the subscriber receives the delta followed by the halt snapshot; `RptSeq` is contiguous. The subscriber sees the halt snapshot supersede the delta.
- **Multiple instruments subscribed incrementally by one session:** Each instrument's `BookDelta` stream is independent. A gap on one instrument requires re-subscription only for that instrument; other instruments are unaffected.
- **Relay restart while incremental subscribers are connected:** Relay subscribers disconnect and reconnect. On reconnect to the restarted relay, the relay re-registers their `MDUpdateType` flag. The relay waits for `DUMP_END` from the primary before serving initial snapshots, per Feature 006 Rule AC-MD-19.
- **Sequence number rollover:** The per-instrument sequence number rolls over from the maximum value to 1 (not 0), consistent with Feature 006 `BookChanged` semantics. A subscriber receiving a rollover sees an apparent gap; the server treats the rollover as normal. The subscriber must re-subscribe; the fresh initial snapshot carries the new sequence number as the baseline.
- **Incremental subscription for a HALTED instrument:** Accepted; initial snapshot from `DepthCache` delivered immediately (current frozen book state, non-empty unless already cleared). If `TRADING_STATUS` field group is enabled, the snapshot includes `SecurityTradingStatus` reflecting the halted state. No deltas are delivered until trading resumes.
- **Pool exhaustion (`BookDelta` buffer pool exhausted):** Consistent with Feature 006 Rule D-04 pool-exhaustion semantics: the `BookDelta` event is dropped; `DepthCache` is not updated for the dropped event; `market.data.book_changed.dropped` counter incremented. An incremental subscriber that re-subscribes during an exhaustion window receives a snapshot reflecting pre-exhaustion book state.
- **Session sends duplicate incremental subscription for same instrument:** Existing subscription replaced idempotently; new initial snapshot delivered; counter reset from the new snapshot's `RptSeq`. This is consistent with Feature 006 idempotency semantics for `MarketDataRequest`.
- **Auction uncross produces zero fills (no crossing orders):** No `BookDelta` is emitted (no book change occurred). Incremental subscribers receive no message for that uncross event. This is correct — if the book is unchanged, no delta is warranted.

---

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [006 — Market Data](../006-market-data/requirements.md) | Base market data infrastructure extended by this feature; subscription lifecycle, DepthCache, I/O thread pool, coalescing, relay topology, and field groups all inherited |
| [013 — Market Data HA](../013-marketdata-ha/requirements.md) | HA failover and warm standby behavior applies to incremental subscribers (Rule IMD-13); relay channel propagation extended with DELTA frame type |
| [016 — Market Phases and Auctions](../016-market-phases-auctions/requirements.md) | Phase transitions (halt, auction uncross, end-of-day) define when full snapshots replace delta streams (Rules IMD-09, IMD-10) |
| [009 — Persistence](../009-persistence/requirements.md) | BookDelta events are derived state (fully rebuildable from the command log); they are not persisted to the command log or event log; no persistence dependency beyond what BookChanged already requires |
