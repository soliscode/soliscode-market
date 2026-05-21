# Design Review: Market Data Pipeline Correctness — 2026-03-24

> Reviewer: agents/system-review/market-data-validator.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **[Missing] Rule number gap D-14 through D-19 then D-21 and D-20 — Rule numbering is non-sequential.** The requirements document lists rules D-01 through D-19 but then breaks sequence: D-21 appears before D-20 in the document text. Rule D-21 (I/O Thread Crash Handling) appears at line 112 and Rule D-20 (Subscription Count Limits) appears at line 116. These rules are fully specified; the numbering inversion is editorial. Recommended fix: renumber so D-20 precedes D-21.

2. **[Missing] Overview component table references "MDA-17" for the `isHeld()` rule; the requirement document names this MDA-18.** `market-data/overview.md` line 41 cites "Feature 013 Rule 4 / MDA-17" for the `SnapshotPublisher.isHeld()` pre-publish check. The authoritative requirements document (Feature 013) calls this rule MDA-18, and AC-MDA-18 is the corresponding acceptance criterion. MDA-17 is a distinct criterion (stream monotonicity during standby catch-up). Recommended fix: update overview.md to reference "Feature 013 Rule 4 / MDA-18".

3. **[Missing] Buffer size formula inconsistency between overview.md and api-contracts.md for ORDER_COUNT-enabled case.** `components/market-data/overview.md` §5 states the ORDER_COUNT buffer size is `16 + depth × 40` bytes, expanding each level to "price (8) + quantity (8) + order count (8) + side (8) + reserved (8) = 40 bytes per level." The `api-contracts.md` BookChanged layout and `design.md` §Buffer Pool Ownership Protocol both compute the ORDER_COUNT buffer as `16 + depth × 40` bytes but derive this from 16 bytes (price) + 8 bytes (qty) + 4 bytes (order count) = 28 bytes per level for one side, yielding `depth × 4` additional bytes beyond the 32-byte base, i.e. `16 + depth × 32 + depth × 8 = 16 + depth × 40`. The final totals agree, but the overview's per-field breakdown does not match the api-contracts layout. Recommended fix: align the overview's per-field breakdown with the authoritative layout in api-contracts.md.

4. **[Missing] MatchingCommand size discrepancy between api-contracts.md and Feature 023 requirements.** `api-contracts.md` states the MatchingCommand total is 144 bytes (including `displayQty` and `minimumQty` fields). Feature 023 Rule ICE-32 states the command grows from "48 bytes to 56 bytes" to add the `displayQty` field. This is inconsistent with the api-contracts total of 144 bytes. The api-contracts total is the more recent authoritative value; the Feature 023 figure appears stale. This inconsistency does not affect market data correctness but could mislead implementation. Recommended fix: update Feature 023 ICE-32 to match the current api-contracts.md total.

5. **[Missing] Relay DepthCache documentation inconsistency.** Design.md states "Relays do not maintain a DepthCache, do not decode BookChanged events"; later the same document (Subscription Snapshot on Connect section) states "each relay maintains a local read-only DepthCache copy that is populated and kept current by the periodic dump broadcast." AC-MD-18 states "Relay processes do not maintain a DepthCache." These three statements conflict. The correct behaviour is that relays maintain a local DepthCache copy (populated only from dump broadcasts and SNAPSHOT frames) for serving initial subscription snapshots. The "do not maintain a DepthCache" statements in design.md and AC-MD-18 are the inaccurate ones. Recommended fix: revise design.md and AC-MD-18 to state that relays maintain a read-only local DepthCache copy populated from the dump broadcast, not from live BookChanged events.

6. **[Missing] Heartbeat interval for idle instruments is not in the configuration table.** Rule D-02 and the design explicitly state that idle instruments produce no market data snapshots and that FIX session heartbeats are the liveness mechanism. The configuration table (requirements.md) does not document the `HeartBtInt` default for the market data FIX acceptor. Subscribers need guidance on the recommended heartbeat interval for the market data port. Recommended fix: add `market.market-data.heartbeat-interval-seconds` (or document the use of the standard FIX acceptor heartbeat configuration) to the configuration table.

7. **[D-08 / Coalescing] Coalescing applies to depth snapshots; trade and status events not explicitly confirmed as coalescing-eligible.** If a subscriber is slow and a `LAST_TRADE`-triggered snapshot overwrites a pending depth-triggered snapshot in the I/O thread's pending slot, the result is correct (latest full refresh wins). However, the requirements and design do not explicitly state that LAST_TRADE and SESSION_STATS triggered re-encodes can also be coalesced at the subscriber level. This is a documentation gap, not a correctness risk, since the pending-slot model uses full refreshes. Recommended fix: add a note to Rule D-08 clarifying that coalescing applies to all snapshot types (depth, LAST_TRADE, TRADING_STATUS, SESSION_STATS triggers) since the pending slot always holds the latest full-refresh.

---

## Well-Specified Areas

