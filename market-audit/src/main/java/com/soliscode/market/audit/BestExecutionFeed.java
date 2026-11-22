/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqClientIds;

/// T-0309 (RQ-9): the RFQ response poller's feed of best-execution records to the audit recorder,
/// where the RFQ journal is not durable (Topology A, and C without persistence). The poller offers
/// each record, already immutable; the recorder drains them, adding the client ids and the trading
/// date on its own thread.
///
/// A bounded queue of references (`market.audit.best-execution-feed-capacity`): an offer never waits.
/// A full queue drops the record and counts it, logging at ERROR once a second at most, as
/// [AuditFeed]: the poller is on the session layer's path. Records from the feed keep no position (0).
///
/// Thread safety: [#offer] from any thread; [#poll] from the recorder's.
public final class BestExecutionFeed implements AuditSource {

    private static final Logger LOG = LoggerFactory.getLogger(BestExecutionFeed.class);
    private static final long LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final ArrayBlockingQueue<RfqBestExecution> queue;
    private final TradeDateFunction tradeDates;
    private final RfqClientIds clientIds;
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong lastDropLog = new AtomicLong();

    /// Creates the feed.
    ///
    /// @param capacity the records it holds, a power of two, 256 or more
    /// @param tradeDatesArg the trading dates
    /// @param clientIdsArg the ids clients know RFQs and quotes by
    public BestExecutionFeed(final int capacity, final TradeDateFunction tradeDatesArg,
                             final RfqClientIds clientIdsArg) {
        if (capacity < 256 || Integer.bitCount(capacity) != 1) {
            throw new IllegalArgumentException(
                    "Best-execution feed capacity must be a power of two of at least 256: " + capacity);
        }
        this.queue = new ArrayBlockingQueue<>(capacity);
        this.tradeDates = tradeDatesArg;
        this.clientIds = clientIdsArg;
    }

    /// Offers a record; never waits.
    ///
    /// @param record the record
    /// @return `false` if the feed was full and the record dropped
    public boolean offer(final RfqBestExecution record) {
        if (queue.offer(record)) {
            return true;
        }
        long count = dropped.incrementAndGet();
        long now = System.nanoTime();
        long last = lastDropLog.get();
        if ((last == 0L || now - last >= LOG_INTERVAL_NANOS) && lastDropLog.compareAndSet(last, now)) {
            LOG.error("Audit best-execution feed full: record of RFQ {} dropped ({} dropped so far)",
                    record.rfqId(), count);
        }
        return false;
    }

    /// The records dropped because the feed was full.
    ///
    /// @return the count
    public long dropped() {
        return dropped.get();
    }

    @Override
    public int id() {
        return TradeRecord.SOURCE_RFQ;
    }

    @Override
    public boolean durable() {
        return false;
    }

    @Override
    public int poll(final List<AuditRecord> into, final int max) {
        int read = 0;
        RfqBestExecution record;
        while (read < max && (record = queue.poll()) != null) {
            into.add(BestExecutionRecords.of(record, clientIds, tradeDates, TradeRecord.SOURCE_RFQ, 0L));
            read++;
        }
        return read;
    }

    @Override
    public long position() {
        return 0L;
    }
}
