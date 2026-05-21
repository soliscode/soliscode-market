# Design Review: Market Data Pipeline — 2026-03-14

> Reviewer: agents/system-review/market-data-validator.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **[Missing — IOC/FOK BookChanged trigger]** The trigger table in design.md lists "Market order fully matched (no residual)" as a trigger but does not address the case where an IOC or FOK order fills resting orders without itself resting. These fills remove resting liquidity from the book and must produce `BookChanged` events. The trigger table should explicitly enumerate IOC and FOK as triggers when they consume resting orders, to make the specification unambiguous and prevent an implementer from skipping these events.

2. **[Missing — SMP cancel-resting BookChanged trigger]** The design.md trigger table omits the case where SMP in `CANCEL_RESTING` mode removes a resting order from the book. A resting order cancelled by SMP is a book-changing operation and must trigger a `BookChanged` event. This is implied by "Cancel of resting order" in the table but is not confirmed explicitly for the SMP code path. Explicitly add "SMP cancel-resting" to the trigger table to prevent implementers from short-circuiting event emission for SMP cancels.

3. **[Missing — heartbeat interval for idle instruments]** No configuration key for a periodic heartbeat message on instruments with no book changes is documented. Constitution Section 2 (Scope) does not require heartbeats, but there is also no explicit statement that they are out of scope. The absence is not a correctness gap but it is an operational concern: subscribers using heartbeat absence to detect a stale feed will misinterpret a quiet market as a connectivity failure. Explicitly document the decision (either "heartbeats not supported" or add the configuration key with a default of 0 = disabled).

4. **[Missing — maximum subscriptions per session and per-request instruments cap]** No upper bound on the number of subscriptions per session or the number of instruments per `MarketDataRequest` is documented. Without a cap, a single malicious or misconfigured client can exhaust the `SubscriptionRegistry` fan-out table. Add configuration keys (e.g., `market.market-data.max-subscriptions-per-session`, `market.market-data.max-symbols-per-request`) with defaults, even if the defaults are large.

5. **[Missing — instrument HALTED/SUSPENDED subscription handling]** The design and requirements do not specify what happens when a subscriber subscribes to an instrument that is in a HALTED or SUSPENDED trading state. The constitution defines these states and the architecture routes `TRADING_STATUS` phase changes to the market data layer, but the subscription lifecycle section and edge-case section are silent on this. Document the expected behaviour: either (a) accept the subscription and immediately send the current (frozen) DepthCache snapshot with `TRADING_STATUS = Halted`, or (b) reject with `MarketDataRequestReject`. Without this, implementers will produce divergent behaviour.

6. **[Missing — instrument-state-to-subscriber notification on HALTED/CONTINUOUS transitions]** Neither the requirements nor the design documents specify whether subscribers receive a snapshot notification when an instrument transitions into HALTED, out of HALTED, or between any other phase-change states. If `TRADING_STATUS` is not in the enabled field groups, there is no mechanism whatsoever for subscribers to learn that matching has stopped for an instrument. Specify that an instrument-state event triggers a snapshot re-encode and dispatch whenever a phase changes, even when no book change has occurred — and note that this is already implied by AC-MD-28 (`TRADING_STATUS` updates trigger a snapshot), but only when `TRADING_STATUS` is in the field group configuration. Clarify what happens when `TRADING_STATUS` is not configured.

7. **[Missing — MarketDataRequestReject (35=Y) format not in api-contracts.md]** AC-MD-03 references `MarketDataRequestReject (Y)` but this message type is absent from the FIX Protocol Messages outbound table in `api-contracts.md`. The field set (MDReqID, MDReqRejReason, Text) is also undocumented in the API contracts. Add the message to the outbound FIX table and document its key fields.

