/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

/// Governs hidden-reserve refill priority after the display clip is exhausted. Feature 023.
public enum IcebergPriorityMode {
    /// Immediate refill at the tail of the price level.
    SAME_PRIORITY,

    /// Deferred refill after all displayed orders are consumed.
    DISPLAY_FIRST
}
