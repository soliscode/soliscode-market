/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.List;

/// Ranks and selects quotes from the collected set when the quote window closes.
///
/// Thread safety: single-threaded access within the RFQ consumer thread.
public interface QuoteSelectionStrategy {

    /// Ranks the given quotes and returns them in priority order (best first).
    ///
    /// The input list contains only quotes with status `ACTIVE_TRADEABLE`.
    /// The returned list determines the presentation order to the requester.
    /// The first element is the best quote.
    ///
    /// @param quotes the collected quotes to rank; not empty
    /// @param side the RFQ side; determines price ranking direction
    ///
    /// @return ranked quotes in priority order (best first); never null or empty
    List<Quote> rank(List<Quote> quotes, Side side);

    /// T-0304 (Feature 011 Rule TE-4): ranks as [#rank(List, Side)], each quote's size taken as at
    /// most `sizeCap`, the quantity it would execute (under the `MINIMUM` quantity policy, the
    /// requested quantity). A strategy that does not rank by size ignores the cap.
    ///
    /// @param quotes the collected quotes to rank; not empty
    /// @param side the RFQ side; determines price ranking direction
    /// @param sizeCap the most of each quote's size that counts; `Long.MAX_VALUE` for no cap
    /// @return ranked quotes in priority order (best first); never null or empty
    default List<Quote> rank(final List<Quote> quotes, final Side side, final long sizeCap) {
        return rank(quotes, side);
    }
}
