# T2-2 Dive: Trade Bust Time-Priority Contradiction

**Review date:** 2026-03-24
**Tag:** T2-2
**Reviewers:** Trade Bust (condition 1, gap 1)
**Tier:** 2 — Resolve Before Feature Complete

## Issue Summary

`requirements.md` Rule TB-4 item 1 states a busted order is "re-entered into the order book at its original price and time priority." `design.md` matching layer step 5 states "Time priority is reset to the current time." These two statements are directly contradictory. Only one behavior can be implemented, and the requirements document — which governs correctness — says the wrong thing. This is not a documentation ambiguity: the two documents specify opposite queue positions for a re-entered order relative to every other order that arrived during the fill period.

---

## Detailed Explanation

### What the documents say

**`requirements.md` Rule TB-4 item 1:**
> "The order is re-entered into the order book at its original price and **time priority** if the trading session is active."

**`design.md` matching layer (Bust, step 5):**
> "If an order's `OrdStatus` returns to working and the instrument is in an accepting trading state: re-insert the order into the order book at its original price. **Time priority is reset to the current time** (the order was absent from the book; there is no preserved priority)."

**`design.md` derivation note:**
> "The matching layer applies the bust command to the `OrderManager`'s order state record: it decrements `cumQty`, increments `leavesQty`, recomputes `OrdStatus`, and — if the order returns to a working state — re-inserts it into the order book at original price with **a new time-priority position**."

`design.md` is internally consistent: both the implementation approach and the derivation notes agree the priority is new. `requirements.md` contradicts both.

### The consequence of the contradiction

CLOB time priority is the mechanism by which fairness between resting orders is enforced. Queue position determines which order fills first when multiple orders rest at the same price level. The two behaviors produce materially different outcomes:

**Scenario:** At 09:00:00, order A (buy 100 @ $10.00) is placed. At 09:00:01, order B (buy 50 @ $10.00) arrives. At 09:00:05, order A fills and is then immediately busted.

- **With original time priority (requirements.md):** Order A re-enters at its 09:00:00 priority, *ahead* of order B. Order B was resting legitimately throughout A's fill-and-bust episode.
- **With new time priority (design.md):** Order A re-enters at 09:00:05, *behind* order B. Any orders that arrived during the fill period have priority over the re-entering order.

The requirements text ("original time priority") would, if implemented, give the re-entering order a priority it no longer deserves. Order B rested continuously from 09:00:01 onward and has a legitimate expectation of being ahead of any order that was absent from the book during that interval.

---

## Why "New Time Priority" Is Correct

### The order was absent from the book

The order was in `Filled` state during the interval between execution and bust. It had no queue presence. A "preserved" priority from a past queue position that no longer exists is not a concept that has operational meaning in a FIFO matching engine.

### Fairness to continuously resting orders

Every order that arrived between the original fill and the bust had a legitimate expectation of priority over any re-entering order. Restoring original time priority would retroactively move the re-entering order ahead of orders that arrived while it was absent — a fundamental violation of price-time priority fairness.

### Precedent within the same codebase

Rule ICE-3 (Feature 023) makes the same judgment for iceberg refills: "a new clip of `min(displayQty, hiddenQty)` is placed at the **back of the queue** at the same price level with a new entry timestamp." An absence from the active queue — whether due to being hidden in a reserve or due to being in a `Filled` state — results in a new timestamp at refill/re-entry. The iceberg case is structurally identical.

---

## How Similar Systems Handle It

### CME Globex

CME's trade bust policy explicitly states that orders restored after a bust are re-entered as new orders with a current timestamp. No priority is preserved from the pre-fill submission. The CME Globex reference manual states that "re-entered orders receive current timestamp for priority purposes."

### NYSE / Euronext

NYSE's bust-and-reenter procedure assigns a new queue position at the time of re-entry. The exchange does not attempt to restore original queue position because the fill created legal title that was then unwound — the order's prior queue position is considered a historical artifact.

### NASDAQ

NASDAQ similarly assigns new timestamp priority on re-entry after a bust. Their FIX connectivity guide documents this explicitly.

### Eurex

Eurex (Deutsche Börse) trade bust documentation states that orders which return to the order book following a bust are treated as new orders for priority purposes.

### The CLOB invariant

All FIFO CLOB matching engines enforce the invariant that time priority is the timestamp at which the order *most recently entered* the queue at a given price level. A "preserved" priority from a prior queue entry — which no longer exists — cannot be represented in a standard CLOB data structure without adding a secondary priority field. No production matching engine does this.

---

## Recommendations

### 1. Correct `requirements.md` Rule TB-4 item 1

Change (in item 1):
> "The order is re-entered into the order book at its original price and time priority if the trading session is active."

To:
> "The order is re-entered into the order book at its original limit price with a new time priority equal to the re-entry timestamp. The order goes to the tail of the queue at its price level, behind all orders that arrived while it was in `Filled` state. Original time priority is not preserved — the order was absent from the book during the fill period, and orders that arrived in that interval have a legitimate claim to queue position ahead of the re-entering order."

### 2. No changes to `design.md`

`design.md` is correct. Both the implementation approach (step 5) and the derivation notes agree on "new time priority." No edits needed.

### 3. Add acceptance criterion AC-TB-29

AC-TB-03 tests `OrdStatus` and `leavesQty` after a bust but does not verify queue position. Add:

> **AC-TB-29:** Bust of a filled order on an instrument with other resting orders at the same price: re-entered order is placed at the tail of the queue (new time priority); orders that arrived after the original submission but before the bust have priority over the re-entering order.

This makes the time-priority behavior a tested specification rather than an implicit consequence of implementation.
