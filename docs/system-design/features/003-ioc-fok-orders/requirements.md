# Feature 003 — IOC and FOK Orders: Requirements

> See [design.md](design.md) for design decisions and approach.

---

## Rules

### Rule IOC-1 — Sweep and Cancel

An IOC order undergoes the standard multi-level sweep. When the sweep terminates — for any reason — any remaining `leavesQty` is immediately cancelled by the engine. No residual ever enters the book.

Termination reasons: book exhausted, limit price no longer crosses best resting price, or SMP action cancels the incoming order.

### Rule IOC-2 — Interaction with Market Order No-Liquidity Config

`market.matching.market-order-no-liquidity` governs resting market orders. An IOC **market** order never rests, so the `HOLD` mode does not apply to it.

| `market-order-no-liquidity` setting | Behaviour for IOC Market Order |
|-------------------------------------|-------------------------------|
| `CANCEL` | Sweep produces zero fills; residual cancelled |
| `HOLD` | IOC overrides HOLD; residual is cancelled (IOC semantics take precedence) |
| `REJECT_IF_EMPTY` | Order is rejected before entry when the book is completely empty at submission; emits `ExecType=Rejected` only — no `ExecType=New` is sent (see Rule IOC-5) |

**Limit order note:** `REJECT_IF_EMPTY` applies only to market orders. An IOC limit order is never subject to this check — if the book is empty or the limit price is non-marketable, the IOC limit order receives `ExecType=New` followed by `ExecType=Cancelled` (zero fills). Limit orders are not affected by the `market-order-no-liquidity` setting.

### Rule IOC-3 — Interaction with Price Protection Collar

The price-protection collar applies to IOC market orders identically to plain market orders: fills within the band proceed normally; when a fill would breach the band, the sweep halts and the remainder is cancelled. A single `ExecType=Cancelled` report covers both the collar halt and the IOC residual cancellation. The cancellation report carries: `CumQty` = total filled quantity across all fills in the sweep to date; `LeavesQty` = original `OrderQty` − `CumQty`; `OrdStatus=Cancelled`.

### Rule IOC-4 — SMP Interaction

SMP fires during the live sweep. IOC does not alter SMP behaviour:

- `CANCEL_AGGRESSIVE`: the IOC order is cancelled at the point SMP fires; fills produced before the SMP-triggering resting order are kept
- `CANCEL_RESTING`: the resting same-account order is cancelled; the IOC sweep continues to the next eligible resting order. **Note:** this produces two separate `ExecType=Cancelled` reports for two different `OrderID`s — one for the SMP-cancelled resting order, and one for the IOC residual (if any remains after the sweep). These are distinct orders; the two reports are not duplicates.
- `CANCEL_BOTH`: both orders cancelled at the SMP-triggering point; fills before that point are kept

In all cases the IOC residual (if any) is cancelled after the sweep, producing the standard `ExecType=Cancelled` report.

### Rule IOC-5 — Execution Report Sequence

An IOC order begins with `ExecType=New, OrdStatus=New` before any matching attempt, **except when rejected by `REJECT_IF_EMPTY`** (see Rule IOC-2), in which case only `ExecType=Rejected` is emitted with no preceding `ExecType=New`.

| Outcome | Report sequence |
|---------|----------------|
| REJECT_IF_EMPTY (book completely empty at submission) | Rejected (ExecType=Rejected, OrdStatus=Rejected; no preceding ExecType=New) |
| Zero fills (no crossable liquidity) | New → Cancelled (cumQty=0, leavesQty=original qty) |
| One or more fills, residual remains | New → Fill(s) → Cancelled (cumQty=filled, leavesQty=residual) |
| Fully filled (leavesQty reaches 0 during sweep) | New → Fill(s) → Filled (standard aggressive fill sequence) |

### Rule FOK-1 — Dry-Run Check

Before any fills are produced, a read-only dry-run traversal of the opposite book computes the **fillable quantity** (see Fillable Quantity Definition below). If `fillableQty ≥ order.quantity`, the engine proceeds with the live sweep. If `fillableQty < order.quantity`, the engine cancels the order immediately — no fills are produced.

The live sweep following a passed dry run uses the same traversal logic and produces exactly the fills counted during the dry run (the book cannot change between the dry run and live sweep because matching is single-threaded per instrument).

### Rule FOK-2 — Execution Report Sequence

| Outcome | Report sequence |
|---------|----------------|
| REJECT_IF_EMPTY (book completely empty at submission, pre-dry-run) | Rejected (ExecType=Rejected, OrdStatus=Rejected; no preceding ExecType=New) |
| Dry-run fails (insufficient fillable quantity) | New → Cancelled (cumQty=0, leavesQty=original qty) |
| Dry-run passes, fully filled | New → Fill(s) → Filled |

