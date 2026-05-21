# Dive: T1-5 — Features 002 and 003 Missing Configuration Sections

**Date:** 2026-03-15
**Source:** 2026-03-14 synthesis report, T1-5
**Reviewers that flagged it:** completeness, latency, fix

---

## The Exact Gap

Both `features/002-order-lifecycle/requirements.md` (line 167) and `features/003-ioc-fok-orders/requirements.md` (line 138) contain:

```markdown
## Configuration

Not yet documented.
```

The synthesis flagged this as Tier 1 because tech-design agents use the feature's Configuration section to determine which config keys must be wired in `MarketProperties`, which Spring beans depend on which values, and which startup validations are needed. A placeholder means these features cannot be fully driven into Java implementation design without guessing at configuration surfaces.

---

## What Configuration Actually Applies

The state machine rules in Feature 002 are FIX-protocol-prescribed — there are no knobs on the transitions themselves. Feature 003's IOC/FOK behaviour is similarly tightly constrained by the rules. The configuration that matters for both features is **already defined in other features** but never cross-referenced here.

### Feature 002 — Order Lifecycle

Feature 002 is the order state machine plus `OrderContextStore`. Its configuration surface divides into two groups:

**Group A — Cross-feature keys that affect `OrderContextStore` retention and cleanup (defined in Feature 009):**

| Key | Defined in | Effect on Feature 002 |
|-----|-----------|----------------------|
| `market.session.clordid-dedup-window-hours` | Feature 009, P-16d | Controls how long TERMINAL `OrderContext` entries are kept in the compaction snapshot for D-1 clOrdId duplicate detection; default 24 h |
| `market.session.order-context.snapshot-interval-seconds` | Feature 009, P-16b | Compaction trigger interval for 24/7 markets (Option B); controls maximum rebuild time on restart |

**Group B — Cross-feature keys that gate order entry and therefore affect the lifecycle (defined in Feature 004):**

| Key | Defined in | Effect on Feature 002 |
|-----|-----------|----------------------|
| `market.pre-trade.max-resting-orders` | Feature 004, Rule R-2 | Maximum concurrent resting orders per session; caps `OrderContextStore` active-order population |

**Group C — GtdExpiryMonitor (architecture §3.16):**

GTD expiry is handled by `GtdExpiryMonitor`, which has no dedicated config keys. It is started automatically when GTD orders can be accepted (always in `CONTINUOUS` phase), sleeps until the next expiry time, and on restart rebuilds from `OrderContextStore`. No config surface belongs to Feature 002 for this.

**Conclusion for Feature 002:** No new config keys need to be invented. The configuration section should document the relevant cross-feature keys and explicitly state that Feature 002 introduces no keys of its own.

---

### Feature 003 — IOC/FOK Orders

Feature 003 references three cross-feature config keys in its rules without documenting them:

| Rule | References | Key (defined in Feature 001 / architecture §5.2) |
|------|-----------|--------------------------------------------------|
| IOC-2, FOK-3 | "CANCEL, HOLD, REJECT_IF_EMPTY modes" | `market.matching.market-order-no-liquidity` |
| IOC-3, FOK-4 | "price-protection collar" | `market.matching.market-order-price-protection`, `market.matching.market-order-collar.reference`, `market.matching.market-order-collar.width-bps` |
| IOC-4, FOK-5 | "SMP interaction" | `market.matching.self-match-prevention`, `market.matching.self-match-prevention-key` |

When the rules say "REJECT_IF_EMPTY mode configured" or "collar interaction", an implementer reading Feature 003 in isolation has no direct path to which config key controls this behaviour. The Configuration section must make that linkage explicit.

**Conclusion for Feature 003:** No new config keys needed. The configuration section should table the cross-feature keys that govern IOC/FOK behaviour and point to where they are defined.

---

## Why This Is Tier 1 (Not Just a Documentation Nicety)

### Tech-design agents will mishandle the wiring

