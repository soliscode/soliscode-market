# Decision 021 — Configurable Per-Venue OrdRejReason Mapping

## Decision

The platform exposes a venue-wide configuration knob `market.session.reject-codes.*` mapping each internal `RejectCause` (a stable enum of semantic rejection causes) to a numeric FIX `OrdRejReason` value. Validator-emitted rejections look up the wire code through the configured mapping rather than hardcoding the constant. Defaults are the FIX-spec-correct values chosen during [Feature 035](../../features/035-auction-tifs-and-order-types/_index.md). Venues with incumbent-style rejection conventions (NYSE / Nasdaq / CME) select a preset bundle via `market.session.reject-codes.preset`; per-cause overrides apply on top of the preset.

`CxlRejReason` is **out of scope** for this decision. The current cancel-reject path (`SessionHandler.sendOrderCancelReject`) does not emit the `CxlRejReason` field at all; differentiation is by `Text` only. Per-venue mapping cannot apply to a field that is not emitted, and the F-035 design explicitly chose `Text` differentiation for cancel rejects. A separate task can revisit `CxlRejReason` emission if the gap matters.

## Consequences

### For participants

- Wire format is unchanged for venues running the default `fix-spec` preset.
- Venues running a `nyse-style` / `nasdaq-style` / `cme-style` preset emit `OrdRejReason` values consistent with the chosen incumbent's conventions, easing client-side parsing for participants migrating from those venues.
- The `Text` field is unaffected by the mapping — participants still receive a venue-neutral diagnostic string.

### For venue operators

- A single configuration line (`market.session.reject-codes.preset: nyse-style`) flips the entire mapping. Per-cause overrides handle the cases where the venue's policy diverges from any known preset.
- Existing deployments need no configuration change — the absence of `market.session.reject-codes.*` resolves to the `fix-spec` preset, which preserves current behaviour.
- Mapping changes apply at startup (no hot-reload). A misconfigured cause-to-code mapping fails fast with a startup validation error.

### For tests

- Unit tests asserting specific numeric `OrdRejReason` values continue to pass under the default `fix-spec` preset.
- Integration tests that override `market.session.reject-codes.preset` verify that the wire code emitted by a fixed scenario changes accordingly.
- Cross-cause integration tests are not required — each cause is independently tested.

### For the matching layer

- **No change.** All rejection emission lives in the session layer; the matching layer never emits `OrdRejReason`. Layer isolation is preserved.

## Rationale

### Why a semantic enum, not a numeric pass-through

The FIXTranslator currently scatters `OrdRejReason.UNSUPPORTED_ORDER_CHARACTERISTIC`, literal `8`, and `OrdRejReason.OTHER` across ~10 call sites with subtly different meanings ("incoherent OrdType/TIF combination", "MOO requires no Price", "Unsupported Side value"). The numeric code at each site encodes a venue-policy decision; the cause encodes the actual condition. Introducing a `RejectCause` enum lets the policy decision live in one place — the mapper — while the call sites declare the cause they encountered. A naive "venue config maps int → int" would lose the semantic: it could not distinguish "MOO requires no Price" from "Incoherent OrdType/TIF" because both emit `=11` today.

### Preset bundles instead of per-cause configs by default

Most venues fall into a small number of incumbent-style buckets. Requiring operators to configure 17 per-cause mappings to get NYSE-style behaviour would be a foot-gun — they would copy-paste a stale list and miss new causes added in later releases. Presets are versioned with the platform; new causes added by future tasks acquire a sensible default in every preset without operator action.

### Defaults match F-035 design

