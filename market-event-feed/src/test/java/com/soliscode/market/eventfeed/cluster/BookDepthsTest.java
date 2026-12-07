/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.cluster;

import java.util.Arrays;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.MatchingEventCodec;
import com.soliscode.market.eventfeed.StateCodec;
import com.soliscode.market.transport.chronicle.BookChangedLogRecord;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0524 (ADR 063, section 4) — the books a matching cluster's market data makes for the feed: a snapshot sets one,
/// a delta changes it, a delta before any snapshot makes none, applying again changes nothing, and the books are
/// saved with the checkpoint.
@Tag("unit")
class BookDepthsTest {

    private static final int INSTRUMENT = 7;
    private static final int ADD = 0;
    private static final int DELETE = 2;

    private final MatchingEventCodec codec = new MatchingEventCodec();
    private final BookDepths depths = new BookDepths();

    @Test
    @DisplayName("a delta before any snapshot makes no book; a snapshot sets it and a delta changes it")
    void aSnapshotSetsTheBookAndADeltaChangesIt() {
        assertThat(depths.apply(delta(new long[] {0, 101L, 3L, ADD}))).as("no snapshot yet").isNull();

        BookChangedLogRecord book = depths.apply(snapshot(new long[] {100L, 5L, 99L, 2L}, new long[] {102L, 4L}));
        assertThat(levels(book)).isEqualTo("bids 100x5 99x2 | asks 102x4");

        BookChangedLogRecord after = depths.apply(delta(new long[] {0, 101L, 3L, ADD}, new long[] {0, 99L, 0L,
                DELETE}, new long[] {1, 102L, 1L, ADD}));
        assertThat(levels(after)).as("an add above the best, a delete, a level's new quantity")
                .isEqualTo("bids 101x3 100x5 | asks 102x1");

        BookChangedLogRecord again = depths.apply(delta(new long[] {0, 101L, 3L, ADD}, new long[] {0, 99L, 0L,
                DELETE}, new long[] {1, 102L, 1L, ADD}));
        assertThat(levels(again)).as("applied again: the same book").isEqualTo(levels(after));
    }

    @Test
    @DisplayName("the books are saved with the checkpoint, and a delta after a restore applies to the saved book")
    void theBooksAreSavedWithTheCheckpoint() {
        depths.apply(snapshot(new long[] {100L, 5L}, new long[] {102L, 4L}));
        StateCodec out = StateCodec.writer();
        depths.save(out);

        BookDepths restored = new BookDepths();
        restored.restore(StateCodec.reader(out.toByteArray()));
        assertThat(levels(restored.apply(delta(new long[] {1, 103L, 6L, ADD}))))
                .isEqualTo("bids 100x5 | asks 102x4 103x6");

        restored.clear();
        assertThat(restored.apply(delta(new long[] {1, 103L, 6L, ADD}))).as("cleared: cold").isNull();
    }

    @Test
    @DisplayName("a record that is not of the encoding is refused, and one that is no book makes none")
    void otherRecordsMakeNoBook() {
        assertThatThrownBy(() -> depths.apply(new byte[] {99, 1, 2})).isInstanceOf(RuntimeException.class);
        byte[] state = new byte[MatchingEventCodec.bookChangedMaxSize(4)];
        int length = codec.encodeSecurityState(INSTRUMENT, com.soliscode.market.api.TradingState.HALTED, 0, 1L,
                state, 0);
        assertThat(depths.apply(Arrays.copyOf(state, length))).isNull();
    }

    private byte[] snapshot(final long[] bids, final long[] asks) {
        BookChanged book = new BookChanged() {
            @Override public int instrumentId() { return INSTRUMENT; }
            @Override public int bidLevelCount() { return bids.length / 2; }
            @Override public int askLevelCount() { return asks.length / 2; }
            @Override public long bidPrice(final int level) { return bids[2 * level]; }
            @Override public long bidQuantity(final int level) { return bids[2 * level + 1]; }
            @Override public long askPrice(final int level) { return asks[2 * level]; }
            @Override public long askQuantity(final int level) { return asks[2 * level + 1]; }
        };
        byte[] out = new byte[MatchingEventCodec.bookChangedMaxSize(16)];
        return Arrays.copyOf(out, codec.encodeBookChanged(book, out, 0));
    }

    /// A delta of entries `{side, price, quantity, action}`.
    private byte[] delta(final long[]... entries) {
        BookDelta delta = new BookDelta() {
            @Override public long sequenceNumber() { return 2L; }
            @Override public int instrumentId() { return INSTRUMENT; }
            @Override public int entryCount() { return entries.length; }
            @Override public int side(final int entry) { return (int) entries[entry][0]; }
            @Override public long price(final int entry) { return entries[entry][1]; }
            @Override public long quantity(final int entry) { return entries[entry][2]; }
            @Override public int updateAction(final int entry) { return (int) entries[entry][3]; }
            @Override public int orderCount(final int entry) { return 0; }
        };
        byte[] out = new byte[MatchingEventCodec.bookDeltaMaxSize(16)];
        return Arrays.copyOf(out, codec.encodeBookDelta(delta, out, 0));
    }

    private static String levels(final BookChangedLogRecord book) {
        StringBuilder text = new StringBuilder("bids");
        for (int i = 0; i < book.bidLevelCount(); i++) {
            text.append(' ').append(book.bidPrice(i)).append('x').append(book.bidQuantity(i));
        }
        text.append(" | asks");
        for (int i = 0; i < book.askLevelCount(); i++) {
            text.append(' ').append(book.askPrice(i)).append('x').append(book.askQuantity(i));
        }
        return text.toString();
    }
}
