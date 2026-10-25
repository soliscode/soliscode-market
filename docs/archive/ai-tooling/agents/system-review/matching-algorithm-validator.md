# Agent: Matching Algorithm Validator

## Purpose

Review the CLOB matching engine design and related features for algorithmic correctness. Focus on edge cases in the interaction between matching rules, order types, SMP modes, and stop order re-entry. Flag any scenario where the specified behaviour is ambiguous, contradictory, or missing.

## Documents to Read (in order)

### FIX Protocol References (read first)

1. `.ai/references/state-machines/order-lifecycle.md` — complete order state machine; ExecType/OrdStatus combinations, fill rules, cancel/replace rules
2. `.ai/skills/fix-protocol/references/enumerations.md` — OrdType, TimeInForce, OrdStatus, ExecType, Side enumerations

### Design Documents

3. `docs/system-design/system/constitution.md` — layer isolation laws, success criteria
4. `docs/system-design/system/domain-model.md` — order types, states, TimeInForce values
5. `docs/system-design/system/decisions/003-matching-engine-design.md` — CLOB ADR
6. `docs/system-design/features/001-clob-matching-engine/requirements.md` — Rules R1–R10, edge cases, ACs
7. `docs/system-design/features/001-clob-matching-engine/design.md` — data structure and implementation notes
8. `docs/system-design/features/003-ioc-fok-orders/requirements.md` — IOC/FOK rules, SMP interaction, dry-run definition
9. `docs/system-design/features/007-stop-order-trigger/requirements.md` — stop activation, re-entry, cascading
10. `docs/system-design/features/002-order-lifecycle/requirements.md` — order state machine, fill tracking
11. `docs/system-design/features/023-iceberg-orders/requirements.md` — iceberg display/hidden quantity rules, refill behaviour
12. `docs/system-design/features/023-iceberg-orders/design.md` — iceberg implementation: book insertion, refill trigger
13. `docs/system-design/features/025-peg-orders/requirements.md` — peg-order repricing rules, reference price triggers
14. `docs/system-design/features/025-peg-orders/design.md` — peg-order implementation: repricing loop, book re-insertion
15. `docs/tech-design/reference/java-conventions.md` — class names and data structure choices

## Review Checklist

### 1. Price-Time Priority

- [ ] Are there any order types or arrival scenarios where FIFO priority within a price level could be violated?
- [ ] Does cancel/replace timestamp reset apply consistently across both `RESET_ON_ANY_CHANGE` and `PRESERVE_ON_DECREASE_ONLY` modes for every possible change combination (price up, price down, qty up, qty down, no change)?
- [ ] Edge case: cancel/replace with **identical** price and quantity — which mode applies?
- [ ] Edge case: cancel/replace that moves an order to a price level that makes it **immediately marketable** — is the triggered sweep documented?

### 2. Multi-Level Sweep Termination

- [ ] Are all three termination conditions documented: book exhausted, limit price no longer crosses, SMP action cancels incoming?
- [ ] For each termination condition, is the exact state of partial fills and the execution report sequence specified?
- [ ] Is there a termination condition for price-collar breach? Is the report for "collar halt + IOC residual cancel" a single `ExecType=Cancelled` or two reports?

### 3. Self-Match Prevention (SMP) Interaction Matrix

Review all four SMP modes against all relevant order types:

| | Limit | Market | IOC | FOK (dry-run) | FOK (live sweep) |
|---|---|---|---|---|---|
| CANCEL_AGGRESSIVE | | | | | |
| CANCEL_RESTING | | | | | |
| CANCEL_BOTH | | | | | |
| NONE | | | | | |

- [ ] `CANCEL_RESTING` during a FOK **dry-run**: is the same-account order excluded from fillable-quantity count? Does the live sweep then cancel it?
- [ ] `CANCEL_AGGRESSIVE` during a FOK **dry-run**: does the dry-run fail immediately or count zero qty for that candidate?
- [ ] `CANCEL_RESTING` with multiple consecutive same-account resting orders: does the sweep advance past all of them?
- [ ] `CANCEL_RESTING` + IOC: after cancelling a resting same-account order, if there are no further opposite-side orders, does the IOC residual get a single Cancelled report (not two)?
- [ ] Is SMP evaluated during stop-order re-entry (triggered stop re-submitted as a new aggressive order)?

