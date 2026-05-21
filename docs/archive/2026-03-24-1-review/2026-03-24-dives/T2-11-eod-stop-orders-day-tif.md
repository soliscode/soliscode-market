# T2-11 Dive: EOD Stop Orders with Day TIF and TRIGGERED_PENDING Stops Not Addressed

**Review date:** 2026-03-24
**Tag:** T2-11
**Reviewers:** EOD (gaps 4, 5)
**Tier:** 2 — Resolve Before Feature Complete

## Issue Summary

Rule EOD-3's `CancelAll(Day)` scope table uses the phrase "resting orders" — which conventionally refers to orders in the CLOB book. Stop orders in the `StopList` (in `RESTING` / `PENDING_TRIGGER` state) are not CLOB book orders; they are in a separate data structure. The rule does not state whether Day-TIF stop orders in the StopList are included in `CancelAll(Day)`. Separately, stop orders in `TRIGGERED_PENDING` state (trigger condition met, synthetic sequencer command not yet confirmed) are in a liminal state — not in the stop list, not yet in the CLOB book — and their EOD treatment is completely unspecified.

---

## Detailed Explanation

### The two states that are unaddressed

**Feature 007** (Stop Order Trigger) defines three stop order states in the StopList:

| State | Meaning |
|-------|---------|
| `RESTING` | Awaiting trigger — in the StopList, not in the CLOB book |
| `TRIGGERED_PENDING` | Trigger condition met; synthetic MatchingCommand submitted to sequencer but not yet confirmed (applied from log) |
| `REMOVED` | Synthetic command applied or order cancelled |

**Gap 1 — RESTING Day stops:** Rule EOD-3's scope table says "All resting orders with `TimeInForce=Day`." The word "resting" is ambiguous. In CLOB terminology, "resting" means "in the order book." Stop orders in `RESTING` state are in the StopList, not the book. A strict reading of Rule EOD-3 excludes them from `CancelAll(Day)`. If they survive EOD they will trigger the next business day from a stale trigger price — potentially producing fills at a price the participant no longer intends.

**Gap 2 — TRIGGERED_PENDING Day stops:** This is the more complex case. A stop in `TRIGGERED_PENDING` state has:
- Already met its trigger condition (a fill crossed its stop price today)
- Already had a synthetic `MatchingCommand` submitted to the sequencer
- Not yet had that command applied from the sequencer log (the command is in the sequencer queue)

