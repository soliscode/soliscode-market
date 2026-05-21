# Design Review: Market Data — 2026-04-02

> Reviewer: agents/system-review/market-data-validator.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **Missing (GTD/Day expiry as BookChanged trigger)** — The design's BookChanged trigger table omits GTD and Day order expiry as explicit triggers. A GTD order expiring removes a resting order from the book; its `ExecType=Expired` event should produce a `BookChanged` just as a cancel does. The requirement document does not list expiry in the trigger table, and the design's trigger table also omits it. Without explicit documentation, an implementor could miss emitting `BookChanged` on expiry, leaving the DepthCache stale until the next qualifying event. Recommended fix: add a row to the BookChanged trigger table in design.md: "GTD/Day order expiry — Yes — order removed from book; equivalent to cancel."

2. **Missing (depth-range guard implementation guidance absent from design.md)** — Requirements Rule D-08 (depth-range guard note) states that `BookChanged` events are only emitted for fills that affect price levels within configured depth, and that implementors must add a depth-range guard. The design.md trigger table marks every fill-related operation as "Yes — always triggers" with no mention of this guard. The requirement and design are inconsistent on whether fills deeper than `depth` produce `BookChanged` events. If the design is taken as authoritative and every fill triggers unconditionally, the guard is missing; if the requirement is authoritative, the design omits the guard logic. Either way, one of the two documents needs to be updated to agree with the other, and the guard must be explicitly specified. Recommended fix: add a note to the "Fill (partial or full) on resting order" row in the trigger table: "Emitted only when the affected price level falls within the top-`depth` levels on that side; fills exclusively at levels deeper than `depth` do not emit `BookChanged`."

3. **Missing (relay — reconnect DepthCache state when segment deleted before standby tails it)** — Feature 013 edge-case table documents the Chronicle Queue log segment deletion scenario for the MDA standby ("DepthCache starts empty and accumulates from present"). No equivalent is documented for relay processes. If a relay's upstream connection is lost, it closes subscriber sessions and reconnects, then waits for a full `DUMP_BEGIN … DUMP_END` broadcast before accepting new connections (Rule D-09b). However, no document specifies what happens if the relay reconnects to a *new* primary (after MDA failover) whose relay channel is a freshly started Chronicle Queue with no prior SNAPSHOT frames in it. The relay would wait for the periodic dump (up to `dump-interval-ms`, default 5 s), which is acceptable, but the scenario is not called out in either Feature 006 or Feature 013. Recommended fix: add a note to the relay startup sequence or Feature 013 edge-case table: "If relay reconnects to a new primary (post-MDA-failover), it waits for the first DUMP_END from the new primary before accepting subscribers; DepthCache initialised from the dump, same as initial startup."

4. **Missing (no documented maximum failover time / RTO for the market data adapter)** — Feature 013 documents the standby lag alert threshold and handoff max lag, but does not specify or bound the failover RTO in concrete time units. Architecture §3.11 notes the outage window is bounded by the etcd lease TTL, but there is no equivalent to the matching-layer RTO table (§3.7.6). This is a condition rather than a blocker because the DepthCache rebuild-delay-on-promotion is zero by design (warm standby), so the dominant term (etcd TTL) is already documented as a configurable. Recommended fix: add a one-line RTO formula to Feature 013: `RTO ≈ etcd_ttl_seconds` (no log replay, no snapshot load, no OCS rebuild); the dominant term is the lease TTL; operator sets `ttl-seconds` according to their RTO budget.

5. **Missing (no document specifies whether ORDER_COUNT per-level counts the iceberg as one or as two entries across refills)** — ICE-25 in Feature 023 states that ORDER_COUNT counts each iceberg's displayed clip as one order, with hidden reserve not counted separately. This is correct and fully specified. However, there is no explicit statement about what happens to the ORDER_COUNT at the moment of a refill: a refill removes the exhausted clip and inserts a new one atomically within the same `submit()` call, with a single `BookChanged` emitted post-refill (ICE-24). The ORDER_COUNT in that `BookChanged` must reflect the new clip (one order), not a transient zero during the refill. The design does not explicitly confirm that the ORDER_COUNT in the `BookChanged` buffer is populated after the refill completes (not during the mid-refill transient state). In practice this follows naturally from the trigger being post-operation, but it is worth stating explicitly. Recommended fix: add a note to ICE-25 or the BookChanged trigger table row for iceberg refills: "ORDER_COUNT in the post-refill BookChanged reflects the new clip as one order; the mid-refill transient state (zero at that level) is never observed."

