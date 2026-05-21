# T2-1 Dive: FOK Dry-Run Does Not Simulate Iceberg Refills

**Review date:** 2026-03-24
**Tag:** T2-1
**Reviewers:** Matching (condition 4, gap 1)
**Tier:** 2 — Resolve Before Feature Complete

## Issue Summary

A FOK order's dry-run traversal counts only the *currently displayed* quantity of each resting iceberg order. It does not simulate the mid-sweep refill that would occur during a live sweep. As a result, a FOK that could be fully satisfied through iceberg refills will be rejected by the dry-run, even though the same order would fill completely if it were executed as a live sweep. This behavioral consequence is not documented anywhere in Feature 003 or Feature 023.

---

## Detailed Explanation

### How the dry-run works (Rule FOK-6)

The FOK dry-run iterates the opposite-side book in price-time priority order and accumulates `fillableQty` by summing `min(candidate.leavesQty, incoming.remainingUnfilled)` for each candidate that passes price, collar, and SMP filters. It stops early when `fillableQty ≥ order.quantity`. Rule FOK-1 guarantees that the book state seen during the dry-run is identical to what the live sweep will see, because matching is single-threaded per instrument.

### How iceberg orders work in the live sweep (Rule ICE-3)

Only the displayed clip participates in matching (ICE-08). When the displayed clip is fully consumed mid-sweep, a refill occurs atomically within the same `submit()` call: a new clip of `min(displayQty, hiddenQty)` is placed at the tail of the price level (ICE-10, ICE-12). If the aggressive order still has `leavesQty` and the price still crosses, the newly refilled clip is immediately eligible as the next candidate. Multiple refills can occur in a single `submit()` — AC-ICE-04 explicitly tests "large aggressive order sweeps through displayed clip and multiple refills in one `submit()` call."

### The gap

The dry-run is a read-only traversal; it does not execute fills and therefore does not trigger refills. When the dry-run visits an iceberg order, it sees only the `leavesQty` of the displayed clip — not the hidden reserve. The hidden reserve is structurally invisible to the dry-run because it is not a separate resting order with its own `OrderEntry`; it is an internal field of the same `OrderState`.

**Concrete scenario (from matching reviewer Gap 1):**
- FOK buy order, `qty = 100`
- Book has one iceberg ask: `displayQty = 10`, `hiddenQty = 200`, price crosses
- Dry-run: sees 10 units; `fillableQty = 10 < 100`; dry-run fails; FOK cancelled
- If executed as a live sweep: displayed clip consumed → 10 refills of 10 → total 100 units filled; FOK would succeed

The rejection is not a bug — it is a consequence of the dry-run design. But it is a **silent behavioral consequence**: neither Feature 003 nor Feature 023 tells implementors, operators, or client documentation writers that this interaction exists.

---

## How Similar Systems Handle It

### CME Globex

CME's FOK ("FAK with minimum quantity = full order size") dry-run counts only visible quantities. CME's market data publishes iceberg orders with visible quantity only; the dry-run is based on the same view the market data layer presents. CME's FIX connectivity documentation explicitly states: "Iceberg (reserve) quantity is not included in the FAK/FOK fillability check." This is a deliberate design boundary with documented operator implications.

### NASDAQ TotalView / OUCH

NASDAQ's reserve orders (analogous to icebergs) expose only displayed quantity in the order book. Their IOC/FOK dry-run is book-based; reserve quantity is not visible to the dry-run. The NASDAQ TotalView specification states that reserve orders show only displayed shares in the book.

### NYSE Arca

NYSE Arca uses a "check-then-execute" model for FOK. The check is against the displayed book only. Reserve/iceberg quantity is not counted in the check. This is documented in the NYSE Arca order type reference.

### Eurex

Eurex supports iceberg orders ("Iceberg-Max") and IOC/FOK combinations. Their system documentation explicitly excludes iceberg reserve quantity from FOK feasibility checks, stating: "FOK orders are evaluated against the visible order book only."

