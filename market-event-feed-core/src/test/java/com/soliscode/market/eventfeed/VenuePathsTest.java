/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.eventfeed.sink.InMemoryFeedSink;
import com.soliscode.market.eventfeed.source.VenueSources;
import com.soliscode.market.eventfeed.venue.VenueFeed;
import com.soliscode.market.eventfeed.venue.VenueProjections;

import static org.assertj.core.api.Assertions.assertThat;

/// The venue's paths, and the sources of [VenueFeed]. T-0617 (ADR 067, section 8): no RFQ journal among them.
@Tag("unit")
class VenuePathsTest {

    @TempDir
    Path tmp;

    @Test
    @DisplayName("the venue's directories are the queues' and the book-changed log's, and no RFQ journal")
    void theVenuesDirectories() {
        Path events = tmp.resolve("events-log");
        VenuePaths paths = new VenuePaths(tmp.resolve("commands"), events, tmp.resolve("admin"));

        assertThat(paths.all()).containsExactly(tmp.resolve("commands"), events,
                events.resolve(VenueSources.BOOK_CHANGED_SUBDIR), tmp.resolve("admin"));
    }

    @Test
    @DisplayName("the feed over the venue's queues has no RFQ journal source")
    void theFeedHasNoRfqJournalSource() {
        VenuePaths paths = new VenuePaths(tmp.resolve("commands"), tmp.resolve("events"), tmp.resolve("admin"));
        try (FeedRuntime runtime = VenueFeed.builder(paths, VenueProjections.builder().build())
                .sink(new InMemoryFeedSink()).build()) {
            runtime.doWork();
            assertThat(runtime.status().sources()).extracting(SourceStatus::name).containsExactly(
                    VenueSources.COMMAND_LOG, VenueSources.ADMIN_BROADCAST, VenueSources.EVENT_LOG,
                    VenueSources.BOOK_CHANGED);
        }
    }
}
