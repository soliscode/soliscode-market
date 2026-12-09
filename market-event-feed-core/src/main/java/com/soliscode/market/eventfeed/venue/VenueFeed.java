/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.venue;

import com.soliscode.market.eventfeed.FeedRuntime;
import com.soliscode.market.eventfeed.VenuePaths;
import com.soliscode.market.eventfeed.source.VenueSources;

/// Assembles a [FeedRuntime] over a Topology B venue's queues (ADR-037 §1).
/// Every source is registered — including those with no projections — so each
/// one is tracked on `feed-status`. Sources are polled in the order command log,
/// admin broadcast, event log, book-changed log. T-0617 (ADR 067, section 8): RFQ's output is a source the
/// caller adds, read from RFQ's cluster.
public final class VenueFeed {

    private VenueFeed() {
    }

    /// Returns a runtime builder with the venue sources registered; the caller adds the sink,
    /// checkpoint store, clock and intervals, then builds.
    ///
    /// @param paths where the venue keeps its queues
    /// @param projections what to run over each source
    /// @return a runtime builder with the venue sources registered
    public static FeedRuntime.Builder builder(final VenuePaths paths, final VenueProjections projections) {
        return FeedRuntime.builder()
                .source(VenueSources.commandLog(paths.commandLogDir()), projections.commandLog())
                .source(VenueSources.adminBroadcast(paths.adminBroadcastDir()), projections.adminBroadcast())
                .source(VenueSources.eventLog(paths.eventLogDir()), projections.eventLog())
                .source(VenueSources.bookChanged(paths.eventLogDir()), projections.bookChanged())
                .stateful(projections.stateful());
    }
}
