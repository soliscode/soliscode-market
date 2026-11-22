/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

/// Thrown when an admin command references an unknown instrument symbol or ID.
public class InstrumentNotFoundException extends RuntimeException {

    /// Creates an InstrumentNotFoundException with the given message.
    ///
    /// @param message detail describing the unknown symbol or ID
    public InstrumentNotFoundException(final String message) {
        super(message);
    }
}