8. **[D-06 — Coalescing and buffer-ownership consistency risk]** Rule D-06 specifies that the snapshot body is encoded once. The design addresses buffer lifetime via copy-into-slot at the I/O thread level, which is correct. However, the design notes that the market-data thread copies encoded bytes "into each subscriber's pending slot" (step 4 of the architecture diagram) and signals I/O threads. The I/O threads are described as running a "busy-spin or park/unpark event loop" and the signal is a "simple `AtomicInteger` flag or `LockSupport.unpark`". The protocol for ensuring that the market-data thread has finished writing all pending slots before I/O threads begin reading them is not fully specified. A missing memory barrier or premature unpark could allow an I/O thread to read a partially-written slot. The design should explicitly document that: (a) all slot copies complete before the signal is sent, (b) the signal carries sufficient memory visibility (e.g., a volatile write or `AtomicInteger.set()` after all copies), and (c) I/O threads read the signal before reading slots. This is a potential race condition with direct subscriber-correctness impact and is the only issue in this review that could produce incorrect output.

---

## Well-Specified Areas

**Buffer Pool Protocol.** The two-queue (BookChanged queue and pool queue) per-instrument SPSC design is precisely specified. Pool size, buffer size formula (`8 + depth × 32` or `8 + depth × 40` with ORDER_COUNT), startup initialization, overflow policy (drop + counter + rate-limited log), and the DepthCache-not-updated guarantee on pool exhaustion are all documented with no ambiguity. The decision rationale (pool vs single-slot for incremental feed compatibility) is well-motivated.

**DepthCache.** The structure, thread ownership (single market-data consumer thread, no cross-thread access), update logic, session statistics reset rules, and per-field-group optionality are fully documented. The in-place array overwrite pattern is correctly identified as allocation-free.

**Serialize-Once Encoding.** The separation of shared body from per-session framing is clearly specified. The encode buffer ownership model (exclusive to the market-data thread, reusable immediately after dispatch because subscribers each get their own copy) correctly eliminates the shared-buffer lifetime problem. The composed writer chain and hot-path branch-free encoding are well designed.

**Subscriber-Level Coalescing.** The copy-into-slot model, the per-subscriber pending-slot array, overwrite semantics, and the correctness argument ("every message is a full refresh, no state is lost") are solid. The `market.data.subscriber.coalesced` counter as a slow-consumer operational signal is a good design detail.

**Subscription Lifecycle.** Subscribe, unsubscribe, session disconnect, and reconnect are all specified. Idempotency of repeated subscription requests is confirmed. Immediate DepthCache snapshot on subscribe is specified and verified by AC-MD-01 and AC-MD-08. `MarketDataRequestReject (Y)` on unknown symbol is specified (AC-MD-03).

**Relay Tree.** The relay architecture is comprehensive: the DUMP_BEGIN/DUMP_ENTRY/DUMP_END protocol, relay startup sequencing, per-subscriber coalescing at relays, relay lag coalescing, relay failure handling, and the unidirectional channel rationale are all precisely documented. The four internal-channel message type bytes are specified. The relay's field-group-agnostic design is correctly noted.

**Time-Series Sink.** The async SPSC queue with drop-on-full policy, the batching wrapper with count and time thresholds, the three implementations and their testing strategies, and the Spring Boot auto-configuration isolation are all sound and complete.

**Market Data HA (MDA-01..MDA-16).** All 16 rules have corresponding acceptance criteria. The warm-standby DepthCache currency guarantee at the moment of lease acquisition is well-motivated and cross-referenced with the architecture document's sequence diagrams. The fencing token protection against split-brain is documented. The edge case of a standby with an empty DepthCache at lease acquisition is handled.

**Configuration.** Core market-data parameters (depth, pool-size, queue-capacity, io-threads, fields, relay settings, sink settings) and HA parameters (lease key, TTL, heartbeat interval, lag thresholds) are documented with types and defaults.

**D-01..D-19 Rules.** All 19 rules are present and each has clear, measurable acceptance criteria. The rules are internally consistent with the design.

**BookChanged Event Payload.** The `BookChanged` format in `api-contracts.md` documents: instrument identity, bid/ask level counts, bid/ask prices and quantities, and optional order counts. The buffer-size formula matches the field layout. The sequence number in the `BookChanged` payload is intentionally absent (subscribers use the full-refresh model, not gap detection on depth snapshots), which is correct and consistent with the no-incremental-feed-in-v1 scope.

