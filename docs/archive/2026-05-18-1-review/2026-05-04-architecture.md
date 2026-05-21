# Design Review: Architecture — 2026-05-04

> Reviewer: .ai/agents/system-review/architecture-reviewer.md
> Scope: Feature 035 architectural impact

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **[Layer Isolation — `PreTradeValidator` phase gate]** `PreTradeValidator.validateAuctionPhaseAcceptance` reads `SessionTradingStateCache.getSubPhase(instrumentId)`, but no document confirms `SessionTradingStateCache` exposes a `getSubPhase()` method today. The java-conventions table lists `SessionTradingStateCache` as a `ConcurrentHashMap<Integer, TradingState>` with no sub-phase field. Document the mechanism (push from `InstrumentProcessor` via existing event, or new event type) before implementation.

2. **[Data Flow — defence-in-depth reject under STRICT]** The tech-design notes that under STRICT the `InstrumentProcessor.route()` rejection is "defence-in-depth" for stale-cache windows. The staleness bound is undocumented. Document the staleness bound and the event that updates the cache.

3. **[Data Flow — drain partial-scan allocation risk]** `AuctionPendingQueue.drain()` is documented as a single-pass `forEach` followed by `clear()`, but `insertAuctionOrderIntoBook` re-adds skipped entries. The tech-design notes a "temporary `ArrayList<OrderEntry>` allocated once per `InstrumentProcessor` (a long-lived field)" — but "temporary" conflicts with that. Add a sentence confirming the list is a pre-allocated field with a fixed initial capacity, cleared (not re-allocated) between drains.

4. **[Configuration Schema — missing from architecture §7]** The three new config keys (`market.matching.auction.entry-policy`, `market.matching.auction.new-order-freeze-millis`, `market.matching.auction.cancel-freeze-millis`) are absent from the architecture document's config schema table (§7). Add the three keys.

5. **[Error-code inconsistency between system and tech design]** System `design.md` uses `OrdRejReason=8` for incoherent TIF/OrdType combinations; tech-design uses `OrdRejReason=11` for the same condition. AC-011 says `OrdRejReason=8`. Recommend updating the tech-design error table to use `OrdRejReason=8` throughout for coherence violations.

6. **[Feature 016 compatibility table not yet updated]** F-016 Rule PH-11 has no row for MOO, LOO, MOC, or LOC. The update to F-016 Rule PH-11 should be filed or noted as a prerequisite before implementation.

7. **[Threading — `AuctionPendingQueue.clear()` on EOD transition correctness]** `drain(sink)` ownership semantics not specified across all four call sites: `insertAuctionOrderIntoBook`, `expireStagedOrder`, cancel removal, and EOD drain. Clarify pool ownership semantics.

8. **[Recovery — F-016 deferral note impacts F-035 end-to-end testability]** F-016 requirements include a "Phase 6.1 deferral" note stating that no production driver yet emits `STATE_TRANSITION` commands with an `AuctionSubPhase.UNCROSSING` sub-phase. Feature 035's integration ACs (AC-013 through AC-038) depend on the same production auction pipeline. Document a clear prerequisite.

---

## Layer Isolation Assessment

**`market-api`** — `EntryPolicy` enum, `OrderType` extension, `TimeInForce` extension: pure Java enums with no Spring or framework imports. Satisfied.

**`market-matching`** — `AuctionPendingQueue`, `RoutingDecision`, `InstrumentProcessor`/`InstrumentStateStore` extensions: depend only on `market-api` and Agrona (already used). No new cross-module dependency. Satisfied.

**`market-session`** — `FIXTranslator`, `PreTradeValidator` extensions: stay in `market-session`. The `SessionTradingStateCache.getSubPhase()` accessor must remain within `market-session` data, fed by events from the matching layer. Partially satisfied — pending documentation (Condition 1).

**`market-app`** — `MarketProperties.Matching.Auction` nested record + `MatchingConfiguration` wiring: confined to `market-app`. Matching-layer classes remain annotation-free. Satisfied.

**`market-transport`** — SBE schema additive enum values; no `blockLength` change. Satisfied.

**Module dependency direction:** all new dependencies respect the existing graph. No cycles. Satisfied.

---

## Threading Model Assessment

Feature 035 introduces no new threads and no new locks.

| Thread | Owner | Input | Output | Lifecycle |
|--------|-------|-------|--------|-----------|
| Matching thread (per instrument) | `InstrumentProcessor` | Existing MPSC queue | Existing SPSC queues + BookChanged | No change from F-016 |
| Session threads | `SessionHandler` | FIX wire, PreTradeValidator | Sequencer transport | No change |