[Feature 035](../../features/035-auction-tifs-and-order-types/_index.md) settled on FIX-spec-correct codes during the T1 design-review sweep: `OrdRejReason=11` for coherence and price-presence violations; `OrdRejReason=4` for phase-acceptance and freeze-window violations. The `fix-spec` preset is exactly that mapping. Two minor drifts between the F-035 design and the current code (one site emits literal `8` for unsupported TIF; phase-rejection paths default to code `0` because they go through the no-code `rejectOrder(reason)` callback) are corrected as a side-effect of wiring the mapper through in Phase 2 — see [BOARD T-0054](https://gitlab.com/soliscode/soliscode-market/-/issues/54).

### Operationally low-risk

The decision touches one type and one interface. No matching-layer changes; no wire-format changes for existing deployments; no new persistence; no allocations on the hot path (the mapper is a pre-built `int[]` indexed by `RejectCause.ordinal()`, populated once at startup).

### Per-instrument override deferred

A future iteration may want per-instrument-group overrides (e.g. options vs. equities use different conventions). This ADR scopes to venue-wide for v1; Feature 033 (Instrument Groups) infrastructure can layer per-group overrides without further ADR work.

## Implementation

### Cause enum (initial set)

| `RejectCause` | `fix-spec` default | Rationale |
|---------------|--------------------|-----------|
| `INCOHERENT_TIF_ORDTYPE` | 11 | F-035: coherence violation |
| `MISSING_REQUIRED_PRICE` | 11 | F-035: price-presence violation |
| `SPURIOUS_PRICE` | 11 | F-035: price-presence violation |
| `INCOHERENT_STOP_TIF` | 11 | Coherence violation (Stop+IOC/FOK) |
| `UNSUPPORTED_ORDER_TYPE` | 11 | Unsupported order characteristic |
| `UNSUPPORTED_TIME_IN_FORCE` | 11 | Unsupported order characteristic (current code emits literal `8`; that drift is corrected when Phase 2 wires the mapper) |
| `UNSUPPORTED_SIDE` | 11 | Unsupported order characteristic (current code emits `99` (Other); corrected by Phase 2) |
| `UNSUPPORTED_EXEC_INST` | 11 | Unsupported order characteristic |
| `UNSUPPORTED_PEG_TYPE` | 11 | Unsupported order characteristic |
| `WRONG_TRADING_PHASE` | 4 | F-035: phase rejection (TooLateToEnter) |
| `AUCTION_FREEZE` | 4 | F-035: freeze rejection (TooLateToEnter) |
| `KILL_SWITCH_ACTIVE` | 2 | Exchange closed — closest FIX-spec semantic |
| `UNKNOWN_SYMBOL` | 1 | FIX-spec: Unknown symbol |
| `INVALID_HANDL_INST` | 11 | Unsupported order characteristic |
| `DUPLICATE_CLORDID` | 6 | FIX-spec: Duplicate order |
| `EXCEEDS_LIMIT` | 3 | FIX-spec: Order exceeds limit. A limit on the order: price bounds and band, quantity bounds, notional, position, daily volume, open orders (T-0260, T-0264). Every preset keeps `3`. Not the rate limits, which stay `VALIDATION_FAILED` (0) |
| `VALIDATION_FAILED` | 0 | Catch-all for `PreTradeValidator` reasons that do not yet have a dedicated cause; later refactors split these out |
| `INTERNAL_ERROR` | 0 | Broker option / Other |
| `OTHER` | 0 | Catch-all (back-compat with the no-code `rejectOrder(reason)` callback) |
| `REQUIRED_FIELD_MISSING` | 99 | T-0182: a field the request's dialect requires is missing or empty. No preset changes it |
| `UNSUPPORTED_REQUEST_FIELD` | 11 | T-0182: a field or value the request's dialect says is not supported. No preset changes it |
| `INVALID_REQUEST_FIELD` | 99 | T-0182: a number that cannot be read, an `OrderQty` of zero or less, or a repeated field, on FIX 5.0 SP2. No preset changes it |
| `UNSUPPORTED_PRICE_TYPE` | 11 | T-0482: an order's `PriceType (423)` that the venue does not take, does not fit the instrument's price basis, or is a discount or premium on a pegged order. No preset changes it |
| `UNSUPPORTED_QTY_TYPE` | 11 | T-0483: an order's `QtyType (854)` that the venue does not take, units on an instrument whose contract multiplier is above 1, or a `ContractMultiplier (231)` other than the instrument's. No preset changes it |
| `UNSUPPORTED_TRADING_SESSION` | 11 | T-0485: an order's `NoTradingSessions (386)` group the venue does not take: a `TradingSessionID (336)` other than 1, a `TradingSessionSubID (625)` other than 2 or 4, a 625 on a pegged order or that does not fit the order's time in force, more than one entry, or a group out of place. No preset changes it |
| `ORDER_TOO_LONG` | 99 | T-0520: an order whose text fields are too long together for a matching shard's log entry (its client block would be longer than 1,864 bytes). No preset changes it |

### Preset bundles (target)

| Preset | Distinct mapping |
|--------|------------------|
| `fix-spec` (default) | The table above. |
| `nyse-style` | `WRONG_TRADING_PHASE` and `AUCTION_FREEZE` map to `8` ("not allowed in current trading phase"); `INCOHERENT_TIF_ORDTYPE` and `MISSING_REQUIRED_PRICE` map to `8` (NYSE conflates these). |
| `nasdaq-style` | Similar to NYSE for the auction-window rejections; `UNSUPPORTED_ORDER_TYPE` maps to `8` (Nasdaq does not distinguish characteristic vs. type). |
| `cme-style` | `UNSUPPORTED_EXEC_INST` maps to `99` (CME treats unknown ExecInst as generic); auction-window codes track CME's convention. |

The exact preset contents are tunable; the v1 deliverable is the `fix-spec` preset only. Other presets land in a follow-up task or as additional Phase 3 entries.

### Configuration shape

```yaml
market:
  session:
    reject-codes:
      preset: fix-spec       # default; one of fix-spec, nyse-style, nasdaq-style, cme-style
      overrides:             # optional; per-cause override on top of the preset
        WRONG_TRADING_PHASE: 8
        AUCTION_FREEZE: 99
```

### Interface

```java
public interface RejectCodeMapper {
    /// Resolves the FIX OrdRejReason wire code for a semantic cause.
    /// Allocation-free: implementations index a pre-built int[].
    int ordRejReason(RejectCause cause);
}
```

### Phasing (per [BOARD T-0054](https://gitlab.com/soliscode/soliscode-market/-/issues/54))

- **Phase 1 (this ADR).** Define the enum, the interface, the `fix-spec` preset, and unit tests verifying every cause maps to the documented default. No call-site changes; the mapper exists but is unused.
- **Phase 2.** Wire the mapper through `FIXTranslator` (and `SessionHandler` for the no-code reject path). Each hardcoded numeric site is replaced with a `RejectCause` lookup. Drifts between current code and F-035 design (the literal `8`, the `99` for unsupported Side, the missing `4` for phase rejections) are corrected by this wiring. Existing tests that assert specific codes are reviewed and updated to match the F-035-correct defaults.
- **Phase 3.** Preset bundles for `nyse-style`, `nasdaq-style`, `cme-style`. `market.session.reject-codes.preset` config wired into `MarketProperties`. Per-cause override mechanism. Integration test that swaps preset and watches the wire code change. Per-venue selection guide doc.

## Deferred

- **Per-instrument-group override of the mapping.** Defer until a venue actually demands it; Feature 033 infrastructure can carry it.
- **Hot-reload of the mapping.** The current platform has no hot-reload for any session-layer config; adding it for reject codes only would be inconsistent. Defer.
- **`CxlRejReason` per-venue mapping.** Out of scope; the current code does not emit `CxlRejReason`.
- **Inbound `BusinessMessageReject` mapping.** Same `RejectCause` enum could in principle drive the `BusinessRejectReason` field on `BusinessMessageReject`; defer until a concrete venue demand surfaces.

## Cross-references

- [Feature 035 — Auction TIFs and Order Types](../../features/035-auction-tifs-and-order-types/_index.md) — the feature whose `OrdRejReason` audit catalysed this ADR; the `fix-spec` preset codifies F-035's design choices.
- [Feature 034 — Feature Catalog](../../features/034-feature-catalog/_index.md) — the catalog gate emits unsupported-feature rejections; the mapper covers `UNSUPPORTED_*` causes.
- [BOARD T-0054](https://gitlab.com/soliscode/soliscode-market/-/issues/54) — implementation task tracking this ADR across three phases.
- [`docs/tech-design/reference/reject-code-mapping.md`](../../../tech-design/reference/reject-code-mapping.md) — Java-level tech design.
