/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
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
/// T-0355 (RQ-21): a QuoteRequest that is an RFQ list, and a DEALER_PASS of several lines, carry its
/// lines as a second group after the named dealers (schema version 12), each with its own named
/// firms as a group inside it. The group is written only when there are lines, so a single request's
/// entry is as version 11 wrote it, and a reader takes the group as present only when the entry goes
/// on past the named dealers.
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
    /// T-0355: the length of one line, before its named dealers.
    private static final int LINE_LENGTH = RfqCommandEncoder.LinesEncoder.sbeBlockLength();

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
                .accountId(command.accountId())
                .responseSide((short) command.responseSide());
        int named = command.namedDealerCount();
        RfqCommandEncoder.NamedDealersEncoder dealers = encoder.namedDealersCount(named);
        for (int i = 0; i < named; i++) {
            dealers.next().dealerFirmId(command.namedDealer(i));
        }
        int lineCount = command.lineCount();
        if (lineCount > 0) {
            RfqCommandEncoder.LinesEncoder lines = encoder.linesCount(lineCount);
            for (int i = 0; i < lineCount; i++) {
                lines.next()
                        .lineRfqId(command.lineRfqId(i))
                        .lineQuantity(command.lineQuantity(i))
                        .lineExpireTimeMs(command.lineExpireTimeMs(i))
                        .lineInstrumentId(command.lineInstrumentId(i))
                        .lineAccountId(command.lineAccountId(i))
                        .lineSide((short) command.lineSide(i))
                        .lineQuoteType((short) (command.lineQuoteType(i) & 0xFF))
                        .lineNumber(command.lineNumber(i));
                int lineNamed = command.lineNamedDealerCount(i);
                RfqCommandEncoder.LinesEncoder.LineDealersEncoder lineDealers = lines.lineDealersCount(lineNamed);
                for (int d = 0; d < lineNamed; d++) {
                    lineDealers.next().lineDealerFirmId(command.lineNamedDealer(i, d));
                }
            }
        }
        return encoder.encodedLength();
    }

    /// T-0355: the encoded length of a command, its named dealers and its lines included.
    ///
    /// @param command the command
    /// @return the length in bytes
    public static int length(final RfqCommand command) {
        int length = length(command.namedDealerCount());
        int lineCount = command.lineCount();
        if (lineCount > 0) {
            length += GROUP_HEADER_LENGTH;
            for (int i = 0; i < lineCount; i++) {
                length += LINE_LENGTH + GROUP_HEADER_LENGTH + command.lineNamedDealerCount(i) * DEALER_LENGTH;
            }
        }
        return length;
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
        // T-0312: an entry written before reads its zeroed padding as 0, a version 9 one the null value.
        int responseSide = decoder.responseSide();
        if (responseSide != RfqCommand.RESPONSE_SIDE_BUY && responseSide != RfqCommand.RESPONSE_SIDE_SELL) {
            responseSide = RfqCommand.RESPONSE_SIDE_NONE;
        }
        Logged block = new Logged(decoder.commandType(), decoder.sessionId(), decoder.side(), decoder.timerType(),
                decoder.quoteType(), decoder.rfqId(), decoder.quoteId(), decoder.instrumentId(), decoder.bidPrice(),
                decoder.askPrice(), decoder.bidQuantity(), decoder.askQuantity(), decoder.quantity(),
                decoder.expireTimeMs(), decoder.dealerId(), decoder.requestRef(), decoder.participantId(),
                seqNo, timestampMs, firmId, List.of(), accountId, List.of(), responseSide);
        RfqCommandDecoder.NamedDealersDecoder dealers = decoder.namedDealers();
        int count = dealers.count();
        Integer[] named = new Integer[count];
        for (int i = 0; i < count; i++) {
            named[i] = dealers.next().dealerFirmId();
        }
        // T-0355: the lines only where the entry goes on past the named dealers (version 12 writes
        // them only for a list; versions 10 and 11 never).
        List<Line> lines = !version9 && decoder.limit() - offset < length ? decodeLines() : List.of();
        return count == 0 && lines.isEmpty() ? block : block.with(List.of(named), lines);
    }

    /// T-0355: reads the lines group of the wrapped entry, after its named dealers.
    ///
    /// @return the lines, in order
    private List<Line> decodeLines() {
        RfqCommandDecoder.LinesDecoder decoded = decoder.lines();
        Line[] read = new Line[decoded.count()];
        for (int i = 0; i < read.length; i++) {
            RfqCommandDecoder.LinesDecoder line = decoded.next();
            long rfqId = line.lineRfqId();
            long quantity = line.lineQuantity();
            long expireTimeMs = line.lineExpireTimeMs();
            int instrumentId = line.lineInstrumentId();
            int lineAccount = line.lineAccountId();
            int side = line.lineSide();
            int quoteType = line.lineQuoteType();
            int number = line.lineNumber();
            RfqCommandDecoder.LinesDecoder.LineDealersDecoder lineDealers = line.lineDealers();
            Integer[] lineNamed = new Integer[lineDealers.count()];
            for (int d = 0; d < lineNamed.length; d++) {
                lineNamed[d] = lineDealers.next().lineDealerFirmId();
            }
            read[i] = new Line(rfqId, instrumentId, side, quantity, expireTimeMs, quoteType, lineAccount,
                    List.of(lineNamed), number == 0 ? i + 1 : number);
        }
        return List.of(read);
    }

    /// T-0355: a line of an RFQ list as the command log keeps it.
    ///
    /// @param rfqId the line's RFQ id
    /// @param instrumentId its instrument
    /// @param side the requester's side
    /// @param quantity its quantity
    /// @param expireTimeMs the requester's ExpireTime, 0 when none
    /// @param quoteType the QuoteType asked for, 0xFF when not given
    /// @param accountId the requester's account, 0 when none
    /// @param namedDealers the dealer firms the line names; empty when it asks all
    /// @param number the line's place in the request, counted from 1 (T-0379)
    public record Line(long rfqId, int instrumentId, int side, long quantity, long expireTimeMs, int quoteType,
                       int accountId, List<Integer> namedDealers, int number) {

        /// Keeps an unmodifiable copy of the named firms.
        public Line {
            namedDealers = List.copyOf(namedDealers);
        }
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
    /// @param lines an RFQ list's lines, or a pass's (T-0355); empty for anything else
    /// @param responseSide the side a requester's QuoteResponse names (T-0312), 0 when none
    public record Logged(int commandType, int sessionId, int side, int timerType, int quoteType, long rfqId,
                         long quoteId, int instrumentId, long bidPrice, long askPrice, long bidQuantity,
                         long askQuantity, long quantity, long expireTimeMs, int dealerId, long requestRef,
                         int participantId, long seqNo, long timestampMs, int firmId, List<Integer> namedDealers,
                         int accountId, List<Line> lines, int responseSide)
            implements RfqCommand {

        /// Keeps unmodifiable copies of the named firms and the lines.
        public Logged {
            namedDealers = List.copyOf(namedDealers);
            lines = List.copyOf(lines);
        }

        /// A command naming no response side (T-0312).
        ///
        /// @param commandTypeArg the command type
        /// @param sessionIdArg the session, or a dealer's id
        /// @param sideArg the side
        /// @param timerTypeArg the timer type
        /// @param quoteTypeArg the QuoteType, 0xFF when not given
        /// @param rfqIdArg the RFQ
        /// @param quoteIdArg the quote
        /// @param instrumentIdArg the instrument
        /// @param bidPriceArg the bid
        /// @param askPriceArg the offer
        /// @param bidQuantityArg the bid size
        /// @param askQuantityArg the offer size
        /// @param quantityArg the quantity
        /// @param expireTimeMsArg the expiry
        /// @param dealerIdArg the dealer
        /// @param requestRefArg the session layer's reference
        /// @param participantIdArg the participant
        /// @param seqNoArg its number in the log
        /// @param timestampMsArg the venue time it was taken at
        /// @param firmIdArg the requesting session's firm, 0 when none
        /// @param namedDealersArg the dealer firms a QuoteRequest names
        /// @param accountIdArg the sender's account, 0 when none
        /// @param linesArg an RFQ list's lines, or a pass's
        public Logged(final int commandTypeArg, final int sessionIdArg, final int sideArg, final int timerTypeArg,
                      final int quoteTypeArg, final long rfqIdArg, final long quoteIdArg, final int instrumentIdArg,
                      final long bidPriceArg, final long askPriceArg, final long bidQuantityArg,
                      final long askQuantityArg, final long quantityArg, final long expireTimeMsArg,
                      final int dealerIdArg, final long requestRefArg, final int participantIdArg, final long seqNoArg,
                      final long timestampMsArg, final int firmIdArg, final List<Integer> namedDealersArg,
                      final int accountIdArg, final List<Line> linesArg) {
            this(commandTypeArg, sessionIdArg, sideArg, timerTypeArg, quoteTypeArg, rfqIdArg, quoteIdArg,
                    instrumentIdArg, bidPriceArg, askPriceArg, bidQuantityArg, askQuantityArg, quantityArg,
                    expireTimeMsArg, dealerIdArg, requestRefArg, participantIdArg, seqNoArg, timestampMsArg,
                    firmIdArg, namedDealersArg, accountIdArg, linesArg, RfqCommand.RESPONSE_SIDE_NONE);
        }

        /// A command with no lines.
        ///
        /// @param commandTypeArg the command type
        /// @param sessionIdArg the session, or a dealer's id
        /// @param sideArg the side
        /// @param timerTypeArg the timer type
        /// @param quoteTypeArg the QuoteType, 0xFF when not given
        /// @param rfqIdArg the RFQ
        /// @param quoteIdArg the quote
        /// @param instrumentIdArg the instrument
        /// @param bidPriceArg the bid
        /// @param askPriceArg the offer
        /// @param bidQuantityArg the bid size
        /// @param askQuantityArg the offer size
        /// @param quantityArg the quantity
        /// @param expireTimeMsArg the expiry
        /// @param dealerIdArg the dealer
        /// @param requestRefArg the session layer's reference
        /// @param participantIdArg the participant
        /// @param seqNoArg its number in the log
        /// @param timestampMsArg the venue time it was taken at
        /// @param firmIdArg the requesting session's firm, 0 when none
        /// @param namedDealersArg the dealer firms a QuoteRequest names
        /// @param accountIdArg the sender's account, 0 when none
        public Logged(final int commandTypeArg, final int sessionIdArg, final int sideArg, final int timerTypeArg,
                      final int quoteTypeArg, final long rfqIdArg, final long quoteIdArg, final int instrumentIdArg,
                      final long bidPriceArg, final long askPriceArg, final long bidQuantityArg,
                      final long askQuantityArg, final long quantityArg, final long expireTimeMsArg,
                      final int dealerIdArg, final long requestRefArg, final int participantIdArg, final long seqNoArg,
                      final long timestampMsArg, final int firmIdArg, final List<Integer> namedDealersArg,
                      final int accountIdArg) {
            this(commandTypeArg, sessionIdArg, sideArg, timerTypeArg, quoteTypeArg, rfqIdArg, quoteIdArg,
                    instrumentIdArg, bidPriceArg, askPriceArg, bidQuantityArg, askQuantityArg, quantityArg,
                    expireTimeMsArg, dealerIdArg, requestRefArg, participantIdArg, seqNoArg, timestampMsArg,
                    firmIdArg, namedDealersArg, accountIdArg, List.of());
        }

        @Override
        public int lineCount() {
            return lines.size();
        }

        @Override
        public long lineRfqId(final int line) {
            return lines.get(line).rfqId();
        }

        @Override
        public int lineInstrumentId(final int line) {
            return lines.get(line).instrumentId();
        }

        @Override
        public int lineSide(final int line) {
            return lines.get(line).side();
        }

        @Override
        public long lineQuantity(final int line) {
            return lines.get(line).quantity();
        }

        @Override
        public long lineExpireTimeMs(final int line) {
            return lines.get(line).expireTimeMs();
        }

        @Override
        public int lineQuoteType(final int line) {
            return lines.get(line).quoteType();
        }

        @Override
        public int lineAccountId(final int line) {
            return lines.get(line).accountId();
        }

        @Override
        public int lineNamedDealerCount(final int line) {
            return lines.get(line).namedDealers().size();
        }

        @Override
        public int lineNumber(final int line) {
            return lines.get(line).number();
        }

        @Override
        public int lineNamedDealer(final int line, final int index) {
            return lines.get(line).namedDealers().get(index);
        }

        @Override
        public int namedDealerCount() {
            return namedDealers.size();
        }

        @Override
        public int namedDealer(final int index) {
            return namedDealers.get(index);
        }

        private Logged with(final List<Integer> dealers, final List<Line> linesArg) {
            return new Logged(commandType, sessionId, side, timerType, quoteType, rfqId, quoteId, instrumentId,
                    bidPrice, askPrice, bidQuantity, askQuantity, quantity, expireTimeMs, dealerId, requestRef,
                    participantId, seqNo, timestampMs, firmId, dealers, accountId, linesArg, responseSide);
        }
    }
}
