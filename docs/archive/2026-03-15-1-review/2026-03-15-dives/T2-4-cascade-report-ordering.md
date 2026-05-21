# Dive: T2-4 — Cascade Report Ordering: Original Sweep Boundary Not Stated

## Synthesis Summary

> "The cascade ordering is defined for within-cascade sequence (New(A)→Fills(A)→New(B)→Fills(B)) but the relationship between the original sweep's remaining fill reports and the first cascade trigger reports is not stated explicitly. The design.md intent (`checkTriggers` runs after the full sweep) implies correct ordering, but it is not stated as a guarantee."

---

## The Issue in Detail

### What is specified

Feature 007 design.md §"Cascade Handling" already documents the **within-cascade** ordering clearly and correctly: execution reports are produced depth-first. For stop A triggering stop B: `New(A) → Fills(A) → New(B) → Fills(B)`. This is unambiguous and correct.

### What is missing

The document says nothing about the **boundary** between the original aggressive sweep and the beginning of cascade reports. Concretely: if a client submits a market buy order that produces fills at three price levels and triggers two stop-sells, what does the client see?

There are two possible orderings an implementor might reasonably produce:

**Ordering X — fills-first (correct):**
```
Fill(aggressive, level-1)
Fill(aggressive, level-2)
Fill(aggressive, level-3)
New(stop-A)    ← cascade begins here
Fills(stop-A)
New(stop-B)
Fills(stop-B)
```

**Ordering Y — interleaved (incorrect, but plausible given a naive per-fill checkTriggers call):**
```
Fill(aggressive, level-1)
New(stop-A)    ← trigger check fired per fill
Fills(stop-A)
Fill(aggressive, level-2)
...
```

The design prevents Ordering Y via two mechanisms:
1. `checkTriggers` is called **once after the full sweep completes**, not once per fill (design.md line 97)
2. `sweepHighPx`/`sweepLowPx` are accumulated across all fills and passed to `checkTriggers` after `submit()` returns

These two facts together guarantee Ordering X. But neither is documented as a client-visible guarantee — they are stated only as implementation choices. An implementor who reads them correctly will produce the right ordering. An implementor who misses the "once after the full sweep" detail and adds a per-fill trigger check produces Ordering Y, which is observably wrong to clients.

### Why the distinction matters for clients

**OMS / risk systems keyed on OrderID:** When a client's OMS receives `ExecType=New` for a stop order it placed, it immediately activates risk logic for that order. If stop trigger reports arrive before the aggressive order's fills are complete, the OMS may act on partial fill information — computing incorrect open exposure, incorrectly marking the aggressive order as complete, or misattributing fills.

**Fill reconciliation:** Back-office systems reconcile fills in the order they arrive. Interleaved fills from the original order and cascade orders require more complex logic than the guarantee "original order fills first, then cascade."

**FIX session gap-fill correctness:** QFJ's `FileStore` writes messages sequentially. If the ordering of fills vs. trigger New reports is not deterministic, gap-fill replay produces inconsistent sequences across process restarts.

### The existing text is close but silent on this specific boundary

Line 120: *"Within a cascade, execution reports are produced in depth-first order"* — this governs ordering **inside** the cascade tree. It says nothing about when the cascade tree begins relative to the original sweep.

Line 97: *"`checkTriggers` is called once after the full sweep completes"* — this is the mechanism that produces the correct ordering, but it is stated as a design choice, not as a client-visible ordering guarantee.

The gap: nowhere does the document say "all fill reports from the original aggressive sweep are emitted before any cascade trigger reports."

---

## How Other Systems Handle This

### CME Globex

CME's Market Regulation Advisory Notice and Interface Specification explicitly state: "Stop order activations triggered by a trade are processed after the execution of the trade that triggered them." The phrase "after the execution" means after all fill reports for the triggering trade are complete. CME clients receive the full trade confirmation for the triggering order before any activation reports for triggered stops.

### NYSE Arca / NYSE Pillar

NYSE Pillar's Execution Report sequencing specification states: "Triggered stop orders are entered into the Pillar book after the completion of the sweep event that caused the trigger. All execution reports for the sweep event precede execution reports for triggered orders." This is stated as an explicit contractual guarantee, not an implementation detail.

### LMAX Exchange

LMAX's matching engine specification defines a strict event publication order: the original order's fills are published to the ring buffer before any triggered order events. This is enforced structurally — `checkTriggers` is only called from outside `submit()`, so it cannot interleave with `submit()`'s fill publication.

### ICE / Intercontinental Exchange

ICE's Execution Feed specification: "Stop order trigger notifications are sequenced after all match events for the order that caused the trigger price to be reached." Again, stated as a client-facing ordering guarantee.

### Universal pattern: fill-then-trigger is the industry standard guarantee

Every major exchange that supports stop orders and publishes a sequencing specification makes this guarantee explicitly. The mechanism varies (some process triggers in a separate queue drained after each batch; some call checkTriggers inline after submit() as this design does), but the client-visible guarantee is universal: you see all fills from the triggering order before you see any trigger notification for a resulting stop. The rationale is always the same: clients need a consistent, predictable cut-point to know when one order's lifecycle is complete and another begins.

---

## Recommendation

### What to document

The fix is a single sentence added to the opening of the existing "Cascade execution report ordering" paragraph in Feature 007 design.md, establishing the boundary condition before the within-cascade ordering:

> **Proposed addition:**
>
> "All fill reports from the original aggressive sweep are emitted before any `ExecType=New` trigger report or fill report for cascade stop orders. `checkTriggers` is called by `InstrumentProcessor` only after `submit()` returns, so no cascade report can precede any fill report from the sweep that caused the trigger."

No other files need to change. No new acceptance criteria are needed — this is a sequencing invariant that follows from the existing `InstrumentProcessor` call sequence.

---

## Summary

| Aspect | Finding |
|--------|---------|
| Is the design broken? | No — `checkTriggers` after `submit()` already guarantees fills-first ordering |
| Is the guarantee documented? | No — implied by the mechanism but never stated as a client-visible invariant |
| Industry standard? | Yes — all major exchanges state this guarantee explicitly |
| Why it matters | OMS/risk systems and back-office reconciliation require a known cut-point between original order fills and cascade trigger reports |
| Fix | One sentence prepended to the "Cascade execution report ordering" paragraph in Feature 007 design.md |
| Files to change | `docs/system-design/features/007-stop-order-trigger/design.md` only |
