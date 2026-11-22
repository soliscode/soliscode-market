/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Discriminator for synthetic timer commands in the RFQ engine.
public enum TimerType {
    /// RFQ quote collection window has expired.
    WINDOW_EXPIRED(1),
    /// An individual dealer quote has expired.
    QUOTE_EXPIRED(2);

    private final int wireValue;

    TimerType(final int wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /// Returns the SBE wire value for this timer type.
    ///
    /// @return the wire value
    public int wireValue() {
        return wireValue;
    }
}