### Industry consensus

Across all major exchanges, the FOK dry-run (or pre-check) is performed against the *visible* book only. Simulating refills would require the dry-run to execute fills (making it a "speculative live sweep"), which undermines the purpose of the dry-run as a read-only feasibility check. The universal convention is: **FOK cannot rely on iceberg reserve quantity**. This is, however, consistently documented in connectivity guides and order type specifications — which is precisely what is missing here.

---

## Why Not Simulate Refills?

It is worth understanding why simulating refills in the dry-run would be problematic:

1. **The dry-run is a read-only computation.** Simulating refills would require tracking state mutations (clip consumed, hidden qty decremented, new clip at tail) without committing them. This would require either a full copy of affected `OrderState` objects or a complex undo log — significantly more complex than the current stateless traversal.

2. **Allocation-free constraint (NFR N-10).** The FOK dry-run runs on the matching thread. Allocating temporary objects to simulate refill state would violate the allocation-free hot path requirement. The existing dry-run is zero-allocation (only integer arithmetic on immutable `leavesQty` values).

3. **Refill puts the new clip at the tail.** Even if refills were simulated, after refill the new clip goes to the *tail* of the price level. Other orders already queued at the same price ahead of the refilled clip would be matched first. Simulating the exact fill sequence across multiple refills would require replicating the full sweep-with-refill loop, making the dry-run as expensive as the live sweep.

4. **Simulated refills = live sweep.** If the dry-run simulates all refills, it becomes equivalent to a speculative live sweep — and the entire point of a dry-run is to avoid that. The simpler, correct model is: the dry-run counts visible liquidity only.

The current design choice (count only displayed) is correct. The gap is documentation only.

---

## Recommendations

No behavioral change is needed. The required action is documentation in two feature files.

### Feature 003 (FOK Orders)

**Add to Rule FOK-6 (Fillable Quantity Definition), after step 2:**

> **Iceberg orders:** The `leavesQty` of a candidate resting iceberg order is the currently displayed clip only. The hidden reserve is not included in `fillableQty`. The FOK dry-run does not simulate iceberg refills — doing so would require state mutations that violate the read-only and allocation-free constraints of the dry-run. As a consequence, a FOK order may be rejected by the dry-run even though sufficient total iceberg quantity exists at crossing prices; a live sweep of the same order would fill completely through sequential refills.

**Add to Edge Cases:**

> - FOK against a single iceberg with `displayQty=10, hiddenQty=200, qty=100`: dry-run computes `fillableQty=10 < 100`; FOK cancelled. The hidden reserve is invisible to the dry-run. This is the intended behavior — FOK relies only on committed visible liquidity.

**Add to Acceptance Criteria:**

| AC-FOK-16 | FOK against iceberg where `displayQty=10, hiddenQty=200, qty=100`: dry-run sees only 10 visible units; FOK cancelled with `ExecType=Cancelled`; hidden reserve not counted | Unit |

### Feature 023 (Iceberg Orders)

**Add to Edge Cases:**

> - FOK order against iceberg: A FOK order's dry-run counts only the iceberg's currently displayed clip. The hidden reserve does not contribute to the FOK fillability check. A FOK order whose required quantity exceeds the total visible book liquidity (even if iceberg hidden reserves would cover it through refills) will be rejected. This is an accepted trade-off between dry-run simplicity/allocation-free compliance and complete liquidity awareness. See Feature 003 Rule FOK-6.

---

## What NOT to Change

- The dry-run algorithm is correct. The "count displayed only" behavior is allocator-safe and consistent with industry convention.
- Do not add a "simulate refills" mode — complexity and allocation implications make this impractical on the hot path.
- Rule ICE-1 (ICE-03) already rejects iceberg+FOK combinations for the *incoming* FOK order itself. This is a separate, orthogonal constraint: the FOK order cannot carry iceberg parameters, but it is free to sweep against resting iceberg orders. The T2-1 issue concerns resting icebergs, not the FOK order's own parameters.
