package com.soliscode.market.transport.codec.sbe;

import java.util.List;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.transport.codec.sbe.generated.RfqCommandDecoder;
import com.soliscode.market.transport.codec.sbe.generated.RfqCommandEncoder;

/// ADR 048 (T-0306): the SBE form of an `RfqCommand` as the RFQ command log keeps it, with the
/// log's number and the venue time it was taken at (schema version 10, template 5).
///
/// T-0311: an entry is the fixed block, then the group of the dealer firms a QuoteRequest names, so
/// its length varies ([#length]). The log keeps no header: an entry of [#VERSION_9_LENGTH] bytes alone
/// was written under version 9, before the group, and reads as naming none, firm 0 (its padding).
///
/// Thread safety: not thread-safe; one instance per thread.
public final class RfqCommandCodec {

    /// The length of the fixed block.
    public static final int BLOCK_LENGTH = RfqCommandEncoder.BLOCK_LENGTH;
    /// The length of an entry written under schema version 9: its block alone (T-0307: the block has
    /// grown since, so the two differ).
    public static final int VERSION_9_LENGTH = 112;

    /// The length of the named dealers' group header.
    private static final int GROUP_HEADER_LENGTH = RfqCommandEncoder.NamedDealersEncoder.HEADER_SIZE;
    /// The length of one named dealer.
    private static final int DEALER_LENGTH = RfqCommandEncoder.NamedDealersEncoder.sbeBlockLength();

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
    /// @return the encoded length, [#length] of the command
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
                .firmId(command.firmId())
                .seqNo(seqNo)
                .timestampMs(timestampMs)
                .accountId(command.accountId());
        int named = command.namedDealerCount();
        RfqCommandEncoder.NamedDealersEncoder dealers = encoder.namedDealersCount(named);
        for (int i = 0; i < named; i++) {
            dealers.next().dealerFirmId(command.namedDealer(i));
        }
        return encoder.encodedLength();
    }

    /// T-0311: the encoded length of a command naming this many dealer firms.
    ///
    /// @param namedDealers the number of named dealer firms
    /// @return the length in bytes
    public static int length(final int namedDealers) {
        return BLOCK_LENGTH + GROUP_HEADER_LENGTH + namedDealers * DEALER_LENGTH;
    }

    /// Decodes a command.
    ///
    /// @param buffer where to read
    /// @param offset the offset to read at
    /// @param length the entry's length: [#VERSION_9_LENGTH] for one written under schema version 9
    /// @return the command, with its number and time
    public Logged decode(final DirectBuffer buffer, final int offset, final int length) {
        // T-0311: a version 9 entry is the block alone; the decoder then reads the group as empty, and
        // (T-0307) the account, which version 9 has not, as its null value.
        boolean version9 = length <= VERSION_9_LENGTH;
        decoder.wrap(buffer, offset, version9 ? VERSION_9_LENGTH : RfqCommandDecoder.BLOCK_LENGTH,
                version9 ? 9 : RfqCommandDecoder.SCHEMA_VERSION);
        int firmId = decoder.firmId();
        int accountId = decoder.accountId();
        if (accountId == RfqCommandDecoder.accountIdNullValue()) {
            accountId = 0;
        }
        long seqNo = decoder.seqNo();
        long timestampMs = decoder.timestampMs();
        Logged block = new Logged(decoder.commandType(), decoder.sessionId(), decoder.side(), decoder.timerType(),
                decoder.quoteType(), decoder.rfqId(), decoder.quoteId(), decoder.instrumentId(), decoder.bidPrice(),
                decoder.askPrice(), decoder.bidQuantity(), decoder.askQuantity(), decoder.quantity(),
                decoder.expireTimeMs(), decoder.dealerId(), decoder.requestRef(), decoder.participantId(),
                seqNo, timestampMs, firmId, List.of(), accountId);
        RfqCommandDecoder.NamedDealersDecoder dealers = decoder.namedDealers();
        int count = dealers.count();
        if (count == 0) {
            return block;
        }
        Integer[] named = new Integer[count];
        for (int i = 0; i < count; i++) {
            named[i] = dealers.next().dealerFirmId();
        }
        return block.withNamedDealers(List.of(named));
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
    /// @param firmId the requesting session's firm (T-0311), 0 when none
    /// @param namedDealers the dealer firms a QuoteRequest names (T-0311); empty when it asks all
    /// @param accountId the sender's account (T-0307), 0 when none
    public record Logged(int commandType, int sessionId, int side, int timerType, int quoteType, long rfqId,
                         long quoteId, int instrumentId, long bidPrice, long askPrice, long bidQuantity,
                         long askQuantity, long quantity, long expireTimeMs, int dealerId, long requestRef,
                         int participantId, long seqNo, long timestampMs, int firmId, List<Integer> namedDealers,
                         int accountId)
            implements RfqCommand {

        /// Keeps an unmodifiable copy of the named firms.
        public Logged {
            namedDealers = List.copyOf(namedDealers);
        }

        @Override
        public int namedDealerCount() {
            return namedDealers.size();
        }

        @Override
        public int namedDealer(final int index) {
            return namedDealers.get(index);
        }

        private Logged withNamedDealers(final List<Integer> dealers) {
            return new Logged(commandType, sessionId, side, timerType, quoteType, rfqId, quoteId, instrumentId,
                    bidPrice, askPrice, bidQuantity, askQuantity, quantity, expireTimeMs, dealerId, requestRef,
                    participantId, seqNo, timestampMs, firmId, dealers, accountId);
        }
    }
}
