/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.market;

import java.lang.management.ManagementFactory;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import net.openhft.chronicle.bytes.Bytes;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.PriceScale;
import com.soliscode.market.eventfeed.sink.InMemoryFeedSink;
import com.soliscode.market.eventfeed.source.OpenResult;
import com.soliscode.market.transport.chronicle.BookChangedLogCodec;
import com.soliscode.market.transport.chronicle.BookChangedLogRecord;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0191 — the conflated `book` table.
class BookProjectionTest {

    private final AtomicLong now = new AtomicLong(1_000L);
    private final InMemoryFeedSink sink = new InMemoryFeedSink();
    private final BookProjection projection = new BookProjection(3, 250L, now::get);

    @Test
    @DisplayName("the row flattens the top levels best first with zeros beyond the book")
    void theRowFlattensTheTopLevelsBestFirstWithZerosBeyondTheBook() {
        projection.onRecord(book(7, new long[][] {{100, 5}, {99, 7}}, new long[][] {{101, 2}}), 11L, sink);
        projection.onTick(now.get(), sink);

        assertThat(row(7)).containsEntry("instrumentId", 7L).containsEntry("bidLevels", 2L)
                .containsEntry("askLevels", 1L)
                .containsEntry("bid1Px", px(100L)).containsEntry("bid1Qty", 5L)
                .containsEntry("bid2Px", px(99L)).containsEntry("bid2Qty", 7L)
                .containsEntry("bid3Px", px(0L)).containsEntry("bid3Qty", 0L)
                .containsEntry("ask1Px", px(101L)).containsEntry("ask1Qty", 2L)
                .containsEntry("ask2Px", px(0L)).containsEntry("srcSeq", 11L);
    }

    @Test
    @DisplayName("levels beyond the configured depth are dropped")
    void levelsBeyondTheConfiguredDepthAreDropped() {
        projection.onRecord(book(7, new long[][] {{100, 1}, {99, 1}, {98, 1}, {97, 1}}, new long[0][]), 1L, sink);
        projection.onTick(now.get(), sink);

        assertThat(row(7)).containsEntry("bidLevels", 3L).containsEntry("bid3Px", px(98L)).doesNotContainKey("bid4Px");
    }

    @Test
    @DisplayName("updates within an interval are conflated to the latest and emitted once per interval")
    void updatesWithinAnIntervalAreConflatedToTheLatestAndEmittedOncePerInterval() {
        projection.onRecord(book(7, new long[][] {{100, 1}}, new long[0][]), 1L, sink);
        projection.onTick(now.get(), sink);
        long rowsAfterFirst = sink.operations();

        now.addAndGet(100);
        projection.onRecord(book(7, new long[][] {{100, 2}}, new long[0][]), 2L, sink);
        projection.onRecord(book(7, new long[][] {{100, 3}}, new long[0][]), 3L, sink);
        projection.onTick(now.get(), sink);
        assertThat(sink.operations()).as("still within the interval").isEqualTo(rowsAfterFirst);

        now.addAndGet(150);
        projection.onTick(now.get(), sink);
        assertThat(sink.operations()).isEqualTo(rowsAfterFirst + 1);
        assertThat(row(7)).containsEntry("bid1Qty", 3L).containsEntry("srcSeq", 3L);

        now.addAndGet(1_000);
        projection.onTick(now.get(), sink);
        assertThat(sink.operations()).as("nothing changed: no row").isEqualTo(rowsAfterFirst + 1);
    }

    @Test
    @DisplayName("under a sustained rate emits per instrument never exceed one per interval and heap stays flat")
    void underASustainedRateEmitsPerInstrumentNeverExceedOnePerIntervalAndHeapStaysFlat() {
        int instruments = 20;
        long ticks = 10_000;
        long retainedAtWarmUp = 0;
        for (long t = 0; t < ticks; t++) {
            now.addAndGet(1); // 1 ms per tick: every instrument updates every millisecond
            for (int i = 0; i < instruments; i++) {
                projection.onRecord(book(i, new long[][] {{100 + t % 7, t}}, new long[0][]), t, sink);
            }
            projection.onTick(now.get(), sink);
            if (t == 1_000) {
                retainedAtWarmUp = retainedHeap();
            }
        }
        // 10 s at 250 ms per row: at most one row per instrument per interval (plus the first).
        assertThat(sink.operations()).isLessThanOrEqualTo((long) instruments * (ticks / 250 + 1));
        assertThat(sink.rows(BookProjection.ENTITY)).hasSize(instruments);
        assertThat(retainedHeap() - retainedAtWarmUp).as("retained heap growth, bytes")
                .isLessThan(8L * 1024 * 1024);
    }

    private static long retainedHeap() {
        for (int i = 0; i < 3; i++) {
            System.gc();
        }
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    @Test
    @DisplayName("a source reset clears the table and the next entry restores the row")
    void aSourceResetClearsTheTableAndTheNextEntryRestoresTheRow() {
        projection.onRecord(book(7, new long[][] {{100, 5}}, new long[0][]), 1L, sink);
        projection.onTick(now.get(), sink);

        projection.onSourceReset(OpenResult.COLD_START, sink);
        assertThat(sink.rows(BookProjection.ENTITY)).isEmpty();

        projection.onRecord(book(7, new long[][] {{90, 1}}, new long[0][]), 9L, sink);
        projection.onTick(now.get(), sink);
        assertThat(row(7)).containsEntry("bid1Px", px(90L));
    }

    @Test
    @DisplayName("a change not yet emitted survives saving and restoring the state")
    void aChangeNotYetEmittedSurvivesSavingAndRestoringTheState() {
        projection.onRecord(book(7, new long[][] {{100, 5}}, new long[0][]), 1L, sink);
        projection.onTick(now.get(), sink);
        now.addAndGet(10);
        projection.onRecord(book(7, new long[][] {{101, 6}}, new long[0][]), 2L, sink); // conflated, pending

        BookProjection restored = new BookProjection(3, 250L, now::get);
        restored.restoreState(projection.saveState());
        now.addAndGet(250);
        restored.onTick(now.get(), sink);

        assertThat(row(7)).containsEntry("bid1Px", px(101L)).containsEntry("bid1Qty", 6L).containsEntry("srcSeq", 2L);
    }

    private Map<String, Object> row(final int instrumentId) {
        return sink.row(BookProjection.ENTITY, Integer.toString(instrumentId)).orElseThrow().fields();
    }

    private static BookChangedLogRecord book(final int instrumentId, final long[][] bids, final long[][] asks) {
        Bytes<?> bytes = Bytes.allocateElasticOnHeap();
        bytes.writeInt(instrumentId).writeInt(bids.length).writeInt(asks.length);
        for (final long[] level : bids) {
            bytes.writeLong(level[0]).writeLong(level[1]);
        }
        for (final long[] level : asks) {
            bytes.writeLong(level[0]).writeLong(level[1]);
        }
        BookChangedLogRecord record = new BookChangedLogRecord();
        BookChangedLogCodec.decode(bytes, record);
        return record;
    }

    /// A price as the feed writes it: a decimal string (T-0290, row v2).
    private static String px(final long price) {
        return PriceScale.format(price);
    }
}