When `/tech-design` runs for Feature 002 or 003, it reads the feature's Configuration section to determine `MarketProperties` field generation. An empty section will either cause it to omit the relevant fields entirely (breaking startup validation) or to invent its own keys (creating inconsistency with Feature 001 and 009 definitions).

### The latency reviewer's concern

The latency reviewer flagged that `PositionStore`/`DailyVolumeStore` fill-notification threading is tied to session-thread ownership — a concern that shows up in Feature 002's order lifecycle. Without an explicit configuration statement, the tech-design agent has no signal that `max-resting-orders` is the capacity bound for the `OrderState` pool, which is a latency-critical pre-allocation decision.

### The FIX reviewer's concern (fix Gap 3)

The FIX reviewer noted no complete mapping from pre-trade validation rules to `OrdRejReason` values. Feature 003 Rule FOK-6 specifies that a FOK whose quantity cannot be met ends in `OrdStatus=Cancelled` (not Rejected) — this distinction matters at the FIX wire level and is only derivable from the feature spec. Documenting which config keys are in play for each IOC/FOK path (e.g., REJECT_IF_EMPTY → `OrdRejReason` vs. normal cancellation) belongs in the Configuration section.

---

## How Other Systems Handle This

### QuickFIX/J + matching engine separation
QFJ handles FIX session state; the matching engine handles IOC/FOK residual. Standard integration docs always include a "Configuration cross-reference" table that maps session-layer knobs (message store type, session reset mode) to matching-layer knobs (fill-or-kill depth limit, SMP mode). These tables live in the IOC/FOK feature spec, not just in the matching engine spec.

### CME Globex configuration guides
CME's FIX specification for immediate-or-cancel orders always references which gateway configuration governs "no-liquidity behaviour" (equivalent to `market-order-no-liquidity`). Each order-type spec has a "Applicable configuration" section pointing to the trading venue's configuration guide for the relevant fields.

### LMAX Exchange / Disruptor-based engines
LMAX's internal specs (published in engineering blog posts and the LMAX Disruptor design) explicitly separate "protocol-prescribed behaviour" from "venue-configurable behaviour" in each feature spec. For IOC: the residual cancel is protocol-prescribed (no config); the collar width is venue-configurable and cross-referenced to the risk parameter spec.

**Universal pattern:** Feature specs for IOC/FOK always have a short "Governing configuration" cross-reference section. Features whose behaviour is entirely protocol-prescribed explicitly say so ("No configuration — behaviour is FIX 4.4 prescribed") so that implementers know they haven't missed anything.

---

## Recommendation

Both features need their Configuration sections replaced with accurate content. Neither requires new config keys — both need cross-references and a clear "no own keys" statement.

### Feature 002 — proposed Configuration section content

```markdown
## Configuration

Feature 002 introduces no configuration keys of its own. The order state machine transitions
and FIX message mappings are FIX 4.4 protocol-prescribed and not configurable.

The following keys from other features govern aspects of order lifecycle behaviour:

| Key | Defined in | Effect |
|-----|-----------|--------|
| `market.session.clordid-dedup-window-hours` | Feature 009, P-16d | Retention period for TERMINAL OrderContext entries used by D-1 clOrdId duplicate detection; default 24 h |
| `market.session.order-context.snapshot-interval-seconds` | Feature 009, P-16b | Compaction trigger for 24/7 markets; controls OrderContextStore replay time on restart |
| `market.pre-trade.max-resting-orders` | Feature 004, Rule R-2 | Per-session cap on concurrent resting orders; also sets the default OrderState pool size |
```

### Feature 003 — proposed Configuration section content

```markdown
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
```

---

## Files to Change

| File | Change |
|------|--------|
| `docs/system-design/features/002-order-lifecycle/requirements.md` | Replace "Not yet documented." with the cross-reference table above |
| `docs/system-design/features/003-ioc-fok-orders/requirements.md` | Replace "Not yet documented." with the cross-reference table above |
