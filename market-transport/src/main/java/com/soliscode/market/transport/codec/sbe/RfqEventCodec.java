package com.soliscode.market.transport.codec.sbe;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.transport.codec.sbe.generated.RfqEventDecoder;
import com.soliscode.market.transport.codec.sbe.generated.RfqEventEncoder;

/// ADR 048 (T-0306): the SBE form of an `RfqEvent` as the RFQ event journal keeps it (schema
/// version 10, template 6).
///
/// T-0307 (ADR 049): an entry has no message header, and the text follows the block, so a block that
/// grows would read an older entry's text as its new fields. An entry written from version 10 on
/// therefore starts with [#MARKER] and the schema version, then the block and the text; an entry
/// that does not start with the marker was written under version 9 (release 0.1.28 and before): a
/// 96-byte block read at version 9, its account and time 0.
///
/// Thread safety: not thread-safe; one instance per thread.
public final class RfqEventCodec {

    /// The longest text kept, in bytes; a longer one is cut.
    public static final int MAX_TEXT_BYTES = 1024;
    /// The first byte of an entry written from schema version 10 on: no event type has this value.
    public static final int MARKER = 0xFF;
    /// The bytes before the block of such an entry: the marker and the schema version.
    public static final int PREFIX_LENGTH = 2;
    /// The block length of an entry written under schema version 9.
    public static final int VERSION_9_BLOCK_LENGTH = 96;
    /// The longest encoding.
    public static final int MAX_LENGTH = PREFIX_LENGTH + RfqEventEncoder.BLOCK_LENGTH
            + RfqEventEncoder.textHeaderLength() + MAX_TEXT_BYTES;

    private final RfqEventEncoder encoder = new RfqEventEncoder();
    private final RfqEventDecoder decoder = new RfqEventDecoder();

    /// Creates a codec.
    public RfqEventCodec() {
    }

    /// Encodes an event.
    ///
    /// @param event the event
    /// @param buffer where to write, with room for [#MAX_LENGTH]
    /// @param offset the offset to write at
    /// @return the encoded length
    public int encode(final RfqEvent event, final MutableDirectBuffer buffer, final int offset) {
        buffer.putByte(offset, (byte) MARKER);
        buffer.putByte(offset + 1, (byte) RfqEventEncoder.SCHEMA_VERSION);
        encoder.wrap(buffer, offset + PREFIX_LENGTH)
                .eventType((short) event.eventType())
                .status((short) event.status())
                .side((byte) event.side())
                .quoteType((byte) event.quoteType())
                .targetSessionId(event.targetSessionId())
                .rfqId(event.rfqId())
                .quoteId(event.quoteId())
                .instrumentId(event.instrumentId())
                .participantId(event.participantId())
                .price(event.price())
                .quantity(event.quantity())
                .offerPrice(event.offerPrice())
                .bidSize(event.bidSize())
                .offerSize(event.offerSize())
                .expireTimeMs(event.expireTimeMs())
                .requestRef(event.requestRef())
                .tradeId(event.tradeId())
                .accountId(event.accountId())
                .transactTimeMs(event.transactTimeMs());
        String text = event.text();
        if (text.length() * 3 > MAX_TEXT_BYTES) {
            text = text.substring(0, MAX_TEXT_BYTES / 3);
        }
        encoder.text(text);
        return PREFIX_LENGTH + encoder.encodedLength();
    }

    /// Decodes an event.
    ///
    /// @param buffer where to read
    /// @param offset the offset to read at
    /// @return the event
    public Journaled decode(final DirectBuffer buffer, final int offset) {
        if ((buffer.getByte(offset) & 0xFF) == MARKER) {
            int version = buffer.getByte(offset + 1) & 0xFF;
            decoder.wrap(buffer, offset + PREFIX_LENGTH, RfqEventDecoder.BLOCK_LENGTH, version);
        } else {
            // T-0307: written under version 9, without the marker: the old block, then the text.
            decoder.wrap(buffer, offset, VERSION_9_BLOCK_LENGTH, 9);
        }
        int accountId = decoder.accountId();
        if (accountId == RfqEventDecoder.accountIdNullValue()) {
            accountId = 0;
        }
        long transactTimeMs = decoder.transactTimeMs();
        if (transactTimeMs == RfqEventDecoder.transactTimeMsNullValue()) {
            transactTimeMs = 0L;
        }
        return new Journaled(decoder.eventType(), decoder.targetSessionId(), decoder.status(), decoder.rfqId(),
                decoder.quoteId(), decoder.instrumentId(), decoder.side(), decoder.price(), decoder.quantity(),
                decoder.offerPrice(), decoder.bidSize(), decoder.offerSize(), decoder.expireTimeMs(),
                decoder.quoteType(), decoder.requestRef(), decoder.participantId(), decoder.tradeId(),
                decoder.text(), accountId, transactTimeMs);
    }

    /// An event read back from the RFQ event journal.
    ///
    /// @param eventType the event type
    /// @param targetSessionId the target
    /// @param status the FIX code
    /// @param rfqId the RFQ
    /// @param quoteId the quote
    /// @param instrumentId the instrument
    /// @param side the side
    /// @param price the bid or single price
    /// @param quantity the quantity
    /// @param offerPrice the offer
    /// @param bidSize the bid size
    /// @param offerSize the offer size
    /// @param expireTimeMs the expiry
    /// @param quoteType the QuoteType, or -1
    /// @param requestRef the reference of the request answered
    /// @param participantId the target's participant id
    /// @param tradeId the trade id
    /// @param text the text
    /// @param accountId a fill leg's account (T-0307), 0 when none
    /// @param transactTimeMs a fill's venue time (T-0307), 0 when not known
    public record Journaled(int eventType, int targetSessionId, int status, long rfqId, long quoteId,
                            int instrumentId, int side, long price, long quantity, long offerPrice, long bidSize,
                            long offerSize, long expireTimeMs, int quoteType, long requestRef, int participantId,
                            long tradeId, String text, int accountId, long transactTimeMs) implements RfqEvent {
    }
}
