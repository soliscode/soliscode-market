/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// The wire protocol of an order-entry session (Feature 042 Rule SET-1).
public enum OrderEntryProtocol {
    /// FIX 4.4 tag-value, through Artio.
    FIX,
    /// FIXP 1.1 with SBE application messages, through the venue's own session layer.
    FIXP
}
