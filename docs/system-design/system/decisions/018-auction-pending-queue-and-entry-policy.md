# Decision 018 — Auction Pending Queue and Entry Policy

## Decision

Auction-only orders that arrive before they are eligible to enter the regular order book are held in a per-instrument **`AuctionPendingQueue`** owned by the `InstrumentProcessor` and drained into the `OrderBook` at the state transition into the `COLLECTING` sub-phase, before `matchingEnabled` is flipped off for the auction cross.

The queue is internally split into **two partitions**:

- **`openingBound`** — a `Long2ObjectHashMap<OrderEntry>` of MOO/LOO entries destined for the next opening-auction uncross, with a parallel `openingOrder` `LongArrayList` recording insertion order.
- **`closingBound`** — symmetric structure for MOC/LOC entries destined for the next closing-auction uncross, with parallel `closingOrder`.

The map provides O(1) lookup and removal; the parallel `LongArrayList` provides FIFO traversal at drain time. Cancellation removes the entry from the map (O(1)) but leaves a tombstone in the `LongArrayList`; the list is compacted in place when `tombstoneCount > size / 2` after a `remove`. Drain (`drainOpening` / `drainClosing`) walks the FIFO list, looks up each `orderId` in the partition map, skips any orderId no longer present (cancelled), invokes the pre-allocated sink, then clears both list and map. Drain transfers ownership of each `OrderEntry` to the sink; `clear()` does not double-release.

Whether MOO/LOO/MOC/LOC may be submitted *outside* their auction window is governed by a venue-wide configuration value `market.matching.auction.entry-policy ∈ {STRICT, STAGED}`, defaulting to `STRICT` (FIX-spec-compliant equities behaviour).

See [Feature 035 — auction-tifs-and-order-types](../../features/035-auction-tifs-and-order-types/_index.md) for ACs and the catalog flips paired with this ADR. For the related GTC carry-over default flip, see [ADR 019](019-gtc-carry-over-default.md).

## Consequences

### Auction Pending Queue

- The `AuctionPendingQueue` lives on the matching thread for the instrument it serves; no locking is needed (consistent with [Constitution §4](../constitution.md), single-threaded-per-instrument).
- The CLOB sweep loop and depth-of-book broadcast both remain unchanged — auction-pending orders are invisible to continuous matching and to market data until they enter the book at the drain.
- Cancellation lookup must check both the queue and the book; each partition map is keyed by `orderId`, so the additional lookup is O(1) in each partition (constant total).
- Per-partition FIFO is preserved by the parallel `LongArrayList`, which (combined with deterministic command-log replay) guarantees that the post-recovery drain reproduces the exact pre-crash drain order. Time priority assigned at drain time is therefore replay-stable.
- Tombstone-driven memory growth is bounded: the `tombstoneCount > size / 2` compaction trigger keeps the `LongArrayList` no more than 2× the live size at any moment. Compaction is a single in-place O(n) scan, amortised O(1) per cancel, runs on the matching thread, and is bounded by the current queue size — it stays off the per-order continuous hot path because cancels of staged auction-only orders are rare relative to continuous-trading cancels.
- Recovery: queue contents are reconstructed from command-log replay (no new durable structure). The drain is a deterministic function of state transitions, which are themselves replayed.

### Entry Policy

- Under `STRICT` (default), MOO/LOO/MOC/LOC submitted outside their auction window are rejected with `OrdRejReason=4` (TooLateToEnter) — equities-style behaviour. (Coherence and price-presence violations use `OrdRejReason=11` per the FIX-spec mapping; see [Feature 035 — Rules WIRE-2 / OT-1 / OT-2 / POL-1](../../features/035-auction-tifs-and-order-types/requirements.md).)
- Under `STAGED`, the same orders are accepted into the `AuctionPendingQueue` any time during the trading day; futures-style behaviour.
- Per-instrument or per-instrument-group override of the policy is deferred to v2 — operators that need it on a subset of products today must run those products on a separate venue config.
- Cross-session overnight survival of staged orders is **not** in v1; an unfilled residual after the staged-for cross is cancelled with `ExecType=Expired`.

## Rationale

### Why a separate queue and not an in-book auction-only flag

The competing alternative was to rest MOC/LOC in the `OrderBook` with a per-entry `auctionOnly` flag and skip them in the sweep loop. Rejected because:

