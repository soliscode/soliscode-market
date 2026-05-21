# Design Review: Market Data Pipeline — 2026-03-17

> Reviewer: agents/system-review/market-data-validator.md

## Review Status: APPROVED WITH CONDITIONS

---

## Conditions

1. **Incremental refresh references in Feature 013 design**: The Feature 013 HA design document (`design.md`) includes `MarketDataIncrementalRefresh (35=X)` updates in both the planned handoff and unplanned failover sequence diagrams as a post-reconnect flow step. The incremental market data feed is listed as in-scope in the constitution and requirements but is explicitly out of scope of Feature 006's design. No rule in Feature 006 or Feature 013 requirements covers `35=X` message construction, sequencing, or gap recovery. These diagram references imply a capability that has no backing specification. Either remove the `35=X` references from the Feature 013 diagrams and restrict the post-reconnect flow to the specified `35=W` snapshot-only behaviour, or open a separate feature to specify the incremental feed before those references can stand.

2. **`DepthCache` staleness on pool exhaustion at re-subscribe time**: The design correctly states that on pool exhaustion the `DepthCache` is not updated (level 1 backpressure). However, the consequence for a subscriber who disconnects and re-subscribes during an exhaustion window is described only in the design document, not captured in any rule or acceptance criterion. This is a correctness-visible condition: the subscriber receives a snapshot that does not reflect the current book state with no indication that it may be stale. Rule D-04 says the current `DepthCache` snapshot is sent immediately on subscribe, but makes no qualification for the exhaustion case. This should either be a documented acceptance caveat in the requirements under D-04/AC-MD-01, or a new rule should explicitly state that `DepthCache` reflects the last successfully delivered `BookChanged` event, not necessarily the current book state.

3. **`TRADING_STATUS` absent: subscribers receive no halt notification via market data**: The Edge Cases section of Feature 006 correctly documents that with `TRADING_STATUS` not in configured field groups, phase-change events produce no market data notification. This is architecturally sound (AC-MD-29) but the consequence — that operator configuration choices can silently suppress HALTED instrument notifications to all market data subscribers — is not surfaced as a configuration warning or deployment guidance rule. Given that a HALTED instrument with incorrect field group configuration can mislead all subscribers into believing the market is still active (they continue receiving depth-of-book snapshots with no halt flag), this should be elevated to an explicit operator guidance rule or at minimum a configuration warning.

---

## Blocking Issues

None.

---

## Well-Specified Areas

**BookChanged Event Triggers (D-01 / Feature 001 / Feature 006 design)**
Every matching action that changes the order book is comprehensively enumerated in the design document's trigger table. This covers: new resting limit orders, cancel of resting order, partial or full fills, cancel/replace, stop trigger re-entry, CancelAll (with correct coalescing per Feature 008), fully matched market orders, IOC (with nuanced residual cancel case), FOK (no `BookChanged` when no fill), SMP `CANCEL_RESTING` and `CANCEL_BOTH` (book changes), and SMP `CANCEL_AGGRESSIVE` (no book change). The IOC case is particularly precise: each fill triggers `BookChanged`; residual cancel triggers a further `BookChanged`; complete fill with no residual produces no cancel event and no additional emission. The FOK case is correctly specified: only fill events trigger; no-fill means no resting order placed, book unchanged, no `BookChanged`.

**DepthCache Ownership and Thread Safety**
The design is explicit: `DepthCache` is accessed exclusively by the single market-data consumer thread. Non-depth fields (`lastPx`, `lastQty`, `tradingStatus`, session stats) are updated from their respective event sources on the same market-data thread. No locking is needed, no allocation is triggered on update (arrays pre-sized to `depth` at startup, overwritten in-place). The invariant that `DepthCache` is owned by the market-data thread is enforced by design — the matching thread writes only into pre-allocated `DirectBuffer` objects and never accesses `DepthCache` directly.

**Serialize-Once Encoding and Buffer Lifecycle**
The design correctly establishes that the encode buffer is owned exclusively by the market-data thread and reused immediately after dispatch. Per-subscriber coalescing uses a copy-into-slot model, not reference counting, which eliminates shared buffer lifetime risk entirely. The design explicitly states the encode buffer "can be reused immediately after dispatch." The I/O thread's pending slot is written by the market-data thread only when the I/O thread is not reading, coordinated by the `volatile` signal. The happens-before chain is explicitly documented and correct per the Java Memory Model.

**Buffer Pool Protocol**
The ownership flow is complete and correct: pool queue pre-filled at startup, matching thread claims with non-blocking `poll()`, exhaustion produces a drop and counter increment with no exception thrown, `DepthCache` not updated for dropped events, buffer returned to pool after market-data thread reads. The two-direction SPSC queues (one for `BookChanged`, one for pool recycle) are correctly identified as SPSC because there is exactly one matching thread and one market-data consumer per instrument. Pool size minimum of 2 is documented. AC-MD-05 correctly specifies that on exhaustion the next successful event delivers normally.

