# Market Data Validator Review — 2026-03-15

## Review Status: APPROVED WITH CONDITIONS

---

## Conditions

**C-1 (Internal Contradiction — CancelAll BookChanged trigger)**
Feature 006 design.md contains a direct internal contradiction:
- Derivation Notes table: "CancelAll coalesces — individual cancels suppress BookChanged; a single BookChanged is emitted per instrument after all cancels complete."
- BookChanged Trigger Conditions table: "CancelAll command — Yes (per cancel event) — Each cancelled order triggers its own BookChanged."

Feature 008 (Cancel-on-Disconnect design) is authoritative and confirms coalescing. Fix: correct the trigger conditions table to read: "CancelAll command — Yes (single event per instrument after all cancels) — Individual cancels suppress BookChanged; a single BookChanged is emitted per instrument after all orders for that instrument are cancelled."

**C-2 (Lease Key Naming Inconsistency)**
Component overview (`docs/system-design/components/market-data/overview.md`): etcd lease key = `market/marketdata/lease`.
Feature 013 requirements: `market/market-data/lease` (with hyphen).
These are different etcd key paths. At runtime, primary and standby would elect against different keys — the election would never resolve. Fix: align both documents to `market/market-data/lease` (consistent with config namespace convention).

**C-3 (RFQ Trade Print: delivery path to market data layer unspecified)**
Feature 011 Rule MD-3 states that RFQ executions emit `RfqTradeEvent` to the market data layer for `LAST_TRADE` updates. Feature 006 design specifies only CLOB `MatchingEvent` fills as the fill event source. For an RFQ-mode instrument (tradingMode=RFQ), no CLOB fills ever occur, so `DepthCache.lastPx`/`lastQty` would remain zero. Subscribers receive incorrect market data. Fix: extend Feature 006 design to specify (a) the transport from the RFQ engine to the market data layer (dedicated SPSC queue or shared fill queue with discriminator), (b) how `RfqTradeEvent` maps to `DepthCache.lastPx`/`lastQty`, and (c) whether SESSION_STATS totalVolume is updated from RFQ fills.

**C-4 (SMP CANCEL_BOTH missing from BookChanged trigger table)**
`CANCEL_RESTING` is listed in the trigger table (resting order removed → BookChanged). `CANCEL_BOTH` is not listed. For `CANCEL_BOTH`, the resting order is removed from the book, which changes visible depth — a BookChanged must be emitted. `CANCEL_AGGRESSIVE` correctly omits a BookChanged (book unchanged). Fix: add: "SMP CANCEL_BOTH — Yes — Resting order removal triggers BookChanged as a regular cancel would."

**C-5 (IOC fully-filled description misleading — "final cancel" implied even when no residual)**
Trigger table: "IOC — each fill and the final cancel each trigger BookChanged separately." For a fully-filled IOC (leavesQty=0), no cancel event is emitted. Fix: clarify to "each fill triggers BookChanged; the residual cancel (if any) triggers a further BookChanged."

**C-6 (Pool exhaustion → stale snapshot on re-subscribe window not documented)**
When pool exhaustion occurs, DepthCache is not updated. A subscriber who re-subscribes during this window receives a stale snapshot with no indication that book changes were lost. Document this as an accepted design trade-off in the pool exhaustion Edge Cases section.

**C-7 (Minor: `io-threads` maximum value and sizing guidance not documented)**
The requirements document does not warn that `io-threads > subscriber-count` provides no benefit. Minor documentation gap.

---

## Well-Specified Areas

- **BookChanged triggers (D-02):** Comprehensive coverage of all matching operations. CancelAll coalescing correct per Derivation Notes (subject to C-1 fix).
- **DepthCache thread safety:** Exclusively owned by market-data consumer thread; no cross-thread access.
- **Serialize-once encoding and buffer lifetime:** Copy-into-slot model eliminates shared-buffer races. Happens-before chain via `AtomicInteger` correctly documented.
- **Buffer pool protocol:** Non-blocking `poll()`; drop-and-counter on exhaustion; SPSC pool queue; minimum size 2; AC-MD-05 covers observable.
- **I/O thread fan-out:** Partition-per-thread isolates slow subscribers. Volatile signal mechanism separates write and read phases correctly.
- **Subscriber-level coalescing:** Coalescing only at I/O thread level preserves event history. Full-refresh semantics guarantee consistent snapshot.
- **Subscription lifecycle:** Subscribe, unsubscribe, disconnect, reconnect, HALTED/SUSPENDED instrument subscriptions all covered. Initial snapshot delivery on subscribe correct.
- **Heartbeat for idle instruments:** Explicitly no synthetic heartbeat; subscribers rely on FIX session heartbeat (tag 108). Correct FIX 4.4 behaviour; decision documented.
- **Relay tree:** Unidirectional internal channel; DUMP_BEGIN/DUMP_ENTRY/DUMP_END protocol; startup sequencing; relay/primary failure paths specified.
- **Field groups:** All five (DEPTH, ORDER_COUNT, LAST_TRADE, TRADING_STATUS, SESSION_STATS) documented with FIX tags, source events, DepthCache fields.
- **Time-series sink:** Three-phase architecture; drop-on-full policy; Spring Boot auto-configuration; all three DB implementations covered; `sink.retention-days` documented.
- **Market Data HA (Feature 013):** Warm standby; fencing token; no rebuild delay at promotion; standby lag metric; planned handoff sequence; split-brain prevention.
- **Configuration:** `market.market-data.port` (9877), `depth`, `pool-size`, `queue-capacity`, `io-threads`, `fields`, relay params, sink params including `sink.retention-days` — all present and documented.

---

## Gaps Found

**Gap 1 (C-1) — CancelAll BookChanged contradiction in design.md:** If implemented per-cancel, 100 resting orders at disconnect produces 100 snapshot publishes instead of 1. Subscribers see 99 intermediate partially-cancelled states.

**Gap 2 (C-2) — Lease key path inconsistency:** Two different etcd paths; market data HA election would fail at runtime.

**Gap 3 (C-3) — RFQ trade print delivery path unspecified:** For RFQ-mode instruments, `LAST_TRADE` field group would permanently show zeros; subscribers receive incorrect data.

**Gap 4 (C-4) — SMP CANCEL_BOTH not in trigger table:** Subscribers see stale book with phantom resting order at cancelled price level.

---

## Cross-Feature Inconsistencies

1. **Feature 006 design.md vs. itself (C-1):** Derivation Notes and Trigger Conditions table contradict each other on CancelAll. Feature 008 is authoritative.

2. **Feature 013 vs. component overview (C-2):** Lease key paths differ. Feature 013 is authoritative (`market/market-data/lease`).

3. **Feature 011 vs. Feature 006 (C-3):** MD-3 specifies RFQ trade print to market data layer; Feature 006 design only sources LAST_TRADE from CLOB fills.

4. **Feature 006 design.md vs. Feature 001 requirements (C-5):** IOC trigger description implies cancel always follows fill; Feature 001 correctly documents no cancel for fully-filled IOC.

---

## Configuration Gaps

**CG-1:** `market.market-data.relay.role` — undefined behaviour when `relay.enabled=false` and this key is present. Document (silently ignored or validation error).

**CG-2:** `market.market-data.relay.count` — described as "monitoring; not enforced" but no acceptance criterion links it to a metric or log event. Clarify observability purpose.

**CG-3:** Sink database-specific sub-parameters (e.g., `sink.questdb.host`, `sink.timescaledb.jdbc-url`) appear only in design.md implementation section, not in the requirements configuration table. Add a reference from the requirements table to design.md for per-sink parameters.