### 4. Market Order Behaviour

- [ ] `HOLD` mode + stop order: if a held (unpriced) market order is in the book and a stop order triggers and enters as a market order, which fills first?
- [ ] `HOLD` mode: is the held market order treated as better than all limit prices, or as a separate "virtual best price" level?
- [ ] `COLLAR` mode + no last trade (cold start): is the fallback to `BEST_OPPOSITE` documented for all reference configurations?
- [ ] `COLLAR` mode + `REJECT_IF_EMPTY`: if the book is empty, which check fires first — rejection or collar evaluation?
- [ ] Is there a specified behaviour when `COLLAR` is active and `reference=LAST_TRADE` but `BEST_OPPOSITE` is also empty?

### 5. IOC/FOK Specific

- [ ] FOK dry-run + `COLLAR`: does the dry-run collar filter use the same reference price computation as the live sweep?
- [ ] FOK where the dry-run passes but a concurrent modification could change the book — is it explicitly stated that single-threaded matching makes this impossible?
- [ ] IOC that is **fully filled** (leavesQty=0): is it confirmed that no `ExecType=Cancelled` is sent (ends with Filled only)?
- [ ] Is the execution report sequence for IOC with zero fills and `REJECT_IF_EMPTY` mode specified as `Rejected` (not `New → Cancelled`)?
- [ ] FOK with `REJECT_IF_EMPTY`: order is rejected before the dry-run. Is `ExecType=Rejected` emitted or `ExecType=Cancelled`?

### 6. Stop Order Trigger

- [ ] Are the crossing conditions for buy and sell stops precisely defined? (buy stop: `lastTradePx ≥ stopPx`; sell stop: `lastTradePx ≤ stopPx`)
- [ ] Cascading stops: when multiple stops are triggered by a single fill, what is the priority order for re-submission? (stop-price order? entry-order? FIFO?)
- [ ] Is there a documented behaviour for a stop order that triggers, re-enters as a market order, and immediately triggers further stops from its own fills?
- [ ] Can a stop-limit order that has triggered and partially filled be cancelled? Is this specified?
- [ ] Is the `ExecType=New` re-entry report for a triggered stop emitted before or after the triggered order's fills? Could a FIX client receive a fill report before the re-entry New?

### 7. Fill Event Correctness

- [ ] Rule R7 states one fill event per resting order consumed — does this hold when a resting order is only partially consumed?
- [ ] Is the fill event for the **aggressive** order documented? Does each partial fill against a resting order produce one fill event for the resting side and one for the aggressive side?
- [ ] Are cumulative quantities (`cumQty`) on both sides computed correctly across a multi-level sweep?
- [ ] Is there a documented fill event for a triggered stop order's initial New acknowledgement vs its subsequent fill events?

### 8. Data Structure Correctness

- [ ] Bids TreeMap key: `Long.MAX_VALUE - price`. What happens if `price` is negative (e.g., negative-yield bonds)?
- [ ] Empty level cleanup: is removal of empty `ArrayDeque`s from the `TreeMap` documented to happen immediately after each resting order is consumed?
- [ ] Is the `submit()` pre-allocated return list cleared at entry? Is there a risk of stale results if an exception is thrown mid-sweep?
- [ ] Is `OrderEntry` a value type (record) or a mutable object? If mutable, can a resting order's fields be modified during a sweep?

### 9. Allocation-Free Hot Path

- [ ] Is there any path through `submit()`, cancel, or cancel/replace that allocates heap objects?
- [ ] Does the FOK dry-run allocate a temporary list to track same-account orders to cancel in the live sweep?
- [ ] Are `ExecutionReport` objects pre-allocated or pooled?

### 10. Iceberg Order Correctness (Feature 023)

