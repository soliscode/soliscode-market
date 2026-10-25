# Agent: Market Data Validator

## Purpose

Review the market data pipeline design for correctness and completeness. Validate that every market data rule (D-01..D-19) is fully specified, that the serialize-once broadcast architecture preserves message integrity, that the I/O thread fan-out with coalescing delivers correct depth snapshots, and that the subscription lifecycle handles all edge cases. Verify consistency between the DepthCache, buffer pool, relay tree, and time-series sink. Flag gaps in HA failover behaviour for the market data adapter.

## Documents to Read (in order)

1. `docs/system-design/system/constitution.md` — scope, NFRs, anti-patterns
2. `docs/system-design/system/architecture.md` — topologies, threading model, data flows
3. `docs/system-design/system/domain-model.md` — message types, BookChanged event
4. `docs/system-design/system/api-contracts.md` — FIX market data messages, depth snapshot format
5. `docs/system-design/features/006-market-data/requirements.md` — D-01..D-19 rules and acceptance criteria
6. `docs/system-design/features/006-market-data/design.md` — buffer pool protocol, DepthCache, serialize-once encoding, I/O thread pool, relay tree, time-series sink
7. `docs/system-design/features/013-marketdata-ha/requirements.md` — MDA-01..MDA-16 HA rules
8. `docs/system-design/features/001-clob-matching-engine/requirements.md` — BookChanged event triggers
9. `docs/system-design/features/023-iceberg-orders/requirements.md` — iceberg display quantity rules and market data visibility constraints
10. `docs/system-design/components/market-data/overview.md` — market data component responsibilities

## Review Checklist

### 1. BookChanged Event Triggers

- [ ] Every matching engine action that modifies the order book produces a `BookChanged` event: new order resting, fill (partial or full), cancel, cancel/replace, expiry.
- [ ] Stop order activation that adds a resting order to the book triggers a `BookChanged` event.
- [ ] Self-match prevention (SMP) that cancels a resting order triggers a `BookChanged` event.
- [ ] Is the `BookChanged` event payload documented? Does it include: instrument ID, side affected, price levels changed, sequence number?
- [ ] Are `BookChanged` events produced for IOC/FOK orders that fully fill without resting? (They change the book temporarily — the fills remove resting orders.)

### 2. DepthCache

- [ ] The DepthCache maintains a current view of the order book's top N price levels per side.
- [ ] The DepthCache is updated by the matching thread (same thread that produces `BookChanged`) — no cross-thread access.
- [ ] Is the depth (N levels) configurable per instrument or global?
- [ ] How does the DepthCache handle a price level disappearing (all orders at that level filled or cancelled)? Does it shift levels up?
- [ ] Is the DepthCache allocation-free on update? (Critical for hot-path compliance.)
- [ ] Does the DepthCache track total quantity at each price level, number of orders, or both?

### 3. Serialize-Once Encoding

- [ ] The depth snapshot is serialized once into a shared buffer, then sent to all subscribers.
- [ ] The serialization format is documented (SBE, FIX, or custom binary).
- [ ] The shared buffer is from a pool — documented lifecycle (acquire, serialize, fan-out, release).
- [ ] Is the buffer reference-counted or otherwise protected against premature release (before all I/O threads have finished sending)?
- [ ] Is the serialized message immutable after creation? (No thread should modify it during fan-out.)
- [ ] What happens if serialization fails (buffer too small, encoding error)? Is the update dropped with a log entry, or does it block the matching thread?

### 4. Buffer Pool Protocol

- [ ] Buffer pool size is documented (number of pre-allocated buffers).
- [ ] Buffer allocation is allocation-free (pre-allocated, not `new byte[]` per message).
- [ ] What happens when the pool is exhausted? (Backpressure to matching thread? Drop the update? Block? Grow the pool?)
- [ ] Buffer size is sufficient for the maximum depth snapshot message.
- [ ] Is the buffer pool thread-safe? Which threads access it (matching thread to acquire, I/O threads to release)?
- [ ] Is there a documented maximum buffer hold time (to detect leaks)?

### 5. I/O Thread Pool Fan-Out

