/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq.strategy;

import java.util.Comparator;
import java.util.List;

import com.soliscode.market.api.Quote;

/// T-0309 (Feature 011 design "Where it is captured: the engine"): the strategies' sort, an
/// insertion sort over the list itself (`get` and `set`, indexed loops), stable as `List.sort` is,
/// so that ranking allocates nothing: `List.sort` takes TimSort's scratch array from 32 quotes. The
/// list holds at most `market.rfq.max-dealers` quotes (1,024 at most).
///
/// Thread safety: stateless.
final class QuoteSort {

    private QuoteSort() {
    }

    /// Sorts the list in place, stably: equal quotes keep their order.
    ///
    /// @param quotes the list, modifiable
    /// @param order the order
    static void sort(final List<Quote> quotes, final Comparator<Quote> order) {
        int n = quotes.size();
        for (int i = 1; i < n; i++) {
            Quote key = quotes.get(i);
            int j = i - 1;
            while (j >= 0 && order.compare(quotes.get(j), key) > 0) {
                quotes.set(j + 1, quotes.get(j));
                j--;
            }
            quotes.set(j + 1, key);
        }
    }
}
