/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.function.Consumer;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.MarketDataOutput;
import com.soliscode.market.marketdata.MatchingEventCodec;
import com.soliscode.market.matching.BookChangedBuffer;
import com.soliscode.market.matching.BookChangedBufferPool;
import com.soliscode.market.matching.BookDeltaBufferPool;
import com.soliscode.market.matching.MutableBookDelta;

/// T-0266 — a matching cluster member's market data: the processors of one shard send their book
/// snapshots and deltas through [#bookChangedTransport] and [#bookDeltaTransport], and their trades,
/// trading states and system events to [#producer], as they send them to the MD event channel in
/// the other topologies (ADR-033). Here each event is encoded at once, on the service thread, with
/// [MatchingEventCodec], and written to the shard's output stream ([MarketDataOutput]); a pooled
/// buffer goes straight back to its pool. Nothing is allocated per event.
///
/// The output is set when the shard's service starts; until then the events are dropped.
///
/// Thread safety: the shard's service thread only.
public final class ClusterMarketData {

    /// The longest encoded event an output-stream record holds.
    public static final int MAX_EVENT_BYTES = ClusterProtocol.MAX_RECORD_LENGTH - ClusterProtocol.OUT_MD_BODY_OFFSET;

    private final BookChangedBufferPool bookPool;
    private final @Nullable BookDeltaBufferPool deltaPool;
    private final MatchingEventCodec codec = new MatchingEventCodec();
    private final byte[] scratch = new byte[MAX_EVENT_BYTES];
    private final UnsafeBuffer scratchView = new UnsafeBuffer(scratch);
    private final Transport<BookChanged, BookChanged> bookChanged = new BookTransport<>(false);
    private final Transport<BookDelta, BookDelta> bookDelta = new BookTransport<>(true);
    private final MatchingEventListener producer = new Producer();
    private volatile @Nullable MarketDataOutput output;

    /// Creates a shard's market data.
    ///
    /// @param bookPoolArg the shard's BookChanged buffer pool
    /// @param deltaPoolArg the shard's BookDelta buffer pool, or `null` without deltas
    /// @param bookDepth the deepest book snapshot (`market.matching.book-changed-max-depth`)
    /// @param deltaEntries the most entries of a delta (`market.market-data.incremental.max-delta-entries`),
    ///     0 without deltas
    /// @throws IllegalStateException if either does not fit an output-stream record
    public ClusterMarketData(final BookChangedBufferPool bookPoolArg, final @Nullable BookDeltaBufferPool deltaPoolArg,
            final int bookDepth, final int deltaEntries) {
        if (MatchingEventCodec.bookChangedMaxSize(bookDepth) > MAX_EVENT_BYTES) {
            throw new IllegalStateException("market.matching.book-changed-max-depth " + bookDepth
                    + ": a book snapshot would not fit the matching cluster's output-stream record ("
                    + MAX_EVENT_BYTES + " bytes)");
        }
        if (deltaPoolArg != null && MatchingEventCodec.bookDeltaMaxSize(deltaEntries) > MAX_EVENT_BYTES) {
            throw new IllegalStateException("market.market-data.incremental.max-delta-entries " + deltaEntries
                    + ": a book delta would not fit the matching cluster's output-stream record ("
                    + MAX_EVENT_BYTES + " bytes)");
        }
        this.bookPool = bookPoolArg;
        this.deltaPool = deltaPoolArg;
    }

    /// Sets where the events go: the shard's output stream, once its service starts.
    ///
    /// @param outputArg the output
    public void output(final MarketDataOutput outputArg) {
        this.output = outputArg;
    }

    /// The transport the processors send their book snapshots to.
    ///
    /// @return the transport
    public Transport<BookChanged, BookChanged> bookChangedTransport() {
        return bookChanged;
    }

    /// The transport the processors send their book deltas to.
    ///
    /// @return the transport
    public Transport<BookDelta, BookDelta> bookDeltaTransport() {
        return bookDelta;
    }

    /// The listener the processors send their trades, trading states and system events to.
    ///
    /// @return the listener
    public MatchingEventListener producer() {
        return producer;
    }

    /// The shard's BookDelta pool, or `null` without deltas.
    ///
    /// @return the pool
    public @Nullable BookDeltaBufferPool deltaPool() {
        return deltaPool;
    }

    private void write(final int length) {
        MarketDataOutput out = output;
        if (out != null) {
            out.write(scratchView, 0, length);
        }
    }

    /// Encodes and writes a book event, then returns its buffer to its pool.
    private final class BookTransport<T> implements Transport<T, T> {
        private final boolean delta;

        BookTransport(final boolean deltaArg) {
            this.delta = deltaArg;
        }

        @Override
        public boolean send(final T message) {
            if (delta) {
                MutableBookDelta buffer = (MutableBookDelta) message;
                write(codec.encodeBookDelta(buffer, scratch, 0));
                BookDeltaBufferPool pool = deltaPool;
                if (pool != null) {
                    pool.release(buffer);
                }
            } else {
                BookChangedBuffer buffer = (BookChangedBuffer) message;
                write(codec.encodeBookChanged(buffer, scratch, 0));
                bookPool.release(buffer);
            }
            return true;
        }

        @Override
        public @Nullable T poll() {
            return null;
        }

        @Override
        public int drain(final Consumer<T> handler, final int limit) {
            return 0;
        }

        @Override
        public void close() {
            // The output stream belongs to the service.
        }
    }

    /// Encodes and writes the events that carry no pooled buffer.
    private final class Producer implements MatchingEventListener {
        @Override
        public void onTrade(final int instrumentId, final long tradeId, final long price, final long quantity,
                final boolean aggressorIsBuy, final long executionTimeNanos) {
            write(codec.encodeTrade(instrumentId, tradeId, price, quantity, aggressorIsBuy, executionTimeNanos,
                    scratch, 0));
        }

        @Override
        public void onSecurityState(final int instrumentId, final TradingState state, final int reasonCode,
                final long eventTimeNanos) {
            write(codec.encodeSecurityState(instrumentId, state, reasonCode, eventTimeNanos, scratch, 0));
        }

        @Override
        public void onSystemEvent(final int eventCode, final long eventTimeNanos) {
            write(codec.encodeSystemEvent(eventCode, eventTimeNanos, scratch, 0));
        }
    }
}
