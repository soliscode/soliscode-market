/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.chronicle;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.TailerDirection;
import net.openhft.chronicle.wire.DocumentContext;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

/// Chronicle Queue adapter implementing [EventLogTailer] for Topology B local
/// reads of the event log. Wraps an `ExcerptTailer` and decodes each entry
/// with [EventLogRecordCodec] into a reused [MutableMatchingEvent].
///
/// Relocated from `market-app` (T-0188) so read-side consumers outside the
/// composition module can share one decoder.
///
/// ADR 045: the session layer reads the event journal with one of these, live and at start-up
/// ([#after]). Each event it returns carries its identity in the journal as its
/// `streamEventId`, `(shard + 1) << 48 | index`, from which its `ExecID` is derived: the same in
/// every process and every run. Entries that are not order events (the recovery fence, venue
/// state records) are passed over.
///
/// Thread safety: NOT thread-safe; one consumer thread per instance.
public final class ChronicleEventLogTailer implements EventLogTailer {

    private final ExcerptTailer tailer;
    private final @Nullable ChronicleQueue owned;
    private final long streamBase;
    private final MutableMatchingEvent reusableEvent = new MutableMatchingEvent();
    private long position;
    /// Reads backward from the end, for [#tailPosition]; made on first use.
    private @Nullable ExcerptTailer backward;

    /// Creates a tailer adapter over an already-positioned `ExcerptTailer`. Its events carry no
    /// journal identity.
    ///
    /// @param tailerArg the Chronicle tailer to read from
    public ChronicleEventLogTailer(final ExcerptTailer tailerArg) {
        this(tailerArg, null, -1);
    }

    private ChronicleEventLogTailer(final ExcerptTailer tailerArg, final @Nullable ChronicleQueue ownedArg,
            final int shard) {
        this.tailer = tailerArg;
        this.owned = ownedArg;
        this.streamBase = shard < 0 ? 0L : (shard + 1L) << 48;
    }

    /// ADR 045 — A reader of the events after `position` in `queue`, each carrying its journal
    /// identity for `shard`. If the queue no longer holds `position` (its cycle was removed), it
    /// reads from the queue's start. Closing the reader closes the queue.
    ///
    /// @param queue the event log
    /// @param position the index to read after, or 0 for the start
    /// @param shard the matching shard whose log it is
    /// @return the reader
    public static ChronicleEventLogTailer after(final ChronicleQueue queue, final long position, final int shard) {
        ExcerptTailer tailer = queue.createTailer();
        if (position > 0 && tailer.moveToIndex(position)) {
            try (DocumentContext dc = tailer.readingDocument()) {
                // the event at `position` itself: already read
            }
        } else {
            tailer.toStart();
        }
        ChronicleEventLogTailer reader = new ChronicleEventLogTailer(tailer, queue, shard);
        reader.position = position;
        return reader;
    }

    @Override
    public @Nullable MatchingEvent poll() {
        while (true) {
            try (DocumentContext dc = tailer.readingDocument()) {
                Bytes<?> bytes = ChronicleReads.entry(dc);
                if (bytes == null) {
                    return null;
                }
                long index = dc.index();
                position = index;
                if (EventLogRecordCodec.decode(bytes, reusableEvent)) {
                    if (streamBase != 0L) {
                        reusableEvent.streamEventId(streamBase | index);
                    }
                    return reusableEvent;
                }
                // not an order event: read on
            }
        }
    }

    @Override
    public long currentPosition() {
        return position;
    }

    /// The index of the last entry in the log, or 0 if it is empty. (Not the queue's
    /// `lastIndex()`, which for an empty cycle is the index its first entry will have.)
    @Override
    public long tailPosition() {
        ExcerptTailer back = backward;
        if (back == null) {
            back = tailer.queue().createTailer().direction(TailerDirection.BACKWARD);
            backward = back;
        }
        back.toEnd();
        try (DocumentContext dc = back.readingDocument()) {
            return dc.isPresent() ? dc.index() : 0L;
        }
    }

    @Override
    public void close() {
        if (owned != null) {
            owned.close();
        }
    }
}
