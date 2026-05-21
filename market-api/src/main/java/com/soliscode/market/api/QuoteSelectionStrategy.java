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
}
