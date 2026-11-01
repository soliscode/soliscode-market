# Feature 035 — Auction TIFs and Order Types: Requirements

> See [design.md](design.md) for design decisions and approach.
> See [../016-market-phases-auctions/requirements.md](../016-market-phases-auctions/requirements.md) for the auction state machine and uncrossing strategy this feature plugs into.

---

## Rules

### Rule TIF-1 — OPG TimeInForce

`OPG` (At The Opening, FIX TIF wire value `2`) is a recognised TimeInForce. An order tagged with `TIF=OPG` is intended to participate exclusively in the next opening auction uncross.

- An OPG order does not participate in continuous matching. If it has not been consumed by an opening-auction uncross, any unfilled residual is cancelled with `ExecType=Expired` and `Text="Auction order expired — no fill at uncross"` immediately after the uncross completes.
- OPG is permitted only on order types `MOO` and `LOO` (see Rule WIRE-2 for the full coherence matrix).
- Acceptance windows depend on the configured auction entry policy (see Rules POL-1 and POL-2).

### Rule TIF-2 — CLO TimeInForce

`CLO` (At The Close, FIX TIF wire value `5`) is a recognised TimeInForce. An order tagged with `TIF=CLO` is intended to participate exclusively in the next closing auction uncross.

- A CLO order does not participate in continuous matching. Any unfilled residual is cancelled with `ExecType=Expired` and `Text="Auction order expired — no fill at uncross"` immediately after the closing-auction uncross completes.
- CLO is permitted only on order types `MOC` and `LOC` (see Rule WIRE-2).
- Acceptance windows depend on the configured auction entry policy (see Rules POL-1 and POL-2).

### Rule OT-1 — MarketOnOpen / LimitOnOpen

`MOO` (MarketOnOpen) and `LOO` (LimitOnOpen) are recognised order types.

- `MOO` carries no limit price. It participates in the opening-auction uncross at the auction clearing price computed by `AuctionStrategy` regardless of price. An MOO submission with a populated `Price` field is rejected with `OrdRejReason=11` (UnsupportedOrderCharacteristic) and `Text="MOO requires no Price"`.
- `LOO` carries a limit price. It participates in the opening-auction uncross only if its limit price crosses the auction clearing price. An LOO submission missing the `Price` field is rejected with `OrdRejReason=11` and `Text="LOO requires Price"`.
- Both `MOO` and `LOO` require `TIF=OPG`. Any other TIF on these order types is rejected per Rule WIRE-2.

### Rule OT-2 — MarketOnClose / LimitOnClose

`MOC` (MarketOnClose) and `LOC` (LimitOnClose) are recognised order types.

- `MOC` carries no limit price. It participates in the closing-auction uncross at the auction clearing price regardless of price. An MOC submission with a populated `Price` field is rejected with `OrdRejReason=11` and `Text="MOC requires no Price"`.
- `LOC` carries a limit price. It participates in the closing-auction uncross only if its limit price crosses the auction clearing price. An LOC submission missing the `Price` field is rejected with `OrdRejReason=11` and `Text="LOC requires Price"`.
- Both `MOC` and `LOC` require `TIF=CLO`. Any other TIF on these order types is rejected per Rule WIRE-2.

### Rule OT-3 — MOO/MOC participation in uncross

MOO and MOC orders carry no participant limit price (`OrderEntry.price = 0`) but must contribute to the auction's clearing-price computation as if they were unconditionally willing to cross at any price.

- During uncross, `MaxVolumeAuctionStrategy` and `MaxVolumeMidpointAuctionStrategy` consult `OrderEntry.orderType()` while sweeping candidate clearing prices. When the entry is MOO or MOC, the strategy treats it as having unlimited price aggressiveness for crossing-volume computation: a buy MOO contributes to cumulative buy volume at every clearing-price candidate, and a sell MOC contributes to cumulative sell volume at every clearing-price candidate.
- A package-private static helper `AuctionPriceUtil.effectivePriceFor(OrderEntry entry, int side)` returns `Long.MAX_VALUE` for MOO/MOC buy, `Long.MIN_VALUE` for MOO/MOC sell, and `entry.price()` otherwise. Both strategies use this helper.
- `OrderBook` and the regular CLOB sweep are unchanged: MOO/MOC orders rest at `price=0` (buy side: bottom of bids, sell side: bottom of asks). Continuous matching is governed by `matchingEnabled=false` during PRE_OPEN/PRE_CLOSE — the `price=0` resting position is operational, not a participant-visible price intent.
- The `OrderEntry.price` invariant is unchanged: MOO/MOC carry `price=0` everywhere except inside the strategy's clearing-price computation, which consults `effectivePriceFor` to produce the algorithmic substitute.

### Rule WIRE-1 — Legacy and modern FIX wire forms

Both legacy and modern FIX 4.4 representations of auction order types are accepted on the wire and decode to the same internal order-type identity.

| Wire form | OrdType | TIF | Internal order type |
|-----------|---------|-----|---------------------|
| Legacy MOO | `OrdType=M` | `TIF=OPG` | `MOO` |
| Modern MOO | `OrdType=1` (Market) | `TIF=OPG` | `MOO` |
| Legacy LOO | `OrdType=M` | `TIF=OPG` (with Price populated) | not valid — see below |
| Modern LOO | `OrdType=2` (Limit) | `TIF=OPG` (Price populated) | `LOO` |
| Legacy MOC | `OrdType=C` | `TIF=CLO` | `MOC` |
| Modern MOC | `OrdType=1` (Market) | `TIF=CLO` | `MOC` |
| Modern LOC | `OrdType=2` (Limit) | `TIF=CLO` (Price populated) | `LOC` |

The legacy `OrdType=M` value carries no limit price by definition and therefore can only decode to `MOO` (when paired with `TIF=OPG`). The legacy `OrdType=C` value can only decode to `MOC` (when paired with `TIF=CLO`). LOO and LOC have no legacy single-character form; they must be expressed using the modern `OrdType=2` (Limit) value paired with the appropriate auction TIF and a populated `Price`.

### Rule WIRE-2 — TIF/OrdType coherence

The validator enforces a closed matrix of valid TIF/OrdType pairings for auction-only values. Incoherent pairings are rejected with `OrdRejReason=11` (UnsupportedOrderCharacteristic) and a Text message identifying the conflict.

