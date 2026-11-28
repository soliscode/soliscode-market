/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Objects;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BookChanged;

/// Writes [BookChanged] events to a separate Chronicle Queue log.
///
/// Called from `InstrumentProcessor` after book-changing commands. Used in
/// Topology B only (in Topology A, BookChanged goes via SPSC queue directly).
///
/// On failure: logs WARN, drops the event, and increments the drop counter.
/// BookChanged is derived data -- the market data consumer re-derives from the
/// event log on restart. Gaps are acceptable (unlike the event log).
///
/// Thread safety: NOT thread-safe. Called exclusively from the matching thread.
public final class BookChangedLogWriter implements AutoCloseable {

    private static final Logger LOG =
            LoggerFactory.getLogger(BookChangedLogWriter.class);

    private final ChronicleQueue queue;
    private final ExcerptAppender appender;
    private long dropCount;

    /// Creates a BookChanged log writer backed by the Chronicle Queue at
    /// the given directory path.
    ///
    /// @param bookChangedLogDir filesystem path for the BookChanged log
    ///        directory
    public BookChangedLogWriter(final String bookChangedLogDir) {
        this.queue = ChronicleQueue.singleBuilder(bookChangedLogDir)
                .rollCycle(LegacyRollCycles.DAILY)
                .build();
        this.appender = queue.createAppender();
    }

    /// Appends a [BookChanged] event to the log.
    ///
    /// On failure, logs WARN, increments the drop counter, and returns -1.
    /// This is intentionally softer than [EventLogWriter] because
    /// BookChanged is derived data.
    ///
    /// @param event the book-changed event to append
    /// @return the Chronicle Queue index, or -1 on failure
    public long append(final BookChanged event) {
        try (DocumentContext dc = appender.writingDocument()) {
            Bytes<?> bytes = Objects.requireNonNull(dc.wire()).bytes();
            bytes.writeInt(event.instrumentId());
            int bidCount = event.bidLevelCount();
            int askCount = event.askLevelCount();
            bytes.writeInt(bidCount);
            bytes.writeInt(askCount);
            for (int i = 0; i < bidCount; i++) {
                bytes.writeLong(event.bidPrice(i));
                bytes.writeLong(event.bidQuantity(i));
            }
            for (int i = 0; i < askCount; i++) {
                bytes.writeLong(event.askPrice(i));
                bytes.writeLong(event.askQuantity(i));
            }
            return appender.lastIndexAppended();
        } catch (final Exception e) {
            dropCount++;
            LOG.warn("BookChanged log append failed (dropped={}):"
                    + " {}", dropCount, e.getMessage());
            return -1L;
        }
    }

    /// Returns the number of events dropped due to append failures.
    ///
    /// @return the cumulative drop count
    public long dropCount() {
        return dropCount;
    }

    @Override
    public void close() {
        queue.close();
    }
}
