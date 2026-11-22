/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.market;

import java.util.function.LongSupplier;

import org.agrona.collections.Int2ObjectHashMap;
import org.agrona.collections.IntArrayList;

import com.soliscode.market.api.PriceScale;
import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.market.eventfeed.FeedSink;
import com.soliscode.market.eventfeed.Projection;
import com.soliscode.market.eventfeed.StateCodec;
import com.soliscode.market.eventfeed.StatefulProjection;
import com.soliscode.market.eventfeed.source.OpenResult;
import com.soliscode.market.transport.chronicle.BookChangedLogRecord;

/// The `book` state table (ADR-037 §3, T-0191), keyed by instrumentId: each instrument's top-of-book
/// depth from the book-changed log, **conflated**.
///
/// Every book-changed entry is a full depth snapshot, so the latest one per instrument is the whole
/// state — including on a cold start or resynchronisation, where the first entry restores the row.
/// The projection keeps one pre-sized slot per instrument (memory is bounded by the instrument
/// universe, not the event rate), overwrites it on every entry, and emits the latest state at most
/// once per `intervalMillis` per instrument ([#onTick]).
///
/// Columns: `instrumentId`, `bidLevels`, `askLevels`, then `bid<i>Px`, `bid<i>Qty`, `ask<i>Px`,
/// `ask<i>Qty` for `i` = 1…`depth` (best first; 0 where the book has fewer levels). Prices are the
/// venue's fixed-point values.
///
/// Thread safety: feed thread only.
public final class BookProjection implements Projection<BookChangedLogRecord>, StatefulProjection {

    /// Entity name.
    public static final String ENTITY = "book";

    /// T-0290 (ADR 046): 2, the prices as decimal strings.
    private static final int ROW_VERSION = 2;

    private final int depth;
    private final long intervalMillis;
    private final LongSupplier clock;
    private final Int2ObjectHashMap<Slot> slots = new Int2ObjectHashMap<>();
    private final IntArrayList dirty = new IntArrayList();
    private final String[] bidPx;
    private final String[] bidQty;
    private final String[] askPx;
    private final String[] askQty;

    /// Creates the projection.
    ///
    /// @param depthArg levels per side in a row (ADR-037 open question 3: 10)
    /// @param intervalMillisArg minimum time between two rows of one instrument (default 250 ms)
    /// @param clockArg epoch-millis clock
    public BookProjection(final int depthArg, final long intervalMillisArg, final LongSupplier clockArg) {
        if (depthArg < 1) {
            throw new IllegalArgumentException("depth must be >= 1: " + depthArg);
        }
        this.depth = depthArg;
        this.intervalMillis = Math.max(0L, intervalMillisArg);
        this.clock = clockArg;
        this.bidPx = columns("bid", "Px");
        this.bidQty = columns("bid", "Qty");
        this.askPx = columns("ask", "Px");
        this.askQty = columns("ask", "Qty");
    }

    @Override
    public void onRecord(final BookChangedLogRecord record, final long srcSeq, final FeedSink sink) {
        int instrumentId = record.instrumentId();
        Slot slot = slots.get(instrumentId);
        if (slot == null) {
            slot = new Slot(depth);
            slots.put(instrumentId, slot);
        }
        slot.bidLevels = Math.min(depth, record.bidLevelCount());
        slot.askLevels = Math.min(depth, record.askLevelCount());
        for (int i = 0; i < depth; i++) {
            boolean bid = i < slot.bidLevels;
            boolean ask = i < slot.askLevels;
            slot.bidPx[i] = bid ? record.bidPrice(i) : 0L;
            slot.bidQty[i] = bid ? record.bidQuantity(i) : 0L;
            slot.askPx[i] = ask ? record.askPrice(i) : 0L;
            slot.askQty[i] = ask ? record.askQuantity(i) : 0L;
        }
        slot.srcSeq = srcSeq;
        if (!slot.dirty) {
            slot.dirty = true;
            dirty.addInt(instrumentId);
        }
    }

