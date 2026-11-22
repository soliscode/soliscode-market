/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.spi;

/// Thrown by the MD plugin registry when boot-time plugin validation
/// fails: duplicate `(formatId, schemaVersion)` pairs (Rule PLG-3),
/// missing required channels, or unrecoverable {@link MdSbeFormatPlugin#start()}
/// failure.
///
/// Wrapping callback exceptions: NOT thrown for runtime callback
/// failures — those are caught by the dispatcher and logged per
/// Rule PLG-6.
public class MdSbePluginException extends RuntimeException {

    /// Creates an exception with the given detail message.
    ///
    /// @param message the detail message
    public MdSbePluginException(final String message) {
        super(message);
    }

    /// Creates an exception with the given detail message and cause.
    ///
    /// @param message the detail message
    /// @param cause   the underlying cause
    public MdSbePluginException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