A FOK order cannot be partially filled; there is no "partial fill then cancel" path. When a FOK dry-run determines the order cannot fill completely, the order is cancelled with `ExecType=Cancelled` — never `ExecType=Rejected`. Rejection (`ExecType=Rejected`) is reserved for pre-trade validation failures before the order enters the matching layer.

### Rule FOK-3 — Interaction with Market Order No-Liquidity Config

`REJECT_IF_EMPTY` applies to FOK market orders: if the book is completely empty at submission, the order is rejected before the dry run. Otherwise, the dry run proceeds and `fillableQty` will be 0 (empty book), causing a normal FOK cancel.

`HOLD` does not apply to FOK (same rationale as IOC — a FOK never rests).

### Rule FOK-4 — Interaction with Price Protection Collar

For a FOK **market** order when `market-order-price-protection: COLLAR` is active, the dry run counts only resting orders within the collar band as fillable. If `fillableQty` (within the band) ≥ `order.quantity`, the dry run passes and the live sweep executes; all fills will be within the band. If `fillableQty` within the band < `order.quantity`, the dry run fails and the FOK is cancelled.

The collar reference price is captured once at the start of the dry run and held unchanged for both the dry-run and the live sweep. For `LAST_TRADE`: `LastTradePriceCache` is not updated until after `submit()` returns (see Feature 001, Rule R9 and architecture §3.4) — both passes read the same pre-sweep reference. For `BEST_OPPOSITE`: the reference does shift during the live sweep as resting orders are consumed, but only in a permissive direction (the band shifts toward the fill side), so no fill approved by the dry-run can be rejected by the live sweep on collar grounds.

### Rule FOK-5 — SMP Interaction

SMP is evaluated during the dry run:

| SMP mode | Dry-run treatment of a same-account resting order |
|----------|--------------------------------------------------|
| `NONE` | Counted normally |
| `CANCEL_AGGRESSIVE` | The FOK itself would be cancelled; treat as zero fillable quantity → dry run fails immediately |
| `CANCEL_RESTING` | Exclude the same-account resting order from fillable quantity; continue to next candidate |
| `CANCEL_BOTH` | The FOK itself would be cancelled; dry run fails immediately |

If the dry run passes under `CANCEL_RESTING`, the live sweep cancels those same-account resting orders and fills from other orders as expected.

### Rule FOK-6 — Fillable Quantity Definition

The **fillable quantity** computed in the FOK dry run is the maximum quantity that could be matched:

1. Iterate the opposite-side book in price-time priority order (best price first, FIFO within each level)
2. For each candidate resting order:
   - Apply limit-price filter: skip if price does not cross the incoming limit price (not applicable for market orders)
   - Apply price-collar filter: skip if a fill at this price would breach the collar band (only when `COLLAR` active and incoming is a market order)
   - Apply SMP filter per Rule FOK-5
   - If the order passes all filters, add `min(candidate.leavesQty, incoming.remainingUnfilled)` to `fillableQty`
3. Stop when `fillableQty ≥ order.quantity` (early exit) or eligible book is exhausted

**Traversal complexity:** FOK dry-run traversal complexity is O(levels × orders-per-level), bounded by `market.matching.max-price-levels-per-instrument`; worst case occurs when the FOK quantity equals the sum of all resting quantities at the best N levels.

**Live sweep authoritativeness:** The `leavesQty` of each candidate resting order recorded during the dry run is authoritative for the subsequent live sweep. Because matching is single-threaded per instrument, the book state cannot change between the dry run and the live sweep — the live sweep sees exactly the same resting orders at exactly the same quantities as the dry run did.

**Iceberg orders:** The `leavesQty` of a candidate resting iceberg order is the currently displayed clip only. The hidden reserve is not included in `fillableQty`. The FOK dry-run does not simulate iceberg refills — doing so would require state mutations that violate the read-only and allocation-free constraints of the dry-run (NFR N-10). As a consequence, a FOK order may be rejected by the dry-run even though sufficient total iceberg quantity exists at crossing prices; a live sweep of the same order would fill completely through sequential refills. This is an accepted trade-off and is consistent with CME, NASDAQ, NYSE Arca, and Eurex behavior. See also Feature 023 edge cases.

### Rule FOK-7 — Stop-IOC and Stop-FOK Rejection