| OrdType | Valid TIFs | Invalid TIF examples → reject text |
|---------|-----------|-----------------------------------|
| `M` (legacy market) | `DAY`, `IOC`, `FOK`, `OPG` | `TIF=DAY` with auction intent → "OrdType=M with TIF=DAY is ambiguous; specify TIF=OPG for opening auction" |
| `C` (legacy at-the-close) | `CLO` only | `TIF=DAY` → "OrdType=C requires TIF=CLO"; `TIF=IOC` → "OrdType=C requires TIF=CLO" |
| `MOO` (internal) | `OPG` only | any other TIF → "MOO requires TIF=OPG" |
| `LOO` (internal) | `OPG` only | any other TIF → "LOO requires TIF=OPG" |
| `MOC` (internal) | `CLO` only | any other TIF → "MOC requires TIF=CLO" |
| `LOC` (internal) | `CLO` only | any other TIF → "LOC requires TIF=CLO" |
| `OPG` TIF | `MOO`, `LOO` (and `M`, `1`, `2` that decode to those) | `OrdType=Stop` + `TIF=OPG` → "TIF=OPG only valid for MOO/LOO order types" |
| `CLO` TIF | `MOC`, `LOC` (and `C`, `1`, `2` that decode to those) | `OrdType=Stop` + `TIF=CLO` → "TIF=CLO only valid for MOC/LOC order types" |

`OrdRejReason=11` ("UnsupportedOrderCharacteristic") is used uniformly for both coherence violations (incoherent OrdType/TIF pairings) and price-presence violations (LOO/LOC missing Price; MOO/MOC carrying Price). The validator runs before any phase-acceptance check (Rule POL-1) so coherence failures are reported even when the instrument is in a phase that would also reject the order. Phase-acceptance violations under STRICT entry-policy use a different code (`OrdRejReason=4` TooLateToEnter) per Rule POL-1.

The complete code mapping for this feature's rejection semantics — and a future v2 venue-config flag to remap codes per-venue — is tracked under BOARD task T-0054.

### Rule POL-1 — STRICT entry policy

When `market.matching.auction.entry-policy` is `STRICT` (default):

- `MOO` and `LOO` are accepted only while the instrument is in `PRE_OPEN`, or in the `COLLECTING` sub-phase of `OPENING_AUCTION`.
- `MOC` and `LOC` are accepted only while the instrument is in `PRE_CLOSE`, or in the `COLLECTING` sub-phase of `CLOSING_AUCTION`.
- A submission outside its permitted phase is rejected with `OrdRejReason=4` (TooLateToEnter) and `Text="Auction TIF not valid in current trading phase"`. This includes submissions arriving during `CONTINUOUS`, `INTRADAY_AUCTION` (any sub-phase), `POST_CLOSE`, `CLOSED`, `HALTED`, and `SUSPENDED`, as well as during the `UNCROSSING` sub-phase of either auction.
- Accepted MOO/LOO/MOC/LOC orders enter the regular `OrderBook` directly. The auction state machine's existing `matchingEnabled = false` gate (Feature 016, T-0007) is what prevents premature matching; no separate pending queue is required under STRICT.

### Rule POL-2 — STAGED entry policy

When `market.matching.auction.entry-policy` is `STAGED`:

- `MOO` and `LOO` are accepted at any point during the trading day (any state in which the instrument accepts general order entry — i.e. not `CLOSED`, `HALTED`, or `SUSPENDED`, and not during an auction `UNCROSSING` sub-phase or the auction freeze window per Rules FRZ-1/FRZ-2). Accepted orders are routed into the per-instrument `AuctionPendingQueue` for the next opening auction.
- `MOC` and `LOC` are accepted at any point during the trading day under the same general-acceptance conditions. Accepted orders are routed into the per-instrument `AuctionPendingQueue` for the next closing auction.
- Submissions during `CLOSED`, `HALTED`, `SUSPENDED`, or during a `UNCROSSING` sub-phase are rejected per the Feature 016 phase-compatibility rules; submissions inside a configured freeze window are rejected per Rules FRZ-1/FRZ-2.
- An accepted but staged order is acknowledged with `ExecType=New` immediately on acceptance into the `AuctionPendingQueue`. Subsequent state transitions and uncross outcomes are reported via standard execution reports.

### Rule POL-3 — Unfilled residual expiry under either policy

After an auction uncross completes, every MOO, LOO, MOC, or LOC order whose remaining quantity is non-zero is cancelled with `ExecType=Expired` and `Text="Auction order expired — no fill at uncross"`. This applies to:

- `LOO` orders whose limit price did not cross the opening auction price.
- `MOO`, `LOO`, `MOC`, `LOC` orders that were partially filled — the unfilled remainder is expired.
- All staged auction orders that were drained into the book under STAGED but did not consume in the uncross.

Auction-only orders never carry over to the next continuous session in v1 (see Out of Scope). There is no overnight cross-session survival of MOO/LOO/MOC/LOC under either policy in v1.

### Rule QUE-1 — AuctionPendingQueue ownership, partitioning and tombstones

Every instrument has a dedicated `AuctionPendingQueue` owned by the same `InstrumentProcessor` that owns the instrument's `OrderBook` and `StopList`. The queue is single-threaded by construction — only the matching thread for that instrument reads or writes it.

The queue is internally split into two partitions:

- **`openingBound`** — a `Long2ObjectHashMap<OrderEntry>` of MOO/LOO entries destined for the next opening-auction uncross.
- **`closingBound`** — a `Long2ObjectHashMap<OrderEntry>` of MOC/LOC entries destined for the next closing-auction uncross.

Each partition has a parallel **`LongArrayList`** (`openingOrder`, `closingOrder`) recording `orderId`s in FIFO insertion order. The map provides O(1) lookup and removal; the list preserves the deterministic FIFO drain order required for replay correctness and time-priority assignment at drain time.

Cancellation removes the `orderId` from the appropriate map (O(1)) but leaves a tombstone in the corresponding `LongArrayList`. Drain skips tombstones (any `orderId` no longer present in the partition map). When `tombstoneCount > size / 2` after a `remove`, the affected `LongArrayList` is compacted in place via a single O(n) scan; amortised compaction cost is O(1) per cancel and runs on the matching thread off the per-order continuous hot path because cancels of staged auction-only orders are rare relative to continuous-trading cancels.

