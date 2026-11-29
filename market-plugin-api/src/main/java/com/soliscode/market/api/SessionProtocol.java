/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.NullMarked;

/// The wire protocol a configured session uses (Feature 042 Rule SET-1): each session logs on over
/// one of them only, on that protocol's port.
@NullMarked
public enum SessionProtocol {
    /// FIX 4.4 tag-value, on the order-entry FIX port (the default).
    FIX,
    /// FIXP 1.1 with SBE application messages, on the binary order-entry port
    /// (`market.order-entry.fixp.port`).
    FIXP
}
