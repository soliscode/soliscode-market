package com.soliscode.market.transport.codec.sbe;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.transport.codec.sbe.generated.RfqEventDecoder;
import com.soliscode.market.transport.codec.sbe.generated.RfqEventEncoder;

/// ADR 048 (T-0306): the SBE form of an `RfqEvent` as the RFQ event journal keeps it (schema
/// version 9, template 6).
///
/// Thread safety: not thread-safe; one instance per thread.
public final class RfqEventCodec {

    /// The longest text kept, in bytes; a longer one is cut.
    public static final int MAX_TEXT_BYTES = 1024;
    /// The longest encoding.
    public static final int MAX_LENGTH = RfqEventEncoder.BLOCK_LENGTH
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
        encoder.wrap(buffer, offset)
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
                .tradeId(event.tradeId());
        String text = event.text();
        if (text.length() * 3 > MAX_TEXT_BYTES) {
            text = text.substring(0, MAX_TEXT_BYTES / 3);
        }
        encoder.text(text);
        return encoder.encodedLength();
    }

    /// Decodes an event.
    ///
    /// @param buffer where to read
    /// @param offset the offset to read at
    /// @return the event
    public Journaled decode(final DirectBuffer buffer, final int offset) {
        decoder.wrap(buffer, offset, RfqEventDecoder.BLOCK_LENGTH, RfqEventDecoder.SCHEMA_VERSION);
        return new Journaled(decoder.eventType(), decoder.targetSessionId(), decoder.status(), decoder.rfqId(),
                decoder.quoteId(), decoder.instrumentId(), decoder.side(), decoder.price(), decoder.quantity(),
                decoder.offerPrice(), decoder.bidSize(), decoder.offerSize(), decoder.expireTimeMs(),
                decoder.quoteType(), decoder.requestRef(), decoder.participantId(), decoder.tradeId(),
                decoder.text());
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
    public record Journaled(int eventType, int targetSessionId, int status, long rfqId, long quoteId,
                            int instrumentId, int side, long price, long quantity, long offerPrice, long bidSize,
                            long offerSize, long expireTimeMs, int quoteType, long requestRef, int participantId,
                            long tradeId, String text) implements RfqEvent {
    }
}
