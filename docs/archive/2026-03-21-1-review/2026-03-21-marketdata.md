# Design Review: Market Data Pipeline — 2026-03-21

> Reviewer: agents/system-review/market-data-validator.md

---

## Review Status: APPROVED WITH CONDITIONS

---

## Conditions

1. **BookChanged payload is incomplete in the domain model** — The `BookChanged` entry in the domain-model Events table (domain-model.md §4) reads "Carries up to `depth` price levels per side" with no field-by-field breakdown. The full layout (sequence number, instrument identity, bid/ask counts, price and quantity arrays, optional order-count arrays) exists only in api-contracts.md. The domain model should include a `BookChanged` field table for completeness, or an explicit cross-reference directing readers to api-contracts.md. This is a documentation gap that could cause implementors to miss the `ORDER_COUNT` field-group extension when reading the domain model in isolation.

2. **MDA-17 numbering collision** — Feature 013 requirements.md uses `AC-MDA-17` twice: once in the acceptance criteria table (row "AC-MDA-17: Standby joining the BookChanged stream mid-stream...") and once in the Rule 4 body ("`SnapshotPublisher` checks `MarketDataLeaseHolder.isHeld()` before writing each `MarketDataSnapshotFullRefresh` ... (MDA-17)"). The `isHeld()` pre-publish fencing test is AC-MDA-18 in the table. The body text should reference MDA-18, not MDA-17. Correct the inline reference in Rule 4.

3. **DepthCache staleness caveat is buried in Rule D-04** — The consequence that a subscribing client during pool exhaustion receives a stale snapshot is described only in a caveat block inside Rule D-04 and confirmed in AC-MD-54. It is not called out in the error handling table in design.md. The design.md error handling table should note the DepthCache-not-updated consequence of pool exhaustion.

4. **Relay depth-one limit is in design.md but absent from requirements.md** — Design.md documents the "maximum relay depth = one hop" rule and startup validation. Requirements.md Rule D-09 does not state this constraint. Add a sub-rule or Rule D-09a.

5. **No explicit rule for FOK zero-fill BookChanged suppression** — The requirements rules do not address the case where a FOK order is cancelled entirely without resting (no fill possible). Add a note to Rule D-02 or Rule D-08 clarifying that FOK/IOC orders that cancel entirely without resting produce no `BookChanged`.

---

## Well-Specified Areas

**BookChanged Event Triggers:** The design.md trigger table covers all eight required cases including SMP modes, stop triggers, IOC/FOK cases, and CancelAll coalescing. Every book-modifying operation is addressed with correct trigger/suppress decisions.

**BookChanged Payload and Sequence Number:** Full binary layout in api-contracts.md with field sizes, ORDER_COUNT extension, alignment padding, both size formulas, sequence number semantics (per-instrument monotonic from 1, FIX tag 83, rollover from Long.MAX_VALUE to 1, resets on restart), and gap-detection guidance.

**DepthCache:** Single-threaded ownership by the market-data consumer thread is confirmed. Depth is server-wide (not per-instrument). Empty price level handling is implicit and correct (matching layer removes empty levels; bid/ask counts reflect available levels). Arrays are pre-sized and overwritten in-place — allocation-free on update. Both quantity and order count (ORDER_COUNT group) are tracked.

**Serialize-Once Encoding:** Shared body contains all FIX body fields; per-session framing applied by each I/O thread at write time. The encode buffer is owned exclusively by the market-data thread and reusable immediately after dispatch due to the copy-into-slot model.

**Buffer Pool Protocol:** Pool size configurable with minimum of 2. Buffers pre-allocated at startup — allocation-free. Non-blocking exhaustion policy documented. Buffer size formulas documented for both field group configurations. SPSC thread safety guaranteed by queue model.

**I/O Thread Pool Fan-Out:** Pool size configurable. Least-loaded subscriber partitioning with stable assignment. Java Memory Model volatile write/read signal for slot visibility documented. I/O thread crash handling (Rule D-21, AC-MD-57) specified with FATAL log, FIX Logout, counter increment.

**Coalescing:** Documented at the I/O thread level only (not at matching-to-marketdata boundary). Per-subscriber pending slot model. Latest-state guarantee with full-refresh messages. `market.data.subscriber.coalesced` counter provided. Trade notifications are embedded in the full-refresh so no trade notification is silently dropped by coalescing.

**Subscription Lifecycle:** All flows (subscribe, updates, unsubscribe, disconnect) documented. Idempotent subscribe/unsubscribe confirmed. Immediate snapshot on subscribe from DepthCache. Optional limits on subscriptions per session and symbols per request. Non-existent symbol and HALTED/SUSPENDED instrument handling specified.

**Market Data Message Format:** All required fields documented including RptSeq (tag 83), NoMDEntries (268), MDEntryType, MDEntryPx, MDEntrySize. MarketDataRequestReject (35=Y) documented. MDEntryType=B deviation disclosed. Heartbeat behavior for idle instruments documented.

**Relay Tree:** One-hop depth limit, relay startup sequence, pre-ready queue, local DepthCache copy maintenance, SNAPSHOT/DUMP_BEGIN/DUMP_ENTRY/DUMP_END internal channel protocol, subscriber assignment strategies all documented. Relay-to-primary static routing configuration documented.