---

## Well-Specified Areas

**BookChanged event payload.** The api-contracts.md `BookChanged` event section is comprehensive. The 16-byte fixed header (sequence number, instrument identity, bid/ask counts, padding), the variable-length level arrays, and the ORDER_COUNT field group extension are all fully specified with byte sizes and alignment rules. The canonical buffer sizing formula (`16 + depth × 32` or `16 + depth × 40`) is consistent across api-contracts.md, design.md, and the component overview.

**Serialize-once encoding.** The design is unambiguous. The shared body is encoded once per `BookChanged` event into a pre-allocated `encodeBuffer` owned exclusively by the market-data thread. Per-session framing (BeginString, BodyLength, MsgSeqNum, SenderCompID, TargetCompID, SendingTime, CheckSum) is applied by each I/O thread at write time. The encode buffer is reusable immediately after dispatch because the coalescing model copies into per-subscriber pending slots, not into a shared reference-counted buffer. No reference counting, no race condition on the encode buffer.

**Buffer pool protocol.** The two-SPSC-queue model (BookChanged queue forward, pool queue for recycle) is fully specified. The non-blocking `offer()` drop-on-full policy for both queues is documented. Pool exhaustion behaviour (drop event, increment counter, do not update DepthCache, rate-limited WARN) is complete and consistent across requirements, design, and architecture §3.6. The `market.marketdata.max-buffer-hold-ms` leak detection mechanism is documented.

**Coalescing architecture.** Coalescing occurs at the I/O thread level (per-subscriber pending slot), not at the matching-to-marketdata boundary. This is explicitly motivated: the FIFO pool model is required for the incremental feed (Feature 026). The coalescing-not-applies caveat (trade events, instrument status events, session heartbeats are never coalesced) is specified in Rule D-08. The memory visibility guarantee (volatile write before signal, volatile read before slot access) is fully specified in design.md §I/O Thread Pool Fan-Out.

**Subscription lifecycle.** Subscribe (MarketDataRequest V), unsubscribe (SubscriptionRequestType=2), session disconnect, and reconnect paths are all documented. Idempotency is implicit in the registry structure. Immediate snapshot from DepthCache on subscribe is specified (AC-MD-01). Unknown symbol → MarketDataRequestReject (Y) is specified (Rule D-03, AC-MD-03). HALTED/SUSPENDED instruments are explicitly handled: subscription accepted, frozen DepthCache snapshot delivered, no further snapshots until a qualifying event (Rule D-04, AC-MD-52).

**Iceberg market data visibility.** ICE-23 (displayed quantity only in BookChanged aggregate), ICE-24 (refill triggers new BookChanged), ICE-25 (ORDER_COUNT counts iceberg as one order) are all specified. The design.md confirms no code changes are needed to the BookChanged aggregation because `OrderEntry.quantity` is always the displayed clip. This is a clean, correct solution.

**Configurable field groups.** The composed writer chain approach is fully specified. The field group table (DEPTH always enabled, ORDER_COUNT, LAST_TRADE, TRADING_STATUS, SESSION_STATS) documents sources, DepthCache fields, and BookChanged impact for each group. The startup-only assembly with no per-message branching is documented. Rule D-12a (WARN when TRADING_STATUS absent) correctly handles the operational disclosure requirement without blocking startup.

**Time-series sink.** Rules D-15 through D-19 cover the full sink lifecycle: off-critical-path delivery via SPSC queue, Spring Boot auto-configuration, three implementations (QuestDB, TimescaleDB, InfluxDB), batching wrapper, drop-on-full overflow policy, retention configuration, and zero overhead when disabled. All 12 related acceptance criteria are present.