- It adds a per-entry branch on the inner CLOB sweep loop, on the hot path. Even if cheap, this is exactly the kind of allocation/branch creep [N-03](../constitution.md) forbids accumulating.
- Auction-pending size would leak into depth-of-book (`35=W`) and incremental (`35=X`) broadcasts unless a separate filter were added — this is wrong signal to the market and would require *two* pieces of complexity to dodge one.
- Cancellation in the in-book model still has the same lookup cost; nothing is saved.

A separate queue keeps the hot path honest: the `OrderBook` continues to mean "things that can match right now", and the broadcast continues to publish exactly the contents of the book.

### Why STRICT default

Equities venues (NYSE, Nasdaq, LSE, Eurex) reject auction-only orders submitted outside the auction window. The acceptance window is operationally simpler, gives participants explicit auction-risk consent, and avoids cross-session lifecycle questions entirely. Default reflects the conservative position; `STAGED` is opt-in for futures-style venues that genuinely accept all-day auction queueing.

### Why the policy is venue-wide rather than per-instrument

Per-instrument override is real complexity: an instrument-config schema change, a per-instrument routing branch in `InstrumentProcessor`, and validator state per instrument. Venue-wide covers the dominant production case in v1; per-instrument override is well-bounded follow-up work. The scope discipline preserves the principle "ship the smaller useful thing" — operators that need split policy in v1 run two venue configs, which is the same answer the platform gives for any other dimension that does not yet vary per instrument.

### Why two partitions (retracts the previous "Why a single queue" position)

The original draft of this ADR argued for a single queue with one map keyed by `orderId`, with the order's `TimeInForce` discriminating which drain event each entry belonged to. That position is **retracted**. The two-partition design is materially better on four axes:

- **Safe drain.** A single map drained at `CLOSED→PRE_OPEN` would have to walk the entire map looking only for entries whose TIF is `OPG`. That is either a full scan with a per-entry filter, or a TIF-bucketed sub-structure that is morally already a partition. With two partitions, drain is a clean iteration over one structure with no mid-iteration mutation of unrelated entries.
- **Per-partition FIFO preservation.** Each partition's parallel `LongArrayList` records insertion order independently. A single shared list interleaving opening-bound and closing-bound arrivals would either drain in the wrong order or require a partition-aware skip on every step. Independent FIFOs make the drain trivially correct.
- **Replay-determinism.** Because each partition's FIFO list is appended in the exact replay order of the corresponding `NewOrderSingle` commands, the post-recovery drain reproduces the pre-crash drain order. With a single shared list, replay would still be deterministic but the per-partition guarantee — "MOO arrivals at this instrument drain in the order they were submitted" — would have to be proven indirectly via the global insertion order, which is fragile to refactoring.
- **Bounded memory via tombstone-compaction.** The compaction trigger (`tombstoneCount > size / 2`) operates per partition. With a single shared list, a long lifecycle of MOO cancels followed by a long stretch of MOC submissions could leave the list 2× larger than necessary in aggregate; per-partition compaction keeps each partition tight to its own live working set.

The per-entry footprint is identical between the two designs (the `OrderEntry` is the same object). The two-partition design adds one map and one list per instrument — small, statically sized, and pre-allocated via the venue config `market.matching.auction.pending-queue-capacity` (default 4096).

### Why this is not a violation of the matching-layer-no-log-write rule

`AuctionPendingQueue` is in-memory only. It is reconstructed at recovery from the command-log replay — the same `NewOrderSingle` commands that originally populated it are replayed and routed through the same queue-versus-book branch they took the first time. The matching layer continues to be a pure consumer of the sequencer log; no new durable structure is introduced and the sequencer remains the sole writer of durable state ([ADR 010](010-sequencer.md)).

### Alternatives considered

- **In-book auction-only flag.** Rejected — see "Why a separate queue" above.
- **Reject all out-of-window auction orders unconditionally (no `STAGED` mode).** Rejected — closes the door on futures-style venues that the catalog already advertises support for. The `STRICT` default already covers the equities case; `STAGED` costs one branch in the new-order router and is the entire mechanism.
- **Persist the queue separately as its own durable artefact.** Rejected — adds a write surface to the matching layer, contradicting [ADR 010](010-sequencer.md). Replay reconstructs the queue for free.
- **Per-instrument `AuctionPendingQueue` policy in v1.** Rejected — see "Why venue-wide" above. Deferred as additive follow-up.
- **Cross-session staged-order survival.** Rejected — the lifecycle questions (which day's reference price, which day's collar, which session owns the order) are large and not in scope for the v1 catalog flip. Unfilled staged residuals expire at the end of the cross.