---

## Gaps Found

### Gap 1 — IOC/FOK not explicitly enumerated as BookChanged triggers
**Rule:** Missing (implied by "Market order fully matched" but not stated)
**Scenario:** An IOC order arrives and fills three resting limit orders before cancelling its residual. The three resting orders are removed from the book. The current trigger table does not list IOC or FOK as explicit triggers.
**Impact:** An implementer could read the table as "market orders only" and skip `BookChanged` emission for IOC/FOK consumption of resting orders, producing a stale DepthCache that does not reflect fills from IOC/FOK aggressors.
**Fix:** Add a row to the trigger table: "IOC/FOK that consumes resting orders — Yes — same as any fill that removes or reduces a resting order."

### Gap 2 — SMP CANCEL_RESTING not explicitly enumerated as a BookChanged trigger
**Rule:** Missing (implied by "Cancel of resting order" but not confirmed for the SMP code path)
**Scenario:** An incoming order triggers SMP in `CANCEL_RESTING` mode, cancelling a resting order. This is a book change.
**Impact:** Implementers might not emit `BookChanged` for SMP-driven resting cancels if they handle SMP via a special code path that bypasses the standard cancel logic.
**Fix:** Explicitly add "SMP cancel-resting (CANCEL_RESTING or CANCEL_BOTH mode)" to the trigger table.

### Gap 3 — Heartbeat for idle instruments
**Rule:** Missing
**Scenario:** An instrument has zero book activity for an extended period. Subscribers cannot distinguish a live but quiet market from a stale connection.
**Impact:** Subscribers relying on message recency to detect feed failures may raise false alarms or, worse, miss a genuine connectivity failure by not having a baseline heartbeat expectation.
**Fix:** Add an explicit decision in the design: either document that market data heartbeats are not in scope for v1, or add `market.market-data.heartbeat-interval-ms` (default 0 = disabled) with documented behaviour.

### Gap 4 — No subscription count or per-request symbol count limits
**Rule:** Missing configuration
**Scenario:** A subscriber sends a `MarketDataRequest` containing 10,000 symbols, or 100 subscribers each subscribe to every instrument.
**Impact:** Memory and CPU growth of the SubscriptionRegistry and pending-slot array is unbounded without explicit caps.
**Fix:** Add `market.market-data.max-subscriptions-per-session` and `market.market-data.max-symbols-per-request` to the configuration table with documented reject behaviour (MarketDataRequestReject Y).

### Gap 5 — HALTED/SUSPENDED instrument subscription behaviour unspecified
**Rule:** Missing
**Scenario:** A subscriber subscribes to instrument AAPL while it is in HALTED state.
**Impact:** Implementers will produce divergent behaviour (accept and send frozen snapshot vs. reject). Subscribers will have no documented expectation.
**Fix:** Document in the subscription lifecycle section that HALTED and SUSPENDED instruments accept subscriptions and immediately return the current (frozen) DepthCache snapshot; if `TRADING_STATUS` field group is enabled, the snapshot includes the halted status.

### Gap 6 — No explicit subscriber notification on trading phase transitions when TRADING_STATUS is not configured
**Rule:** D-12, D-13; gap in edge case coverage
**Scenario:** `market.market-data.fields = [DEPTH]` (no TRADING_STATUS). An instrument transitions to HALTED. Subscribers receive no notification because the phase-change event queue is not created (AC-MD-29 excludes it).
**Impact:** Subscribers operating on a DEPTH-only feed have no way to know the instrument has halted. This may be acceptable by design (subscribers must manage their own state via execution reports) but the absence of documentation creates an implementation and operational risk.
**Fix:** Add an explicit edge case entry: "TRADING_STATUS not in configured field groups: phase-change events do not trigger snapshot re-encode; subscribers receive no notification of phase transitions via the market data feed."