- [ ] Is the display quantity (`DisplayQty`) validated to be ≤ the total order quantity at submission?
- [ ] When the displayed portion is fully filled, is the refill trigger specified? (Immediately on fill event, or after the sweep completes?)
- [ ] Is the refill quantity equal to the original `DisplayQty`, or capped at the remaining hidden quantity if smaller?
- [ ] Does the refill re-insert the order at the **back** of its price-time queue (new timestamp), or does it preserve position? Standard practice is back-of-queue — confirm.
- [ ] Are iceberg refills visible in the `BookChanged` event? (They change the book — a new displayed quantity appears at that price level.)
- [ ] What does the `ExecutionReport` look like on a fill that empties the displayed portion and triggers a refill? Does the client receive one report for the fill plus one `ExecType=Replaced` for the refill, or just the fill?
- [ ] SMP interaction: if the displayed portion of an iceberg matches against an order from the same account, is the SMP action applied? Does SMP also cancel/skip the hidden portion?
- [ ] Can an iceberg order be cancel/replaced? Can `DisplayQty` be changed? Can `OrderQty` be decreased below what has already been revealed?
- [ ] For FOK dry-run: does the fillable-quantity count include only the displayed portion, or the full iceberg quantity?
- [ ] Is `DisplayQty` included in the market data snapshot, or is only the displayed portion visible (market data must not reveal the hidden portion)?

### 10b. Peg Order Correctness (Feature 025)

- [ ] Are all supported peg types documented? At minimum: primary peg (tracks best bid/ask), midpoint peg. Any others (last-trade peg, VWAP peg)?
- [ ] Is the repricing trigger defined? (Fires on `BookChanged` that changes the relevant reference price.)
- [ ] What happens to a peg order during `HOLD` mode (no reference price)? Is it rejected, held, or frozen at its last price?
- [ ] Can a peg order's reprice cause it to cross the spread and become immediately marketable? If so, does it execute as a market order, or is it held at the best opposite price?
- [ ] Is the repricing allocation-free? If repricing inserts a new entry at a new price level, is the old book entry cleaned up atomically?
- [ ] Is there a maximum reprice frequency (per-book-change or rate-limited) to prevent a peg order from continuously churning?
- [ ] What is the `ExecutionReport` sequence when a peg order reprices? Is an `ExecType=Replaced` sent for each price update, or are silent repricing updates allowed?
- [ ] Does a peg order lose time priority on each reprice? (Yes, if it is re-inserted at the new price level.)
- [ ] Can peg orders be used with IOC or FOK TIF? (Peg + IOC would make immediate sense; peg + FOK is less clear — is it allowed?)
- [ ] Are peg orders exempt from the price collar check (`COLLAR` mode)? The collar was designed for market orders; peg orders track the book and may not need the same guard.

### 11. Missing Edge Cases

- [ ] HOLD mode + price collar: a held market order rests in the book; a new aggressive order arrives whose collar band would exclude the held market order's "virtual" price — what happens?
- [ ] Two market orders both in HOLD state at the same time — are they FIFO ordered?
- [ ] Cancel/replace of a resting stop order (not yet triggered): is the stop price updated? Does the timestamp reset?
- [ ] Collar `width-bps=0`: is zero width permitted? Would it prevent all fills or allow fills exactly at the reference price?

## Output Format

### Status

Begin the report with a status line:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — No gaps, ambiguities, or contradictions found. Ready for implementation.

**APPROVED WITH CONDITIONS** — Minor gaps with clear likely-intended resolutions. Proceed to implementation once each condition is addressed. Immediately follow the status line with:

```
## Conditions
1. [File, rule/AC, scenario, recommended resolution]
```

**BLOCKED** — One or more issues would produce undefined, contradictory, or incorrect matching behaviour if implemented as written. Design must be updated before implementation. Immediately follow the status line with:

```
## Blocking Issues
1. [File, rule/AC, why blocking, recommended fix]
```

An issue is **blocking** if: a state the engine will definitely reach has no defined behaviour; two rules contradict each other with no resolution; or the matching thread has unbounded work with no documented cap.

An issue is a **condition** if: the gap has a clear likely-intended resolution consistent with surrounding rules; or it covers an edge case unlikely in typical operation but needing documentation.

### Detail Sections

After the status (and Conditions / Blocking Issues if present), include:

**Confirmed Correct** — rules and edge cases that are fully and unambiguously specified.

**Gaps / Ambiguities** — for each issue found:
- Location (file and rule/AC number)
- The specific scenario that is unspecified or ambiguous
- The most likely intended behaviour
- Recommended clarification wording

**Potential Contradictions** — pairs of rules that could conflict in specific scenarios, with a proposed resolution.
