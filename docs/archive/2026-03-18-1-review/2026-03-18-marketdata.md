# Design Review: Market Data Pipeline — 2026-03-18

> Reviewer: agents/system-review/market-data-validator.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **[Missing] BookChanged payload missing sequence number field** — The `BookChanged` event format (api-contracts.md §BookChanged Event) does not include a sequence number. The design's full-snapshot delivery model makes subscriber-side gap detection impossible without one; subscribers cannot tell whether they received all updates or experienced a silent gap during pool exhaustion. Recommended fix: add a monotonically increasing per-instrument `BookChanged` sequence number to the event and pass it through to `MarketDataSnapshotFullRefresh` (tag 83 `RptSeq` in FIX 4.4 is standard for this purpose).

2. **[Missing] Heartbeat config key undocumented** — The design explicitly states that market data subscribers rely on the FIX session heartbeat (tag 108) to detect session liveness, but no market-data-specific heartbeat interval configuration key is listed in the configuration table. The FIX session acceptor parameters (e.g. `market.market-data.heartbeat-interval-seconds`) should be documented in the Feature 006 configuration section or cross-referenced to Feature 005.

3. **[D-07 / Missing] Subscriber partitioning strategy inconsistency between requirements and design** — D-07 specifies least-loaded (fewest current subscribers) assignment with ties broken by lowest thread index. The design document (I/O Thread Pool Fan-Out section) describes round-robin by subscriber index: "subscriber `i` is owned by I/O thread `i % ioThreadCount`". The acceptance criterion AC-MD-12 aligns with D-07's least-loaded wording. These are contradictory. Recommended fix: align the design text to match D-07 and AC-MD-12 (least-loaded, tie-broken by lowest thread index) and remove the round-robin description, or accept round-robin as the implementation and update D-07 and AC-MD-12 to match.

4. **[Missing] CancelAll coalescing inconsistency between design and requirements** — Feature 006 design (BookChanged Trigger Conditions table) lists "CancelAll command: Yes (per cancel event) — Each cancelled order triggers its own BookChanged". The Derivation Notes table says the opposite: "CancelAll coalesces — individual cancels suppress BookChanged; a single BookChanged is emitted per instrument after all cancels complete." The architecture document (§3.5) also documents the coalescing behaviour. The trigger conditions table contradicts both other sources. Recommended fix: correct the trigger conditions table to remove the "per cancel event" row and replace it with the coalescing description already in the Derivation Notes.

5. **[Missing] Pool exhaustion DepthCache staleness not surfaced to subscriber** — When the buffer pool is exhausted, the DepthCache is not updated (Rule D-04 caveat, AC-MD-54). A subscriber who re-subscribes during an exhaustion window receives a stale snapshot with no indication that it may not reflect current book state. The `market.data.book_changed.dropped` counter provides an operator signal, but there is no subscriber-facing signal (e.g. a gap in the RptSeq field or a status field in the snapshot). This is an accepted trade-off, but it should be documented explicitly as a condition for the subscriber integration guide. Recommended fix: document the staleness contract in the subscription lifecycle section and, if a sequence number is added per Condition 1, a gap in RptSeq numbers will naturally surface the missed events to sophisticated subscribers.

6. **[Missing] Relay startup race: MarketDataRequest queuing scope not fully specified** — AC-MD-19 states that `MarketDataRequest` messages received before *ready* state are queued and served immediately after the local DepthCache is populated. The design does not specify a bound on this queue size, what happens if the queue fills before the dump completes, or whether the queued requests survive a relay restart mid-dump. Recommended fix: add a bounded queue size for pre-ready subscription requests and specify the overflow behaviour (reject with `MarketDataRequestReject` or drop).

7. **[Missing] Fencing token mechanism for dual-primary prevention not referenced in Feature 013** — The architecture §3.11 notes mention a fencing token check to prevent split-brain publishing when both primary and standby briefly hold the lease (network partition). Feature 013's requirements (MDA-01..MDA-16) and edge cases mention "fencing token check prevents both from publishing" only in the edge-case table, but no rule ID covers the fencing token mechanism itself, its configuration, or how a stale-token holder detects and stops. Recommended fix: add a Rule MDA-17 (or renumber the existing AC-MDA-17 to a rule) that specifies the fencing token protocol: token issuance, inclusion in FIX sends, detection of stale token on the old primary, and the stop-sending action.

---

## Well-Specified Areas

