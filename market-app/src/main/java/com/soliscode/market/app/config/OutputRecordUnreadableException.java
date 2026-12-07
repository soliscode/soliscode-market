/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.Serial;

/// T-0599 (review of the branch): a shard's output record that settlement cannot read (another format version). Not
/// a plain `IllegalStateException`, which the shard's reader takes for a member that is gone and moves away from:
/// this stops the shard's reader, and settlement names the shard and the record (ADR 062, section 2).
final class OutputRecordUnreadableException extends IllegalStateException {

    @Serial
    private static final long serialVersionUID = 1L;

    /// @param message what cannot be read
    OutputRecordUnreadableException(final String message) {
        super(message);
    }
}
