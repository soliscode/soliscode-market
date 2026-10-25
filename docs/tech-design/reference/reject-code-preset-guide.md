# Per-Venue Reject-Code Preset Selection Guide

Companion to [ADR 021](../../system-design/system/decisions/021-configurable-reject-codes.md) and the [reject-code mapping tech design](reject-code-mapping.md). This guide helps an operator pick the right `OrdRejReason` preset for a venue and tune it with per-cause overrides.

## TL;DR

Most deployments do not need to touch the reject-codes config — the default `FIX_SPEC` preset emits `OrdRejReason` values that match the FIX 4.4 spec literally and are accepted by any well-behaved client. Override only when migrating clients from a venue that uses non-spec conventions, or when a specific compliance / regulatory regime mandates a particular code.

## Quick reference

| Venue style | Preset | Distinguishing wire codes |
|---|---|---|
| FIX-spec compliant (default) | `FIX_SPEC` | `WRONG_TRADING_PHASE=4`, `AUCTION_FREEZE=4`, all `UNSUPPORTED_*=11`, `KILL_SWITCH=2`, `UNKNOWN_SYMBOL=1`, `DUPLICATE_CLORDID=6` |
| NYSE Pillar / NYSE Arca | `NYSE_STYLE` | Phase + freeze + coherence + price-presence all collapse to `=8` ("not allowed in current trading phase") |
| Nasdaq INET | `NASDAQ_STYLE` | Phase + freeze + unsupported-OrdType collapse to `=8` |
| CME iLink | `CME_STYLE` | `UNSUPPORTED_EXEC_INST=99` (Other) |

## Picking a preset

### When to use `FIX_SPEC` (the default)

- Venue is greenfield with no incumbent client base to match.
- All clients understand the FIX 4.4 spec values literally.
- Internal compliance prefers spec-correct over venue-style.

### When to use `NYSE_STYLE`

- Migrating clients from NYSE Pillar, NYSE Arca, or NYSE American.
- Clients have hard-coded `OrdRejReason=8` parsing for "rejected during a non-trading phase" — common for OMS / EMS implementations originally tuned to NYSE.
- Operators want a single "phase / freeze / coherence" code rather than the FIX-spec triad of 4 / 4 / 11.

### When to use `NASDAQ_STYLE`

- Migrating clients from Nasdaq INET, BX, or PSX.
- Clients treat `OrdRejReason=8` broadly for "request not allowed right now" (phase) AND "unsupported order kind" (Nasdaq does not distinguish "characteristic" from "order type").
- Operators want a Nasdaq-style consolidation of unsupported-OrdType under the phase-rejection bucket.

### When to use `CME_STYLE`

- Migrating clients from CME iLink (`MDP 3.0` / `iLink 3`).
- Clients expect unknown / unsupported `ExecInst` flags to carry `OrdRejReason=99` (Other) rather than `=11` (Unsupported characteristic).

### When to roll a custom mapping

If your venue's convention does not match any preset, start from the closest preset and apply per-cause overrides. Custom mappings are operationally first-class — there is no penalty for diverging from a preset.

## Configuration shape

The preset is selected via `market.session.reject-codes.preset`; per-cause overrides are placed under `market.session.reject-codes.overrides`. Both are optional. When the entire `reject-codes` block is absent, the platform behaves as if `preset: FIX_SPEC` were set.

```yaml
market:
  session:
    reject-codes:
      preset: FIX_SPEC          # default — one of FIX_SPEC, NYSE_STYLE, NASDAQ_STYLE, CME_STYLE
      overrides:                # optional — per-RejectCause integer overrides
        WRONG_TRADING_PHASE: 8
        AUCTION_FREEZE: 99
```

### Overrides win

Per-cause overrides are applied last. A preset says "WRONG_TRADING_PHASE → 8"; an override says "WRONG_TRADING_PHASE → 99"; the override wins.

### Property-binding key form

Spring binds `RejectCause` enum keys by name. Use the upper-snake-case enum name, exactly as declared in `com.soliscode.market.api.RejectCause`:

```yaml
market.session.reject-codes.overrides.WRONG_TRADING_PHASE: 99
```

The lowercase / kebab variants (`wrong-trading-phase`, `wrong_trading_phase`) are *not* recognised by the binder; use the canonical enum name.

## Common scenarios

### Scenario 1 — drop-in NYSE migration

Clients expect `=8` for any phase-related rejection.

