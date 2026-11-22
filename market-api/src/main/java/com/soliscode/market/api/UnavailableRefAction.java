/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Action taken when the peg reference price is unavailable. Feature 025.
public enum UnavailableRefAction {
    /// Accept the order and hold it dormant until the reference price becomes available.
    ACCEPT_AND_HOLD,
    /// Reject the order immediately.
    REJECT
}
