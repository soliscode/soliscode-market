/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.function.Consumer;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.matching.BookChangedBuffer;
import com.soliscode.market.matching.BookChangedBufferPool;

/// T-0266 — the spike venue's market data, written to the shard's output stream as `market-app`'s
/// `ClusterMarketData` writes it, in a test encoding of this class's own: a kind byte
/// ([#BOOK], [#TRADE], [#STATE]), the instrument (int), then a book's sequence number (long) and
/// best bid and ask quantities (long, long), a trade's id (long), or a state's ordinal (int).
/// Allocation-free, as the real one is.
final class SpikeMarketData {

    static final byte BOOK = 1;
    static final byte TRADE = 2;
    static final byte STATE = 3;

    private final MarketDataOutput output;
    private final UnsafeBuffer scratch = new UnsafeBuffer(new byte[64]);

    SpikeMarketData(final MarketDataOutput outputArg) {
        this.output = outputArg;
    }

    /// The transport an instrument's processor sends its book snapshots to: written, then the buffer
    /// goes back to `pool`.
    ///
    /// @param pool the processor's BookChanged pool
    /// @return the transport
    Transport<BookChanged, BookChanged> books(final BookChangedBufferPool pool) {
        return new Transport<>() {
            @Override
            public boolean send(final BookChanged book) {
                scratch.putByte(0, BOOK);
                scratch.putInt(1, book.instrumentId());
                scratch.putLong(5, book.sequenceNumber());
                scratch.putLong(13, book.bidLevelCount() > 0 ? book.bidQuantity(0) : 0L);
                scratch.putLong(21, book.askLevelCount() > 0 ? book.askQuantity(0) : 0L);
                output.write(scratch, 0, 29);
                pool.release((BookChangedBuffer) book);
                return true;
            }

            @Override
            public @Nullable BookChanged poll() {
                return null;
            }

            @Override
            public int drain(final Consumer<BookChanged> handler, final int limit) {
                return 0;
            }

            @Override
            public void close() {
            }
        };
    }

    /// The listener a processor sends its trades and trading states to.
    ///
    /// @return the listener
    MatchingEventListener listener() {
        return new MatchingEventListener() {
            @Override
            public void onTrade(final int instrumentId, final long tradeId, final long price, final long quantity,
                    final boolean aggressorIsBuy, final long executionTimeNanos) {
                scratch.putByte(0, TRADE);
                scratch.putInt(1, instrumentId);
                scratch.putLong(5, tradeId);
                output.write(scratch, 0, 13);
            }

            @Override
            public void onSecurityState(final int instrumentId, final TradingState state, final int reasonCode,
                    final long eventTimeNanos) {
                scratch.putByte(0, STATE);
                scratch.putInt(1, instrumentId);
                scratch.putInt(5, state.ordinal());
                output.write(scratch, 0, 9);
            }
        };
    }
}