At EOD, when `CancelAll(Day)` is injected, the stop is not in the StopList (it advanced past `RESTING`) and not in the CLOB book (the synthetic command hasn't been applied yet). It is in a gap between the two data structures.

### Why the ordering analysis matters for TRIGGERED_PENDING

The sequencer assigns monotonic sequence numbers in submission order. When a stop triggers:
1. The matching thread calls `stopList.checkTriggers()`, which advances the stop to `TRIGGERED_PENDING` and submits a synthetic `MatchingCommand` to the sequencer injection API
2. The sequencer assigns sequence number `S` to this command
3. The EOD controller later injects `CancelAll(Day)` with sequence number `S+N`

Because the triggered stop's synthetic command (sequence `S`) precedes `CancelAll(Day)` (sequence `S+N`) in the sequencer log, the matching engine applies the stop's synthetic command first — the resulting market or limit order enters the CLOB book — and then `CancelAll(Day)` cancels it.

This means: **if the triggered stop's synthetic command reaches the sequencer before `CancelAll(Day)` is injected, the ordering guarantee holds and the order is cancelled correctly.** The Day-order cancellation happens via the book, not the stop list.

However, there is an edge case: if the EOD controller injects `CancelAll(Day)` at exactly the same instant as the matching thread submits the stop's synthetic command, there is a sequencer submission race. Depending on which call wins the sequencer injection lock, the order may or may not be cancelled. This race is not documented and the behavior is undefined.

### Why both gaps must be addressed in Rule EOD-3

Rule EOD-3 is the authoritative specification for EOD cancellation scope. Implementors reading only Rule EOD-3 have no guidance on:
1. Whether to sweep the StopList for Day-TIF orders
2. Whether to handle `TRIGGERED_PENDING` orders specially or rely on sequencer ordering

Leaving these as implementation-defined is a correctness risk: an implementor who does not sweep the StopList will silently carry Day stops to the next business day.

---

## How Similar Systems Handle It

### LSE / LSEG (MillenniumIT)
Day orders in all states — including stop list and triggered-but-not-yet-booked — are cancelled at session close. The clearing engine performs a sweep of both the active order book and the stop list when processing a Day-order expiry. `TRIGGERED_PENDING` states do not persist across session boundaries.

### CME Globex
Day orders (including Day stop orders) are cancelled at the daily settlement period regardless of trigger state. CME documents explicitly: "Day stop orders that have been triggered but not yet filled are cancelled at session close along with all other Day orders."

### NASDAQ (OUCH/ITCH)
Day stops are cancelled at the market close sweep. NASDAQ's system-of-record treats the stop list as part of the order lifecycle for TIF purposes: a Day stop that has not triggered by close is expired with the same `ExecType=Expired` as a resting Day limit order.

### NYSE (Pillar)
Day stop orders that have not triggered by the end of the Regular Trading Hours session are cancelled. NYSE's rule documentation specifically addresses stop orders in TIF=Day context.

### General principle
Every major venue treats Day TIF as: "the order — regardless of which data structure currently holds it — expires at end of day." The stop list is an implementation artifact; from a regulatory and client perspective, the Day TIF governs the order's lifetime.

---

## Recommendation

### Two explicit additions to Rule EOD-3

**Addition 1 — Stop list scope:** State explicitly that `CancelAll(Day)` includes stop list orders.

Add to Rule EOD-3 after the scope table:

> **Stop list inclusion:** `CancelAll(Day)` includes stop list orders in `RESTING` (`PENDING_TRIGGER`) state with the applicable `TimeInForce` values. A Day-TIF stop order that has not triggered by cut time is cancelled from the stop list; the participant receives `ExecutionReport` (35=8, `ExecType=4 Cancelled`, `Text="Day stop order cancelled at EOD"`). This is consistent with the principle that `TimeInForce=Day` governs the order's lifetime regardless of which data structure holds it.

**Addition 2 — TRIGGERED_PENDING treatment:** Document the sequencer-ordering guarantee and the edge case.

Add to Rule EOD-3 after the stop list inclusion note:

> **TRIGGERED_PENDING stops at EOD:** A stop order in `TRIGGERED_PENDING` state has submitted its synthetic `MatchingCommand` to the sequencer before `CancelAll(Day)` is injected. Because the sequencer assigns monotonic sequence numbers in submission order, the triggered stop's command (sequence `S`) precedes `CancelAll(Day)` (sequence `S+N`) in the log. The matching engine applies the triggered stop's command first — the resulting market or limit order enters the CLOB book — and `CancelAll(Day)` then cancels it as a Day book order. No special handling for `TRIGGERED_PENDING` is required beyond ensuring the injection of `CancelAll(Day)` uses the same sequencer injection path (which is already the case per Rule EOD-3). **Race condition exclusion:** the sequencer injection lock prevents concurrent submission of the triggered stop command and `CancelAll(Day)` within a single JVM; in Topology B/C where the matching process and EOD controller are separate processes, the sequencer serializes them at the injection API boundary.

### New acceptance criteria

**AC-EOD-28:** Day-TIF stop order in `RESTING` state at EOD cut time is cancelled by `CancelAll(Day)`; participant receives `ExecutionReport(ExecType=4 Cancelled, Text="Day stop order cancelled at EOD")`; stop is removed from the StopList.

**AC-EOD-29:** `TRIGGERED_PENDING` Day stop at EOD cut time: the stop's synthetic command sequence number is lower than `CancelAll(Day)`'s sequence number; the resulting book order (market or limit) is cancelled by `CancelAll(Day)`; participant receives `ExecutionReport(ExecType=4 Cancelled)` for the triggered order; no duplicate cancellation events.

---

## Summary of Recommended Changes

| Document | Location | Change |
|----------|----------|--------|
| `requirements.md` | Rule EOD-3, after scope table | Add stop list inclusion paragraph |
| `requirements.md` | Rule EOD-3, after stop list inclusion | Add TRIGGERED_PENDING treatment paragraph |
| `requirements.md` | Acceptance Criteria | Add AC-EOD-28 (RESTING Day stop cancelled) and AC-EOD-29 (TRIGGERED_PENDING ordering guarantee) |
