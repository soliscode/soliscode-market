/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RfqTradePrintSink;

/// The RFQ trade-print channel (T-0307, Feature 011 Rule MD-1, ADR 049 §5): a pre-allocated
/// single-producer / single-consumer ring of primitive slots from the RFQ engine thread to the
/// [MdEventPump] thread, which drains it after its [MdEventChannel] each iteration and hands each
/// print to [MatchingEventBroker#onRfqTrade].
///
/// **Producer (RFQ engine thread).** [#offer] writes the six fields into the next slot and
/// publishes it with an ordered (release) store of the tail. A full ring drops the print, counts
/// it ([#dropped()], the `md.rfq_print.dropped` metric) and logs a WARN at most once a second; the
/// trade itself stands, since every other consumer reads it from the RFQ journal.
///
/// **Consumer (`md-event-pump`).** [#drain] reads the published slots in order, calls the
/// handler with primitives and frees them with an ordered store of the head.
///
/// **MD-2.** A slot holds the instrument, trade id, price, quantity, aggressor side (the
/// requester's) and time only: no quote, dealer or requester identity.
///
/// No allocation on either side after construction.
///
/// Thread safety: exactly one producer thread and one consumer thread.
public final class RfqTradePrintChannel implements RfqTradePrintSink {

    private static final Logger LOG = LoggerFactory.getLogger(RfqTradePrintChannel.class);

    /// At most one overflow WARN per this interval.
    private static final long DROP_LOG_INTERVAL_NANOS = 1_000_000_000L;

    private final int mask;
    private final int[] instrumentIds;
    private final long[] tradeIds;
    private final long[] prices;
    private final long[] quantities;
    private final boolean[] aggressorIsBuys;
    private final long[] executionTimes;

    /// Next slot the consumer reads; written by the consumer only.
    private final AtomicLong head = new AtomicLong();
    /// Next slot the producer writes; written by the producer only.
    private final AtomicLong tail = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();

    /// Producer-local cache of `head`, to avoid a volatile read per offer while there is room.
    private long headCache;
    /// Producer-local time of the last overflow WARN.
    private long lastDropLogNanos;
    private boolean droppedSinceLog;

    /// Receives drained prints (pump thread).
    @FunctionalInterface
    public interface Handler {

        /// Called once per drained print, in offer order.
        ///
        /// @param instrumentId       the instrument that traded
        /// @param tradeId            the RFQ trade id
        /// @param price              the price (`PriceScale`)
        /// @param quantity           the quantity
        /// @param aggressorIsBuy     `true` if the requester bought
        /// @param executionTimeNanos the venue time of the trade, epoch nanoseconds
        void onRfqTrade(int instrumentId, long tradeId, long price, long quantity, boolean aggressorIsBuy,
                long executionTimeNanos);
    }

    /// Creates a channel; every slot is allocated here.
    ///
    /// @param capacity the number of slots, a power of two of at least 2
    /// @throws IllegalArgumentException if `capacity` is not a power of two of at least 2
    public RfqTradePrintChannel(final int capacity) {
        if (capacity < 2 || Integer.bitCount(capacity) != 1) {
            throw new IllegalArgumentException("capacity must be a power of two >= 2: " + capacity);
        }
        this.mask = capacity - 1;
        this.instrumentIds = new int[capacity];
        this.tradeIds = new long[capacity];
        this.prices = new long[capacity];
        this.quantities = new long[capacity];
        this.aggressorIsBuys = new boolean[capacity];
        this.executionTimes = new long[capacity];
    }

    /// Returns the number of slots.
    ///
    /// @return the capacity
    public int capacity() {
        return mask + 1;
    }

    @Override
    public boolean offer(final int instrumentId, final long tradeId, final long price, final long quantity,
            final boolean aggressorIsBuy, final long executionTimeNanos) {
        final long t = tail.get();
        final long capacity = mask + 1L;
        if (t - headCache >= capacity) {
            headCache = head.get();
            if (t - headCache >= capacity) {
                recordDrop();
                return false;
            }
        }
        final int i = (int) (t & mask);
        instrumentIds[i] = instrumentId;
        tradeIds[i] = tradeId;
        prices[i] = price;
        quantities[i] = quantity;
        aggressorIsBuys[i] = aggressorIsBuy;
        executionTimes[i] = executionTimeNanos;
        tail.lazySet(t + 1);
        return true;
    }

    /// Drains every print published so far into `handler`, in offer order. Pump thread only.
    /// A handler that throws loses that one print (its slot is still freed) and the exception
    /// propagates; the remaining prints stay for the next drain.
    ///
    /// @param handler receives each print
    /// @return the number of prints drained
    public int drain(final Handler handler) {
        long h = head.get();
        final long t = tail.get();
        int drained = 0;
        while (h < t) {
            final int i = (int) (h & mask);
            final int instrumentId = instrumentIds[i];
            final long tradeId = tradeIds[i];
            final long price = prices[i];
            final long quantity = quantities[i];
            final boolean aggressorIsBuy = aggressorIsBuys[i];
            final long executionTimeNanos = executionTimes[i];
            h++;
            head.lazySet(h);
            drained++;
            handler.onRfqTrade(instrumentId, tradeId, price, quantity, aggressorIsBuy, executionTimeNanos);
        }
        return drained;
    }

    /// Returns the number of prints dropped because the ring was full.
    ///
    /// @return the drop count
    public long dropped() {
        return dropped.get();
    }

    /// Returns the number of prints published and not yet drained (a racy estimate off the pump thread).
    ///
    /// @return the queued count
    public int size() {
        return (int) (tail.get() - head.get());
    }

    private void recordDrop() {
        final long drops = dropped.incrementAndGet();
        final long now = System.nanoTime();
        if (!droppedSinceLog || now - lastDropLogNanos >= DROP_LOG_INTERVAL_NANOS) {
            droppedSinceLog = true;
            lastDropLogNanos = now;
            LOG.warn("RFQ trade-print channel full: {} prints dropped so far (md.rfq_print.dropped)", drops);
        }
    }
}