**Time-Series Sink:** Off-path architecture confirmed. MarketDataPoint fields documented. Drop-on-full SPSC policy documented. Three sink implementations, batching wrapper, Spring Boot auto-configuration approach all well-specified.

**Market Data HA (Feature 013):** All MDA-01 through MDA-16 rules covered. Warm standby continuously tails BookChanged stream and maintains current DepthCache. On failover subscribers receive accurate snapshot immediately. SubscriptionRegistry rebuilt organically. Pre-publish isHeld() fencing with residual GC-pause risk documented. Standby lag metric and alertable threshold configurable.

**Edge Cases:** HALTED/SUSPENDED subscription, empty book, single-sided book, and pre-open/auction phase all covered.

**Rule ID Coverage:** All D-01 through D-19 rules present. Non-contiguous numbering (D-12a, D-20, D-21 out of sequence) is a cosmetic issue.

---

## Gaps Found

**G-01 — Serialization failure path not documented.** The design.md error handling table does not specify what happens if `SnapshotEncoder.encode()` throws (e.g., buffer overflow from a misconfigured buffer size). An explicit entry is needed: "encode failure — log FATAL, suppress dispatch for this instrument, increment error counter."

**G-02 — Maximum buffer hold time not formally specified.** No formal upper bound exists on how long a buffer may be held by the market-data consumer thread under GC pause. Requirements should include operational guidance: pool-size should be sized to accommodate the expected maximum GC pause duration at the target event rate.

**G-03 — Relay configuration keys absent from requirements.md configuration table.** The keys `market.market-data.relay.upstream-host`, `market.market-data.relay.upstream-port`, `market.market-data.relay.max-subscribers`, and `market.market-data.relay.port` are documented in design.md but are absent from the requirements.md configuration table.

**G-04 — Time-series sink consistency guarantee not specified.** No specification of the consistency relationship between time-series data and the matching-layer event log. Data points dropped during SPSC queue lag are not reconcilable. Should be explicitly stated as best-effort capture.

**G-05 — SUSPENDED state not explicitly covered in AC-MD-52.** Rule D-04 covers "HALTED or SUSPENDED" but AC-MD-52 mentions only "HALTED." Add AC-MD-52a or expand AC-MD-52 to explicitly cover SUSPENDED instruments.

**G-06 — No documented behavior when relay-to-primary upstream connection drops mid-operation.** Design.md covers relay crash and primary crash, but not a transient network partition between a running relay and the primary. Whether the relay serves stale snapshots or closes subscriber connections is unspecified.

**G-07 — `market.data.book_changed.dropped` counter name not canonically listed.** The counter appears in requirements and design text but is not listed in the requirements.md configuration table or a metrics table.

---

## Cross-Feature Inconsistencies

**CI-01 — Buffer size per-level breakdown inconsistency between overview.md and api-contracts.md.** overview.md states the ORDER_COUNT-enabled per-level breakdown as "price (8) + quantity (8) + order count (8) + side (8) + reserved (8) = 40 bytes," which does not match the non-interleaved layout in api-contracts.md (bid prices array, bid quantities array, ask prices array, ask quantities array, bid order counts array, ask order counts array). The totals match but the field decomposition is misleading. Correct overview.md to reference the non-interleaved layout.

**CI-02 — design.md buffer startup formula uses 8-byte header; api-contracts.md uses 16-byte header (critical).** design.md §Buffer Pool Ownership Protocol "Startup Initialisation" states base size as `8 + depth × 32` bytes (DEPTH only) and `8 + depth × 40` bytes (ORDER_COUNT enabled). api-contracts.md and overview.md both specify a 16-byte fixed header (8-byte sequence number + 4-byte instrument identity + 1-byte bid count + 1-byte ask count + 2-byte padding), making the correct formulas `16 + depth × 32` and `16 + depth × 40`. The design.md formulas would cause implementors to allocate under-sized buffers. Correct design.md to match api-contracts.md.

**CI-03 — Feature 013 Rule 4 body text references MDA-17 for the isHeld() fencing check; the table assigns that behavior to AC-MDA-18.** (Duplicate of Condition 2 above.)

**CI-04 — Architecture §3.2 data flow diagram labels the matching-to-market-data edge as `off-path queue` without indicating the buffer pool.** Minor clarity gap; the buffer pool is the architecturally significant mechanism that allows non-blocking drops. Annotating the edge as `off-path queue (buffer pool)` would align the diagram with the detailed design.

---

## Configuration Gaps

| Key | Location referenced | Missing from |
|-----|---------------------|--------------|
| `market.market-data.relay.upstream-host` | design.md relay section | requirements.md config table |
| `market.market-data.relay.upstream-port` | design.md relay section | requirements.md config table |
| `market.market-data.relay.max-subscribers` | design.md relay section | requirements.md config table |
| `market.market-data.relay.port` | design.md relay section | requirements.md config table |
| `market.market-data.sink.questdb.*` (host, ilp-port, http-port) | design.md sink section | requirements.md config table |
| `market.market-data.sink.timescaledb.*` (jdbc-url, username, password, chunk-interval) | design.md sink section | requirements.md config table |
| `market.market-data.sink.influxdb.*` (url, token, org, bucket) | design.md sink section | requirements.md config table |

The requirements.md config table documents top-level sink keys but defers implementation-specific parameters to design.md. Either list the implementation-specific keys in requirements.md with a note, or add an explicit cross-reference.