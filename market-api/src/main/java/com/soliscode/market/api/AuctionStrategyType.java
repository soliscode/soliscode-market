/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Config-level discriminator selecting the AuctionStrategy implementation.
/// Resolved by market-app at startup. Feature 016.
public enum AuctionStrategyType {
    /// Max-volume price with minimum-surplus / reference-price / high-price tie-breaking (Rule AU-2).
    MAX_VOLUME,
    /// Max-volume price with midpoint tie-breaking (Rule AU-3).
    MAX_VOLUME_MIDPOINT
}