- [ ] The fan-out from the matching thread to I/O threads is documented (queue, ring buffer, or direct handoff).
- [ ] The I/O thread pool size is configurable.
- [ ] Each I/O thread handles a subset of subscribers — the partitioning strategy is documented (round-robin, hash-based, or subscriber-group).
- [ ] Is there backpressure from I/O threads to the matching thread? If an I/O thread is slow, does it affect the matching thread?
- [ ] What happens if an I/O thread crashes or hangs? Is there a watchdog or health check?

### 6. Coalescing

- [ ] If multiple `BookChanged` events occur for the same instrument before the previous depth snapshot is sent, the updates are coalesced into a single snapshot.
- [ ] Coalescing guarantees that subscribers always receive the latest state, not intermediate states.
- [ ] Is coalescing per-instrument or per-subscriber?
- [ ] Does coalescing happen at the matching thread level (DepthCache always has latest state) or at the I/O thread level (I/O thread skips stale queued messages)?
- [ ] Is there a documented maximum coalescing delay (time between book change and subscriber receipt)?
- [ ] Can coalescing cause a subscriber to miss a trade notification? (Coalescing depth is fine, but trade events should not be coalesced.)

### 7. Subscription Lifecycle

- [ ] Subscription request message format is documented (FIX `MarketDataRequest` 35=V or custom).
- [ ] Subscribe and unsubscribe operations are idempotent.
- [ ] On subscribe, the subscriber receives an initial snapshot of the current depth.
- [ ] On unsubscribe, the subscriber is removed from the fan-out list cleanly (no more messages after ack).
- [ ] Is there a maximum number of subscriptions per session?
- [ ] Is there a maximum number of instruments per subscription request?
- [ ] What happens if a subscriber subscribes to an instrument that does not exist? (Reject with reason code.)
- [ ] What happens if a subscriber subscribes to an instrument that is in HALTED or SUSPENDED state? (Accept but send current frozen depth? Or reject?)

### 8. Market Data Message Format

- [ ] The depth snapshot message includes: instrument ID, number of bid levels, number of ask levels, and for each level: price, quantity, number of orders.
- [ ] The message includes a sequence number for gap detection by subscribers.
- [ ] Is there a heartbeat message for idle instruments (no book changes)?
- [ ] Is there a `MarketDataRequestReject` (35=Y) for invalid subscription requests?
- [ ] Are trade events (last trade price, last trade quantity) included in the market data feed, or in a separate message?
- [ ] Is the message format consistent with the FIX 4.4 `MarketDataSnapshotFullRefresh` (35=W) or `MarketDataIncrementalRefresh` (35=X) specification?

### 9. Relay Tree

- [ ] The relay tree topology is documented (for multi-hop fan-out in large deployments).
- [ ] Each relay node receives the serialized buffer and forwards it without re-serialization.
- [ ] Is there a documented maximum relay depth (number of hops)?
- [ ] How does the relay tree handle a node failure? (Subscribers reconnect to another node? Automatic rerouting?)
- [ ] Is the relay tree relevant only for Topology C/D, or also for B?

### 10. Time-Series Sink

- [ ] The time-series sink receives all depth snapshots for historical storage.
- [ ] The sink is off the critical path (async, does not block I/O threads or matching thread).
- [ ] The sink's data format is documented (same as wire format, or a separate storage format).
- [ ] Is the sink's write latency bounded? What happens if the sink falls behind?
- [ ] Is the sink's retention period configurable?
- [ ] Is there a documented consistency guarantee between the time-series data and the matching engine's event log?

### 11. Market Data HA (MDA-01..MDA-16)

- [ ] MDA rules cover: primary/secondary MDA failover, subscriber reconnection, snapshot resync after failover.
- [ ] On MDA failover, do subscribers receive a full snapshot to re-sync, or do they rely on sequence numbers to detect gaps?
- [ ] Is there a documented maximum failover time for the market data adapter?
- [ ] During failover, are book updates queued or dropped? What is the subscriber's experience?
- [ ] Is the secondary MDA tailing the same event source as the primary (warm standby), or does it rebuild state on promotion?
- [ ] MDA-01..MDA-16 rule IDs are all present in the requirements and acceptance criteria.

### 12. Iceberg Order Market Data Visibility (Feature 023)