```yaml
market:
  session:
    reject-codes:
      preset: NYSE_STYLE
```

Result:
- `WRONG_TRADING_PHASE` → 8
- `AUCTION_FREEZE` → 8
- `INCOHERENT_TIF_ORDTYPE` → 8
- `MISSING_REQUIRED_PRICE` → 8
- All others → FIX-spec defaults.

### Scenario 2 — Nasdaq with strict spec for non-phase rejections

NYSE-style for phase / freeze, FIX-spec for everything else (don't conflate coherence with phase like full NYSE_STYLE does).

```yaml
market:
  session:
    reject-codes:
      preset: FIX_SPEC
      overrides:
        WRONG_TRADING_PHASE: 8
        AUCTION_FREEZE: 8
```

Result:
- `WRONG_TRADING_PHASE` → 8 (operator override)
- `AUCTION_FREEZE` → 8 (operator override)
- `INCOHERENT_TIF_ORDTYPE` → 11 (FIX-spec — preserved)
- `MISSING_REQUIRED_PRICE` → 11 (FIX-spec — preserved)

### Scenario 3 — internal venue with all rejections collapsed to one code

Some venues use `=99` (Other) universally and rely on `Text(58)` for diagnostics.

```yaml
market:
  session:
    reject-codes:
      preset: FIX_SPEC
      overrides:
        WRONG_TRADING_PHASE: 99
        AUCTION_FREEZE: 99
        INCOHERENT_TIF_ORDTYPE: 99
        MISSING_REQUIRED_PRICE: 99
        SPURIOUS_PRICE: 99
        UNSUPPORTED_ORDER_TYPE: 99
        UNSUPPORTED_TIME_IN_FORCE: 99
        UNSUPPORTED_SIDE: 99
        UNSUPPORTED_EXEC_INST: 99
        UNSUPPORTED_PEG_TYPE: 99
        DUPLICATE_CLORDID: 99
        UNKNOWN_SYMBOL: 99
```

This is verbose but explicit. A future enhancement may add a `UNIVERSAL_OTHER` preset for this case.

## Diagnostics

### Verifying the resolved mapping at startup

The platform does not log the resolved table at startup. To verify your configuration:
- Run the unit / integration tests under `market-app` (`RejectCodeMapperConfigurationTest`) — these directly exercise the bean-factory helper with the same config-binding path used in production.
- Or write a small probe test that injects `RejectCodeMapper` and asserts the wire codes for each `RejectCause`.

### When a venue's wire output looks wrong

1. Check `market.session.reject-codes.preset` — if absent, the venue is on `FIX_SPEC`.
2. Check `market.session.reject-codes.overrides` for any per-cause override that may have flipped the code unexpectedly.
3. Compare the `Text(58)` field against the cause-name catalogue: the validator's rejection text usually maps unambiguously to a single `RejectCause`. See the cause-to-text mapping in `FIXTranslator.inferValidationCause(...)` for the inference rules.

## Limitations and forward-looking

- **`CxlRejReason` mapping is not configurable.** ADR 021 explicitly scopes `CxlRejReason` out — the platform always emits `=99` (Other) on `OrderCancelReject`. Differentiation is by `Text(58)` only. A future ADR may revisit this if a venue demands distinct cancel-reject codes.
- **Per-instrument-group overrides are not supported.** All session-layer rejections share the venue-wide mapping. A future iteration may layer per-`InstrumentGroup` overrides on top.
- **Hot-reload is not supported.** Mapping changes require a restart. The platform has no hot-reload for any session-layer config; adding it for reject codes only would be inconsistent.
- **Inbound `BusinessMessageReject` codes are not part of this mapping.** `BusinessRejectReason` (FIX tag 380) on `35=j` flows through a separate path and is not currently configurable. If a venue needs per-venue mapping there, file a follow-up.

## Cross-references

- [ADR 021 — Configurable Per-Venue OrdRejReason Mapping](../../system-design/system/decisions/021-configurable-reject-codes.md)
- [Reject-Code Mapping Tech Design](reject-code-mapping.md) — implementation details and Phase 2 wiring map
- `com.soliscode.market.api.RejectCause` — the cause enum
- `com.soliscode.market.session.RejectCodePreset` — the preset enum
- `com.soliscode.market.session.PresetRejectCodeMapper` — the configurable mapper
- [BOARD T-0054](https://gitlab.com/soliscode/soliscode-market/-/issues/54) — implementation task