`NewOrderSingle` messages combining `OrdType` = `Stop` (3) or `StopLimit` (4) with `TimeInForce` = `IOC` (3) or `FOK` (4) are rejected at the FIX session layer before any matching command is created. The FIX rejection uses `ExecutionReport` with `ExecType=Rejected, OrdStatus=Rejected` and `OrdRejReason=0` (Broker/Exchange Option), indicating an invalid order-type combination.

### Rule FOK-8 — Cancel/Replace of IOC and FOK

IOC and FOK orders are immediately resolved within the `submit()` call. By the time an `OrderCancelReplaceRequest` arrives, the order is already terminal. The session layer returns `OrderCancelReject` (CxlRejReason=0 "Too Late to Cancel").

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-IOC-01 | IOC limit buy fully crosses sufficient resting asks: ExecType=New then fill(s) then Filled; no Cancelled report | Unit |
| AC-IOC-02 | IOC limit buy partially fills (book runs out within limit price): ExecType=New, fill(s), then Cancelled with correct cumQty and leavesQty | Unit |
| AC-IOC-03 | IOC limit buy at non-marketable price (limit < best ask): ExecType=New then Cancelled with cumQty=0 | Unit |
| AC-IOC-04 | IOC market buy, full fill: ExecType=New then fill(s) then Filled | Unit |
| AC-IOC-05 | IOC market buy, empty ask book (CANCEL mode): ExecType=New then Cancelled (cumQty=0) | Unit |
| AC-IOC-06 | IOC market buy, empty ask book (REJECT_IF_EMPTY mode): ExecType=Rejected emitted with no preceding ExecType=New; no further reports | Unit |
| AC-IOC-07 | IOC market buy, HOLD mode configured: residual is cancelled, not held; same outcome as CANCEL mode | Unit |
| AC-IOC-08 | IOC market buy, partial fill then book exhausted: fills produced for consumed levels, then Cancelled for residual | Unit |
| AC-IOC-09 | IOC + SMP=CANCEL_AGGRESSIVE, same-account resting order first in book: IOC cancelled by SMP with zero fills; ExecType=New then Cancelled | Unit |
| AC-IOC-10 | IOC + SMP=CANCEL_AGGRESSIVE, same-account resting order encountered after a non-SMP fill: prior fill kept; IOC cancelled; ExecType=New, Fill, Cancelled | Unit |
| AC-FOK-01 | FOK limit buy, exactly sufficient liquidity at limit price: dry run passes; ExecType=New then fill(s) then Filled | Unit |
| AC-FOK-02 | FOK limit buy, insufficient liquidity (total book qty < order qty): dry run fails; ExecType=New then Cancelled (cumQty=0) | Unit |
| AC-FOK-03 | FOK limit buy, sufficient total qty but part of it beyond the limit price: dry run excludes out-of-range levels; fails; Cancelled | Unit |
| AC-FOK-04 | FOK market buy, sufficient liquidity: dry run passes; ExecType=New then fill(s) then Filled | Unit |
| AC-FOK-05 | FOK market buy, insufficient liquidity: ExecType=New then Cancelled (cumQty=0) | Unit |
| AC-FOK-06 | FOK market buy, empty book (REJECT_IF_EMPTY mode): ExecType=Rejected emitted with no preceding ExecType=New; dry run not reached | Unit |
| AC-FOK-07 | FOK + SMP=CANCEL_RESTING: same-account resting order excluded from dry run; other liquidity sufficient; dry run passes; live sweep cancels same-account order and fills from others; Filled | Unit |
| AC-FOK-08 | FOK + SMP=CANCEL_RESTING: same-account order is the only liquidity; dry run excludes it; insufficient; Cancelled | Unit |
| AC-FOK-09 | FOK + SMP=CANCEL_AGGRESSIVE: same-account resting order exists; dry run fails immediately; Cancelled | Unit |
| AC-FOK-10 | FOK + price-protection collar (COLLAR mode): fillable quantity within band ≥ order qty; dry run passes; all fills within band; Filled | Unit |
| AC-FOK-11 | FOK + price-protection collar: fillable quantity within band < order qty; dry run fails; Cancelled | Unit |
| AC-FOK-12 | Stop-IOC rejected at entry: ExecType=Rejected with OrdRejReason=0 (Broker/Exchange Option); no matching command sent to matching layer | Unit |
| AC-FOK-13 | Stop-FOK rejected at entry: ExecType=Rejected with OrdRejReason=0 (Broker/Exchange Option) | Unit |
| AC-FOK-14 | Cancel/replace of a FOK that has already been cancelled: OrderCancelReject (CxlRejReason=0) | Unit |
| AC-FOK-15 | FOK market order, `REJECT_IF_EMPTY` mode, book non-empty at submission but `fillableQty` < `order.quantity` (dry-run fails): `ExecType=New` then `ExecType=Cancelled`; `REJECT_IF_EMPTY` only applies when the book is completely empty, not when the dry-run fails with partial or zero fillable quantity | Unit |
| AC-FOK-16 | FOK buy qty=100 against book containing one iceberg ask (`displayQty=10, hiddenQty=200`, price crosses): dry-run sees only 10 visible units; `fillableQty=10 < 100`; dry-run fails; `ExecType=New` then `ExecType=Cancelled` with `cumQty=0`; hidden reserve not counted | Unit |