**I/O Thread Pool Fan-Out and Subscriber Partitioning**
The architecture is clearly specified. Subscribers are assigned round-robin; assignment is stable for the subscription lifetime; each I/O thread owns a disjoint partition with no inter-thread contention. The signal protocol (volatile write by market-data thread, volatile read by I/O thread) is correctly specified with the explicit Java Memory Model justification. Write order within each partition rotates per cycle to prevent systematic latency bias (AC-MD-16). The `isHeld()` check before dispatch in Topology B/C standby role is documented and has a corresponding AC (AC-MD-09).

**Coalescing — Subscriber-Level Only**
The design correctly places coalescing exclusively at the I/O thread level, not at the matching-to-marketdata boundary. This is architecturally important: the pool-based FIFO queue preserves all events for future incremental feed compatibility. Coalescing at the subscriber-network boundary is correct because `35=W` is always a full refresh — no state is lost when an intermediate snapshot is skipped. Trade events and depth events share the same full-snapshot model; there is no separate trade event stream that could be coalesced away. The `market.data.subscriber.coalesced` counter provides an operational signal.

**Subscription Lifecycle**
Subscribe path: symbol resolution, `MarketDataRequestReject (Y)` for unknown symbols, immediate `DepthCache`-based snapshot on first subscription, round-robin I/O thread assignment. Unsubscribe path: `MDReqID`-keyed removal from `SubscriptionRegistry`. Disconnect path: all entries removed on `onLogout()`, requiring client re-subscribe on reconnect. HALTED instrument subscriptions: accepted, frozen `DepthCache` snapshot delivered immediately (AC-MD-52), `TRADING_STATUS` reflects halted state when field group enabled (AC-MD-53). `DepthCache` entry never cleared on halt — this is correct. Subscription count limits (D-20, AC-MD-50, AC-MD-51) are optional and well-specified.

**Market Data Message Format**
`35=W` (`MarketDataSnapshotFullRefresh`) is used for all publications. The format table (symbol, `NoMDEntries`, `MDEntryType`, `MDEntryPx`, `MDEntrySize`) matches the FIX 4.4 standard. Per-session framing fields (`BeginString`, `BodyLength`, `MsgSeqNum`, `SenderCompID`, `TargetCompID`, `SendingTime`, `CheckSum`) are applied at write time by the I/O thread, not encoded in the shared body. `MsgSeqNum` is per-session, which is correct. The `MDReqID` (tag 262) echo in `MarketDataSnapshotFullRefresh` is noted in the API contracts. Heartbeat for idle instruments is correctly specified as absent — subscribers rely on the FIX session heartbeat.

**Relay Tree Architecture**
The relay topology is well-specified. Relays are stateless: they receive pre-encoded snapshot bodies, add FIX framing, and write to subscriber sockets. They do not maintain a `DepthCache` or decode `BookChanged` events (AC-MD-18). The internal channel protocol with four message types (`SNAPSHOT 0x01`, `DUMP_BEGIN 0x02`, `DUMP_ENTRY 0x03`, `DUMP_END 0x04`) is fully specified (AC-MD-49). The startup sequence (wait for `DUMP_END` before serving subscribers, queuing early requests, AC-MD-19) handles the cold-start case. Relay field groups must match the primary — this constraint is documented. Relay failure handling (subscriber disconnect and reconnect to another relay) is specified (AC-MD-20). Relay topology applies only in Topology B/C (AC-MD-21).

**Time-Series Sink**
The architecture is complete and correct: off the critical path via SPSC queue; drop-on-full with counter; zero overhead when disabled; three implementations (QuestDB, TimescaleDB, InfluxDB) with auto-configuration; batching wrapper. D-15 through D-19 are fully covered. Retention policy is documented per implementation. `sink.enabled=false` creates no queue or thread (AC-MD-41).

**Market Data HA (MDA-01 through MDA-16)**
All 17 rules (including AC-MDA-17) are substantiated by the Feature 013 design. The standby tails the `BookChanged` stream continuously, maintains a current `DepthCache`, suppresses publishing until lease acquisition, and serves accurate snapshots immediately on promotion. etcd lease-based HA with TTL and heartbeat is fully specified. Standby lag monitoring and the planned handoff lag check are both specified. The `SubscriptionRegistry` is not replicated; rebuilt organically. Fencing token prevents dual-primary snapshot publication. All edge cases including network partition and `DepthCache` empty at startup are covered. `BookChangedLogTransport` tailer error results in process exit to maintain `DepthCache` integrity.

