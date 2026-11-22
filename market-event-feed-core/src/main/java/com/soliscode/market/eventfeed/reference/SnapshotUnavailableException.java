/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.reference;

/// The venue's admin REST API could not be read for a reference-data resync (T-0189). Transient:
/// the projection retries with backoff.
public final class SnapshotUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /// Creates the exception.
    ///
    /// @param message what could not be read, and why
    /// @param cause the underlying failure, or `null`
    public SnapshotUnavailableException(final String message, final Throwable cause) {
        super(message, cause);
    }

    /// Creates the exception without a cause.
    ///
    /// @param message what could not be read, and why
    public SnapshotUnavailableException(final String message) {
        super(message);
    }
}
