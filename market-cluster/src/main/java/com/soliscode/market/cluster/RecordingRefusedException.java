/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

/// T-0533 — a member's output recording holds a record that its log did not make, or is the
/// recording of another log: nothing is appended to it, and the member stops.
public final class RecordingRefusedException extends IllegalStateException {

    /// The serial version.
    private static final long serialVersionUID = 1L;

    /// Creates the exception.
    ///
    /// @param message what was found
    public RecordingRefusedException(final String message) {
        super(message);
    }
}
