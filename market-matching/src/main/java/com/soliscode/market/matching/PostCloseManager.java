/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.PostCloseMode;

/// Enforces POST_CLOSE order validation. Feature 016.
///
/// Called by `InstrumentProcessor` before accepting a new order when the
/// instrument is in POST_CLOSE state.
///
/// Thread safety: NOT thread-safe. Single-threaded access from the matching thread only.
public final class PostCloseManager {

    private final PostCloseMode mode;
    private final ClosingPriceStore closingPriceStore;

    /// Creates a post-close manager.
    ///
    /// @param modeArg the post-close order acceptance policy
    /// @param closingPriceStoreArg the store holding the official closing price
    public PostCloseManager(final PostCloseMode modeArg, final ClosingPriceStore closingPriceStoreArg) {
        this.mode = modeArg;
        this.closingPriceStore = closingPriceStoreArg;
    }

    /// Validates whether a new order is permitted in POST_CLOSE state.
    ///
    /// @param command the new order command
    /// @param instrumentId the instrument ID (used to look up closing price)
    ///
    /// @return `true` if the order is accepted; `false` if it should be rejected
    public boolean validateOrder(final MatchingCommand command, final int instrumentId) {
        if (mode == PostCloseMode.NO_ENTRY) {
            return false;
        }
        if (mode == PostCloseMode.TRADE_AT_LAST) {
            long closingPrice = closingPriceStore.get(instrumentId);
            if (closingPrice == 0) {
                // No closing price recorded — reject
                return false;
            }
            return command.price() == closingPrice;
        }
        return false;
    }

    /// Returns the configured post-close mode.
    ///
    /// @return the `PostCloseMode`
    public PostCloseMode mode() { return mode; }
}