**BookChanged trigger conditions:** Feature 006 design enumerates every matching engine action that produces a `BookChanged` event with explicit coverage of new resting orders, partial fills, full fills, cancels, cancel/replace, stop order triggers, SMP `CANCEL_RESTING` and `CANCEL_BOTH`, IOC residual cancels, FOK fills, and market orders. The distinction that `SMP CANCEL_AGGRESSIVE` does not produce a `BookChanged` (because no resting order is removed) is explicitly documented.

**Buffer pool protocol:** The two-queue (pool queue + bookChanged queue) per-instrument protocol is fully specified with startup initialization, publish path (matching thread), and consume path (market-data thread). Pool exhaustion handling (non-blocking drop, counter increment, rate-limited warning, DepthCache-not-updated) is unambiguous. Buffer size formulas for both ORDER_COUNT enabled and disabled cases are documented and consistent between api-contracts.md and design.md.

**Serialize-once encoding with per-session framing:** The boundary between the shared encode buffer (body) and per-session framing (header/trailer computed at write time by I/O threads) is cleanly specified. The volatile-write/volatile-read happens-before chain used to coordinate the market-data thread with I/O threads is explicitly documented, including the correctness risk of a non-volatile signal.

**Subscriber coalescing:** The copy-into-slot mechanism is fully specified. The design correctly distinguishes coalescing at the I/O thread (subscriber-to-network) boundary from the matching-to-marketdata boundary (which preserves FIFO order for future incremental feed). AC-MD-10 and AC-MD-13 are consistent with this: AC-MD-10 verifies no coalescing at the pool boundary; AC-MD-13 verifies coalescing at the I/O thread level.

**Subscription lifecycle:** Subscribe, unsubscribe, disconnect, and reconnect paths are all specified. Idempotency of repeated subscriptions is noted in the API contracts (MarketDataSubscription section). Subscribe to HALTED/SUSPENDED instruments (accept, serve frozen DepthCache) is documented in D-04, AC-MD-52, and AC-MD-53.

**Configurable field groups and composed writer chain:** All five field groups (DEPTH, ORDER_COUNT, LAST_TRADE, TRADING_STATUS, SESSION_STATS) are documented with their FIX tags, event sources, DepthCache fields, and BookChanged impact. The startup assembly of the writer chain and the event source routing (CLOB fill SPSC queue, RFQ fill SPSC queue, phase-change queue) are fully specified. The rule that no queue is created for a disabled group (AC-MD-29) closes the allocation-free constraint for the optional paths.

**Time-series sink architecture:** The SPSC queue, BatchingTimeSeriesSink wrapper, three sink implementations, Spring Boot auto-configuration pattern, and testing strategy are all well-specified. Retention policy, overflow behaviour (drop-on-full with counter), and zero-overhead when disabled are documented.

**Market Data HA (Feature 013):** All 17 acceptance criteria (AC-MDA-01..AC-MDA-17) are present and cover: Topology B Chronicle Queue, Topology C Aeron multicast, standby DepthCache maintenance, lease acquisition, FIX acceptor lifecycle, SubscriptionRegistry organic rebuild, lag monitoring, planned handoff sequence, unplanned failover sequence, and monotonic stream position advancement. The edge cases section covers the newly-deployed standby with empty DepthCache, segment deletion, subscriber reconnect before acceptor opens, and partial snapshot delivery on crash.

**I/O thread crash handling (D-21):** Fully specified — FIX Logout to affected subscribers, FATAL log, counter increment, remaining threads continue, no redistribution of crashed thread's subscribers, health check alert.

**FIX wire format consistency:** `MarketDataSnapshotFullRefresh` (35=W), `MarketDataRequestReject` (35=Y), and `MarketDataRequest` (35=V) field tables in api-contracts.md are consistent with Feature 006 design's snapshot publishing section. The MDEntryType=B TradeVolume non-standard extension is flagged with a disclosure note.

---

## Gaps Found

### Gap 1: BookChanged event carries no sequence number

**Rule:** Missing (no rule covers subscriber-side gap detection)
**Scenario:** Pool exhaustion silently drops BookChanged events; DepthCache is not updated for dropped events (D-04 caveat). A subscriber receiving snapshots has no way to distinguish "no book changes occurred" from "events were dropped". After an exhaustion window ends, the subscriber receives a snapshot that may skip several book states.
**Impact:** Subscribers cannot implement gap detection or raise an alert on missed updates. Any monitoring tool consuming market data and checking for continuity must rely on an operator-level counter (`market.data.book_changed.dropped`) rather than a per-subscriber signal.
**Recommended fix:** Add a per-instrument monotonic `bookChangedSeqNo` to the BookChanged event (incremented after every successful pool-claim). Pass it through the DepthCache and encode it as FIX tag 83 (`RptSeq`) in `MarketDataSnapshotFullRefresh`. Subscribers can detect non-consecutive RptSeq values and raise a gap alert or trigger a re-subscribe.

