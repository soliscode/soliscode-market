package com.soliscode.market.transport.chronicle;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ExcerptTailer;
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
/// Thread safety: NOT thread-safe; one consumer thread per instance.
public final class ChronicleEventLogTailer implements EventLogTailer {

    private final ExcerptTailer tailer;
    private final MutableMatchingEvent reusableEvent = new MutableMatchingEvent();
    private long position;

    /// Creates a tailer adapter over an already-positioned `ExcerptTailer`.
    ///
    /// @param tailerArg the Chronicle tailer to read from
    public ChronicleEventLogTailer(final ExcerptTailer tailerArg) {
        this.tailer = tailerArg;
    }

    @Override
    public @Nullable MatchingEvent poll() {
        try (DocumentContext dc = tailer.readingDocument()) {
            if (!dc.isPresent() || dc.wire() == null) {
                return null;
            }
            Bytes<?> bytes = dc.wire().bytes();
            if (!EventLogRecordCodec.decode(bytes, reusableEvent)) {
                return null;
            }
            position = dc.index();
            return reusableEvent;
        }
    }

    @Override
    public long currentPosition() {
        return position;
    }
}