The public API of `AuctionPendingQueue` is:

| Method | Behaviour |
|--------|-----------|
| `addOpening(orderId, entry)` | Append to `openingBound` map and `openingOrder` list |
| `addClosing(orderId, entry)` | Append to `closingBound` map and `closingOrder` list |
| `remove(orderId)` | Check both partition maps; O(1) map remove; tombstone in the corresponding list; compact if threshold crossed |
| `contains(orderId)` | Check both partition maps |
| `size()` | Total live entries across both partitions |
| `drainOpening(Consumer<OrderEntry>)` | Iterate `openingOrder` FIFO, look up each id in `openingBound`, skip tombstones, invoke sink, then clear both list and map |
| `drainClosing(Consumer<OrderEntry>)` | Symmetric for the closing partition |
| `clear()` | Empty both partitions; does NOT release `OrderEntry`s (drain sinks have already taken ownership) |

Other invariants:

- Orders held in the `AuctionPendingQueue` are not visible to depth-of-book broadcasts. Market data subscribers see only the contents of `OrderBook`; staged auction-only orders do not contribute to any `MDEntryType` quantity until they are drained per Rule QUE-2.
- The `AuctionPendingQueue` is cleared on instrument transition to `CLOSED` at end of day. Any residual entries are expired per Rule POL-3 before `CANCEL_ALL_DAY` runs.
- Both partitions are pre-sized via venue config `market.matching.auction.pending-queue-capacity` (default `4096`).

### Rule QUE-2 — Drain into OrderBook at COLLECTING transition

At the entry to a `COLLECTING` sub-phase, the appropriate partition of the `AuctionPendingQueue` is drained into the `OrderBook` for that instrument before `matchingEnabled` is flipped off for the auction.

- On `CLOSED → PRE_OPEN` (or whichever transition opens the order-collection window for the opening auction), `drainOpening(insertOpeningIntoBookSink)` is invoked. Entries are visited in FIFO arrival order from `openingOrder`, looked up in `openingBound`, and any orderId no longer present (tombstoned by an earlier cancel) is skipped. Each drained order receives its book-entry timestamp at drain time, establishing time priority within the auction.
- On `CONTINUOUS → PRE_CLOSE` (or whichever transition opens the order-collection window for the closing auction), `drainClosing(insertClosingIntoBookSink)` is invoked symmetrically.
- The drain happens on the matching thread before any new commands for the new phase are processed, ensuring the auction's `AuctionStrategy` invocation sees a complete book.
- The drain sinks (`insertOpeningIntoBookSink`, `insertClosingIntoBookSink`, `expireOpeningStagedSink`, `expireClosingStagedSink`) are pre-allocated `final Consumer<OrderEntry>` fields on `InstrumentProcessor`, captured at construction to avoid per-drain lambda allocation. Drain transfers ownership of each `OrderEntry` to the sink, which releases the entry on book-insertion success or expiry; `clear()` does not double-release.

FIFO insertion order is preserved per partition, which (combined with the deterministic command-log replay) guarantees that the post-recovery drain reproduces the exact pre-crash drain order.

### Rule QUE-3 — Cancellation routing

`OrderCancelRequest` for an auction-only order succeeds whether the order is currently held in the `AuctionPendingQueue` or has already been drained into the `OrderBook`. Routing is internal:

- If `AuctionPendingQueue.contains(orderId)` is `true` (lookup checks both partition maps), the queue entry is removed via `remove(orderId)` (O(1) map removal; list tombstone) and `ExecType=Canceled` is sent.
- Otherwise, the standard book-cancel path runs and `ExecType=Canceled` is sent.
- Cancellation during the `UNCROSSING` sub-phase is rejected per Feature 016 Rule PH-3 (book frozen during uncrossing) regardless of whether the order is in queue or book — but in practice the queue is empty during `UNCROSSING` because Rule QUE-2 drained it at the prior transition. The reject uses `CxlRejReason=99` (Other) and `Text="Book frozen during uncrossing"` (deliberately distinct text from the freeze-window rejection text in Rule FRZ-2).
- Cancellation during a configured cancel-freeze window is governed by Rule FRZ-2 and applies uniformly whether the order is in queue or book.

### Rule FRZ-1 — New-order freeze

`market.matching.auction.new-order-freeze-millis` (long, default `0`) defines a window before the scheduled `UNCROSSING` deadline during which all new-order entry for that instrument is rejected.

- When the value is `0`, no new-order freeze applies and current Feature 016 behaviour is preserved.
- When the value is `> 0`, any new order (including DAY, GTC, GTD, MOO, LOO, MOC, LOC) submitted within the configured number of milliseconds before the auction's scheduled uncross deadline is rejected with `OrdRejReason=4` (TooLateToEnter) and `Text="Auction freeze in effect"`.
- The freeze applies during the `COLLECTING` sub-phase only when within the window, and continues through the entire `UNCROSSING` sub-phase regardless of `new-order-freeze-millis` value (existing book-frozen rule).
- The freeze is evaluated synchronously on the matching thread at command-processing time against the uncross deadline maintained by `TradingScheduler` and surfaced via `AuctionUncrossDeadlineCalculator` — no separate timer thread is introduced.

### Rule FRZ-2 — Cancel freeze

`market.matching.auction.cancel-freeze-millis` (long, default `0`) defines a window before the scheduled `UNCROSSING` deadline during which `OrderCancelRequest` (for the affected instrument) is rejected.

- When the value is `0`, no cancel freeze applies and current Feature 016 behaviour is preserved.
- When the value is `> 0`, any cancel submitted within the configured number of milliseconds before the auction's scheduled uncross deadline is rejected with `CxlRejReason=99` (Other) and `Text="Auction freeze in effect"`.
- *As built (T-0219, ADR-038):* the matching engine reports the refused cancel as a refusal (not as a rejected order) with the reason; the session answers a participant's cancel with `OrderCancelReject`, `CxlRejReason=99`, `Text="Auction freeze in effect"` or `"Book frozen during uncrossing"`, and the order keeps its `ClOrdID` and exposure. A cancel the venue generated (mass cancel, cancel-on-disconnect) is refused silently. Until T-0219 the participant received an `ExecutionReport` with `ExecType=Rejected`.
- Cancels during the `UNCROSSING` sub-phase are rejected regardless of `cancel-freeze-millis` value (existing book-frozen rule). That rejection uses `CxlRejReason=99` and `Text="Book frozen during uncrossing"` — deliberately distinct from the freeze-window text so operators and audit consumers can distinguish the two failure modes from the wire alone.
- Like the new-order freeze, this is a synchronous matching-thread check against `AuctionUncrossDeadlineCalculator`.

