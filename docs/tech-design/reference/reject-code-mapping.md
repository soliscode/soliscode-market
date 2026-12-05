# Reject-Code Mapping (Java Tech Design)

Companion to [ADR 021 — Configurable Per-Venue OrdRejReason Mapping](../../system-design/system/decisions/021-configurable-reject-codes.md). Implementation lives across `market-api` (the cause enum) and `market-session` (the mapper interface + the `fix-spec` default impl). Wired into `FIXTranslator` and `SessionHandler` in Phase 2 per [BOARD T-0054](https://gitlab.com/soliscode/soliscode-market/-/issues/54).

## Class layout

| Class | Module | Role |
|-------|--------|------|
| `com.soliscode.market.api.RejectCause` | `market-api` | Enum of stable semantic rejection causes. Stable wire-shape: ordering and existing values must not change once shipped (preset bundles index by `ordinal()`). |
| `com.soliscode.market.session.RejectCodeMapper` | `market-session` | Interface — single method `int ordRejReason(RejectCause cause)`. |
| `com.soliscode.market.session.FixSpecRejectCodeMapper` | `market-session` | Default impl — backed by a final `int[]` indexed by `cause.ordinal()`, populated at construction with the FIX-spec-correct values from ADR 021's table. |

In Phase 1 the mapper is exposed as a constructor parameter on `FIXTranslator` / `SessionHandler` (with a default `FixSpecRejectCodeMapper` instance for callers that do not inject one). No call-site change in Phase 1.

## `RejectCause` enum

Stable semantic causes covering the v1 surface. The enum lives in `market-api` because:
- It is a pure value type with no behaviour or framework dependency.
- Future tasks may extend the platform such that the matching layer or another module needs to emit a `RejectCause` (e.g. matching-side defence-in-depth rejections that emit identical wire output).
- Putting it in `market-session` would prevent that future use without a circular dependency.

```java
public enum RejectCause {
    INCOHERENT_TIF_ORDTYPE,
    MISSING_REQUIRED_PRICE,
    SPURIOUS_PRICE,
    INCOHERENT_STOP_TIF,
    UNSUPPORTED_ORDER_TYPE,
    UNSUPPORTED_TIME_IN_FORCE,
    UNSUPPORTED_SIDE,
    UNSUPPORTED_EXEC_INST,
    UNSUPPORTED_PEG_TYPE,
    WRONG_TRADING_PHASE,
    AUCTION_FREEZE,
    KILL_SWITCH_ACTIVE,
    UNKNOWN_SYMBOL,
    INVALID_HANDL_INST,
    DUPLICATE_CLORDID,
    EXCEEDS_LIMIT,
    VALIDATION_FAILED,
    INTERNAL_ERROR,
    OTHER,
    // T-0182: FIX 5.0 SP2 order entry
    REQUIRED_FIELD_MISSING,
    UNSUPPORTED_REQUEST_FIELD,
    INVALID_REQUEST_FIELD,
    // T-0520: an order whose client block does not fit a log entry
    ORDER_TOO_LONG,
    // T-0482: a PriceType (423) not taken, or not fitting the instrument
    UNSUPPORTED_PRICE_TYPE,
    // T-0483: a QtyType (854) not taken, or a ContractMultiplier (231) not the instrument's
    UNSUPPORTED_QTY_TYPE,
    // T-0485: a NoTradingSessions (386) group not taken
    UNSUPPORTED_TRADING_SESSION
}
```

**Stability contract.** Once an enum value ships, its name and ordinal position are fixed. New causes are appended at the end. Removing a cause requires a deprecation cycle (mark `@Deprecated` for one release; update all preset bundles to map it to the same code as `OTHER`; remove in a subsequent release with a release note).

## `RejectCodeMapper` interface

```java
package com.soliscode.market.session;

import com.soliscode.market.api.RejectCause;

/// Maps a semantic `RejectCause` to the FIX-wire `OrdRejReason`
/// numeric value for the configured venue. Implementations are
/// stateless after construction; lookup is allocation-free
/// (indexes a pre-built `int[]` keyed by `cause.ordinal()`).
///
/// See ADR 021 (`docs/system-design/system/decisions/021-configurable-reject-codes.md`).
@FunctionalInterface
public interface RejectCodeMapper {

    /// Returns the FIX-wire `OrdRejReason` for the given cause.
    /// Implementations must not allocate.
    ///
    /// @param cause the semantic rejection cause
    /// @return the FIX 4.4 OrdRejReason wire value
    int ordRejReason(RejectCause cause);
}
```

## `FixSpecRejectCodeMapper` (default implementation)

```java
package com.soliscode.market.session;

import com.soliscode.market.api.RejectCause;

/// FIX-spec-correct default mapping. Codifies the choices of
/// Feature 035 / ADR 021 — the baseline preset.
public final class FixSpecRejectCodeMapper implements RejectCodeMapper {

    private final int[] table;

    public FixSpecRejectCodeMapper() {
        RejectCause[] causes = RejectCause.values();
        this.table = new int[causes.length];
        for (RejectCause c : causes) {
            this.table[c.ordinal()] = defaultFor(c);
        }
    }

    @Override
    public int ordRejReason(RejectCause cause) {
        return table[cause.ordinal()];
    }

    private static int defaultFor(RejectCause cause) {
        return switch (cause) {
            case INCOHERENT_TIF_ORDTYPE,
                 MISSING_REQUIRED_PRICE,
                 SPURIOUS_PRICE,
                 INCOHERENT_STOP_TIF,
                 UNSUPPORTED_ORDER_TYPE,
                 UNSUPPORTED_TIME_IN_FORCE,
                 UNSUPPORTED_SIDE,
                 UNSUPPORTED_EXEC_INST,
                 UNSUPPORTED_PEG_TYPE,
                 INVALID_HANDL_INST,
                 UNSUPPORTED_REQUEST_FIELD,
                 UNSUPPORTED_PRICE_TYPE,
                 UNSUPPORTED_QTY_TYPE,
                 UNSUPPORTED_TRADING_SESSION -> 11;
            case REQUIRED_FIELD_MISSING,
                 INVALID_REQUEST_FIELD, ORDER_TOO_LONG -> 99;
            case WRONG_TRADING_PHASE,
                 AUCTION_FREEZE -> 4;
            case KILL_SWITCH_ACTIVE -> 2;
            case EXCEEDS_LIMIT -> 3;
            case UNKNOWN_SYMBOL -> 1;
            case DUPLICATE_CLORDID -> 6;
            case VALIDATION_FAILED,
                 INTERNAL_ERROR,
                 OTHER -> 0;
        };
    }
}
```

The `switch` expression is exhaustive over the enum at compile time; adding a new `RejectCause` without updating `defaultFor` produces a compile error. The constructor pre-populates the lookup table once so the hot-path `ordRejReason(...)` is a single array index.

## Allocation profile

- Construction: one `int[]` allocation of `RejectCause.values().length` ints, populated by an exhaustive switch.
- Steady-state: zero allocations. `ordRejReason(cause)` is `table[cause.ordinal()]`. The cause is enum-constant, the table is final, the index is computed by the JIT-inlined `Enum.ordinal()`.
- The mapper is shared across all session threads. Stateless after construction.

## Phase 2 wiring (forward-looking, not in Phase 1)

`FIXTranslator` and `SessionHandler` gain a constructor-injected `RejectCodeMapper`. Each hardcoded `OrdRejReason.*` constant becomes `mapper.ordRejReason(RejectCause.*)`. The injected default in `SessionConfiguration` is `new FixSpecRejectCodeMapper()`.

Concrete cause-to-site mapping (for Phase 2):

| Site (file:line) | Today | Phase 2 cause |
|------------------|-------|---------------|
| `FIXTranslator.java:264` (incoherent OrdType/TIF) | `=11` | `INCOHERENT_TIF_ORDTYPE` |
| `FIXTranslator.java:285` (OrdTypeFeature unsupported) | `=11` | `UNSUPPORTED_ORDER_TYPE` |
| `FIXTranslator.java:294` (MOO has Price) | `=11` | `SPURIOUS_PRICE` |
| `FIXTranslator.java:300` (MOC has Price) | `=11` | `SPURIOUS_PRICE` |
| `FIXTranslator.java:306` (LOO no Price) | `=11` | `MISSING_REQUIRED_PRICE` |
| `FIXTranslator.java:312` (LOC no Price) | `=11` | `MISSING_REQUIRED_PRICE` |
| `FIXTranslator.java:325` (TifFeature unsupported) | `=8` | `UNSUPPORTED_TIME_IN_FORCE` (Phase 2 fixes drift) |
| `FIXTranslator.java:335` (SideFeature unsupported) | `=99` | `UNSUPPORTED_SIDE` (Phase 2 fixes drift) |
| `FIXTranslator.java:344` (Stop+IOC/FOK) | `=0` | `INCOHERENT_STOP_TIF` (Phase 2 fixes drift) |
| `FIXTranslator.java:382` (PegTypeFeature unsupported) | `=11` | `UNSUPPORTED_PEG_TYPE` |
| `FIXTranslator.java:402` (ExecInst parse fail) | `=11` | `UNSUPPORTED_EXEC_INST` |
| `FIXTranslator.java:410` (ExecInstFeature unsupported) | `=11` | `UNSUPPORTED_EXEC_INST` |
| `FIXTranslator.java:236` (Unknown symbol) | `=0` | `UNKNOWN_SYMBOL` (Phase 2 fixes drift) |
| `FIXTranslator.java:243` (HandlInst) | `=0` | `INVALID_HANDL_INST` (Phase 2 fixes drift) |
| `FIXTranslator.java:434` (Duplicate ClOrdID) | `=0` | `DUPLICATE_CLORDID` (Phase 2 fixes drift) |
| `FIXTranslator.java:445` (PreTradeValidator) | `=0` | `VALIDATION_FAILED` (refined further when validator returns structured causes; since T-0260/T-0264 a limit refusal, recognised by `PreTradeValidator.exceedsLimit`, is `EXCEEDS_LIMIT`) |
| `FIXTranslator.java:467` (Internal error) | `=0` | `INTERNAL_ERROR` |
| `SessionHandler.java:490` (rate-limit throttle) | `=0` | `OTHER` (or new `RATE_LIMITED` if added in Phase 2) |

`PreTradeValidator` returns rejection text only; it does not currently carry structured cause information. A Phase 2 refinement may extend the validator to return `(cause, text)` tuples so `WRONG_TRADING_PHASE`, `AUCTION_FREEZE`, `KILL_SWITCH_ACTIVE` etc. are passed through with their correct cause. That refinement is in scope for Phase 2; Phase 1 only delivers the foundations.

## Test plan

Phase 1 unit test: `FixSpecRejectCodeMapperTest` — one parameterised test verifying that every `RejectCause` value maps to the documented default integer. Adding a new cause without a default is a compile error (per the exhaustive `switch`); this test catches default-value regressions.

Phase 2 will add an integration test that toggles the preset and observes the wire code change.

## Change log

- 2026-05-06 — Phase 1 — initial type definitions, default mapper, ADR 021. No call-site wiring.
