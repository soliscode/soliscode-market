/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.EnumMap;

import com.soliscode.market.api.RejectCause;

/// FIX-spec-correct default mapping for `RejectCause` to
/// `OrdRejReason`. Codifies the choices in [Feature 035](
/// ../../../../../../docs/system-design/features/035-auction-tifs-and-order-types/_index.md
/// ) and [ADR 021](
/// ../../../../../../docs/system-design/system/decisions/021-configurable-reject-codes.md
/// ).
///
/// Allocation-free at lookup time: `defaultFor` populates a
/// pre-built `int[]` once at construction; `ordRejReason(cause)`
/// is a single array index.
///
/// The exhaustive `switch` over `RejectCause` is the regression
/// guard — adding a new cause without updating `defaultFor`
/// produces a compile error.
public final class FixSpecRejectCodeMapper implements RejectCodeMapper {

    private final EnumMap<RejectCause, Integer> table;

    /// Builds the lookup table eagerly from the exhaustive switch.
    public FixSpecRejectCodeMapper() {
        this.table = new EnumMap<>(RejectCause.class);
        for (final RejectCause c : RejectCause.values()) {
            this.table.put(c, defaultFor(c));
        }
    }

    @Override
    public int ordRejReason(final RejectCause cause) {
        Integer v = table.get(cause);
        return v == null ? 0 : v;
    }

    private static int defaultFor(final RejectCause cause) {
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
                 INVALID_REQUEST_FIELD, ORDER_TOO_LONG, BREACH_LEVEL -> 99;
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
