/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.transport.chronicle.EventLogRecordCodec;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

/// The settlement records of a venue with persistence (T-0246): the fills, busts and corrections
/// of the matching event log, each with the account, instrument and side of its order. T-0271:
/// the execution carries them; an entry written before it is joined with the order's context,
/// while the session layer keeps it.
///
/// The event log is the venue's record of what was executed, and it outlives the process, as the
/// order contexts do (they are logged and replayed). Settlement therefore gives the same answer
/// after a restart, and counts the fills of a period in which the session layer was down. A
/// record's position is its index in the log.
///
/// An execution whose order has no context cannot be attributed to an account and is left out,
/// with a warning that says how many.
///
/// Thread safety: thread-safe; the log is opened once, on first use, and each reader has its own
/// tailer.
final class SettlementEventLog implements SettlementRecords, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(SettlementEventLog.class);
    /// A read: the end of the log.
    private static final int AT_END = 0;
    /// A read: an entry that is no settlement record.
    private static final int SKIPPED = 1;
    /// A read: a settlement record.
    private static final int FOUND = 2;

    private final Path directory;
    private final OrderContextStore contexts;
    private @Nullable ChronicleQueue queue;
    /// Nothing at or before this position is read. Moved only by [#reset].
    private volatile long floor;

    /// Creates the reader of an event log.
    ///
    /// @param directoryArg the matching event log's directory (`market.persistence.event-log-path`)
    /// @param contextsArg the session layer's order contexts
    SettlementEventLog(final Path directoryArg, final OrderContextStore contextsArg) {
        this.directory = directoryArg;
        this.contexts = contextsArg;
    }

    @Override
    public SettlementRecordReader openAfter(final long requested) {
        long position = Math.max(requested, floor);
        ExcerptTailer tailer = queue().createTailer();
        // The index after a cut made at the end of a roll cycle is in no cycle: then the record
        // that follows it, and failing that the start (the reader skips what is not after it).
        if (position > 0 && !tailer.moveToIndex(position) && !tailer.moveToIndex(position + 1)) {
            tailer.toStart();
        }
        return new Reader(tailer, position);
    }

    @Override
    public long lastPosition() {
        try (ExcerptTailer tailer = queue().createTailer()) {
            long end = tailer.toEnd().index();
            return end <= 0 ? 0L : end - 1;
        }
    }

    @Override
    public boolean isDurable() {
        return true;
    }

    @Override
    public void reset() {
        // The log is the venue's record and nothing of it is deleted: what it holds now, which
        // belongs to the tests before, is no longer read.
        floor = lastPosition();
    }

    @Override
    public synchronized void close() {
        ChronicleQueue open = queue;
        if (open != null) {
            open.close();
            queue = null;
        }
    }

    private synchronized ChronicleQueue queue() {
        ChronicleQueue open = queue;
        if (open == null) {
            open = ChronicleQueue.singleBuilder(directory).rollCycle(LegacyRollCycles.DAILY).build();
            queue = open;
        }
        return open;
    }

    /// Reads the log forward from one position.
    private final class Reader implements SettlementRecordReader {

        private final ExcerptTailer tailer;
        private final long after;
        private final MutableMatchingEvent event = new MutableMatchingEvent();
        private long position;
        private int kind;
        private int accountId;
        private int instrumentId;
        private int side;
        private int unattributed;

        Reader(final ExcerptTailer tailerArg, final long afterArg) {
            this.tailer = tailerArg;
            this.after = afterArg;
        }

        @Override
        public boolean next() {
            while (true) {
                int read;
                try (DocumentContext document = tailer.readingDocument()) {
                    read = read(document);
                }
                if (read != SKIPPED) {
                    return read == FOUND;
                }
            }
        }

        /// Reads one document of the log.
        ///
        /// @param document the document
        /// @return `FOUND` for a settlement record, `SKIPPED` for an entry that is none, `AT_END`
        private int read(final DocumentContext document) {
            if (!document.isPresent()) {
                return AT_END;
            }
            long index = document.index();
            if (document.isMetaData() || document.wire() == null || index <= after) {
                return SKIPPED;
            }
            Bytes<?> bytes = document.wire().bytes();
            if (!EventLogRecordCodec.decode(bytes, event)) {
                return SKIPPED;
            }
            int eventKind = SettlementRecordReader.kindOf(event);
            if (eventKind == NONE) {
                return SKIPPED;
            }
            return attribute(index, eventKind);
        }

        /// Gives the execution just read its account, instrument and side.
        ///
        /// @param index its position
        /// @param eventKind its kind
        /// @return `FOUND`, or `SKIPPED` for an execution that cannot be attributed
        private int attribute(final long index, final int eventKind) {
            position = index;
            kind = eventKind;
            if (eventKind == CUT) {
                // T-0247: the end of business dates; no order. T-0523: the instrument field names the shard.
                accountId = 0;
                instrumentId = event.instrumentId();
                side = 0;
                return FOUND;
            }
            if (event.instrumentId() != 0) {
                // T-0271: the execution carries its order's attribution.
                accountId = event.accountId();
                instrumentId = event.instrumentId();
                side = event.side();
                return FOUND;
            }
            // An entry written before T-0271: the order's context, if it is still kept.
            MutableOrderContext context = contexts.get(event.orderId());
            if (context == null) {
                unattributed++;
                return SKIPPED;
            }
            accountId = context.accountId();
            instrumentId = context.instrumentId();
            side = context.side();
            return FOUND;
        }

        @Override
        public long position() {
            return position;
        }

        @Override
        public int kind() {
            return kind;
        }

        @Override
        public long orderId() {
            return event.orderId();
        }

        @Override
        public long fillId() {
            return kind == CUT ? event.eventSeqNo() : event.fillId();
        }

        @Override
        public int accountId() {
            return accountId;
        }

        @Override
        public int instrumentId() {
            return instrumentId;
        }

        @Override
        public int side() {
            return side;
        }

        @Override
        public long price() {
            return event.fillPrice();
        }

        @Override
        public long quantity() {
            // T-0523: a cut's quantity is the date before the first it ends (the shard's previous date)
            return kind == CUT ? event.cumulativeQuantity() : event.fillQuantity();
        }

        @Override
        public void close() {
            if (unattributed > 0) {
                LOG.warn("Settlement: {} execution(s) in the event log after position {} have no order context "
                        + "and are not attributed to an account", unattributed, after);
            }
            tailer.close();
        }
    }
}