**BookChanged event triggers** are comprehensively defined in `design.md` §BookChanged Trigger Conditions with an explicit per-operation table. All matching engine actions that modify the book are covered: new resting limit order, cancel, partial and full fill, cancel/replace, stop order trigger, market order fully matched, IOC/FOK fills, SMP CANCEL_RESTING, and SMP CANCEL_BOTH. The CancelAll coalescing exception (single BookChanged per instrument after batch cancel) is correctly cross-referenced to Feature 008. The edge case of SMP CANCEL_AGGRESSIVE (no book change, no BookChanged) is explicitly documented. FOK zero-fill suppression is correctly called out in Rule D-02.

**Serialize-once buffer model** is thoroughly specified. The BufferPool ownership protocol (matching thread claims, market-data thread releases) is defined in `design.md` §Buffer Pool Ownership Protocol with allocation-free guarantees on the matching thread. The encode-once / fan-out model (shared body, per-session framing at write time) is clearly described. The memory visibility guarantee — volatile write after all slot copies, volatile read before any slot access — correctly prevents I/O threads from observing partially-written slots. Buffer immutability after dispatch is guaranteed by the copy-into-slot model at the I/O thread level.

**DepthCache** is well-specified. Owned exclusively by the single market-data consumer thread (no cross-thread access). Updates are allocation-free (arrays pre-sized to `depth` at startup, overwritten in-place). Disappearing price levels handled correctly via bid/ask count fields in each BookChanged buffer. Both aggregate quantity and order count (optional) are tracked per level. Staleness caveat during pool exhaustion explicitly documented in Rule D-04, AC-MD-54, and design.md §Slow Consumer and Pool Exhaustion.

**I/O thread pool fan-out** is well-specified. Thread count is configurable. Least-loaded subscriber assignment with lowest-index tie-break is defined (Rule D-07, design.md §Subscriber Partitioning). I/O thread crash handling defined in Rule D-21: FATAL log, FIX Logout to that thread's subscribers, remaining threads unaffected.

**Coalescing** is correctly specified at the I/O-thread level only. Pool-model boundary preserves every BookChanged event FIFO for incremental feed compatibility. Per-subscriber slot overwrite guarantees latest state is always delivered. One slow subscriber cannot delay delivery to others (disjoint partitions, AC-MD-15).

**Subscription lifecycle** is complete. Subscribe, unsubscribe, and session disconnect all specified. Initial snapshot from DepthCache on subscription (including HALTED/SUSPENDED instruments). MarketDataRequestReject for unknown symbols and for subscription/symbol count limit violations. Reconnect behaviour (no server-side state retained, re-subscribe from DepthCache) fully defined.

**Market data message format** is completely specified. MarketDataSnapshotFullRefresh (35=W) includes all required fields. Optional NUMBER_OF_ORDERS (tag 346), LAST_TRADE entry (MDEntryType=2), SecurityTradingStatus (tag 326), and SESSION_STATS entries all documented. MarketDataRequestReject (35=Y) documented with MDReqRejReason codes. Trade events correctly included in the feed as MDEntryType=2 rather than a separate message type.

**Relay tree** is fully specified, including one-hop depth limit (Rule D-09a), relay stale-timeout and reconnect protocol (D-09b), dump broadcast mechanism (DUMP_BEGIN/DUMP_ENTRY/DUMP_END), internal channel type bytes (AC-MD-49), and relay startup sequencing.

**Time-series sink** is fully specified. Three implementations (QuestDB, TimescaleDB, InfluxDB). Off-critical-path via SPSC queue. Drop-on-full with counter increment (D-19). Batching (D-18). Retention period configurable via `sink.retention-days` (default 7). Zero overhead when disabled (AC-MD-41).

**HA failover (Feature 013)** is complete and consistent with the architecture. MDA-01 through MDA-16 all present. Warm standby builds DepthCache continuously from BookChanged stream with no rebuild delay on promotion (MDA-04, MDA-14). SubscriptionRegistry not replicated; rebuilt organically on subscriber reconnect (MDA-05). Pre-publish `isHeld()` fencing prevents stale primary from publishing during split-brain window (Rule 4 / MDA-18).

**Iceberg order market data visibility (Feature 023)** is correctly specified. Rule ICE-23 mandates BookChanged reports displayed quantity only; hidden reserve excluded. Rule ICE-24 mandates a BookChanged event on refill. Rule ICE-25 specifies ORDER_COUNT counts each iceberg's displayed clip as one order.

---

## Gaps Found

**Gap 1 — No documented maximum buffer hold time for leak detection**
- Scenario: A market-data consumer thread that stalls never releases a claimed buffer back to the pool. The pool drains to zero. All subsequent BookChanged events are dropped indefinitely. The only signal is the `market.data.book_changed.dropped` counter, which does not distinguish a permanent pool leak from a transient burst.
- Impact: Pool leaks are operationally indistinguishable from sustained slow-consumer load.
- Recommended fix: Document a recommended alert: if `book_changed.dropped` is sustained and pool buffers are never released (pool depth gauge stays at zero), an operator health check should flag a likely pool leak. Alternatively, document a periodic pool-depth gauge as part of the named counters table.

