/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.source;

import java.nio.file.Path;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;
import com.soliscode.market.transport.chronicle.BookChangedLogCodec;
import com.soliscode.market.transport.chronicle.BookChangedLogRecord;
import com.soliscode.market.transport.chronicle.EventLogRecordCodec;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

/// Factories for the venue queues the feed reads (ADR-037 §1, Topology B): the four of matching and
/// admin. T-0617 (ADR 067, section 8): RFQ's events are read from RFQ's recorded output, not a queue.
/// Each returns a new, not-yet-open, read-only [ChronicleFeedSource] with the
/// writer's roll cycle and a decoder that reuses one record instance.
public final class VenueSources {

    /// Source name of the sequencer command log.
    public static final String COMMAND_LOG = "command-log";
    /// Source name of the matching event log.
    public static final String EVENT_LOG = "event-log";
    /// Source name of the matching book-changed log.
    public static final String BOOK_CHANGED = "book-changed";
    /// Source name of the primary's admin broadcast channel.
    public static final String ADMIN_BROADCAST = "admin-broadcast";

    /// Sub-directory of the event-log directory holding the book-changed log
    /// (see `PersistenceConfiguration.bookChangedLogWriter` in `market-app`).
    public static final String BOOK_CHANGED_SUBDIR = "book-changed";

    private static final int COMMAND_HEADER_BYTES = Long.BYTES;

    private VenueSources() {
    }

    /// The sequencer command log (`SequencerLogWriter`, hourly roll).
    ///
    /// @param commandLogDir the venue's `command-log-path`
    /// @return a read-only source of command frames
    public static ChronicleFeedSource<CommandLogRecord> commandLog(final Path commandLogDir) {
        CommandLogRecord record = new CommandLogRecord();
        return new ChronicleFeedSource<>(COMMAND_LOG, commandLogDir, LegacyRollCycles.HOURLY,
                bytes -> decodeCommand(bytes, record));
    }

    /// The matching event log (`EventLogWriter`, daily roll).
    ///
    /// @param eventLogDir the venue's `event-log-path`
    /// @return a read-only source of matching events
    public static ChronicleFeedSource<MatchingEvent> eventLog(final Path eventLogDir) {
        MutableMatchingEvent event = new MutableMatchingEvent();
        return new ChronicleFeedSource<>(EVENT_LOG, eventLogDir, LegacyRollCycles.DAILY,
                bytes -> EventLogRecordCodec.decode(bytes, event) ? event : null);
    }

    /// The book-changed log (`BookChangedLogWriter`, daily roll), stored under
    /// `<event-log-path>/book-changed`.
    ///
    /// @param eventLogDir the venue's `event-log-path`
    /// @return a read-only source of full depth snapshots
    public static ChronicleFeedSource<BookChangedLogRecord> bookChanged(final Path eventLogDir) {
        BookChangedLogRecord record = new BookChangedLogRecord();
        return new ChronicleFeedSource<>(BOOK_CHANGED, eventLogDir.resolve(BOOK_CHANGED_SUBDIR),
                LegacyRollCycles.DAILY, bytes -> BookChangedLogCodec.decode(bytes, record) ? record : null);
    }

    /// The admin broadcast channel (`AdminBroadcastChannel`, hourly roll),
    /// read without going through `AdminBroadcastChannel` itself, whose
    /// constructor opens the queue writable.
    ///
    /// @param adminBroadcastDir the venue's admin broadcast queue directory
    /// @return a read-only source of decoded admin frames
    public static ChronicleFeedSource<AdminBroadcastFrame.Decoded> adminBroadcast(final Path adminBroadcastDir) {
        byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
        return new ChronicleFeedSource<>(ADMIN_BROADCAST, adminBroadcastDir, LegacyRollCycles.HOURLY,
                bytes -> decodeAdmin(bytes, scratch));
    }

    private static @Nullable CommandLogRecord decodeCommand(final Bytes<?> bytes, final CommandLogRecord into) {
        long remaining = bytes.readRemaining();
        if (remaining < COMMAND_HEADER_BYTES) {
            return null;
        }
        long sequenceNumber = bytes.readLong();
        int length = (int) bytes.readRemaining();
        byte[] target = into.prepare(sequenceNumber, length);
        bytes.read(target, 0, length);
        return into;
    }

    private static AdminBroadcastFrame.@Nullable Decoded decodeAdmin(final Bytes<?> bytes, final byte[] scratch) {
        int length = (int) bytes.readRemaining();
        if (length == 0) {
            return null;
        }
        if (length > scratch.length) {
            throw new IllegalStateException("admin broadcast record exceeds max size: " + length);
        }
        bytes.read(scratch, 0, length);
        return AdminBroadcastFrame.decode(scratch, 0, length);
    }
}