### Rule FRZ-3 — Freeze applies uniformly to all order types

The freeze gates defined by Rules FRZ-1 and FRZ-2 do not distinguish by order type. DAY, GTC, GTD, MOO, LOO, MOC, and LOC are all subject to the same rejection during the configured freeze windows. There is no early-freeze carve-out for auction-only order types and no carve-out for imbalance-improving orders in v1 (see Out of Scope).

The two knobs are independent: a venue may configure `cancel-freeze-millis=30000` and `new-order-freeze-millis=0` (cancels frozen earlier than new orders), or vice versa, or set them equal for a symmetric freeze, without any change to the schema.

### Rule GTC-1 — GTC survives session disconnect/reconnect

A resting GTC order remains in the `OrderBook` and remains owned by its originating participant when the participant's FIX session disconnects and subsequently reconnects within the same trading day.

- Disconnection alone does not cancel GTC orders. They continue to participate in matching during the disconnect.
- On reconnect, the participant can query, cancel, or replace any GTC order it owns from before the disconnect.

### Rule GTC-2 — GTC survives process restart

A resting GTC order is restored to the `OrderBook` after a market-process restart via existing recovery rails:

- Matching-side `OrderState` is replayed by `MatchingRecoveryCoordinator` from the durable command log.
- Session-side `OrderContext` is replayed by `EventLogCatchUpReader.catchUp()` from the durable event log.

No new dedicated GTC store is introduced. After recovery, the GTC order is indistinguishable from one that was never affected by the restart: it occupies its prior price-time priority position in the book and is owned by the same participant.

### Rule GTC-3 — GTC survives end-of-day CANCEL_ALL_DAY

GTC orders are preserved across the EOD `CANCEL_ALL_DAY` boundary by virtue of `market.sessions.gtc-carry-over` defaulting to `true` per F-029 (see [ADR 019](../../system/decisions/019-gtc-carry-over-default.md)). The end-of-day `CANCEL_ALL_DAY` operation cancels orders filtered by `TimeInForce=DAY` only; GTC orders are not in scope of that filter and remain on the book across the EOD boundary.

### Rule GTC-4 — Cross-session GTC ownership keyed by senderCompID

A participant may log back in on a new TCP connection (and potentially from a different machine) hours or days after submitting a GTC order, and must still be recognised as the owner of that order for query, cancel, and replace operations.

- Ownership lookups in `OrderContextStore` are keyed by `senderCompID` — the stable participant identity — not by `sessionId`, which is an ephemeral routing concern.
- `MutableOrderContext` carries `senderCompID` as a first-class field. It also retains `sessionId` as a routing hint, refreshed at each successful logon, used solely to deliver `ExecutionReport` and `OrderCancelReject` back to the currently-connected session for that participant.
- No conditional re-association step is required: a logon under a fresh `sessionId` simply updates the routing hint on each `MutableOrderContext` for that `senderCompID`. The order-ownership relationship is unchanged because it was never sessionId-keyed in the first place.
- The model holds across both same-day reconnects (`sessionId` may or may not be reused) and full-process restarts that issue brand-new sessionIds for every participant: in either case the participant's first `OrderStatusRequest` after logon returns the order's current state without a "not found" error.

### Rule CAT-1 — Feature catalog flips

Feature 034's order-type and TIF feature catalog entries flip from `Unimplemented("T-0025")` to `IMPLEMENTED` for the values delivered by this feature:

- `OrderTypeFeature.MOO` → `IMPLEMENTED`
- `OrderTypeFeature.LOO` → `IMPLEMENTED`
- `OrderTypeFeature.MOC` → `IMPLEMENTED`
- `OrderTypeFeature.LOC` → `IMPLEMENTED`
- `TifFeature.OPG` → `IMPLEMENTED`
- `TifFeature.CLO` → `IMPLEMENTED`

`TifFeature.GTX` remains `Unimplemented` and is explicitly out of scope for this feature.

### Rule SCH-1 — Production TradingScheduler in scope

This feature delivers the production `TradingScheduler` that emits `STATE_TRANSITION` commands carrying both `TradingState` and `AuctionSubPhase`, closing out the F-016 Phase 6.1 deferral.

- `TradingScheduler` reads a per-instrument schedule from `market.instruments.<instrumentId>.schedule.*` covering open time, opening-uncross time, optional intraday-auction triggers, pre-close time, closing-uncross time, and post-close end. Sensible equity-style defaults (09:30 / 09:30:30 / 15:55 / 16:00 ET) apply for venues that do not customise.
- For each scheduled boundary the scheduler emits a `STATE_TRANSITION` command into the matching command stream so that the transition is replay-deterministic. Both the `TradingState` and the `AuctionSubPhase` fields are populated.
- A new helper `AuctionUncrossDeadlineCalculator` derives the per-instrument `auctionUncrossDeadlineNanos` from the scheduled uncross time. The freeze gates (Rules FRZ-1 / FRZ-2) and the `PHASE_CHANGE` event (Rule OBS-1) both consume this value.
- The deterministic-time test admin command `AuctionStateAdminCommand` is retained for unit-level testing in isolation. F-035 system tests exercise the production `TradingScheduler` with `Clock.fixed(...)` time advancement.

### Rule SCH-2 — Schedule configuration schema

The new `market.instruments.<instrumentId>.schedule.*` configuration namespace is venue-loaded at startup. Per-instrument keys (with example values) are listed in the Configuration section. Schedules may be overridden per instrument; venues that do not override fall back to the equity-style defaults.

### Rule OBS-1 — PHASE_CHANGE event and stale-cache observability

A new event type `PHASE_CHANGE` propagates trading-state transitions from `InstrumentProcessor` to `SessionHandler` so that session-side caches stay current.