**Empty Book and One-Sided Book**
An empty book results in `NoMDEntries=0` in the snapshot — the Feature 013 edge case table explicitly documents this ("MarketDataSnapshotFullRefresh with NoMDEntries=0 is served; client handles empty book per FIX 4.4 specification"). One-sided books are handled by the bid/ask level count fields in the `BookChanged` format: `bidCount = 0` causes bid levels to be omitted from `NoMDEntries` (documented in the design's snapshot construction section and the BookChanged event format in api-contracts.md). This is correctly propagated through the `DepthCache` and the `SnapshotEncoder`.

**Configuration Completeness**
All significant parameters are listed with types, defaults, and descriptions: `market.market-data.depth`, `pool-size`, `queue-capacity`, `io-threads`, `fields`, `relay.*`, `sink.*`, `max-subscriptions-per-session`, `max-symbols-per-request`, and all HA parameters (`lease.*`, `ha.*`). Defaults are reasonable.

---

## Gaps Found

**Gap 1 — D-02 / D-06: Serialization failure handling not specified**
Rule D-06 specifies serialize-once encoding. Neither D-06, the design's Error Handling table, nor any acceptance criterion specifies behaviour when the `SnapshotEncoder.encode()` call fails (e.g. encode buffer overflow if depth levels somehow exceed the pre-allocated buffer size, or an encoding exception from price formatting). The design states the buffer is "pre-allocated and sized at startup" but does not specify what happens if an encoder error occurs at runtime. A gap exists between the startup sizing guarantee and the runtime error path. There is no AC covering encode failure. Impact: low (pre-allocation makes failure unlikely), but the error path should be documented.

**Gap 2 — D-07 / D-08: I/O thread crash handling not specified**
Rule D-07 specifies the I/O thread pool. The design documents subscriber-level coalescing and slow consumer handling but does not specify behaviour when an I/O thread itself crashes (uncaught exception in the write loop). There is no AC or rule covering I/O thread restart, subscriber notification on crash, or recovery of the thread's pending slot state. With a crashed I/O thread, all subscribers in that thread's partition silently stop receiving snapshots with no FIX session disconnection. This is a gap in the I/O thread lifecycle specification.

**Gap 3 — AC-MD-13 / D-08: Coalescing counter semantics are ambiguous**
AC-MD-13 specifies that when a socket write returns `EAGAIN` "a subsequent snapshot for the same instrument overwrites the slot and increments `market.data.subscriber.coalesced`". The design document's Subscriber-Level Coalescing section states the counter is incremented when "a slot already contains an unwritten previous snapshot" and is overwritten. These descriptions are equivalent, but AC-MD-13 also says "subsequent snapshot overwrites the slot" — it is not clear whether the counter is incremented once per overwrite event or once per EAGAIN. The design implies per-overwrite. This ambiguity is minor but relevant to monitoring interpretation.

**Gap 4 — D-12: `SESSION_STATS` MDEntryType=B (TradeVolume) FIX conformance**
The design specifies `MDEntryType=B` for TradeVolume (total session volume). In FIX 4.4, the `NoMDEntries` `MDEntryType` enumeration does not include the value `B` as a volume entry — the value `B` is defined in FIX 5.0 as `TradingSessionVWAP` and is not in the FIX 4.4 standard. Total session traded volume in FIX 4.4 market data is conventionally carried via `MDEntryType=B` in some exchange implementations but this is a non-standard extension. The design does not document this as a FIX 4.4 extension, a deviation, or a client certification note. This creates a potential interoperability gap with strict FIX 4.4 clients. (Compare: the OrdStatus=5 deviation is explicitly documented in api-contracts.md with a "must be disclosed during FIX client certification" note.)

**Gap 5 — Rule D-13 / AC-MD-27 / AC-MD-28: Initial trigger for `LAST_TRADE` and `TRADING_STATUS` re-encode when no prior `BookChanged`**
AC-MD-27 states "a fill with no book change still triggers a snapshot re-encode and dispatch." AC-MD-28 states "a phase transition with no book change still triggers a snapshot re-encode and dispatch." However, neither rule nor AC specifies behaviour for the very first subscription when no `BookChanged` has ever been received for that instrument but a fill or phase change has. The `DepthCache` entry for that instrument exists (zero bid/ask levels) and has `lastPx`, `tradingStatus` etc. populated. The subscribe-time snapshot path (step 5 in the Subscribe section) reads directly from `DepthCache` and does not re-encode — it sends whatever is currently in `DepthCache`. This is correct, but the first-subscription snapshot containing non-depth fields (LAST_TRADE, TRADING_STATUS) with no prior BookChanged has no explicit AC. This is an edge case that could affect the first subscriber to an instrument that has traded but never had a resting order.

**Gap 6 — `CancelAll` coalescing: specification reference exists but detail is in Feature 008**
The Feature 006 requirements and design reference CancelAll coalescing to Feature 008. AC-MD-10 covers the non-coalescing case. However, no acceptance criterion in Feature 006 directly tests the CancelAll coalescing case (multiple cancels for the same instrument produce a single `BookChanged`). The specification is correct but the test coverage obligation is delegated implicitly.

---

## Cross-Feature Inconsistencies

**Inconsistency 1 — Feature 013 design introduces `35=X` not covered by Feature 006 or any specified feature**
Feature 013 design (`design.md`) includes `MarketDataIncrementalRefresh (35=X)` as the post-reconnect update stream in both the planned handoff and unplanned failover sequence diagrams. Feature 006 specifies only `35=W` (`MarketDataSnapshotFullRefresh`). The constitution includes the incremental feed as in-scope but explicitly states it is an in-scope item — not a capability described anywhere in the current design. Feature 006 design explicitly defers the incremental feed under "Future Incremental Feed Compatibility." The sequence diagrams in Feature 013 are therefore inconsistent with the current specification state. Subscribers following the Feature 013 flow diagrams would expect `35=X` updates they will not receive.

**Inconsistency 2 — `BookChanged` buffer size formula inconsistency between api-contracts.md and component overview**
`api-contracts.md` gives the buffer size formula as `8 + depth × 32` bytes (ORDER_COUNT disabled) and `8 + depth × 40` bytes (ORDER_COUNT enabled). The component overview (`components/market-data/overview.md`) gives the formula as `8 + depth * 32` but does not mention the ORDER_COUNT variant. This is a minor documentation inconsistency — the api-contracts.md is the authoritative source and is internally consistent, but the overview does not reflect the ORDER_COUNT variant.

**Inconsistency 3 — Feature 013 design references `SequencerLogTransport` for `BookChanged` delivery; Feature 006 design uses a different transport path name**
Feature 013 design refers to `BookChangedLogTransport` as the tailer for the `BookChanged` event stream in Topology B. The component overview also uses `BookChangedLogTransport`. Architecture §3.6 uses a generic `SpscArrayQueue` for the in-process path. Feature 013 does not distinguish the `BookChangedLogTransport` (Topology B Chronicle Queue) from the in-memory queue (Topology A). This is a naming consistency issue that does not affect correctness but should be aligned.

**Inconsistency 4 — Relay subscriber assignment strategy described as "fewest current subscribers" but named "round-robin"**
The Feature 006 design's relay section states the round-robin (default) strategy assigns "each new subscriber connection to the relay with the fewest current subscribers." The section header calls this "Round-robin (default)." Least-loaded assignment is not round-robin — it is a distinct algorithm. This is a naming inconsistency that will create confusion in implementation. Rule D-09 and AC-MD-17 do not specify the assignment strategy precisely, so this does not affect compliance but should be corrected.

---

## Configuration Gaps

**Configuration Gap 1 — No configurable per-subscriber pending slot count limit**
The coalescing design allocates `pendingSnapshot[subscriberIndex][instrumentId]` slots for every (subscriber, instrument) combination. With 50 subscribers, 100 instruments, and all subscribed to all instruments, the maximum state is documented as ~3 MB. However, there is no configurable cap on the number of concurrent instrument subscriptions per I/O thread slot array, and the memory calculation is not tied to any configuration parameter. For large deployments (high subscriber count × high instrument count × large depth), this could be a significant memory concern. A configuration note or limit on `(max-subscriptions-per-session × instruments × depth × 640 bytes)` is absent.

**Configuration Gap 2 — No configurable Aeron stream URI or buffer size for Topology C `BookChanged` delivery**
Feature 013 design references Aeron multicast for Topology C `BookChanged` delivery. The Feature 006 and Feature 013 configuration tables do not include any `market.market-data.aeron.*` parameters (stream URI, buffer size, publication channel, subscription channel). In contrast, Topology B is parameterized via `market.market-data.book-changed-log-dir` (referenced in Feature 013 design text). The Aeron configuration gap means Topology C `BookChanged` delivery cannot be configured without undocumented parameters.

**Configuration Gap 3 — `market.market-data.relay.count` is documented as "monitoring; not enforced"**
This parameter exists in the configuration table but has no enforcement semantics. Its only purpose is monitoring, but there is no metric or alert that references it, and no AC tests relay count monitoring. Either this parameter should be removed, or the metric/alert that uses it should be specified.

**Configuration Gap 4 — No `market.market-data.book-changed-log-dir` in Feature 006 configuration table**
Feature 013 design references `market.market-data.book-changed-log-dir` as the Chronicle Queue log directory for Topology B. This parameter appears in the Feature 013 design text but is absent from both the Feature 006 configuration table and the Feature 013 configuration table. It is an undocumented required parameter for Topology B operation.