### Gap 2: No sequence number in BookChanged event payload definition

**Rule:** api-contracts.md §BookChanged Event
**Scenario:** The BookChanged binary format (api-contracts.md) does not include any sequence number field. Domain-model.md's BookChanged description also omits it. The MatchingEvent SBE format includes `eventSeqNo` for session-layer gap detection after matching failover (P-17), but no equivalent exists in BookChanged for market-data subscriber gap detection.
**Impact:** The sequence number gap is both a wire-format gap and a subscriber-contract gap. Implementing gap detection later would require a breaking change to the BookChanged buffer format.
**Recommended fix:** Reserve 8 bytes in the current BookChanged buffer (adding padding is already used for alignment) to accommodate a future `bookChangedSeqNo` field, even if the value is initially always zero. This avoids a breaking buffer format change later.

### Gap 3: No heartbeat for idle instruments

**Rule:** Design explicitly states no heartbeat messages are emitted for idle instruments.
**Scenario:** A subscriber subscribed to an instrument with no book activity receives no FIX messages on the market data port beyond the initial snapshot. The FIX session heartbeat (tag 108) keeps the FIX session alive, but subscribers have no way to distinguish a truly idle book from a market data publishing failure (e.g., the SnapshotPublisher stopped processing BookChanged events, or the I/O thread for this subscriber stalled).
**Impact:** A subscriber monitoring "time since last snapshot" will generate spurious alerts on actively traded instruments with no book changes, or may fail to detect a genuine publishing failure on normally active instruments. This is a monitoring/operational gap, not a data correctness issue.
**Recommended fix:** Document the no-heartbeat behaviour explicitly in the subscriber integration guide and recommend that subscribers use FIX session heartbeats (not snapshot cadence) as the liveness signal. Optionally, add a configurable `market.market-data.heartbeat-interval-ms` rule that, when set, emits a `MarketDataSnapshotFullRefresh` with the current DepthCache state even with no book change, allowing subscribers to verify publishing health.

### Gap 4: Relay subscriber assignment and load balancing not fully specified

**Rule:** D-09 (relay tree), AC-MD-20
**Scenario:** The design mentions two subscriber assignment strategies (round-robin by default, config-based), but it does not specify: how a subscriber is directed to a specific relay (DNS? load balancer? static config?), what happens when a relay is at capacity before another, or what the "config-based" mapping format looks like.
**Impact:** An operator deploying a relay tree has insufficient specification to configure subscriber-to-relay routing. The relay failure case (AC-MD-20) says "subscribers disconnect and reconnect to another relay" but does not specify the mechanism for discovering the alternative relay.
**Recommended fix:** Add a configuration section to the relay design specifying the routing mechanism (e.g., DNS round-robin, a relay discovery endpoint, or explicit per-subscriber config) and the relay capacity limit configuration key.

### Gap 5: Maximum relay depth undocumented

**Rule:** Checklist item (relay tree, maximum relay depth)
**Scenario:** The relay tree design does not document whether relays can chain to other relays (depth > 1) or whether the tree is constrained to exactly two levels (primary → relay → subscribers). If multi-hop relay is intended, additional latency, coalescing, and failure-mode specifications are needed for intermediate relay nodes.
**Impact:** Ambiguity about the intended topology limits implementors from correctly rejecting or supporting multi-hop configurations.
**Recommended fix:** Add a statement to D-09 or the design that explicitly limits relay depth to one hop (primary → relay → subscribers) or specifies the requirements for multi-hop relays.

### Gap 6: TRADING_STATUS omission and instrument state transitions

**Rule:** D-12a, Rule D-04 edge case
**Scenario:** When `TRADING_STATUS` is not in the configured field groups, phase-change events do not trigger snapshot re-encode (AC-MD-29). Subscribers receive no notification of instrument halts, suspensions, or phase transitions via the market data feed. D-12a documents a startup WARN for this configuration. However, there is no documented system-level status message (e.g., a `SecurityStatus` FIX message or a special `MarketDataSnapshotFullRefresh` entry) that would notify subscribers of a market-wide halt.
**Impact:** Subscribers on a depth-only feed cannot distinguish "market is open but no activity" from "market is halted" without separately monitoring the order-entry session or operator channels. While D-12a states this is an accepted operator choice, the checklist item about market-wide halts is not addressed anywhere in the design.
**Recommended fix:** Add an explicit statement to the edge cases section specifying whether a market-wide halt produces any market-data message at all when `TRADING_STATUS` is absent, and whether operators with this configuration are expected to use an out-of-band channel for halt notification.

