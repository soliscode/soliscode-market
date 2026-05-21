# Decision 008 — Session Layer Design

## Decision

Three session-layer design choices:

1. **Pre-trade check placement:** all pre-trade validation is applied in the session layer, before the matching command is encoded. Invalid orders never reach the matching layer.
2. **GTC orders at market close:** GTC (Good Till Cancelled) orders are cancelled at market close identically to Day orders.
3. **Pre-trade price band:** the price band check is optional, with a global default and a per-instrument override.

## Consequences

**Pre-trade placement:**
- The matching layer's allocation-free hot path is never invoked for invalid orders; no wasted work on the matching thread.
- All FIX/business-rule validation concerns are co-located in one layer, making them easier to test and extend.
- The session layer resolves validation failures entirely (sends `ExecType=Rejected` directly) without any cross-thread round-trip.

**GTC at market close:**
- At market close, the `TradingScheduler` sends a single `CancelAll(sessionId)` command per session — the same mechanism as cancel-on-disconnect.
- GTC and Day orders are indistinguishable in system behaviour; the distinction is client-intent signalling only.
- No overnight resting orders; no need for book persistence across sessions for this purpose.

**Price band:**
- Some instruments need tight fat-finger bands; others need none. Making the check optional prevents misconfiguration from blocking valid orders.
- The global default can be overridden per-instrument; the more specific override wins.
- Market orders are not subject to the price band check (no limit price); price risk for market orders is managed at execution time by the matching-layer price-protection collar.

## Rationale

Keeping pre-trade checks in the session layer preserves the matching layer's single responsibility (matching) and its allocation-free invariant. GTC cancellation at market close matches the single-session design; there is no overnight session and no benefit to distinguishing GTC from Day. Optional price bands accommodate diverse instrument characteristics without forcing operators to set dummy values.

## Implementation

- `PreTradeValidator`: called from `FIXTranslator` after field mapping but before command encoding
- `MarketStateManager`: `AtomicBoolean` shared between `TradingScheduler` and `PreTradeValidator`
- `TradingScheduler`: two scheduled tasks (open, close); sends `CancelAll` per session at close
- `LastTradePriceCache`: populated from `ExecType=Trade` events on the session SPSC
- `BestPriceCache`: populated from `PriceReference` events (templateId=3) on the session SPSC
- See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) for class names.
- See [../../features/004-pre-trade-checks/](../../features/004-pre-trade-checks/) for the full pre-trade specification.
