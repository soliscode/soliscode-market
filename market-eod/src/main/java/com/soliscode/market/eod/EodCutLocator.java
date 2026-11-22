/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.time.LocalDate;

/// T-0247 (Feature 029 Rule EOD-2): finds where a business date ends in the settlement event
/// source: the position of its `EOD_CUT` marker, which the end-of-day run has just had the matching
/// layer emit.
@FunctionalInterface
public interface EodCutLocator {

    /// Waits for the end of `businessDate` among the events after `after`.
    ///
    /// @param businessDate the business date
    /// @param after the position the date's events start after (the cut of the date before it)
    /// @return the position of the date's marker (with several matching shards, of the last
    ///         shard's), or -1 if it did not come in time
    long awaitCut(LocalDate businessDate, long after);
}