- [ ] The depth snapshot must expose only the **displayed** quantity of an iceberg order, never the hidden portion.
- [ ] Is the DepthCache updated with `DisplayQty` rather than total `OrderQty` when an iceberg order rests in the book?
- [ ] When an iceberg refills (displayed portion consumed, new displayed portion activated), the `BookChanged` event must reflect only the new displayed quantity at that price level. Verify that the DepthCache update on refill does not leak the hidden quantity.
- [ ] If multiple iceberg orders rest at the same price level, is the level's aggregate quantity the sum of their displayed quantities only?
- [ ] Does the `ORDER_COUNT` per-level counter include iceberg orders as one order (the whole iceberg) or as one entry (the current displayed slice)?

### 13. Edge Cases

- [ ] What happens when an instrument transitions from CONTINUOUS to HALTED? Does the MDA send a final snapshot? Does it send an instrument-status message?
- [ ] What happens when an instrument transitions from HALTED to CONTINUOUS? Does the MDA send a fresh snapshot to all subscribers?
- [ ] What happens during a market-wide halt (all instruments)? Is there a system-level status message?
- [ ] How does the MDA handle an empty order book (no bids, no asks)? Is a zero-level snapshot valid?
- [ ] How does the MDA handle an instrument with only one side (bids but no asks, or vice versa)?
- [ ] What is the behaviour during pre-open / auction phases? Are indicative prices published?

### 14. Configuration Completeness

Verify all market-data-related configuration keys are documented:

- [ ] Depth levels (N) per instrument or global
- [ ] I/O thread pool size
- [ ] Buffer pool size and buffer capacity
- [ ] Coalescing mode or maximum delay
- [ ] Heartbeat interval for idle instruments
- [ ] Maximum subscriptions per session
- [ ] Time-series sink enabled/disabled
- [ ] Time-series sink retention period
- [ ] Relay tree topology (if applicable)
- [ ] Market data port (FIX port B)

### 15. Cross-Feature Consistency

- [ ] D-01..D-19 rule IDs are all referenced in the requirements and acceptance criteria.
- [ ] The `BookChanged` event definition in Feature 006 is consistent with the matching engine's event definition in Feature 001.
- [ ] The market data FIX messages in Feature 006 are consistent with the API contracts document.
- [ ] Feature 013 (Market Data HA) and Feature 006 (Market Data) are consistent on the MDA's state model and failover behaviour.
- [ ] The architecture document's data flow diagrams include the market data pipeline.
- [ ] The threading model in the architecture document accounts for I/O thread pool threads.

## Output Format

### Status

Begin the report with a status line:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — Market data pipeline design is complete, consistent, and delivers correct depth snapshots to all subscribers. Ready for implementation.

**APPROVED WITH CONDITIONS** — Minor gaps with clear resolutions that do not threaten data correctness or subscriber experience. Proceed once each condition is addressed. Immediately follow the status line with:

```
## Conditions
1. [Rule ID or "missing", scenario, recommended fix]
```

**BLOCKED** — A subscriber can receive incorrect depth data, the serialize-once protocol has a race condition, coalescing can drop trade events, or a required market data rule is absent. Design must be updated before implementation. Immediately follow the status line with:

```
## Blocking Issues
1. [Rule ID or "missing", why blocking (data correctness scenario, race condition), recommended fix]
```

An issue is **blocking** if: a subscriber can observe an incorrect order book state; the serialize-once buffer can be modified during fan-out; coalescing logic can drop trade events (not just depth updates); a market state transition produces no notification to subscribers; or the MDA failover can cause permanent data loss for subscribers.

An issue is a **condition** if: a configuration default is undocumented but the mechanism is sound; an edge case (empty book, single-sided book) lacks explicit documentation; or a performance concern (fan-out latency) is unquantified.

### Detail Sections

After the status (and Conditions / Blocking Issues if present), include:

**Well-Specified Areas** — market data pipeline aspects that are complete, unambiguous, and consistent.

**Gaps Found** — for each gap:
- Rule ID (or "missing")
- The scenario not covered
- Data correctness or subscriber impact
- Recommended fix

**Cross-Feature Inconsistencies** — conflicts between Feature 006, Feature 013, the architecture document, or the API contracts.

**Configuration Gaps** — market-data-related configuration keys that are missing or underspecified.