- **Producer:** `InstrumentProcessor` emits `PHASE_CHANGE` on every state or sub-phase change. Payload: `instrumentId`, `tradingState`, `auctionSubPhase`, `auctionUncrossDeadlineNanos`, `transitionNanos`.
- **Consumer:** `SessionHandler` updates `SessionTradingStateCache` on receipt.
- `SessionTradingStateCache` is extended from a `ConcurrentHashMap<Integer, TradingState>` to a structure carrying state, sub-phase, and uncross deadline per instrument. New API methods: `getSubPhase(int instrumentId)` and `getAuctionUncrossDeadlineNanos(int instrumentId)`. The existing `getState(int instrumentId)` continues to work.
- The existing `TRADING_STATUS` event (FIX `35=f`) is unchanged — `PHASE_CHANGE` is an internal cross-layer event, not a wire message (see derivation note D13).
- Both the session-layer rejection path (`PreTradeValidator` consulting `SessionTradingStateCache`) and the matching-layer rejection path (`InstrumentProcessor.route`) emit identical wire output for any rejection. The matching-layer path (which fires only when the session-side cache was stale) additionally:
  - Increments Micrometer counter `market.matching.auction.stale_cache_rejections` with tags `instrumentId`, `orderType`, `entryPolicy`.
  - Emits a WARN log line carrying `orderId`, `instrumentId`, `sessionState`, `matchingState`, and `lagNanos`.

## Acceptance Criteria

