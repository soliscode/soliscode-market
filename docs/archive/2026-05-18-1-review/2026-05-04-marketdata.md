# Design Review: Market Data — 2026-05-04

> Reviewer: .ai/agents/system-review/market-data-validator.md
> Scope: Feature 035 market-data implications

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **[QUE-1 market-data interaction, AC-025]** BookChanged emission at STAGED drain is stated to be correct but the drain-then-emit sequence is not traced through the market-data pipeline to confirm incremental subscribers (F-026) receive the correct ADD events.
2. **[POL-3 / ExecType=Expired, missing rule]** ExecType=Expired emissions for residual auction orders are defined as pure order-lifecycle events. Neither requirements, design, nor tech-design address whether these should suppress or produce a `BookChanged`/`BookDelta` event. If the expiry removes the order from the book, a `BookChanged` must be emitted; the current text implies expiry and book-removal happen together but does not explicitly state this.
3. **[FRZ-1 / FRZ-2 market-data quiescence, missing rule]** The freeze window freezes order entry and cancellation, not observation. None of the documents explicitly state that depth snapshots (35=W) continue uninterrupted during a freeze. This is the expected correct answer, but it is not stated.
4. **[D-08a / IMD scope, missing clarification in requirements.md]** Rule D-08a says no IEP is published. The F-035 "Out of Scope" section confirms indicative price publication is deferred, but no explicit cross-reference from D-08a to F-035 out-of-scope. A reader auditing market-data rules alone cannot confirm no IMD change was made.
5. **[QUE-2 / BookChanged timing]** The drain at CONTINUOUS→PRE_CLOSE inserts orders into `OrderBook` before `matchingEnabled` flips off. It is not explicitly stated whether a single aggregated `BookChanged` is emitted for the entire drain batch or whether individual events are emitted per drained order. For incremental subscribers (F-026) individual ADD events per drained order are required.

---

## Blocking Issues

None.

---

## Well-Specified Areas

**AuctionPendingQueue isolation from market data (ADR-018 rationale, Rule QUE-1, AC-025).** The choice of a separate queue is explicitly motivated by depth-of-book leakage prevention. Rule QUE-1 states the queue is not visible to depth-of-book broadcasts. AC-025 directly tests that during CONTINUOUS under STAGED, staged MOC/LOC orders make no contribution to 35=W quantities. The mechanism is sound: `BookChangeConsumer` reads only from `BookChanged` events produced by `OrderBook`, and the `AuctionPendingQueue` never touches `OrderBook` until the drain. No depth-of-book filter is needed; the isolation is structural.

**Freeze window vs. market-data observation.** Freeze knobs implemented as synchronous gates in `InstrumentProcessor` on order-entry and cancel paths only. The market-data pipeline is untouched. Since no orders enter or leave the book during a freeze, the book is effectively frozen by market action — no explicit quiescence flag required. Correct.

**Indicative price publication out of scope.** Rule D-08a in F-006 states no IEP is published. F-035 requirements (Out of Scope) confirms. F-035 tech-design makes no IMD changes. Documented at two levels.

**BookChanged triggers in matched filling path.** F-006 design.md BookChanged trigger table is exhaustive. IOC residual cancels, stop-order activations, SMP-driven cancels, GTD/Day expirations, and CancelAll all have entries.

**DepthCache correctness and GTC interaction.** GTC orders ride on existing replay rails. After recovery, GTC orders are present in `OrderBook` with original time priority. `DepthCache` rebuilt from `BookChanged` events; converges to reflect GTC orders correctly.

**Iceberg orders and depth snapshot.** Rule ICE-6 / ICE-23–25 (F-023) complete. F-035 introduces no iceberg interaction.

**MDA failover (F-013) and auction state.** Warm-standby continuously tails `BookChanged` events. During auction or freeze, matching engine continues emitting events normally. `DepthCache` converges regardless of phase.

**Serialize-once protocol and auction phases.** Phase-agnostic. `SnapshotEncoder` reads from `DepthCache` and produces body from whatever bid/ask levels are present. ADR-018's separate-queue model ensures `DepthCache` always reflects only what is in `OrderBook`.

---

## Gaps Found

### Gap 1 — BookChanged emission after drain at CONTINUOUS→PRE_CLOSE (Conditions 1 + 5)

For snapshot subscribers the distinction is unobservable. For incremental subscribers (F-026), individual events are necessary to produce correct ADD entries. If a coalescing optimization is ever applied to the drain, incremental subscribers would receive an incorrect delta.

Recommended fix: add a note to Rule QUE-2 stating that the drain loop produces one `BookChanged` emission per inserted order (consistent with how any other resting-order insertion works), and that no coalescing is applied at the drain boundary. Cross-reference F-026 IMD-02.

### Gap 2 — ExecType=Expired does not explicitly trigger BookChanged (Condition 2)

Correctness risk: If an implementor reads only F-035 and does not consult F-006's trigger table, they may omit the `BookChanged` emission after expiring residual auction orders. The book would change but `DepthCache` would not be updated.

Recommended fix: add a sentence to Rule POL-3 (or AC-022/AC-023 verification notes) stating that each expired residual auction order removal triggers a `BookChanged` event, identical to a cancel. Cross-reference F-006 D-02 and BookChanged trigger table.

### Gap 3 — Freeze window market-data behavior not stated (Condition 3)

Impact: Low risk. The matching thread still emits `BookChanged` for any book changes that do occur (none, in a freeze with no entries/cancels). Risk is an implementor adding an incorrect suppression flag.

Recommended fix: add one sentence to Rule FRZ-1 or FRZ-3: "The freeze affects order entry only. Market data depth snapshots (35=W) and incremental updates (35=X) are not affected; they continue to reflect the current book state as normal."

### Gap 4 — D-08a / F-035 IEP cross-reference missing (Condition 4)

Documentation completeness issue, not a correctness issue.

Recommended fix: add a parenthetical to Rule D-08a: "(confirmed out of scope for F-035; see F-035 Out of Scope clause)."

---

## Cross-Feature Inconsistencies

**OrdRejReason code discrepancy.** Documented in other reviews; affects FIX compliance and AC verifiability but not market-data correctness.

**AuctionPendingQueue drain: opening-bound vs. full drain semantics.** The `drain` API's auto-clear semantics conflict with selective draining. If MOC/LOC orders are silently lost at the CLOQUEUE→PRE_OPEN drain, they would not appear at the closing auction, producing no false positive in market-data feed but incorrect from participant perspective. Recommended fix: tech-design should prescribe a concrete approach. Simplest allocation-free fix: a two-phase drain (iterate, route matching entries, re-queue non-matching entries, no `clear()` at end).

---

## Configuration Gaps

No configuration gaps specific to F-035 market-data implications. The auction entry-policy and freeze-window keys fully documented. No new market-data configuration keys introduced.

One documentation completeness note: F-035 requirements.md configuration table does not include cross-reference to market-data configuration (e.g., `TRADING_STATUS` field group) for operators who want phase-change events to appear in 35=W snapshots. A deployment note cross-referencing F-006 Rule D-12 and Rule D-12a would improve operator experience.
