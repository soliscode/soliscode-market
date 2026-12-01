/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

import java.util.Objects;

/// A mass cancel's `Side (54)`, parsed once (F-040 Rule MC-2). With no side a mass cancel takes the
/// orders on both sides, so only a field that is not in the message is [State#ABSENT]: one that is
/// empty, or has a value the dialect does not know, is [State#INVALID], and cancels nothing.
///
/// @param state whether there is a side
/// @param side  the side when the state is [State#VALID], else [OeSide#UNKNOWN]
public record OeMassCancelSide(State state, OeSide side) {

    /// Whether a request has a `Side (54)`.
    public enum State {
        /// The field is not in the message.
        ABSENT,

        /// The field has a side, which may be one the venue does not support.
        VALID,

        /// The field is in the message, and is empty or not a side.
        INVALID
    }

    /// A field that is not in the message.
    public static final OeMassCancelSide ABSENT = new OeMassCancelSide(State.ABSENT, OeSide.UNKNOWN);

    /// A field that is empty or not a side.
    public static final OeMassCancelSide INVALID = new OeMassCancelSide(State.INVALID, OeSide.UNKNOWN);

    /// Checks that there is a side exactly when the state is [State#VALID].
    public OeMassCancelSide {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(side, "side");
        if ((state == State.VALID) == (side == OeSide.UNKNOWN)) {
            throw new IllegalArgumentException("a mass cancel's side is " + state + " with " + side);
        }
    }

    /// Returns the result for a field that is in the message.
    ///
    /// @param side the side the dialect reads, [OeSide#UNKNOWN] when the field is empty or not a side
    /// @return a valid side, or [#INVALID]
    public static OeMassCancelSide of(final OeSide side) {
        return side == OeSide.UNKNOWN ? INVALID : new OeMassCancelSide(State.VALID, side);
    }
}
