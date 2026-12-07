/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RfqEvent;

/// T-0307 (ADR 049): the pollers' feed to the audit recorder, where nothing durable can be tailed
/// (Topology A, whose journals are in memory; Topology C until #367). The outbound poller offers each
/// matching execution and the RFQ response poller each RFQ trade leg; the recorder drains them.
///
/// A bounded ring of pre-allocated primitive slots, many producers and one consumer (a bounded
/// queue in the manner of Vyukov's): an offer allocates nothing and never waits. A full ring drops
/// the record and counts it, logging at ERROR once a second at most: the outbound poller is on the
/// order path, and nothing makes it or a journal's writer wait for audit (constitution §4 law 4).
///
/// Thread safety: [#offerMatching] and [#offerRfq] from any thread; [#poll] from the recorder's.
public final class AuditFeed implements AuditSource {

    private static final Logger LOG = LoggerFactory.getLogger(AuditFeed.class);
    private static final long LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final int LONGS = 7;
    private static final int INTS = 5;

    private final int mask;
    private final AtomicLongArray sequences;
    private final long[] longs;
    private final int[] ints;
    private final AtomicLong enqueue = new AtomicLong();
    private long dequeue;
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong lastDropLog = new AtomicLong();
    private final TradeDateFunction tradeDates;

    /// Creates the feed.
    ///
    /// @param capacity the records it holds (`market.audit.feed-capacity`), a power of two, 1,024 or more
    /// @param tradeDatesArg the trading dates, applied on the recorder's thread
    public AuditFeed(final int capacity, final TradeDateFunction tradeDatesArg) {
        if (capacity < 1024 || Integer.bitCount(capacity) != 1) {
            throw new IllegalArgumentException("Audit feed capacity must be a power of two of at least 1,024: "
                    + capacity);
        }
        this.mask = capacity - 1;
        this.sequences = new AtomicLongArray(capacity);
        for (int i = 0; i < capacity; i++) {
            sequences.set(i, i);
        }
        this.longs = new long[capacity * LONGS];
        this.ints = new int[capacity * INTS];
        this.tradeDates = tradeDatesArg;
    }

    /// Offers a matching event: kept if it is an execution audit records. Called by the outbound
    /// poller on its thread; the event is read now, not kept.
    ///
    /// @param event the event
    /// @return `false` if it was an execution and the feed was full (dropped)
    public boolean offerMatching(final MatchingEvent event) {
        if (!TradeRecords.isRecorded(event)) {
            return true;
        }
        return offer(TradeRecord.ORDER_BOOK, event.execType(), event.fillId(), event.orderId(), event.accountId(),
                event.instrumentId(), event.side(), event.fillPrice(), event.fillQuantity(),
                event.cumulativeQuantity(), event.leavesQuantity(),
                TimeUnit.NANOSECONDS.toMillis(event.executionTimestampNs()));
    }

    /// Offers an RFQ event: kept if it is a trade leg. Called by the RFQ response poller.
    ///
    /// @param event the event
    /// @return `false` if it was a trade leg and the feed was full (dropped)
    public boolean offerRfq(final RfqEvent event) {
        if (event.eventType() != RfqEvent.TRADE_EXECUTED) {
            return true;
        }
        return offer(TradeRecord.RFQ, 2, event.tradeId(), event.rfqId(), event.accountId(), event.instrumentId(),
                event.side(), event.price(), event.quantity(), event.quantity(), 0L, event.transactTimeMs());
    }

    private boolean offer(final int mechanism, final int execType, final long tradeId, final long orderId,
                          final int accountId, final int instrumentId, final int side, final long price,
                          final long quantity, final long cumQty, final long leavesQty, final long timeMs) {
        long pos = enqueue.get();
        while (true) {
            int index = (int) (pos & mask);
            long difference = sequences.get(index) - pos;
            if (difference == 0) {
                if (enqueue.compareAndSet(pos, pos + 1)) {
                    int l = index * LONGS;
                    longs[l] = tradeId;
                    longs[l + 1] = orderId;
                    longs[l + 2] = price;
                    longs[l + 3] = quantity;
                    longs[l + 4] = cumQty;
                    longs[l + 5] = leavesQty;
                    longs[l + 6] = timeMs;
                    int i = index * INTS;
                    ints[i] = mechanism;
                    ints[i + 1] = execType;
                    ints[i + 2] = accountId;
                    ints[i + 3] = instrumentId;
                    ints[i + 4] = side;
                    sequences.lazySet(index, pos + 1);
                    return true;
                }
                pos = enqueue.get();
            } else if (difference < 0) {
                long count = dropped.incrementAndGet();
                long now = System.nanoTime();
                long last = lastDropLog.get();
                if (now - last >= LOG_INTERVAL_NANOS && lastDropLog.compareAndSet(last, now)) {
                    LOG.error("Audit feed full: an execution's trade record was dropped ({} so far)", count);
                }
                return false;
            } else {
                pos = enqueue.get();
            }
        }
    }

    @Override
    public int id() {
        return -1;
    }

    @Override
    public boolean durable() {
        return false;
    }

    @Override
    public int poll(final List<AuditRecord> into, final int max) {
        int read = 0;
        while (read < max) {
            long pos = dequeue;
            int index = (int) (pos & mask);
            if (sequences.get(index) != pos + 1) {
                break;
            }
            int l = index * LONGS;
            int i = index * INTS;
            int mechanism = ints[i];
            int instrumentId = ints[i + 3];
            long timeMs = longs[l + 6];
            TradeRecord record;
            if (mechanism == TradeRecord.RFQ) {
                record = new TradeRecord(TradeRecord.RFQ, ints[i + 1], longs[l], 0L, longs[l + 1], ints[i + 2],
                        instrumentId, ints[i + 4], longs[l + 2], longs[l + 3], longs[l + 4], longs[l + 5], timeMs,
                        tradeDates.tradeDate(instrumentId, timeMs), TradeRecord.SOURCE_RFQ, 0L, 0L, 0, 0L, 0L);
            } else {
                record = TradeRecords.ofMatching(ints[i + 1], longs[l], longs[l + 1], ints[i + 2], instrumentId,
                        ints[i + 4], longs[l + 2], longs[l + 3], longs[l + 4], longs[l + 5], timeMs,
                        TradeRecord.SOURCE_MATCHING, 0L, tradeDates);
            }
            sequences.lazySet(index, pos + mask + 1);
            dequeue = pos + 1;
            into.add(record);
            read++;
        }
        return read;
    }

    @Override
    public long position() {
        return 0L;
    }

    /// The records dropped for want of room.
    ///
    /// @return the count
    public long dropped() {
        return dropped.get();
    }
}