`AuctionPendingQueue` is exclusively owned by the matching thread for one instrument. Freeze gates are synchronous primitive comparisons. Drain ordering (queue drain BEFORE `matchingEnabled = false`) is enforced in source order on a single thread.

**Gap**: The `auctionUncrossDeadlineNanos` field's concurrency contract is not stated. If a timer thread writes it, a `volatile` or atomic is required; if delivered as a sequenced `STATE_TRANSITION` command, no barrier is needed. Should be resolved before implementation.

---

## Data Flow Coverage

All major flows documented (STAGED MOC drain, STRICT MOO rejection, cancel-freeze, queue drain, residual expiry, EOD CLOSED clear, GTC survival).

**Missing flows:**
- **INTRADAY_AUCTION interaction with `AuctionPendingQueue`**: not addressed — what happens to opening-bound staged orders during an intraday auction? Document that they survive intact.
- **STAGED entry during INTRADAY_AUCTION COLLECTION sub-phase**: not addressed. Likely correct (order goes to queue), but not called out.

---

## NFR and Success Criteria Gaps

- **N-03 (allocation-free hot path)**: Satisfied with caveat on skip-list allocation (Condition 3).
- **N-05 (no crossed books)**: Sweep loop unchanged; auction pending queue invisible to CLOB sweep. Satisfied.
- **N-07 (scalability)**: Per-instrument queue; no global shared state. Satisfied.
- **SC-11 (throughput ≥10K/s)**: O(1) gate; drain off continuous hot path. No regression.
- **SC-12 (crash recovery)**: ADR 018 explicitly addresses recovery; queue reconstructed from command-log replay. Satisfied.

---

## Configuration Schema Gaps

Three new keys are fully specified in requirements.md and tech-design but absent from architecture.md §7 config schema table (Condition 4).

| Key | Spec | Default | In arch §7? |
|-----|------|---------|-------------|
| `market.matching.auction.entry-policy` | `STRICT` \| `STAGED` | `STRICT` | No |
| `market.matching.auction.new-order-freeze-millis` | long ≥ 0 | `0` | No |
| `market.matching.auction.cancel-freeze-millis` | long ≥ 0 | `0` | No |

---

## High Availability Assessment

**Snapshot/recovery**: Queue is in-memory, reconstructed deterministically from command-log replay. Drain trigger is a replayed `STATE_TRANSITION` command. No new write surface on the matching layer. Consistent with snapshot-and-replay model (ADR 010). Satisfied.

**Sole-writer invariant (ADR 010)**: Respected. ADR 018 explicitly addresses this. Clean.

**Standby matching process**: Reconstructs queue identically from replay. Satisfied.

**Failover during open STAGED order in queue**: Recovery deterministic; recovered queue indistinguishable from live queue. Correct.

---

## Low Latency Assessment

**Allocation strategy**: `add()` acquires from existing `OrderEntryPool`; map pre-allocated; primitive `forEach`; freeze gates are primitive comparisons. Two `System.nanoTime()` calls per command (~20–50 ns each) — acceptable, consistent with existing audit timestamps.

**Hot-path branch**: One additional switch on `orderType` for MOO/LOO/MOC/LOC; common case (LIMIT/MARKET/IOC/FOK) returns immediately from first guard. Negligible.

**Residual expiry scan**: Off the continuous hot path; allocation-acceptable; bounded by auction-only orders count.

---

## ADR 018 Coherence with Prior ADRs

- **vs. ADR 002 (matching concurrency)**: Inherits single-threaded-per-instrument ownership. Clean.
- **vs. ADR 003 (matching engine design)**: Preserves CLOB sweep loop unchanged. Clean.
- **vs. ADR 010 (sequencer)**: Sole-writer invariant addressed in rationale. Clean.
- **vs. ADR 011 (lease management)**: Not applicable.

---

## Design-Level Recommendations

1. Resolve `SessionTradingStateCache` sub-phase feed source (Condition 1).
2. Document staleness bound (Condition 2).
3. Specify pre-allocated `OrderEntry[]` skip buffer with fixed capacity (Condition 3).
4. Append three `market.matching.auction.*` keys to architecture §7 config schema table (Condition 4).
5. Update tech-design error table to use `OrdRejReason=8` consistently (Condition 5).
6. Add MOO/LOO/MOC/LOC rows to F-016 Rule PH-11 compatibility table (Condition 6).
7. Add paragraph clarifying pool ownership across drain sites (Condition 7).
8. Add "Known deferred prerequisites" section noting F-016 Phase 6.1 dependency for AC-013–AC-038 (Condition 8).
9. Document INTRADAY_AUCTION interaction with `AuctionPendingQueue`.
