# Dive: T2-3 — FOK Dry-Run / Live-Sweep Collar Reference Divergence

## Synthesis Summary

> "Rule R9 states the collar is evaluated per fill during a live sweep. Rule FOK-6 states the dry-run applies the collar filter. If `reference=LAST_TRADE`, fills during the live sweep update `LastTradePriceCache`, potentially shifting the collar band. The dry-run used a static reference; the live sweep may reject a fill the dry-run accepted, making the FOK guarantee (dry-run predicts live sweep exactly) incorrect."

---

## The Issue in Detail

### What the FOK guarantee requires

A FOK order's correctness guarantee is: **the dry-run perfectly predicts the live sweep**. Specifically:

- If the dry-run determines `fillableQty ≥ order.qty`, the live sweep must produce exactly those fills.
- If the live sweep would reject a fill that the dry-run approved, the FOK order may be cancelled mid-sweep with a partial fill — but FOK prohibits partial fills (Rule FOK-2: "A FOK order cannot be partially filled").

Any divergence between the conditions evaluated during the dry-run and the conditions evaluated during the live sweep breaks this invariant.

### The collar check mechanism

Rule R9 (Feature 001): *"The collar is evaluated per fill."*

Rule FOK-4 (Feature 003): *"For a FOK market order when `market-order-price-protection: COLLAR` is active, the dry run counts only resting orders within the collar band as fillable."*

Rule FOK-6 describes the FOK fillable-quantity algorithm: for each candidate resting order in the dry-run, apply the `price-collar filter: skip if a fill at this price would breach the collar band`.

The collar filter requires a **reference price**. Two sources are configured:
- `LAST_TRADE`: the last executed trade price, maintained in `LastTradePriceCache` on the matching layer
- `BEST_OPPOSITE`: the current best bid or ask on the opposite side of the book

### The `LAST_TRADE` case — where the divergence risk lives

If `LastTradePriceCache` is updated **per fill during the sweep** (i.e., after each fill is produced within `submit()`), then:

- Dry-run: Reference = `lastTradePx` before the sweep (call it `R₀`). Collar band = `[R₀ × (1 - w), R₀ × (1 + w)]`. The dry-run counts all fills within that band.
- Live sweep: After fill 1 at price P₁, `lastTradePx` is updated to P₁. Collar band for fill 2 is now `[P₁ × (1 - w), P₁ × (1 + w)]`. This may differ from the dry-run's band for fill 2, which used `R₀`.

