/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

/// Thrown when a pool-exhaustion-policy of THROW is configured and a pool has no free entries.
public final class PoolExhaustedException extends RuntimeException {

    /// Creates an exception with the given message.
    ///
    /// @param message the detail message
    public PoolExhaustedException(final String message) {
        super(message);
    }
}
