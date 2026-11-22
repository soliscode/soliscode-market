/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.admin;

/// Thrown by AdminTransport.send() when no response is received within the configured timeout.
public class AdminTimeoutException extends RuntimeException {

    /// Creates a new timeout exception.
    ///
    /// @param targetName the logical name of the target process
    /// @param timeoutMs the timeout duration in milliseconds
    public AdminTimeoutException(final String targetName, final long timeoutMs) {
        super("Admin command to '" + targetName + "' timed out after " + timeoutMs + "ms");
    }
}
