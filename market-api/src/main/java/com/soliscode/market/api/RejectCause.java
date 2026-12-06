/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Stable semantic causes for FIX `OrdRejReason` emission. Used by
/// `RejectCodeMapper` (in `market-session`) to resolve a numeric
/// `OrdRejReason` per the venue's configured mapping.
///
/// **Stability contract.** Once an enum value ships, its name and
/// ordinal position are fixed (preset bundles index by `ordinal()`).
/// New causes are appended at the end. Removing a cause requires a
/// deprecation cycle.
///
/// See ADR 021 (`docs/system-design/system/decisions/021-configurable-reject-codes.md`)
/// and the reject-code-mapping tech design under
/// `docs/tech-design/reference/reject-code-mapping.md`.
public enum RejectCause {
    /// OrdType / TimeInForce coherence violation. e.g.
    /// `OrdType=M` + `TIF=DAY` (a Market-on-Open requires `TIF=OPG`).
    INCOHERENT_TIF_ORDTYPE,

    /// Required Price is missing. e.g. LOO / LOC submitted without
    /// the `Price` (44) field.
    MISSING_REQUIRED_PRICE,

    /// Price is set on an order type that must not carry one. e.g.
    /// MOO / MOC submitted with the `Price` (44) field.
    SPURIOUS_PRICE,

    /// Stop / Stop-Limit submitted with a TIF that the platform
    /// does not allow on stop orders. e.g. STOP + IOC.
    INCOHERENT_STOP_TIF,

    /// `OrdType` not supported by the venue (catalog-gated).
    UNSUPPORTED_ORDER_TYPE,

    /// `TimeInForce` not supported by the venue (catalog-gated).
    UNSUPPORTED_TIME_IN_FORCE,

    /// `Side` not supported by the venue (catalog-gated).
    UNSUPPORTED_SIDE,

    /// `ExecInst` flag not supported by the venue (catalog-gated)
    /// or unparseable.
    UNSUPPORTED_EXEC_INST,

    /// `PegPriceType` not supported by the venue (catalog-gated).
    UNSUPPORTED_PEG_TYPE,

    /// Order arrived in a trading phase where it is not accepted.
    /// e.g. MOO submitted during `CONTINUOUS` under STRICT entry
    /// policy.
    WRONG_TRADING_PHASE,

    /// Order or cancel arrived during the configured auction
    /// freeze window before `UNCROSSING`.
    AUCTION_FREEZE,

    /// Trading is suspended for the firm or the venue by an
    /// active kill switch.
    KILL_SWITCH_ACTIVE,

    /// T-0587 (ADR 059, section 5): a breach level of a firm-wide limit refuses the request
    /// (`reject-new`, `cancel-all`, `halt` or `throttle`). `OrdRejReason=99` (Other) by default.
    BREACH_LEVEL,

    /// Symbol is not known to the venue.
    UNKNOWN_SYMBOL,

    /// `HandlInst` (21) carries a value the venue does not
    /// support (only `1` automated-private is accepted).
    INVALID_HANDL_INST,

    /// `ClOrdID` (11) was previously used in this session.
    DUPLICATE_CLORDID,

    /// The order would exceed a limit: on open orders (T-0260, Feature 004 Rules R-2, N-2, N-2F:
    /// the resting-order count of its session, firm or venue, or its session's or firm's open
    /// exposure), or on its price, quantity, notional, position or daily volume (T-0264, Rules
    /// P-2, P-3, Q-1, Q-2, N-1, N-3, N-4). `OrdRejReason=3` (Exceeds limit) by default. The rate
    /// limits are not among them.
    EXCEEDS_LIMIT,

    /// `PreTradeValidator` rejected the order with no
    /// finer-grained cause yet wired through. Phase 2 may
    /// refine this to specific causes (`WRONG_TRADING_PHASE`,
    /// `AUCTION_FREEZE`, etc.) once the validator returns
    /// structured cause information.
    VALIDATION_FAILED,

    /// Internal exception during translation; the order could
    /// not be processed.
    INTERNAL_ERROR,

    /// Catch-all for `rejectOrder(reason)` callbacks that do not
    /// carry an explicit cause. Back-compat with the no-code
    /// reject path.
    OTHER,

    /// A field the request's dialect requires is missing or empty (T-0182).
    REQUIRED_FIELD_MISSING,

    /// A field, or a field's value, that the request's dialect says the venue does not support
    /// (T-0182). A cause of its own: a preset's code for another one is not this one's.
    UNSUPPORTED_REQUEST_FIELD,

    /// A number in the request that its dialect cannot read, and does not guess (T-0182).
    INVALID_REQUEST_FIELD,

    /// An order whose client block would be longer than a log entry holds
    /// ([ClientBlock#MAX_LENGTH], T-0520): its texts are too long together. Nothing of it is
    /// stored or sent.
    ORDER_TOO_LONG,

    /// An order's `PriceType (423)` that the venue does not take, or that does not fit its
    /// instrument's price basis, or a discount or premium on a pegged order (T-0482).
    UNSUPPORTED_PRICE_TYPE,

    /// An order's `QtyType (854)` that the venue does not take, or units on an instrument whose
    /// contract multiplier is above 1 (T-0483).
    UNSUPPORTED_QTY_TYPE,

    /// An order's `NoTradingSessions (386)` group the venue does not take: a session other than its one
    /// (`TradingSessionID (336)` 1), a `TradingSessionSubID (625)` other than the opening or the closing
    /// auction, a 625 on a pegged order or whose auction does not fit the order's time in force, more than one
    /// entry, or a group out of place (T-0485).
    UNSUPPORTED_TRADING_SESSION
}