---

## Cross-Feature Inconsistencies

### Inconsistency 1: BookChanged trigger table vs. CancelAll coalescing

**Documents:** Feature 006 design.md (BookChanged Trigger Conditions table, row: "CancelAll command: Yes (per cancel event)") vs. Feature 006 design.md (Derivation Notes: "CancelAll coalesces — individual cancels suppress BookChanged; a single BookChanged is emitted per instrument after all cancels complete") vs. architecture.md §3.5.
**Conflict:** The trigger conditions table says "each cancelled order triggers its own BookChanged". The derivation notes and the architecture document both say individual cancels are suppressed and a single BookChanged is emitted per instrument after all cancels. These are directly contradictory behaviours.
**Impact:** Implementors following the trigger table would produce N BookChanged events per CancelAll (one per resting order), whereas the derivation notes specify exactly 1 per instrument. Both the buffer pool (N pool claims vs. 1) and subscriber coalescing behaviour would differ.
**Recommended fix:** Remove the CancelAll row from the trigger conditions table and add a clear note: "CancelAll is handled differently — see Derivation Notes and Feature 008 design for the coalescing behaviour."

### Inconsistency 2: D-07 (least-loaded assignment) vs. design text (round-robin)

Already covered in Condition 3 above.

### Inconsistency 3: BookChanged payload in api-contracts.md omits sequence number; MatchingEvent in api-contracts.md includes eventSeqNo

**Documents:** api-contracts.md §BookChanged Event vs. api-contracts.md §MatchingEvent
**Conflict:** MatchingEvent includes `eventSeqNo` (8 bytes, described as a Chronicle Queue index used by the session layer for gap detection after failover). BookChanged has no equivalent field. The two event types serve different consumers (session layer vs. market data layer) and different gap-detection use cases, but the asymmetry is unexplained and will be confusing to implementors.
**Impact:** Implementors may assume by analogy that BookChanged also needs a sequence number and add one ad-hoc, leading to an undocumented wire-format extension.
**Recommended fix:** Add a note to the BookChanged event section in api-contracts.md explicitly stating that BookChanged does not carry a sequence number in v1, and cross-reference Condition 1 above as a known gap.

### Inconsistency 4: Component overview buffer size formula differs from api-contracts.md

**Documents:** components/market-data/overview.md §5 (Key Invariants) vs. api-contracts.md §BookChanged Event
**Conflict:** The component overview states buffer sizes as:
- DEPTH variant: `(2 × depth_levels × 32 bytes) + header`
- ORDER_COUNT variant: `(max_orders_per_level × 16 bytes × 2 sides) + header`

The api-contracts.md states:
- ORDER_COUNT disabled: `8 + depth × 32` bytes
- ORDER_COUNT enabled: `8 + depth × 40` bytes

The component overview's ORDER_COUNT formula (`max_orders_per_level × 16 bytes × 2 sides`) is incorrect — it uses a `max_orders_per_level` variable that does not exist in the system (the ORDER_COUNT field is simply an integer count per level, not per-order storage). The correct size for ORDER_COUNT enabled is `depth × 40` bytes as in api-contracts.md.
**Impact:** An implementor reading only the component overview would compute the wrong buffer size for the ORDER_COUNT case.
**Recommended fix:** Correct the component overview buffer size formula to match api-contracts.md: `8 + depth × 40` bytes for ORDER_COUNT enabled.

---

## Configuration Gaps

The following market-data-related configuration keys are absent or underspecified:

| Gap | Detail |
|-----|--------|
| FIX session heartbeat interval for market data port | D-04 and design.md both state that subscribers rely on FIX session heartbeats for liveness, but no configuration key for the market data FIX session's `HeartBtInt` is listed. Feature 005 presumably covers FIX session config, but no cross-reference is provided. |
| Maximum relay subscriber capacity per relay process | The relay design does not specify a configuration key for the maximum number of subscribers a single relay process will accept before refusing new connections. |
| Relay multi-hop depth limit | No configuration key to limit or control relay tree depth; no documentation of whether multi-hop is supported or forbidden. |
| DepthCache maximum instrument count | No configuration key specifying the maximum number of instruments the DepthCache can hold. In practice this equals the number of configured instruments, but the capacity of the `LongHashMap<DepthCache>` and its initial allocation are not documented. |
| Market-wide halt notification mechanism | No configuration key or rule specifying whether a system-level instrument status message is published when all instruments are halted simultaneously. |
| BookChanged sequence number starting value | If a sequence number is added per Condition 1, its initial value (1 vs. 0) and rollover behaviour should be documented. |