**MDA HA rules MDA-01 through MDA-16.** All 16 rules are present, each with a matching acceptance criterion. The warm-standby model (DepthCache always current at promotion, no rebuild delay, subscriber reconnect and resubscribe) is internally consistent. The planned handoff and unplanned failover sequences are fully specified. The pre-publish `isHeld()` fencing rule (MDA-18/Rule 4) correctly addresses the split-brain double-publish window.

**Relay tree.** The one-hop depth limit (Rule D-09a) is enforced at startup by config validation and by the relay's own upstream role check. The DUMP_BEGIN/DUMP_ENTRY/DUMP_END periodic broadcast mechanism for relay initialisation is fully specified. The upstream-stale-timeout-ms mechanism (Rule D-09b) correctly handles upstream connection loss. AC-MD-47 through AC-MD-49 cover the internal channel message framing.

**D-01 through D-19 rule coverage.** All 19 rules are present in requirements.md with matching acceptance criteria. D-20 and D-21 extend the rule set beyond the original range and are also fully specified.

---

## Gaps Found

**Gap 1 — GTD/Day expiry not listed as a BookChanged trigger (Condition 1 above)**
Rule ID: missing from design.md trigger table.
Scenario: A GTD order whose `ExpireDate`/`ExpireTime` passes is removed from the order book by the matching layer's periodic GTD checker (or recovery expiry per Feature 009 Rule P-20). This removal changes the book's top-N levels exactly as a cancel would.
Data correctness impact: If the `BookChanged` emission is omitted after expiry, the DepthCache retains stale level data (phantom resting quantity) until the next unrelated book change on that instrument. A subscriber reconnecting during this window receives an incorrect snapshot showing liquidity that no longer exists.
Recommended fix: Add a row to the trigger table and cross-reference Feature 002/009 GTD expiry rules.

**Gap 2 — Depth-range guard inconsistency between requirements and design (Condition 2 above)**
Rule ID: D-08 (depth-range guard note).
Scenario: The requirements note says `BookChanged` is emitted only for fills affecting levels within the configured depth. The design's trigger table says every qualifying fill always triggers. At `depth=5` on a 20-level book, a fill at level 10 should not trigger a `BookChanged` under the requirements model but would under the design model.
Data correctness impact: Over-emitting `BookChanged` is not a correctness violation (the DepthCache overwrites correctly), but it wastes matching-thread time and pool buffers. Under-emitting (if the guard is implemented per requirements but the design is taken as authoritative by the implementor) would leave DepthCache stale on deep fills — which is also benign since top-N levels are unchanged. The inconsistency is a specification hazard for implementors, not a runtime data-corruption risk, which keeps this a condition rather than a blocker.
Recommended fix: Align the two documents. Prefer the requirements rule (emit only when top-N is affected), and update the design trigger table with a caveat row.

**Gap 3 — Relay reconnect to new primary post-MDA-failover not explicitly documented (Condition 3 above)**
Rule ID: missing from Feature 006 and Feature 013 edge-case tables.
Scenario: Primary MDA process crashes. Standby acquires lease. Relay processes that were connected to the old primary detect TCP disconnect and begin reconnecting. The new primary's relay channel (Chronicle Queue) starts fresh or continues from where the old primary left off depending on whether they share the same on-disk queue. If they do not share the queue (e.g., the new primary is on a different host), the relay must treat the reconnect as a cold start and wait for a full dump.
Data correctness impact: Relay would serve stale DepthCache (last known state before upstream disconnect) until the dump arrives, which is bounded by `dump-interval-ms`. With the existing Rule D-09b stale-timeout mechanism this is handled gracefully, but the scenario is undocumented.
Recommended fix: Add to Feature 013 edge cases.

**Gap 4 — Iceberg refill ORDER_COUNT transient state not explicitly confirmed safe (Condition 5 above)**
Rule ID: ICE-25.
Scenario: During an iceberg refill (mid-sweep), the displayed clip is removed and a new one inserted atomically. The `BookChanged` is emitted after the refill completes. The ORDER_COUNT field in the emitted `BookChanged` must correctly count the new clip (one order at that level), not zero (mid-refill state). This is implied but not stated.
Data correctness impact: If the `BookChanged` is incorrectly emitted before the refill completes, ORDER_COUNT would show zero at a price level that actually has a clip. Low probability (trigger is post-operation by design) but worth explicit confirmation.

