package com.soliscode.market.session;

import java.nio.file.Path;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// ADR 048 (T-0306): the RFQ context log, `<event-log-path>-rfq/context`: what the session layer
/// must echo to clients about each RFQ (the requester's CompID and QuoteReqID, each quote's dealer
/// and its own QuoteID, each acceptance's QuoteRespID), appended before the command each belongs to
/// is sent to the RFQ engine, and replayed into [RfqIds] at start-up, so that ids continue and
/// reports about earlier RFQs carry the clients' own ids.
///
/// Thread safety: appended from the order-entry library thread only; replayed before logons.
public final class RfqContextLog implements RfqIds.ContextLog, AutoCloseable {

    static final byte RECORD_RFQ = 1;
    static final byte RECORD_QUOTE = 2;
    static final byte RECORD_RESPONSE = 3;

    private static final Logger LOG = LoggerFactory.getLogger(RfqContextLog.class);

    private final ChronicleQueue queue;
    /// Set at close: an append after it (the library thread at shutdown) is dropped, not thrown.
    private volatile boolean closed;

    /// Opens (or creates) the log.
    ///
    /// @param dir the queue's directory
    public RfqContextLog(final Path dir) {
        this.queue = ChronicleQueue.singleBuilder(dir).rollCycle(LegacyRollCycles.DAILY).build();
    }

    @Override
    public void rfq(final RfqIds.Rfq rfq) {
        if (closed) {
            return;
        }
        try (DocumentContext dc = queue.acquireAppender().writingDocument()) {
            Bytes<?> b = dc.wire().bytes();
            b.writeByte(RECORD_RFQ);
            b.writeLong(rfq.rfqId());
            b.writeInt(rfq.instrumentId());
            b.writeInt(rfq.side());
            b.writeInt(rfq.requesterParticipantId());
            b.writeUtf8(rfq.requesterCompId());
            b.writeUtf8(rfq.quoteReqId());
        }
    }

    @Override
    public void quote(final RfqIds.Quote quote) {
        if (closed) {
            return;
        }
        try (DocumentContext dc = queue.acquireAppender().writingDocument()) {
            Bytes<?> b = dc.wire().bytes();
            b.writeByte(RECORD_QUOTE);
            b.writeLong(quote.quoteId());
            b.writeLong(quote.rfqId());
            b.writeUtf8(quote.dealer());
            b.writeUtf8(quote.dealerQuoteId());
        }
    }

    @Override
    public void response(final long ref, final String quoteRespId) {
        if (closed) {
            return;
        }
        try (DocumentContext dc = queue.acquireAppender().writingDocument()) {
            Bytes<?> b = dc.wire().bytes();
            b.writeByte(RECORD_RESPONSE);
            b.writeLong(ref);
            b.writeUtf8(quoteRespId);
        }
    }

    /// Replays the log into the store, oldest first; the store keeps the latest RFQs it remembers
    /// (ADR 044) and continues its counters from the highest ids logged.
    ///
    /// @param ids the store
    /// @return the number of records read
    public long replayInto(final RfqIds ids) {
        long count = 0;
        try (ExcerptTailer tailer = queue.createTailer()) {
            while (true) {
                try (DocumentContext dc = tailer.readingDocument()) {
                    if (!dc.isPresent() || dc.wire() == null) {
                        break;
                    }
                    Bytes<?> b = dc.wire().bytes();
                    if (b.readRemaining() == 0) {
                        continue;
                    }
                    byte type = b.readByte();
                    switch (type) {
                        case RECORD_RFQ -> {
                            long rfqId = b.readLong();
                            int instrumentId = b.readInt();
                            int side = b.readInt();
                            int participantId = b.readInt();
                            String compId = text(b);
                            String quoteReqId = text(b);
                            ids.restoreRfq(new RfqIds.Rfq(rfqId, 0, quoteReqId, instrumentId, side, compId,
                                    participantId));
                        }
                        case RECORD_QUOTE -> {
                            long quoteId = b.readLong();
                            long rfqId = b.readLong();
                            String dealer = text(b);
                            String dealerQuoteId = text(b);
                            ids.restoreQuote(new RfqIds.Quote(quoteId, dealer, dealerQuoteId, rfqId));
                        }
                        case RECORD_RESPONSE -> {
                            long ref = b.readLong();
                            ids.restoreResponse(ref, text(b));
                        }
                        default -> LOG.warn("Unknown RFQ context record type {}, skipped", type);
                    }
                    count++;
                }
            }
        }
        LOG.info("RFQ context log replayed: {} record(s)", count);
        return count;
    }

    private static String text(final Bytes<?> b) {
        String s = b.readUtf8();
        return s != null ? s : "";
    }

    @Override
    public void close() {
        closed = true;
        queue.close();
    }
}