## Configuration

Feature 003 introduces no configuration keys of its own. IOC/FOK residual handling and
report sequencing are FIX 4.4 protocol-prescribed and not configurable.

The following keys from Feature 001 govern IOC/FOK sweep behaviour at the matching layer:

| Key | Defined in | Effect on IOC/FOK |
|-----|-----------|-------------------|
| `market.matching.market-order-no-liquidity` | Feature 001, architecture §5.2 | CANCEL (default), HOLD, or REJECT_IF_EMPTY; governs behaviour when the book is empty at IOC/FOK entry (Rules IOC-2, FOK-3) |
| `market.matching.self-match-prevention` | Feature 001, architecture §5.2 | NONE, CANCEL_AGGRESSIVE, CANCEL_RESTING, CANCEL_BOTH; controls SMP exclusion in FOK dry-run and IOC sweep (Rules IOC-4, FOK-5) |
| `market.matching.self-match-prevention-key` | Feature 001, architecture §5.2 | ACCOUNT or FIRM; selects the identity field compared for SMP |
| `market.matching.market-order-price-protection` | Feature 001, architecture §5.2 | NONE or COLLAR; enables price-protection collar on market IOC/FOK sweeps (Rules IOC-3, FOK-4) |
| `market.matching.market-order-collar.reference` | Feature 001, architecture §5.2 | LAST_TRADE or BEST_OPPOSITE; collar reference price source |
| `market.matching.market-order-collar.width-bps` | Feature 001, architecture §5.2 | Collar width in basis points; required when market-order-price-protection=COLLAR |

## Edge Cases

- IOC limit order whose price does not cross the best resting price: Zero fills; residual cancelled immediately
- FOK where the book has exactly the right quantity across multiple levels: Dry run sums fillable quantity level by level; passes; live sweep consumes exactly all levels
- FOK dry run passes but live sweep hits collar mid-execution: Cannot occur. For `LAST_TRADE` reference: `LastTradePriceCache` is not updated until after `submit()` returns — both the dry-run and live sweep read the same pre-sweep reference (see Rule FOK-4 and Feature 001 Rule R9). For `BEST_OPPOSITE` reference: fills shift the band permissively (toward the fill side), so no dry-run approval can be revoked. Single-threaded matching additionally guarantees no external changes to book state between dry-run and live sweep.
- IOC market order, HOLD mode configured: IOC semantics override HOLD; residual is cancelled, never held
- FOK + SMP=CANCEL_RESTING, same-account order is the only order at the best level but other levels have sufficient quantity: Dry run excludes the same-account order, counts deeper levels; if total ≥ qty, passes; live sweep cancels same-account order and fills from other levels
- IOC order that is fully filled (leavesQty=0) during the sweep: No Cancelled report is sent; the order ends with ExecType=Filled
- Two consecutive FOK orders; first consumes all liquidity: Second FOK dry run finds empty book; fails immediately; OrdStatus=Cancelled
- FOK against a single iceberg (`displayQty=10, hiddenQty=200, order qty=100`): dry-run computes `fillableQty=10 < 100`; FOK cancelled with `ExecType=Cancelled`. The hidden reserve is invisible to the dry-run. A live sweep would fill completely through 10 sequential refills, but the dry-run does not simulate refills — FOK relies on committed visible liquidity only (see Rule FOK-6 iceberg note and AC-FOK-16)

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [001 — CLOB Matching Engine](../001-clob-matching-engine/) | IOC/FOK wrap the CLOB multi-level sweep (Rules 3-4) |
| [002 — Order Lifecycle](../002-order-lifecycle/) | IOC/FOK use the standard order state machine and fill tracking |
| [005 — FIX Session](../005-fix-session/) | Stop-IOC/FOK rejection occurs in FIXTranslator |
| [007 — Stop Order Trigger](../007-stop-order-trigger/) | Stop + IOC/FOK combinations are rejected at entry |
