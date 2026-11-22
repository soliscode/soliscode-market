/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// Reads the system clock directly, which venue code may not do.
public final class Clock {

    private Clock() {
    }

    /// The time of day.
    ///
    /// @return milliseconds since the epoch
    public static long now() {
        return System.currentTimeMillis();
    }
}