---

## Cross-Feature Inconsistencies

**Inconsistency 1 — BookChanged trigger table vs. D-08 depth-range guard**
Feature 006 requirements.md Rule D-08 (depth-range guard note): "BookChanged events are only emitted for fills that affect price levels within the configured market depth."
Feature 006 design.md trigger table: every fill-related operation is marked "Yes — always triggers" with no depth-range condition.
These are in direct conflict. One document must be updated to match the other, and the implementor must have a single authoritative statement. (Also documented as Condition 2.)

**Inconsistency 2 — architecture §3.6 vs. design.md coalescing model: "DepthCache always current on next event" phrasing**
Architecture §3.6 states: "If the pool is exhausted, the event is dropped and an overflow counter is incremented (slow-consumer backpressure). The pool model (not single-slot) preserves every event in FIFO order."
Feature 006 requirements.md Rule D-04 states: "The DepthCache entry is never cleared on halt; it retains the last-known book state" and the pool-exhaustion caveat says DepthCache is not updated for dropped events.
These are consistent, but architecture §3.6 could be misread as saying every event is preserved in FIFO order (implying no drops). The phrase "preserves every event in FIFO order" refers to the queue ordering when the pool is not exhausted, not to the overall drop-on-exhaustion policy. Minor clarification in architecture §3.6 would remove the ambiguity.

**Inconsistency 3 — api-contracts.md BookChanged event type byte vs. design.md SPSC queue type prefix**
The api-contracts.md `BookChanged` event layout (event type 2 in `MatchingEvent`) describes the buffer content (header + levels). The design.md §3.6a incremental extension describes a one-byte type prefix on the shared off-critical-path queue: `0x00`=BookChanged (snapshot), `0x01`=BookDelta (incremental). The api-contracts.md `BookDelta` section uses `0x02`=SNAPSHOT and `0x01`=DELTA for the same type byte field. There is an inconsistency in type byte values between the architecture §3.6a diagram (0x00/0x01) and api-contracts.md (0x01/0x02). This affects implementors of the market-data consumer's event dispatch. Recommended fix: consolidate to a single canonical type byte table in api-contracts.md (which already defines the BookDelta format with 0x01/0x02), and remove the 0x00/0x01 references from architecture §3.6a.

---

## Configuration Gaps

The following market-data-related configuration keys are present and complete:

- `market.market-data.port` (FIX port B) — documented with default
- `market.market-data.depth` — documented with default and sizing guidance
- `market.market-data.pool-size` — documented with minimum and default
- `market.market-data.queue-capacity` — documented with default
- `market.market-data.io-threads` — documented with default
- `market.market-data.fields` — documented with default and all group values
- `market.market-data.relay.*` — all relay keys documented
- `market.market-data.sink.*` — all sink keys documented
- `market.market-data.max-subscriptions-per-session` — documented as optional
- `market.market-data.max-symbols-per-request` — documented as optional
- `market.market-data.book-changed-log-dir` — documented (Topology B)
- `market.marketdata.heartbeat-interval-seconds` — documented with default
- `market.marketdata.max-buffer-hold-ms` — documented (pool leak detection)
- `market.market-data.lease.*` — documented in Feature 013
- `market.market-data.ha.standby-lag-alert-threshold` — documented
- `market.market-data.ha.handoff-max-lag-events` — documented

**Minor gap — coalescing mode / maximum coalescing delay is not a configurable parameter.** The design specifies that coalescing occurs at the I/O thread level when a subscriber's socket returns `EAGAIN`, but there is no configurable maximum coalescing delay or mode switch. This is intentional (coalescing is purely reactive to socket back-pressure) but the absence of a configuration key for it is undocumented. Recommend adding a note in requirements.md stating "coalescing is reactive only; there is no configurable maximum coalescing delay; the delay is bounded by the subscriber's socket drain time."

**Minor gap — `market.market-data.relay.count` is documented as "informational only — not enforced."** There is no guidance on what happens if the value is wrong (e.g., operator sets `count=3` but deploys only 2 relays). A note stating the key is purely documentary and has no runtime effect would prevent operator confusion.
