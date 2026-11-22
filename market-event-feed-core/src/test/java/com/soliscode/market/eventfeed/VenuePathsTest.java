/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

import java.nio.file.Path;
import java.util.Objects;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.eventfeed.market.TradeStatsProjection;
import com.soliscode.market.eventfeed.sink.InMemoryFeedSink;
import com.soliscode.market.eventfeed.source.VenueSources;
import com.soliscode.market.eventfeed.venue.VenueFeed;
import com.soliscode.market.eventfeed.venue.VenueProjections;
import com.soliscode.market.transport.chronicle.ChronicleRfqEventJournal;
import com.soliscode.market.transport.codec.sbe.RfqEventCodec;
import com.soliscode.market.transport.codec.sbe.SbeCodec;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0307: the RFQ event journal among the venue's paths, and as an optional source of [VenueFeed].
class VenuePathsTest {

    @TempDir
    Path tmp;

    @Test
    @DisplayName("the rfq journal defaults to where the venue keeps it and is among the excluded directories")
    void theRfqJournalDefaultsToWhereTheVenueKeepsItAndIsAmongTheExcludedDirectories() {
        Path events = tmp.resolve("events-log");
        VenuePaths paths = new VenuePaths(tmp.resolve("commands"), events, tmp.resolve("admin"));

        assertThat(paths.rfqEventLogDir()).isEqualTo(tmp.resolve("events-log-rfq").resolve("events"));
        assertThat(paths.all()).containsExactly(tmp.resolve("commands"), events,
                events.resolve(VenueSources.BOOK_CHANGED_SUBDIR), tmp.resolve("admin"),
                tmp.resolve("events-log-rfq/events"));
    }

    @Test
    @DisplayName("without an rfq journal the feed reads the others alone")
    void withoutAnRfqJournalTheFeedReadsTheOthersAlone() {
        VenuePaths paths = new VenuePaths(tmp.resolve("commands"), tmp.resolve("events"), tmp.resolve("admin"),
                null);

        assertThat(paths.all()).hasSize(4);
        try (FeedRuntime runtime = VenueFeed.builder(paths, VenueProjections.builder().build())
                .sink(new InMemoryFeedSink()).build()) {
            runtime.doWork();
            assertThat(runtime.status().source(VenueSources.RFQ_EVENTS)).isEmpty();
        }
    }

    @Test
    @DisplayName("an rfq journal that does not exist stays not present until the venue writes it")
    void anRfqJournalThatDoesNotExistStaysNotPresentUntilTheVenueWritesIt() {
        Path events = tmp.resolve("events");
        VenuePaths paths = new VenuePaths(tmp.resolve("commands"), events, tmp.resolve("admin"));
        InMemoryFeedSink sink = new InMemoryFeedSink();
        TradeStatsProjection tradeStats = new TradeStatsProjection(new SbeCodec(), 0L, 64, () -> 1_000L);
        VenueProjections projections = VenueProjections.builder().rfqEvents(tradeStats.rfqEvents()).build();
        try (FeedRuntime runtime = VenueFeed.builder(paths, projections).sink(sink).build()) {
            assertThat(runtime.doWork()).isZero();
            assertThat(runtime.status().source(VenueSources.RFQ_EVENTS)).map(SourceStatus::open).contains(false);
            Path journalDir = Objects.requireNonNull(paths.rfqEventLogDir());
            assertThat(journalDir).doesNotExist();

            try (ChronicleRfqEventJournal journal = new ChronicleRfqEventJournal(journalDir)) {
                journal.append(new RfqEventCodec.Journaled(RfqEvent.TRADE_EXECUTED, 3, 0, 31L, 41L, 7, 0,
                        101_000_000_000L, 25L, 0L, 0L, 0L, 0L, -1, 0L, 1, 51L, "", 1, 1_234L));
            }
            assertThat(runtime.doWork()).isEqualTo(1);
            assertThat(sink.events(TradeStatsProjection.TRADES)).singleElement()
                    .satisfies(e -> assertThat(e.record().fields()).containsEntry("mechanism", "RFQ"));
            assertThat(runtime.status().source(VenueSources.RFQ_EVENTS)).map(SourceStatus::open).contains(true);
        }
    }
}
