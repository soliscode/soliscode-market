/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.fix;

/// Thrown when a FIX field value cannot be mapped to an AdminCommandType.
public class UnknownAdminCommandException extends RuntimeException {

    /// Creates an exception with the given message.
    ///
    /// @param message detail describing the unmapped FIX field value
    public UnknownAdminCommandException(final String message) {
        super(message);
    }
}