| ID | Criterion | Verification | Rules |
|----|-----------|--------------|-------|
| AC-001 | OPG TIF accepted on MOO and LOO; rejected on every other order type with `OrdRejReason=11` and `Text="TIF=OPG only valid for MOO/LOO order types"` | Unit | TIF-1, WIRE-2 |
| AC-002 | CLO TIF accepted on MOC and LOC; rejected on every other order type with `OrdRejReason=11` and `Text="TIF=CLO only valid for MOC/LOC order types"` | Unit | TIF-2, WIRE-2 |
| AC-003 | MOO submitted with a populated `Price` field is rejected with `OrdRejReason=11` and `Text="MOO requires no Price"` | Unit | OT-1 |
| AC-004 | LOO submitted without a `Price` field is rejected with `OrdRejReason=11` and `Text="LOO requires Price"` | Unit | OT-1 |
| AC-005 | MOC submitted with a populated `Price` field is rejected with `OrdRejReason=11` and `Text="MOC requires no Price"` | Unit | OT-2 |
| AC-006 | LOC submitted without a `Price` field is rejected with `OrdRejReason=11` and `Text="LOC requires Price"` | Unit | OT-2 |
| AC-007 | Legacy `OrdType=M` + `TIF=OPG` decodes to internal `MOO` and produces identical downstream behaviour to modern `OrdType=1` + `TIF=OPG` | Unit | WIRE-1 |
| AC-008 | Legacy `OrdType=C` + `TIF=CLO` decodes to internal `MOC` and produces identical downstream behaviour to modern `OrdType=1` + `TIF=CLO` | Unit | WIRE-1 |
| AC-009 | Modern `OrdType=2` + `TIF=OPG` + populated `Price` decodes to internal `LOO` | Unit | WIRE-1 |
| AC-010 | Modern `OrdType=2` + `TIF=CLO` + populated `Price` decodes to internal `LOC` | Unit | WIRE-1 |
| AC-011 | `OrdType=C` paired with any TIF other than `CLO` is rejected with `OrdRejReason=11` and `Text="OrdType=C requires TIF=CLO"` | Unit | WIRE-2 |
| AC-012 | Coherence validation runs before phase-acceptance: an MOO with a non-`OPG` TIF submitted during `CONTINUOUS` returns the coherence error, not the phase error | Unit | WIRE-2, POL-1 |
| AC-013 | STRICT policy: MOO submitted during `PRE_OPEN` is accepted into the order book | Integration | POL-1 |
| AC-014 | STRICT policy: LOO submitted during `OPENING_AUCTION` `COLLECTING` sub-phase is accepted | Integration | POL-1 |
| AC-015 | STRICT policy: MOO submitted during `CONTINUOUS` is rejected with `OrdRejReason=4` and `Text="Auction TIF not valid in current trading phase"` | Integration | POL-1 |
| AC-016 | STRICT policy: MOC submitted during `PRE_CLOSE` is accepted | Integration | POL-1 |
| AC-017 | STRICT policy: LOC submitted during `CONTINUOUS` is rejected with the auction-phase rejection text | Integration | POL-1 |
| AC-018 | STRICT policy: any auction-only order submitted during `UNCROSSING` sub-phase is rejected | Integration | POL-1 |
| AC-019 | STAGED policy: LOO submitted during `CONTINUOUS` is accepted, acknowledged with `ExecType=New`, and held in the `AuctionPendingQueue` (not visible in book depth) | Integration | POL-2, QUE-1 |
| AC-020 | STAGED policy: MOC submitted during `CONTINUOUS` is acknowledged with `ExecType=New` and held in the `AuctionPendingQueue` | Integration | POL-2, QUE-1 |
| AC-021 | STAGED policy: auction-only order submitted during `CLOSED`, `HALTED`, or `SUSPENDED` is rejected | Integration | POL-2 |
| AC-022 | LOO whose limit price does not cross the opening auction clearing price is expired after the uncross with `ExecType=Expired` and `Text="Auction order expired — no fill at uncross"` | Integration | POL-3 |
| AC-023 | Partially-filled MOO has its unfilled remainder expired after the uncross with `ExecType=Expired` | Integration | POL-3 |
| AC-024 | Staged auction order that is not consumed in the uncross is expired with `ExecType=Expired` and does not survive overnight | Integration | POL-3, QUE-1 |
| AC-025 | Depth-of-book broadcast during `CONTINUOUS` under STAGED policy with staged MOC/LOC orders shows no contribution from the `AuctionPendingQueue` — broadcast quantities reflect the `OrderBook` only | Integration | QUE-1 |
| AC-026 | At the `CONTINUOUS → PRE_CLOSE` transition under STAGED, all closing-bound entries in the `AuctionPendingQueue` are drained into the `OrderBook` in FIFO arrival order before `matchingEnabled` flips off | Integration | QUE-2 |
| AC-027 | At the `CLOSED → PRE_OPEN` transition under STAGED, all opening-bound entries in the `AuctionPendingQueue` are drained into the `OrderBook` in FIFO arrival order | Integration | QUE-2 |
| AC-028 | Drained orders receive a fresh book-entry timestamp at drain time, establishing time priority within the auction | Unit | QUE-2 |
| AC-029 | Cancel of a staged MOC under STAGED while still in the `AuctionPendingQueue` succeeds with `ExecType=Canceled` | Integration | QUE-3 |
| AC-030 | Cancel of an MOC after it has been drained into the book succeeds with `ExecType=Canceled` via the standard book-cancel path | Integration | QUE-3 |
| AC-031 | `new-order-freeze-millis=0`: behaviour matches existing Feature 016 — no rejections during `COLLECTING` outside of the existing book-frozen `UNCROSSING` window | Integration | FRZ-1 |
| AC-032 | `new-order-freeze-millis=5000`: a new order submitted 6 seconds before scheduled uncross is accepted; one submitted 4 seconds before is rejected with `OrdRejReason=4` and `Text="Auction freeze in effect"` | Integration | FRZ-1 |
| AC-033 | `new-order-freeze-millis=5000`: a new order submitted during `UNCROSSING` is rejected (existing book-frozen rule applies regardless of freeze value) | Integration | FRZ-1 |
| AC-034 | `cancel-freeze-millis=0`: cancels behave per existing Feature 016 — accepted in `COLLECTING`, rejected in `UNCROSSING` | Integration | FRZ-2 |
| AC-035 | `cancel-freeze-millis=10000`: a cancel submitted 11 seconds before scheduled uncross is accepted; one submitted 9 seconds before is rejected with `CxlRejReason=99` and `Text="Auction freeze in effect"` | Integration | FRZ-2 |
| AC-036 | `cancel-freeze-millis=10000`: a cancel submitted during `UNCROSSING` is rejected with `CxlRejReason=99` and `Text="Book frozen during uncrossing"` (distinct from the freeze-window text) regardless of freeze value | Integration | FRZ-2, QUE-3 |
| AC-037 | Freeze gates apply uniformly: with `new-order-freeze-millis=5000`, a DAY limit, a GTC limit, an LOO, and an MOC submitted within the freeze window are all rejected with the same `OrdRejReason=4` / `Text="Auction freeze in effect"` | Integration | FRZ-3 |
| AC-038 | Independent freeze knobs: `cancel-freeze-millis=30000` and `new-order-freeze-millis=0` configured together — within the 30s window, cancels are rejected but new orders are accepted | Integration | FRZ-1, FRZ-2, FRZ-3 |
| AC-039 | GTC order resting in book at session disconnect: participant's reconnect within the same trading day succeeds and the participant can immediately query the GTC order's state | System | GTC-1 |
| AC-040 | GTC order resting in book at session disconnect: incoming aggressive order on the opposite side matches against the resting GTC during the disconnect window and produces a fill | Integration | GTC-1 |
| AC-041 | GTC order resting in book before process restart: after restart, the order is present in `OrderBook` at its prior price-time priority position and is owned by the same participant | System | GTC-2 |
| AC-042 | After process restart, a participant cancel for a recovered GTC order succeeds with `ExecType=Canceled` | System | GTC-2 |
| AC-043 | End-of-day `CANCEL_ALL_DAY` cancels DAY orders only; GTC orders remain on the book and participate in the next trading day (preserved by `market.sessions.gtc-carry-over=true` per F-029, ADR 019) | Integration | GTC-3 |
| AC-044 | A participant logging in on a new TCP connection a day after submitting a GTC order — using a freshly-issued `sessionId` — can query the order without a "not found" error; ownership is resolved via `senderCompID` | System | GTC-4 |
| AC-045 | A participant logging in on a new TCP connection a day after submitting a GTC order can cancel that order successfully via the senderCompID-keyed ownership lookup | System | GTC-4 |
| AC-046 | After a full process restart that issues every reconnecting participant a brand-new `sessionId`, GTC orders are still cancellable by their original participants on the first cancel request after logon, with the cancel reaching the right `MutableOrderContext` via senderCompID-keyed lookup | System | GTC-4 |
| AC-047 | `OrderTypeFeature.MOO`, `OrderTypeFeature.LOO`, `OrderTypeFeature.MOC`, `OrderTypeFeature.LOC` all report `IMPLEMENTED` in the feature catalog after this feature lands | Unit | CAT-1 |
| AC-048 | `TifFeature.OPG` and `TifFeature.CLO` report `IMPLEMENTED` in the feature catalog after this feature lands | Unit | CAT-1 |
| AC-049 | `TifFeature.GTX` continues to report `Unimplemented` after this feature lands | Unit | CAT-1 |
| AC-050 | Buy MOO contributes to cumulative buy volume at every clearing-price candidate during `MaxVolumeAuctionStrategy` sweep; sell MOC contributes to cumulative sell volume at every candidate; verified by stepping through `AuctionPriceUtil.effectivePriceFor` for buy/sell MOO/MOC | Unit | OT-3 |
| AC-051 | `OrderType.requiresParticipantPrice()` returns `true` for LIMIT, IOC, FOK, STOP_LIMIT, LOO, LOC and `false` for MARKET, STOP, MOO, MOC; verified by `OrderTypeTest.should_returnCorrectRequiresParticipantPrice_forEveryOrderType` | Unit | OT-3 |
| AC-052 | Cancel of a staged auction order arriving during `UNCROSSING` (no `cancel-freeze-millis` configured) is rejected with `CxlRejReason=99` and `Text="Book frozen during uncrossing"` (deliberately distinct from the freeze-window text) | Integration | QUE-3 |
| AC-053 | When `InstrumentProcessor` rejects an order whose state was stale in `SessionTradingStateCache`, the Micrometer counter `market.matching.auction.stale_cache_rejections` is incremented with tags `instrumentId`, `orderType`, `entryPolicy`, and a WARN log line carrying `orderId`, `instrumentId`, `sessionState`, `matchingState`, `lagNanos` is emitted | Integration | OBS-1 |
| AC-054 | `PHASE_CHANGE` events emitted by `InstrumentProcessor` carry `instrumentId`, `tradingState`, `auctionSubPhase`, `auctionUncrossDeadlineNanos`, and `transitionNanos`; `SessionHandler` updates `SessionTradingStateCache` on receipt and `getSubPhase` / `getAuctionUncrossDeadlineNanos` return the new values | Integration | OBS-1 |
| AC-055 | The production `TradingScheduler` emits `STATE_TRANSITION` commands at every scheduled boundary with both `TradingState` and `AuctionSubPhase` populated; F-035 system tests drive the scheduler with `Clock.fixed(...)` time advancement and observe deterministic phase progression | System | SCH-1 |
| AC-056 | `AuctionUncrossDeadlineCalculator` produces the same `auctionUncrossDeadlineNanos` value for the freeze gates and for the `PHASE_CHANGE` event payload, so a freeze-gate rejection and the cache-published deadline are consistent at the wire | Unit | SCH-1, OBS-1 |

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.matching.auction.entry-policy` | `STRICT`, `STAGED` | `STRICT` | Venue-wide policy for when MOO/LOO/MOC/LOC submissions are accepted. STRICT permits them only in their auction's pre-phase or COLLECTING sub-phase; STAGED permits them at any time and holds them in `AuctionPendingQueue` until the next auction. |
| `market.matching.auction.new-order-freeze-millis` | integer >= 0 | `0` | Window in milliseconds before each scheduled auction uncross during which new orders are rejected. Applies uniformly to all order types. `0` disables the freeze (preserves Feature 016 behaviour). |
| `market.matching.auction.cancel-freeze-millis` | integer >= 0 | `0` | Window in milliseconds before each scheduled auction uncross during which cancels are rejected. Applies uniformly to all order types. `0` disables the freeze (preserves Feature 016 behaviour). |
| `market.matching.auction.pending-queue-capacity` | integer > 0 | `4096` | Initial capacity for both `openingBound` and `closingBound` partitions of the per-instrument `AuctionPendingQueue`. Pre-sizing avoids per-add map resizing on hot venues that stage many auction orders. |
| `market.instruments.<instrumentId>.schedule.open-time` | local time `HH:mm[:ss]` | `09:30:00` | Per-instrument transition into `CONTINUOUS`. |
| `market.instruments.<instrumentId>.schedule.opening-uncross-time` | local time `HH:mm[:ss]` | `09:30:30` | Per-instrument scheduled opening-auction `UNCROSSING` deadline; consumed by `AuctionUncrossDeadlineCalculator` for the freeze gates and the `PHASE_CHANGE` event. |
| `market.instruments.<instrumentId>.schedule.intraday-auction-times` | list of local times | `[]` | Optional per-instrument intraday-auction triggers. Empty by default. |
| `market.instruments.<instrumentId>.schedule.pre-close-time` | local time `HH:mm[:ss]` | `15:55:00` | Per-instrument transition into `PRE_CLOSE`. |
| `market.instruments.<instrumentId>.schedule.closing-uncross-time` | local time `HH:mm[:ss]` | `16:00:00` | Per-instrument scheduled closing-auction `UNCROSSING` deadline. |
| `market.instruments.<instrumentId>.schedule.post-close-end-time` | local time `HH:mm[:ss]` | `16:30:00` | Per-instrument end of `POST_CLOSE`. |

## Edge Cases

- **STRICT, LOO during CONTINUOUS** (POL-1): rejected with `OrdRejReason=4` and `Text="Auction TIF not valid in current trading phase"`.
- **STAGED, LOO during CONTINUOUS** (POL-2, QUE-1): accepted, acknowledged with `ExecType=New`, held in the `AuctionPendingQueue` opening-bound partition; not visible in market data depth.
- **MOC submitted during PRE_CLOSE** (POL-1): accepted; routed directly into the `OrderBook` (or via the queue followed by an immediate drain if implementation chooses — both produce the same observable outcome).
- **MOO submitted as `OrdType=2` (Limit) without a Price** (OT-1): rejected with `OrdRejReason=11` and `Text="LOO requires Price"`. (The decoder treats `OrdType=2` + `TIF=OPG` as LOO; missing Price is then an LOO-shape error.)
- **MOO submitted as `OrdType=1` (Market) with a populated Price** (OT-1): rejected with `OrdRejReason=11` and `Text="MOO requires no Price"`.
- **Cancel of MOC arrives 1ms before `cancel-freeze-millis` deadline** (FRZ-2): accepted.
- **Cancel of MOC arrives 1ms after `cancel-freeze-millis` deadline** (FRZ-2): rejected with `CxlRejReason=99` and `Text="Auction freeze in effect"`.
- **Cancel of MOC arrives during UNCROSSING with no cancel-freeze configured** (QUE-3, Feature 016 PH-3): rejected with `CxlRejReason=99` and `Text="Book frozen during uncrossing"` (deliberately distinct text from the freeze-window rejection).
- **GTC order resting at process crash** (GTC-2): after recovery completes, a participant cancel succeeds. The order is identifiable to the participant by its original `ClOrdID`.
- **GTC order resting at session disconnect, participant reconnects on a new TCP connection** (GTC-1, GTC-4): participant can query and cancel the order; ownership is resolved by `senderCompID`.
- **EOD CANCEL_ALL_DAY fires** (GTC-3): GTC orders remain on the book; DAY orders are cancelled. Default behaviour follows from `market.sessions.gtc-carry-over=true` (ADR 019).
- **GTC order outlives a full process restart that issues every reconnecting participant a fresh `sessionId`** (GTC-4): the senderCompID-keyed `OrderContextStore` lookup resolves ownership and the routing-hint `sessionId` on each `MutableOrderContext` is refreshed at logon.
- **Idempotency: duplicate `ClOrdID` for an MOO submission**: same handling as duplicate DAY `ClOrdID` — the existing `OrderContextStore` enforces uniqueness; the duplicate is rejected with the standard duplicate-ClOrdID error and does not enter either the `AuctionPendingQueue` or the `OrderBook`.
- **Race: state transition `CONTINUOUS → PRE_CLOSE` arrives concurrently with a new MOC submission**: each instrument is single-threaded, so the two commands serialise. The state transition processes first; the subsequent MOC under STRICT then sees `PRE_CLOSE` and is accepted into the book directly (via the drain path of QUE-2 if anything was staged).
- **Mid-cross MOO arrival under STAGED with `new-order-freeze-millis=5000`, 3 seconds before scheduled uncross deadline** (FRZ-1, FRZ-3): rejected with `OrdRejReason=4` and `Text="Auction freeze in effect"`. The freeze gates fire before the STAGED routing decision.
- **STAGED MOO accepted hours before opening, then EOD CANCEL_ALL_DAY runs before the next opening** (POL-3, QUE-1): the staged order is expired with `ExecType=Expired` as part of the `AuctionPendingQueue` clearing on transition to `CLOSED`; it does not survive overnight.
- **Stale `SessionTradingStateCache`** (OBS-1): `PreTradeValidator` lets a request through that `InstrumentProcessor` then rejects. Wire output is identical to the session-layer rejection. The matching-layer rejection additionally increments `market.matching.auction.stale_cache_rejections` and emits a WARN log line.
- **Closing auction has no crossing orders** (POL-3, Feature 016 AU-5): all MOC/LOC orders awaiting the uncross are expired with `ExecType=Expired` and `Text="Auction order expired — no fill at uncross"`.
- **`OrdType=Stop` + `TIF=OPG`** (WIRE-2): rejected with `OrdRejReason=11` and `Text="TIF=OPG only valid for MOO/LOO order types"`. Coherence check runs before phase check.
- **Tombstone compaction trigger** (QUE-1): on a venue staging 10000 orders into a partition then cancelling 5001 of them, the `LongArrayList` tombstone count exceeds half the live size and an in-place compaction runs once on the matching thread before the next `add`/`drain`.

## Out of Scope (v1)

- **GTX TimeInForce** (Good Till Crossing, FIX `TIF=7`) — deferred. `TifFeature.GTX` remains `Unimplemented` after this feature.
- **Per-instrument or instrument-group override of `auction.entry-policy`** — venue-wide only in v1; per-instrument override deferred to v2.
- **Per-venue rejection-code remapping** — v1 hard-codes the FIX-spec mapping (`OrdRejReason=11` for coherence/price-presence violations, `OrdRejReason=4` for phase / freeze rejections, `CxlRejReason=99` for cancel rejections). v2 venue-config rejection-code mapping is tracked under BOARD task T-0054.
- **Cross-session overnight survival of MOO/LOO/MOC/LOC under STAGED** — unfilled residual expires at end of the staged-for cross. Configurable cross-session survival deferred to v2.
- **Imbalance-improving carve-out during the auction freeze** (NYSE/Nasdaq style, allowing imbalance-reducing orders to cross the freeze) — deferred until indicative-price publication exists.
- **Asymmetric early freeze for auction-only order types relative to continuous orders** — uniform freeze in v1; asymmetric freeze deferred until indicative-price publication exists.
- **New durable GTC store** — GTC rides on existing `MatchingRecoveryCoordinator` and `EventLogCatchUpReader` rails; no dedicated store is introduced in v1.

The production state-transition driver is now in scope: T-0025 includes the production `TradingScheduler` that emits `STATE_TRANSITION` commands carrying both `TradingState` and `AuctionSubPhase`. This closes out the F-016 Phase 6.1 deferral; the test-only `AuctionStateAdminCommand` is retained for unit-level isolation but is no longer the only production path.

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [F-016 — Market Phases and Auctions](../016-market-phases-auctions/requirements.md) | Requires — provides `TradingState`, `AuctionSubPhase`, `AuctionStrategy`, and the `matchingEnabled` gate that this feature plugs MOO/LOO/MOC/LOC and the `AuctionPendingQueue` into. F-016 PH-11 is updated separately to add MOO/LOO/MOC/LOC rows and the cancel-precedence rule; F-016 Phase 6.1 closes out as part of T-0025 (production `TradingScheduler`). |
| [F-029 — End of Day Processing](../029-end-of-day-processing/requirements.md) | Interacts with — `CANCEL_ALL_DAY` must preserve GTC. F-029 default for `market.sessions.gtc-carry-over` flips from `false` to `true` per [ADR 019](../../system/decisions/019-gtc-carry-over-default.md); F-029 doc edit is performed separately. |
| [F-034 — Feature Catalog](../034-feature-catalog/requirements.md) | Interacts with — flips `OrderTypeFeature.{MOO,LOO,MOC,LOC}` and `TifFeature.{OPG,CLO}` from `Unimplemented("T-0025")` to `IMPLEMENTED` |
| [F-004 — Pre-Trade Validation](../004-pre-trade-validation/requirements.md) | Interacts with — F-035 introduces a new method `OrderType.requiresParticipantPrice()` (returns `true` for LIMIT, IOC, FOK, STOP_LIMIT, LOO, LOC; `false` for MARKET, STOP, MOO, MOC). F-004 P-1 (tick-size), P-2 (absolute price bounds), and P-3 (price band) get a unified applicability gate consulting this flag. F-004 doc edit is performed separately. |
| [F-005 — FIX Session](../005-fix-session/requirements.md) | Interacts with — FIX wire decoding for legacy/modern OrdType+TIF pairings, coherence validation, and the senderCompID-keyed `OrderContextStore` lookup for cross-session GTC ownership |
| [F-009 — Persistence](../009-persistence/requirements.md) | Interacts with — relies on existing `MatchingRecoveryCoordinator` (command-log replay) and `EventLogCatchUpReader.catchUp()` (event-log replay) rails for GTC survival across restart |

## Change Log

- **2026-05-04 — T1 design-review sweep applied (T1-1..T1-7).** OrdRejReason mapping flipped to FIX-spec codes (T1-1: 11 for coherence/price violations, 4 for phase/freeze rejections, 99 for cancel rejections, with distinct text for cancel-during-uncross vs freeze-window). `AuctionPendingQueue` rewritten as two `Long2ObjectHashMap` partitions with parallel `LongArrayList` FIFO and tombstone compaction (T1-2). Added Rule OT-3 for MOO/MOC participation in uncross via `AuctionPriceUtil.effectivePriceFor` (T1-3a). Noted dependency on new `OrderType.requiresParticipantPrice()` flag for F-004 (T1-3b). GTC-3 wording updated to reference the F-029 default flip and ADR 019 (T1-4). GTC-4 rewritten to describe the senderCompID-keyed `OrderContextStore` lookup; AC-046 replaced with a positive senderCompID-across-restart AC (T1-5). Added Rule OBS-1 for the new `PHASE_CHANGE` event and the `market.matching.auction.stale_cache_rejections` Micrometer counter (T1-6). Added Rules SCH-1/SCH-2 for the production `TradingScheduler` and per-instrument schedule config absorbed from F-016 Phase 6.1 (T1-7). AC count grew from 49 to 56.