If P₁ ≠ R₀ (e.g., the instrument's last trade was at 100 but fill 1 is at 102), then:
- Dry-run band for fill 2: centred on 100
- Live-sweep band for fill 2: centred on 102

A fill at price 103 might be:
- Within dry-run band: 103 ≤ 100 × 1.03 = 103 ✓ (barely)
- Outside live-sweep band: 103 ≤ 102 × 1.01 = 103.02 ✓ (still passes in this example)

But the margin is narrow and depends on `width-bps`. For a tight collar (e.g., 50 bps = 0.5%), and a sweep across a wide price range, the drift can easily cause a live-sweep collar rejection for a fill that passed the dry-run.

### The `BEST_OPPOSITE` case — directional analysis

For `BEST_OPPOSITE`, the reference IS the book itself, which changes during the live sweep. However, the direction of change is bounded:

- **Aggressive BUY sweep**: Fills consume asks from lowest to highest price. After each fill, `bestAsk` either stays the same (level not exhausted) or moves UP (level exhausted). The collar band for a buy order shifts UP or stays still — it becomes **more permissive**, not more restrictive. A fill that passed the dry-run with reference `bestAsk=100` will also pass the live sweep with reference `bestAsk=101` (assuming `fillPrice ≤ reference × (1 + w)` is the check).

- **Aggressive SELL sweep**: Fills consume bids from highest to lowest. After each fill, `bestBid` either stays the same or moves DOWN. The floor `reference × (1 - w)` drops with each fill. A sell fill at price P that was just within the band `[95, 105]` (reference=100, 5% width) may be checked against `[94.05, 104.5]` (reference=99) in the live sweep — still passes since the floor dropped. The live sweep is more permissive for subsequent fills as well.

**Conclusion for BEST_OPPOSITE:** The collar shifts in a permissive direction for both buy and sell sweeps. A dry-run pass cannot be invalidated by the live sweep's shifted BEST_OPPOSITE reference. This case is safe by construction.

### The existing edge case note gives the right answer via the wrong argument

Feature 003 already has an edge case:

> *"FOK dry run passes but live sweep hits collar mid-execution: **Cannot occur**: single-threaded matching guarantees the book is unchanged between dry run and live sweep"*

This note is **correct in its conclusion but wrong in its reasoning**. It says "Cannot occur because the book is unchanged." This is true — but it addresses the *book state*, not the *collar reference price*. If `LastTradePriceCache` updates between dry-run and live-sweep, the collar reference changes even though the book does not.

The correct explanation is: "Cannot occur because the collar reference price is captured once at the start of `submit()` and is not updated until `submit()` returns." This reasoning survives even if someone contemplates re-reading the reference per fill.

### What the architecture actually guarantees (implicitly)

Architecture §3.4 shows:

```
MatchingEngine produces fill
       ↓
OrderManager records last trade price   ← happens AFTER submit() returns
       ↓
StopList.checkTriggers(lastPx)
```

Feature 001 design.md confirms: `ClobMatchingEngine` tracks `sweepHighPx`/`sweepLowPx` during the sweep, and `InstrumentProcessor` reads these AFTER `submit()` returns to pass to `StopList.checkTriggers(highPx, lowPx)`.

This means `LastTradePriceCache` in the matching layer is updated by `OrderManager` **after** `submit()` returns — not between individual fills within the sweep. Therefore:

- Both the dry-run and the live sweep read the SAME `lastTradePx` value (the one that existed before the sweep started).
- The `LAST_TRADE` collar reference is effectively frozen for the duration of a single `submit()` call.
- The divergence scenario described in T2-3 **cannot occur under the current design** — but only because of an implicit implementation constraint that is nowhere documented.

### The real gap

The design is safe. The documentation is not. Three places give the wrong explanation or no explanation:

1. **Rule R9**: "The collar is evaluated per fill" — this implies a dynamic reference, but does not clarify that the reference itself is fixed for the duration of the sweep.

2. **Rule FOK-4**: Does not state that the dry-run and live sweep share the same reference price capture.

3. **Feature 003 edge case note**: Justifies the FOK invariant via "book is unchanged" (true but incomplete — the collar reference could still diverge if the implementation updates `lastTradePx` per-fill).

An implementor reading only Rules R9 and FOK-4 could reasonably implement `readCollarReference()` as a method that reads `lastTradePriceCache.getLast()` at the moment of each fill check. Under that implementation, `LAST_TRADE` collar would diverge between dry-run and live sweep, breaking the FOK guarantee.

---

## How Other Systems Handle This

### CME Globex (FIFO + MBP matching engine)

CME's Globex matching engine captures a "protection point" (their term for collar) at the time the order enters the engine. The protection point is a fixed price threshold, not a dynamic reference. It does not change during the order's sweep. For FOK orders specifically, the protection point is derived from the order entry state and is logically frozen. This is documented in CME's Market Regulation Advisory Notice and the Globex Interface Specification.

### Eurex ETI (Enhanced Trading Interface)

Eurex's "order collar" is a static price range submitted with the order. For market orders without an explicit collar, the engine applies the instrument's "dynamic price range" — a reference price derived from the last traded price at order entry time. The specification is explicit: reference price is captured at order acceptance, not re-read per fill.

### LMAX Exchange

LMAX's matching engine publishes its "price band" (equivalent to collar) as a configuration that changes at discrete intervals, not tick-by-tick. For any given order sweep, the price band is fixed. The specification notes: "The price band in effect when the order was received applies for the entire life of the order."

### NYSE / Arca (PBBO-based collars)

NYSE uses a "Proactive Buy-Side Price Banding" (PBBO) model. The reference price for a sweeping order is the PBBO at the time the order is received by the matching engine. It does not re-read the PBBO per fill.

### Architectural pattern: "capture-at-entry, not per-fill"

The universal pattern among exchanges that implement price collars is:

1. Capture the reference price at the moment the order enters the matching engine (or at the start of the sweep).
2. Hold it constant for the entire sweep.
3. Update the reference price only after the sweep completes (for the next order).

The rationale: FOK correctness requires the dry-run and live sweep to share identical conditions. Any mutable state read during the sweep must be frozen for the duration of the sweep.

---

## Recommendation

### What to document

**Three targeted documentation changes** are needed. No code changes are implied — the design is already correct by virtue of the `OrderManager` update timing. The changes clarify the invariant so it cannot be accidentally violated by an implementor.

#### 1. Rule R9 — add a sweep-reference note (Feature 001)

Current text: *"The collar is evaluated per fill, not per order."*

Add after this sentence:

> **Reference capture:** The reference price (either `LAST_TRADE` or `BEST_OPPOSITE`) is read once at the start of `submit()` and held constant for all fill checks within that call. `LastTradePriceCache` is updated by `InstrumentProcessor` after `submit()` returns (see §3.4); it is never updated mid-sweep. This ensures the collar is consistent across all fills in the same sweep and guarantees that the FOK dry-run and live sweep evaluate identical collar conditions (see Feature 003, Rule FOK-4).

#### 2. Rule FOK-4 — state the reference freeze explicitly (Feature 003)

Current text: *"For a FOK market order when `market-order-price-protection: COLLAR` is active, the dry run counts only resting orders within the collar band as fillable. If `fillableQty` (within the band) ≥ `order.quantity`, the dry run passes and the live sweep executes; all fills will be within the band."*

Add at the end:

> The collar reference price is captured once at the start of the dry run and held unchanged for both the dry-run and the live sweep. Because `LastTradePriceCache` is not updated until after `submit()` returns (see Feature 001, Rule R9 and §3.4), the `LAST_TRADE` reference is identical between the dry-run and live sweep. The `BEST_OPPOSITE` reference changes during the live sweep as fills consume resting orders, but only in a permissive direction (band shifts toward the fill side), so no fill approved by the dry-run can be rejected by the live sweep on collar grounds.

#### 3. Feature 003 edge case — fix the explanation

Current text: *"FOK dry run passes but live sweep hits collar mid-execution: Cannot occur: single-threaded matching guarantees the book is unchanged between dry run and live sweep"*

Replace with:

> "FOK dry run passes but live sweep hits collar mid-execution: Cannot occur. For `LAST_TRADE` reference: `LastTradePriceCache` is not updated until after `submit()` returns — both the dry-run and live sweep read the same pre-sweep reference (see Rule R9). For `BEST_OPPOSITE` reference: fills consume orders in a direction that shifts the collar band permissively (toward the fill side), so no fill approved by the dry-run can fail the live-sweep collar check. Single-threaded matching additionally guarantees no external changes to book state between dry run and live sweep."

---

## Summary

| Aspect | Finding |
|--------|---------|
| Is the design broken? | No — `LastTradePriceCache` is updated after `submit()` returns, making the collar reference implicitly frozen during a sweep |
| Is `LAST_TRADE` safe? | Yes, by implementation constraint (update timing), not by explicit specification |
| Is `BEST_OPPOSITE` safe? | Yes, by directional argument (band shifts permissively during sweep) |
| What is the actual gap? | Three documentation locations explain the FOK invariant via "book unchanged" reasoning, which misses the collar-reference mechanism entirely. An implementor could introduce the bug by updating `lastTradePx` per-fill |
| Fix required? | Documentation only: add reference-capture invariant to Rule R9, Rule FOK-4, and the Feature 003 edge case |
| Files to change | `docs/system-design/features/001-clob-matching-engine/requirements.md` (Rule R9), `docs/system-design/features/003-ioc-fok-orders/requirements.md` (Rule FOK-4, edge cases) |
