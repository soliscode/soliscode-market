/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

/// T-0307: a batch of audit trade records, or its position, could not be written.
public final class AuditWriteException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /// Creates the exception.
    ///
    /// @param message what failed
    /// @param cause why
    public AuditWriteException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
