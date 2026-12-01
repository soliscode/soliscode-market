/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

import java.util.Objects;

/// A mass cancel's `MassCancelRequestType (530)`, parsed once: every answer to the request, a
/// throttled one's too, uses this result, so a value that is missing or too long is never taken for
/// another (F-040).
///
/// @param state whether there is a value
/// @param value the value when the state is [State#VALID], else 0
/// @param raw   the field as sent, empty when it is missing
public record OeMassCancelRequestType(State state, char value, String raw) {

    /// Whether a request has a `MassCancelRequestType (530)`.
    public enum State {
        /// The field is missing or empty.
        MISSING,

        /// The field has one character, which may be a type the venue does not support.
        VALID,

        /// The field is longer than one character.
        TOO_LONG
    }

    /// A missing or empty field.
    public static final OeMassCancelRequestType MISSING = new OeMassCancelRequestType(State.MISSING, (char) 0, "");

    /// Checks that the result has its state and its text.
    public OeMassCancelRequestType {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(raw, "raw");
    }

    /// Parses the field.
    ///
    /// @param raw the field as sent, empty when it is missing
    /// @return the result
    public static OeMassCancelRequestType of(final CharSequence raw) {
        return switch (raw.length()) {
            case 0 -> MISSING;
            case 1 -> new OeMassCancelRequestType(State.VALID, raw.charAt(0), raw.toString());
            default -> new OeMassCancelRequestType(State.TOO_LONG, (char) 0, raw.toString());
        };
    }
}
