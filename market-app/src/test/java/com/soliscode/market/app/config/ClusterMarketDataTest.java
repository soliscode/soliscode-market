/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.marketdata.MatchingEventCodec;
import com.soliscode.market.matching.BookChangedBuffer;
import com.soliscode.market.matching.BookChangedBufferPool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0266 — a cluster member's market data: each event encoded as the market-data processes decode
/// it, written to the output, its pooled buffer back in the pool at once.
class ClusterMarketDataTest {

    private final List<byte[]> written = new ArrayList<>();

    @Test
    @DisplayName("a book is encoded for the market data processes and its buffer goes back")
    void aBookIsEncodedForTheMarketDataProcessesAndItsBufferGoesBack() {
        BookChangedBufferPool pool = new BookChangedBufferPool(1, 10);
        ClusterMarketData md = new ClusterMarketData(pool, null, 10, 0);
        md.output((buffer, offset, length) -> {
            byte[] copy = new byte[length];
            buffer.getBytes(offset, copy);
            written.add(copy);
        });
        BookChangedBuffer book = pool.claim();
        book.populate(7, new long[] {101}, new long[] {5}, 1, new long[] {102}, new long[] {6}, 1);
        assertThat(md.bookChangedTransport().send(book)).isTrue();
        assertThat(pool.claim()).as("the buffer is back in the pool").isNotNull();

        md.producer().onTrade(7, 99L, 101L, 5L, true, 1_000L);
        md.producer().onSecurityState(7, TradingState.HALTED, 0, 2_000L);

        List<String> decoded = new ArrayList<>();
        MatchingEventCodec codec = new MatchingEventCodec();
        for (final byte[] record : written) {
            codec.decode(record, 0, record.length, new MatchingEventListener() {
                @Override
                public void onBookChanged(final int instrumentId, final BookChanged changed) {
                    decoded.add("book " + instrumentId + " " + changed.bidPrice(0) + "x" + changed.bidQuantity(0) + " "
                            + changed.askPrice(0) + "x" + changed.askQuantity(0));
                }

                @Override
                public void onTrade(final int instrumentId, final long tradeId, final long price, final long quantity,
                        final boolean aggressorIsBuy, final long executionTimeNanos) {
                    decoded.add("trade " + instrumentId + " " + tradeId);
                }

                @Override
                public void onSecurityState(final int instrumentId, final TradingState state, final int reasonCode,
                        final long eventTimeNanos) {
                    decoded.add("state " + instrumentId + " " + state);
                }
            });
        }
        assertThat(decoded).containsExactly("book 7 101x5 102x6", "trade 7 99", "state 7 HALTED");
    }

    @Test
    @DisplayName("before its service starts the events are dropped")
    void beforeItsServiceStartsTheEventsAreDropped() {
        BookChangedBufferPool pool = new BookChangedBufferPool(1, 10);
        ClusterMarketData md = new ClusterMarketData(pool, null, 10, 0);
        BookChangedBuffer book = pool.claim();
        book.populate(7, new long[0], new long[0], 0, new long[0], new long[0], 0);
        assertThat(md.bookChangedTransport().send(book)).isTrue();
        assertThat(pool.claim()).isNotNull();
    }

    @Test
    @DisplayName("a book deeper than a record holds is refused at start")
    void aBookDeeperThanARecordHoldsIsRefusedAtStart() {
        assertThatThrownBy(() -> new ClusterMarketData(new BookChangedBufferPool(1, 40), null, 40, 0))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("book-changed-max-depth 40");
    }
}