**Gap 2 — DepthCache population during relay startup: non-depth field accuracy before first DUMP_END**
- Scenario: During the dump ingestion window (before DUMP_END), the relay cannot serve LAST_TRADE data for instruments with no recent depth changes, because DUMP_ENTRY frames carry the pre-encoded FIX body which may not have been refreshed since the last fill event.
- Impact: Minor — a subscriber's initial snapshot from a relay immediately after relay startup may be missing LAST_TRADE data for instruments with no recent depth changes. Bounded to the dump-interval window.
- Recommended fix: Document this limitation explicitly in the relay startup section of design.md.

**Gap 3 — No explicit specification of indicative prices during auction phases**
- Scenario: Feature 016 covers market phases. No MDEntryType for indicative prices is defined. No explicit statement in Feature 006 or Feature 013 about whether indicative uncrossing prices are published.
- Impact: Operators deploying auction functionality cannot determine from the market data design whether subscribers will receive indicative prices.
- Recommended fix: Add an explicit statement to Rule D-02 or the Edge Cases section: "Indicative uncrossing prices during auction phases are not published in the market data feed in v1. Auction phase transitions are indicated via TRADING_STATUS (tag 326) when that field group is enabled."

**Gap 4 — Market-wide halt produces no explicit notification beyond TRADING_STATUS per-instrument**
- Scenario: A system-level halt (all instruments) produces per-instrument BookChanged-triggered re-encodes, one per instrument. No system-level status message exists on the market data protocol.
- Impact: Market data-only subscribers (connected only to port B) have no way to receive a system-wide halt notification as a single message.
- Recommended fix: Add to the Edge Cases section: "Market-wide halt: each instrument transitions to HALTED state, producing a per-instrument snapshot with TRADING_STATUS reflecting the halted state (if the field group is enabled). No system-level 'all instruments halted' message is published on the market data feed."

---

## Cross-Feature Inconsistencies

**Inconsistency 1 — Component overview cross-references MDA-17 for isHeld() but the requirement is MDA-18**
`components/market-data/overview.md` line 41 references "Feature 013 Rule 4 / MDA-17" for the `SnapshotPublisher.isHeld()` pre-publish check. In `features/013-marketdata-ha/requirements.md`, Rule 4 is identified as MDA-18 and the corresponding acceptance criterion is AC-MDA-18. MDA-17 is a distinct criterion (stream position monotonicity). The rule content is correct and complete; only the cross-reference is wrong.

**Inconsistency 2 — Feature 023 ICE-32 MatchingCommand size (56 bytes) vs. api-contracts.md (144 bytes)**
Feature 023 Rule ICE-32 states "The `MatchingCommand` size increases from 48 bytes to 56 bytes." The api-contracts.md MatchingCommand table shows a total of 144 bytes with `displayQty` already incorporated. The Feature 023 rule is stale relative to the api-contracts authoritative layout. This does not affect market data correctness since `displayQty` is used only in the matching layer to set DepthCache displayed quantities.

**Inconsistency 3 — Relay DepthCache description conflicted between three locations**
- `design.md` §Relay Processes: "Relays do **not** maintain a `DepthCache`, do not decode `BookChanged` events."
- `design.md` §Subscription Snapshot on Connect: "each relay maintains a local read-only `DepthCache` copy that is populated and kept current by the periodic dump broadcast from the primary."
- `requirements.md` AC-MD-18: "Relay processes do not maintain a DepthCache or decode BookChanged events."

The AC-MD-18 wording and the first design.md statement are incorrect relative to the relay startup sequence, which explicitly requires a local DepthCache copy for serving initial subscription snapshots. The DUMP_ENTRY mechanism exists solely to populate this local copy. The second design.md statement is the correct description.

**Inconsistency 4 — D-08 coalescing rule and AC-MD-10 appear contradictory but are reconciled by the pool model**
Rule D-08 states coalescing occurs when a subscriber's socket is not writable. AC-MD-10 states two consecutive book changes produce two distinct messages when subscriber is keeping up. These are not actually contradictory — coalescing occurs only at the subscriber slot level when a subscriber is slow, not at the pool level. The design.md §Future Incremental Feed Compatibility section explains the rationale clearly; the requirements.md should add a brief cross-reference noting this reconciliation.

---

## Configuration Gaps

| Gap | Recommended Addition |
|-----|---------------------|
| No documented default for the market data FIX acceptor `HeartBtInt` | Add `market.market-data.heartbeat-interval-seconds` with a recommended default (e.g., 30 s). |
| `market.market-data.relay.count` is "informational only — not enforced by the runtime" | Clarify that exceeding `relay.count` relay processes simply works and is not blocked. |
| No explicit configuration key for the market data FIX acceptor `SenderCompID` | Document whether this derives from a shared `market.fix.sender-comp-id` key or is independently configured. |
| `sink.retention-days=0` semantics: behaviour when the underlying sink does not support unlimited retention is unspecified | Add implementation notes for QuestDB, TimescaleDB, and InfluxDB retention policy semantics. |
