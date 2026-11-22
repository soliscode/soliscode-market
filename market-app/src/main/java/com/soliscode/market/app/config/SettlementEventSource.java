/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.BustEvent;
import com.soliscode.market.api.CorrectionEvent;
import com.soliscode.market.api.EodCutEvent;
import com.soliscode.market.api.EodEventSource;
import com.soliscode.market.api.FillEvent;
import com.soliscode.market.eod.TradeDates;
import com.soliscode.market.matching.AdminCommandProcessor;

/// The settlement event source (T-0246, Feature 029 Rule EOD-4): the venue's fills, busts and
/// corrections, one event for each side of a trade, read from the matching event log or from
/// the matching event stream ([SettlementRecords]); T-0247: and the end of each business day, an
/// [EodCutEvent] at its `EOD_CUT` marker's position.
///
/// **Positions.** An event's position is that of its record: [#seekTo] starts after a position,
/// [#hasNext] answers whether another event lies at or before one, and [#currentPosition] is the
/// position of the last event returned.
///
/// **What links the events of one trade.** A fill's [FillEvent#seqNo()] is its trade's fill id,
/// and a bust or a correction names that id as its `fillSeqNo`, also after the trade has been
/// corrected and the matching layer knows it by another id. A correction carries the price and
/// quantity before it only if its fill has been read since the last [#seekTo]; a reader that
/// did not count the fill has nothing to correct.
///
/// **Trade date.** A fill's execution date is the business date its position falls in
/// ([TradeDates]).
///
/// Thread safety: not thread-safe; one instance for each reader, which serialises its runs.
final class SettlementEventSource implements EodEventSource {

    private final SettlementRecords records;
    private final Supplier<TradeDates> tradeDates;

    /// Price and quantity of each side read since the last seek, by trade and order.
    private final Map<Side, long[]> sides = new HashMap<>();
    /// The fill id each corrected trade started with, by the id it has now.
    private final Map<Long, Long> firstFillIds = new HashMap<>();

    private @Nullable SettlementRecordReader reader;
    private @Nullable TradeDates dates;
    private @Nullable Object pending;
    private long pendingPosition;
    private long position;

    /// Creates a source.
    ///
    /// @param recordsArg where the records are read from
    /// @param tradeDatesArg the business date of each position, asked for at every seek
    SettlementEventSource(final SettlementRecords recordsArg, final Supplier<TradeDates> tradeDatesArg) {
        this.records = recordsArg;
        this.tradeDates = tradeDatesArg;
    }

    @Override
    public void seekTo(final long positionArg) {
        closeReader();
        position = Math.max(0L, positionArg);
        pending = null;
        sides.clear();
        firstFillIds.clear();
        dates = tradeDates.get();
        reader = records.openAfter(position);
    }

    @Override
    public boolean hasNext(final long maxSeqNo) {
        if (pending == null) {
            SettlementRecordReader open = reader;
            if (open == null || !open.next()) {
                closeReader();
                return false;
            }
            pendingPosition = open.position();
            pending = translate(open);
        }
        if (pendingPosition > maxSeqNo) {
            closeReader();
            pending = null;
            return false;
        }
        return true;
    }

    @Override
    public @Nullable Object next() {
        if (pending == null && !hasNext(Long.MAX_VALUE)) {
            return null;
        }
        Object event = pending;
        pending = null;
        position = pendingPosition;
        return event;
    }

    @Override
    public long currentPosition() {
        return position;
    }

    @Override
    public void close() {
        closeReader();
    }

    private void closeReader() {
        SettlementRecordReader open = reader;
        if (open != null) {
            open.close();
            reader = null;
        }
    }

    private Object translate(final SettlementRecordReader record) {
        long at = record.position();
        long fillId = record.fillId();
        if (record.kind() == SettlementRecordReader.CUT) {
            // T-0247: the end of a business day, at its position among the records.
            return new EodCutEvent(fillId, record.price(), 0L);
        }
        if (record.kind() == SettlementRecordReader.BUST) {
            long first = firstFillIds.getOrDefault(fillId, fillId);
            sides.remove(new Side(first, record.orderId()));
            return new BustEvent(at, first, record.accountId(), record.instrumentId(), record.side(),
                    record.price(), record.quantity());
        }
        if (record.kind() == SettlementRecordReader.CORRECTION) {
            long first = firstFillIds.getOrDefault(fillId, fillId);
            firstFillIds.put(AdminCommandProcessor.correctedFillId(fillId), first);
            long[] before = sides.put(new Side(first, record.orderId()),
                    new long[] {record.price(), record.quantity()});
            return new CorrectionEvent(at, first, record.accountId(), record.instrumentId(), record.side(),
                    before == null ? 0L : before[0], before == null ? 0L : before[1],
                    record.price(), record.quantity());
        }
        // A fill with no id (none is expected) is its own trade: it can be neither busted nor
        // corrected, and must not be taken for another.
        long first = fillId != 0 ? fillId : -at;
        sides.put(new Side(first, record.orderId()), new long[] {record.price(), record.quantity()});
        TradeDates index = dates;
        return new FillEvent(first, record.orderId(), record.accountId(), record.instrumentId(),
                record.side(), record.price(), record.quantity(),
                index == null ? 0L : index.yyyymmddOf(at));
    }

    /// One side of a trade.
    ///
    /// @param fillId the trade's first fill id
    /// @param orderId the order on that side
    private record Side(long fillId, long orderId) {
    }
}