### Gap 7 — MarketDataRequestReject (35=Y) absent from api-contracts.md outbound table
**Rule:** AC-MD-03 references this message; api-contracts.md omits it
**Scenario:** A subscriber subscribes to an unknown symbol. The system sends MarketDataRequestReject (35=Y).
**Impact:** The external API contract is incomplete. Implementers must infer the message fields from FIX 4.4 spec rather than project documentation.
**Fix:** Add `Y | MarketDataRequestReject | Reject of market data subscription request` to the outbound FIX table. Document key fields: MDReqID (tag 262), MDReqRejReason (tag 281), Text (tag 58).

### Gap 8 — Signal/memory-barrier protocol between market-data thread and I/O threads is underspecified
**Rule:** D-07 (fan-out), D-06 (serialize-once); gap in the implementation approach
**Scenario:** Market-data thread copies encoded bytes into subscriber pending slots for I/O thread 0 and I/O thread 1, then calls `LockSupport.unpark` for each. Without an explicit happens-before relationship, the I/O thread may read a slot that is partially written.
**Impact:** This is a potential data race on the subscriber pending slots. An I/O thread could read stale or partially-written bytes and send a corrupted depth snapshot to subscribers — a subscriber-correctness issue.
**Fix:** Document that the signal to I/O threads must use a mechanism that establishes a happens-before relationship over the preceding slot copies (e.g., `AtomicInteger.set()` / `volatile` write after all copies, read by I/O threads via `AtomicInteger.get()` / `volatile` read before slot access, or use of a `java.util.concurrent.locks.StampedLock` release). Alternatively, note that if I/O threads use a busy-spin on a volatile flag, the memory model guarantee follows from the volatile read.

---

## Cross-Feature Inconsistencies

**None blocking.** The following minor inconsistencies were noted:

1. **architecture.md §3.6 buffer size formula vs. api-contracts.md and design.md:** The component overview (`overview.md`) cites the buffer size as `8 + depth * 32` bytes without qualifying that this applies only when ORDER_COUNT is disabled. The api-contracts.md and design.md correctly document both formulas (`8 + depth × 32` without ORDER_COUNT; `8 + depth × 40` with ORDER_COUNT). The overview.md reference is stale but this is documentation-only inconsistency with no correctness impact.

2. **architecture.md §4 threading model:** The I/O thread pool threads are not shown in the threading model diagram. The diagram shows the Market Data Consumer thread but not the configurable I/O thread pool (N threads) that perform the actual socket writes. These threads are described in the design but invisible to the architecture threading model. No functional impact, but the omission makes the threading model incomplete.

3. **BookChanged event field in domain-model.md vs. api-contracts.md:** The domain model's BookChanged description ("Carries up to `depth` price levels per side") does not include a sequence number, consistent with the full-refresh model. The api-contracts.md BookChanged table also has no sequence number field. This is consistent and correct for the v1 full-refresh-only design. No inconsistency.

4. **Feature 013 Configuration table key prefix mismatch:** Feature 013 uses the key prefix `market.marketdata.lease.*` and `market.marketdata.ha.*` (single "market" prefix). Feature 006 uses `market.market-data.*` (with hyphen). These are not the same namespace. If these keys are merged in a single configuration file, the inconsistent naming (`marketdata` vs `market-data`) could cause binding failures. Recommend aligning to a single prefix.

---

## Configuration Gaps

| Gap | Description | Recommendation |
|-----|-------------|---------------|
| Heartbeat interval | No `market.market-data.heartbeat-interval-ms` key | Document as "not supported in v1" or add key with default 0 (disabled) |
| Max subscriptions per session | No cap documented | Add `market.market-data.max-subscriptions-per-session` |
| Max symbols per subscription request | No cap documented | Add `market.market-data.max-symbols-per-request` |
| Market data port | Listed in architecture §5.3 as `market.market-data.port` but absent from Feature 006 configuration table | Add to Feature 006 configuration table for completeness |
| Key prefix consistency | Feature 013 uses `market.marketdata.*`; Feature 006 uses `market.market-data.*` | Normalize to one prefix across both features |
| Sink retention period | D-15 says retention is "configurable" but no configuration key is documented | Add `market.market-data.sink.retention-days` (or equivalent) per database backend, or explicitly state that retention is managed by the database administration layer |
