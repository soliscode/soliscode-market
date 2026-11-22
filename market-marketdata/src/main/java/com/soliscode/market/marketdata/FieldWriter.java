/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

/// Writes a subset of FIX tag-value pairs for a single field group
/// into the encode buffer.
///
/// Implementations are stateless. The composed writer chain is
/// assembled once at startup and invoked on every encode call.
@FunctionalInterface
public interface FieldWriter {

    /// Appends FIX tag-value pairs for this field group.
    ///
    /// @param buffer the target byte array (pre-allocated)
    /// @param offset the current write position within the buffer
    /// @param entry the DepthCacheEntry to read field values from
    ///
    /// @return the new write position (offset + bytes written)
    int write(byte[] buffer, int offset, DepthCacheEntry entry);
}
