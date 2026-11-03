package com.soliscode.market.transport.codec.sbe;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.transport.codec.sbe.generated.RfqCommandDecoder;
import com.soliscode.market.transport.codec.sbe.generated.RfqCommandEncoder;

/// ADR 048 (T-0306): the SBE form of an `RfqCommand` as the RFQ command log keeps it, with the
/// log's number and the venue time it was taken at (schema version 9, template 5).
///
/// Thread safety: not thread-safe; one instance per thread.
public final class RfqCommandCodec {

    /// The encoded length of every command.
    public static final int LENGTH = RfqCommandEncoder.BLOCK_LENGTH;

    private final RfqCommandEncoder encoder = new RfqCommandEncoder();
    private final RfqCommandDecoder decoder = new RfqCommandDecoder();

    /// Creates a codec.
    public RfqCommandCodec() {
    }

    /// Encodes a command.
    ///
    /// @param command the command
    /// @param seqNo its number in the RFQ command log
    /// @param timestampMs the venue time it was taken at (epoch ms)
    /// @param buffer where to write
    /// @param offset the offset to write at
    /// @return the encoded length, [#LENGTH]
    public int encode(final RfqCommand command, final long seqNo, final long timestampMs,
                      final MutableDirectBuffer buffer, final int offset) {
        encoder.wrap(buffer, offset)
                .commandType((short) command.commandType())
                .side((short) command.side())
                .timerType((short) command.timerType())
                .quoteType((short) (command.quoteType() & 0xFF))
                .sessionId(command.sessionId())
                .rfqId(command.rfqId())
                .quoteId(command.quoteId())
                .instrumentId(command.instrumentId())
                .dealerId(command.dealerId())
                .bidPrice(command.bidPrice())
                .askPrice(command.askPrice())
                .bidQuantity(command.bidQuantity())
                .askQuantity(command.askQuantity())
                .quantity(command.quantity())
                .expireTimeMs(command.expireTimeMs())
                .requestRef(command.requestRef())
                .participantId(command.participantId())
                .seqNo(seqNo)
                .timestampMs(timestampMs);
        return LENGTH;
    }

    /// Decodes a command.
    ///
    /// @param buffer where to read
    /// @param offset the offset to read at
    /// @return the command, with its number and time
    public Logged decode(final DirectBuffer buffer, final int offset) {
        decoder.wrap(buffer, offset, RfqCommandDecoder.BLOCK_LENGTH, RfqCommandDecoder.SCHEMA_VERSION);
        return new Logged(decoder.commandType(), decoder.sessionId(), decoder.side(), decoder.timerType(),
                decoder.quoteType(), decoder.rfqId(), decoder.quoteId(), decoder.instrumentId(), decoder.bidPrice(),
                decoder.askPrice(), decoder.bidQuantity(), decoder.askQuantity(), decoder.quantity(),
                decoder.expireTimeMs(), decoder.dealerId(), decoder.requestRef(), decoder.participantId(),
                decoder.seqNo(), decoder.timestampMs());
    }

    /// A command read back from the RFQ command log.
    ///
    /// @param commandType the command type
    /// @param sessionId the session, or a dealer's id
    /// @param side the side
    /// @param timerType the timer type
    /// @param quoteType the QuoteType, 0xFF when not given
    /// @param rfqId the RFQ
    /// @param quoteId the quote
    /// @param instrumentId the instrument
    /// @param bidPrice the bid
    /// @param askPrice the offer
    /// @param bidQuantity the bid size
    /// @param askQuantity the offer size
    /// @param quantity the quantity
    /// @param expireTimeMs the expiry
    /// @param dealerId the dealer
    /// @param requestRef the session layer's reference
    /// @param participantId the participant
    /// @param seqNo its number in the log
    /// @param timestampMs the venue time it was taken at
    public record Logged(int commandType, int sessionId, int side, int timerType, int quoteType, long rfqId,
                         long quoteId, int instrumentId, long bidPrice, long askPrice, long bidQuantity,
                         long askQuantity, long quantity, long expireTimeMs, int dealerId, long requestRef,
                         int participantId, long seqNo, long timestampMs) implements RfqCommand {
    }
}
