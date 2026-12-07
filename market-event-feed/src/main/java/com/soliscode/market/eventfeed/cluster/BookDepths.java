/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.cluster;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.MatchingEventCodec;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.eventfeed.StateCodec;
import com.soliscode.market.transport.chronicle.BookChangedLogRecord;

/// T-0524 (ADR 063, section 4): each instrument's book, as a matching cluster's market data makes it: a snapshot
/// (`BookChanged`) sets it, a delta (`BookDelta`) changes its levels. A delta sets a level to its quantity after the
/// change, or removes it, so applying again what was applied changes nothing: a restart that reads again records
/// after the depths it saved ends at the same books.
///
/// **An instrument has no book until its first snapshot** since the books were last cleared: a delta applied to a
/// depth never seen would make a wrong book.
///
/// Thread safety: the feed thread only.
final class BookDepths {

    /// FIX `MDUpdateAction` DELETE.
    private static final int DELETE = 2;
    /// The side of a delta's bid entry.
    private static final int BID = 0;

    private final Map<Integer, Book> books = new HashMap<>();
    private final MatchingEventCodec codec = new MatchingEventCodec();
    private final Decoded decoded = new Decoded();

    /// Applies one market-data record of a matching cluster's output (`MatchingEventCodec`'s encoding): a snapshot
    /// or a delta changes its instrument's book; anything else (a trade, a trading state) changes none.
    ///
    /// @param body the encoded event
    /// @return the instrument's book after it, or `null` if it changed none (or the instrument has had no snapshot)
    /// @throws RuntimeException if the record is not of that encoding
    @Nullable BookChangedLogRecord apply(final byte[] body) {
        decoded.book = null;
        codec.decode(body, 0, body.length, decoded);
        return decoded.book;
    }

    /// Sets an instrument's book from a snapshot.
    ///
    /// @param instrumentId the instrument
    /// @param snapshot the snapshot
    /// @return the book, as the `book` projection takes it
    BookChangedLogRecord snapshot(final int instrumentId, final BookChanged snapshot) {
        Book book = new Book();
        for (int i = 0; i < snapshot.bidLevelCount(); i++) {
            book.bids.put(snapshot.bidPrice(i), snapshot.bidQuantity(i));
        }
        for (int i = 0; i < snapshot.askLevelCount(); i++) {
            book.asks.put(snapshot.askPrice(i), snapshot.askQuantity(i));
        }
        books.put(instrumentId, book);
        return book.record(instrumentId);
    }

    /// Applies a delta to an instrument's book.
    ///
    /// @param instrumentId the instrument
    /// @param delta the delta
    /// @return the book after it, or `null` if the instrument has had no snapshot
    @Nullable BookChangedLogRecord delta(final int instrumentId, final BookDelta delta) {
        Book book = books.get(instrumentId);
        if (book == null) {
            return null;
        }
        for (int i = 0; i < delta.entryCount(); i++) {
            TreeMap<Long, Long> side = delta.side(i) == BID ? book.bids : book.asks;
            if (delta.updateAction(i) == DELETE || delta.quantity(i) <= 0L) {
                side.remove(delta.price(i));
            } else {
                side.put(delta.price(i), delta.quantity(i));
            }
        }
        return book.record(instrumentId);
    }

    /// Forgets every book (a cold start).
    void clear() {
        books.clear();
    }

    /// Writes every book.
    ///
    /// @param out the state
    void save(final StateCodec out) {
        out.putInt(books.size());
        books.forEach((instrumentId, book) -> {
            out.putInt(instrumentId);
            saveSide(out, book.bids);
            saveSide(out, book.asks);
        });
    }

    /// Reads the books [#save] wrote, in place of the ones held.
    ///
    /// @param in the state
    void restore(final StateCodec in) {
        books.clear();
        int count = in.getInt();
        for (int i = 0; i < count; i++) {
            int instrumentId = in.getInt();
            Book book = new Book();
            restoreSide(in, book.bids);
            restoreSide(in, book.asks);
            books.put(instrumentId, book);
        }
    }

    private static void saveSide(final StateCodec out, final Map<Long, Long> side) {
        out.putInt(side.size());
        side.forEach((price, quantity) -> out.putLong(price).putLong(quantity));
    }

    private static void restoreSide(final StateCodec in, final Map<Long, Long> side) {
        int levels = in.getInt();
        for (int i = 0; i < levels; i++) {
            side.put(in.getLong(), in.getLong());
        }
    }

    /// The book a decoded record makes.
    private final class Decoded implements MatchingEventListener {
        private @Nullable BookChangedLogRecord book;

        @Override
        public void onBookChanged(final int instrumentId, final BookChanged snapshot) {
            book = snapshot(instrumentId, snapshot);
        }

        @Override
        public void onBookDelta(final int instrumentId, final BookDelta delta) {
            book = delta(instrumentId, delta);
        }
    }

    /// One instrument's levels: bids best (highest) first, asks best (lowest) first.
    private static final class Book {
        private final TreeMap<Long, Long> bids = new TreeMap<>(Comparator.reverseOrder());
        private final TreeMap<Long, Long> asks = new TreeMap<>();

        private BookChangedLogRecord record(final int instrumentId) {
            BookChangedLogRecord record = new BookChangedLogRecord();
            record.reset(instrumentId, bids.size(), asks.size());
            int level = 0;
            for (final Map.Entry<Long, Long> bid : bids.entrySet()) {
                record.bid(level++, bid.getKey(), bid.getValue());
            }
            level = 0;
            for (final Map.Entry<Long, Long> ask : asks.entrySet()) {
                record.ask(level++, ask.getKey(), ask.getValue());
            }
            return record;
        }
    }
}
