/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.chronicle;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.wire.DocumentContext;
import net.openhft.chronicle.wire.Wire;

import org.jspecify.annotations.Nullable;

/// The check every reader of a Chronicle queue in this package makes on the document it opened.
///
/// Thread safety: stateless.
final class ChronicleReads {

    private ChronicleReads() {
    }

    /// The bytes of the entry `dc` holds. Does not allocate.
    ///
    /// @param dc a reading document context
    /// @return its bytes, or `null` when it holds no entry
    static @Nullable Bytes<?> entry(final DocumentContext dc) {
        if (!dc.isPresent()) {
            return null;
        }
        Wire wire = dc.wire();
        return wire == null ? null : wire.bytes();
    }
}
