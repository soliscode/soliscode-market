/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.source;

import net.openhft.chronicle.bytes.Bytes;

import org.jspecify.annotations.Nullable;

/// Decodes one Chronicle entry into a record.
///
/// @param <R> the record type (may be a reused flyweight)
@FunctionalInterface
public interface FrameDecoder<R> {

    /// Returns the decoded record, or `null` to skip an empty or unusable entry.
    ///
    /// @param bytes the entry, positioned at its start
    /// @return the decoded record, or `null` to skip an empty or unusable entry
    @Nullable R decode(Bytes<?> bytes);
}