## Implementation

- `AuctionPendingQueue` is a per-instrument structure owned by `InstrumentProcessor`, holding two `Long2ObjectHashMap<OrderEntry>` partitions (`openingBound`, `closingBound`) plus two parallel `LongArrayList`s (`openingOrder`, `closingOrder`). Both partitions are pre-sized to `market.matching.auction.pending-queue-capacity` (default 4096).
- Public API: `addOpening(orderId, entry)`, `addClosing(orderId, entry)`, `remove(orderId)` (checks both partitions, O(1) map remove, leaves a tombstone in the corresponding `LongArrayList`), `contains(orderId)`, `size()`, `drainOpening(Consumer<OrderEntry>)`, `drainClosing(Consumer<OrderEntry>)`, `clear()`.
- Drain iterates the FIFO `LongArrayList`, looks up each `orderId` in the corresponding partition map, skips any `orderId` no longer present (tombstoned/cancelled), invokes the sink, then clears both list and map for that partition. Drain transfers `OrderEntry` ownership to the sink (sink releases on book-insertion success or expiry); `clear()` does not double-release.
- Pre-allocated `final Consumer<OrderEntry>` sinks live on `InstrumentProcessor`: `insertOpeningIntoBookSink`, `insertClosingIntoBookSink`, `expireOpeningStagedSink`, `expireClosingStagedSink`. Capturing these at construction avoids per-drain lambda allocation and keeps the drain path allocation-free in the steady state.
- **Tombstone-compaction trigger.** When `tombstoneCount > size / 2` after a `remove`, the affected `LongArrayList` is compacted in place via a single O(n) scan (write-pointer walks the list, copying live entries forward, truncating to the new live length). Amortised cost is O(1) per cancel. Compaction runs on the matching thread but stays off the per-order continuous hot path because cancels of staged auction-only orders are rare relative to continuous-trading cancels.
- The entry-policy enum is read once at venue startup; the `InstrumentProcessor` caches the value. New-order routing branches on `(orderType, currentState, entryPolicy)` in a small switch.
- Cancellation routing first calls `AuctionPendingQueue.contains(orderId)` (which checks both partition maps); if present, the queue path runs. Otherwise the existing book-cancel path is used.
- Catalog: this ADR is paired with the catalog flips of `OrderTypeFeature.{MOO,LOO,MOC,LOC}` and `TifFeature.{OPG,CLO}` from `Unimplemented("T-0025")` to `IMPLEMENTED` ([Feature 034](../../features/034-feature-catalog/_index.md)).

## Deferred

- **Per-instrument or per-instrument-group entry policy.** v1 is venue-wide. Layered on [Feature 033 — Instrument Groups](../../features/033-instrument-groups/_index.md) in v2.
- **Cross-session staged-order survival.** Out of scope. Unfilled residuals expire at the end of the cross with `ExecType=Expired`.
- **Operator visibility of queue contents.** v1 introspection is via the existing audit stream; an admin REST endpoint exposing the per-instrument queue is a later operational nicety, not a correctness requirement.

---

**Cross-references**

- [ADR 002 — Matching Concurrency](002-matching-concurrency.md) — single-threaded-per-instrument; the queue inherits the same ownership.
- [ADR 003 — Matching Engine Design](003-matching-engine-design.md) — CLOB sweep loop the queue keeps untouched.
- [ADR 010 — Sequencer](010-sequencer.md) — sole writer of durable state; queue is in-memory and replay-reconstructed.
- [ADR 017 — Venue Feature Catalog](017-feature-catalog.md) — `OrderTypeFeature` and `TifFeature` entries flipped to `IMPLEMENTED` by this work.
- [Feature 034 — Venue Feature Catalog](../../features/034-feature-catalog/_index.md) — catalog framework.
- [Feature 035 — Auction TIFs and Order Types](../../features/035-auction-tifs-and-order-types/_index.md) — requirements.md, design.md, ACs.