    @Override
    public void onTick(final long nowMillis, final FeedSink sink) {
        int kept = 0;
        for (int i = 0; i < dirty.size(); i++) {
            int instrumentId = dirty.getInt(i);
            Slot slot = slots.get(instrumentId);
            if (nowMillis - slot.lastEmitMillis >= intervalMillis) {
                emit(instrumentId, slot, sink);
                slot.lastEmitMillis = nowMillis;
                slot.dirty = false;
            } else {
                dirty.setInt(kept++, instrumentId);
            }
        }
        while (dirty.size() > kept) {
            dirty.removeAt(dirty.size() - 1);
        }
    }

    @Override
    public void onSourceReset(final OpenResult reason, final FeedSink sink) {
        slots.clear();
        dirty.clear();
        sink.clear(ENTITY);
    }

    @Override
    public String stateKey() {
        return ENTITY;
    }

    /// T-0197: the slots, including changes not yet emitted (so a resumed feed still emits them).
    @Override
    public byte[] saveState() {
        StateCodec out = StateCodec.writer().putInt(depth).putInt(slots.size());
        slots.forEach((instrumentId, slot) -> {
            out.putInt(instrumentId).putInt(slot.bidLevels).putInt(slot.askLevels).putLong(slot.srcSeq)
                    .putBoolean(slot.dirty).putLong(slot.lastEmitMillis);
            for (int i = 0; i < depth; i++) {
                out.putLong(slot.bidPx[i]).putLong(slot.bidQty[i]).putLong(slot.askPx[i]).putLong(slot.askQty[i]);
            }
        });
        return out.toByteArray();
    }

    @Override
    public void restoreState(final byte[] state) {
        StateCodec in = StateCodec.reader(state);
        int savedDepth = in.getInt();
        slots.clear();
        dirty.clear();
        int count = in.getInt();
        for (int n = 0; n < count; n++) {
            int instrumentId = in.getInt();
            Slot slot = new Slot(depth);
            slot.bidLevels = Math.min(depth, in.getInt());
            slot.askLevels = Math.min(depth, in.getInt());
            slot.srcSeq = in.getLong();
            slot.dirty = in.getBoolean();
            slot.lastEmitMillis = in.getLong();
            for (int i = 0; i < savedDepth; i++) {
                long bp = in.getLong();
                long bq = in.getLong();
                long ap = in.getLong();
                long aq = in.getLong();
                if (i < depth) {
                    slot.bidPx[i] = bp;
                    slot.bidQty[i] = bq;
                    slot.askPx[i] = ap;
                    slot.askQty[i] = aq;
                }
            }
            slots.put(instrumentId, slot);
            if (slot.dirty) {
                dirty.addInt(instrumentId);
            }
        }
    }

    private void emit(final int instrumentId, final Slot slot, final FeedSink sink) {
        FeedRow.Builder row = FeedRow.builder(ROW_VERSION, slot.srcSeq, clock.getAsLong())
                .int64("instrumentId", instrumentId)
                .int64("bidLevels", slot.bidLevels)
                .int64("askLevels", slot.askLevels);
        for (int i = 0; i < depth; i++) {
            row.string(bidPx[i], PriceScale.format(slot.bidPx[i])).int64(bidQty[i], slot.bidQty[i])
                    .string(askPx[i], PriceScale.format(slot.askPx[i])).int64(askQty[i], slot.askQty[i]);
        }
        sink.upsert(ENTITY, Integer.toString(instrumentId), row.build());
    }

    private String[] columns(final String side, final String field) {
        String[] names = new String[depth];
        for (int i = 0; i < depth; i++) {
            names[i] = side + (i + 1) + field;
        }
        return names;
    }

    /// The latest depth of one instrument.
    private static final class Slot {
        private final long[] bidPx;
        private final long[] bidQty;
        private final long[] askPx;
        private final long[] askQty;
        private int bidLevels;
        private int askLevels;
        private long srcSeq;
        private boolean dirty;
        private long lastEmitMillis = Long.MIN_VALUE / 2;

        Slot(final int depth) {
            bidPx = new long[depth];
            bidQty = new long[depth];
            askPx = new long[depth];
            askQty = new long[depth];
        }
    }
}
