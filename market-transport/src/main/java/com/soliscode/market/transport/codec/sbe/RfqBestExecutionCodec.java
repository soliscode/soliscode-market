/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.codec.sbe;

import java.util.ArrayList;
import java.util.List;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.transport.codec.sbe.generated.GroupSizeEncodingEncoder;
import com.soliscode.market.transport.codec.sbe.generated.RfqBestExecutionDecoder;
import com.soliscode.market.transport.codec.sbe.generated.RfqBestExecutionEncoder;

/// T-0309 (RQ-9): the SBE form of an RFQ's best-execution record (schema version 11, template 11),
/// the body an [RfqEventCodec] entry of type `BEST_EXECUTION` carries after its text. It has no
/// message header: the entry's type says it is there, and its prefix gives the version.
///
/// The groups have fixed caps, [#MAX_QUOTES] and [#MAX_DEALERS], so the longest entry is a constant
/// every reader sizes its buffer from; `market-app` refuses settings above them at start-up, and
/// encoding more is an error.
///
/// Encoding allocates nothing (constitution N-10): the view is read by index, and the two strings are
/// written from bytes through a reused scratch buffer, never through SBE's `String` setters (which
/// call `getBytes`). They are kept as ASCII: any other character is written as `?`. Decoding builds an
/// immutable [RfqBestExecution] (client ids null) and allocates; it runs off the RFQ consumer.
///
/// Thread safety: not thread-safe; one instance per thread.
public final class RfqBestExecutionCodec {

    /// The most quotes a record lists.
    public static final int MAX_QUOTES = 1024;
    /// The most dealers a record lists.
    public static final int MAX_DEALERS = 1024;
    /// The longest end text kept, in bytes; a longer one is cut.
    public static final int MAX_TEXT_BYTES = RfqEventCodec.MAX_TEXT_BYTES;
    /// The longest selection strategy name kept, in bytes; a longer one is cut.
    public static final int MAX_STRATEGY_BYTES = 64;
    /// The longest body: the block, both groups full, and both strings at their caps.
    public static final int MAX_LENGTH = RfqBestExecutionEncoder.BLOCK_LENGTH
            + GroupSizeEncodingEncoder.ENCODED_LENGTH
            + MAX_DEALERS * RfqBestExecutionEncoder.DealersEncoder.sbeBlockLength()
            + GroupSizeEncodingEncoder.ENCODED_LENGTH
            + MAX_QUOTES * RfqBestExecutionEncoder.QuotesEncoder.sbeBlockLength()
            + RfqBestExecutionEncoder.endTextHeaderLength() + MAX_TEXT_BYTES
            + RfqBestExecutionEncoder.selectionStrategyHeaderLength() + MAX_STRATEGY_BYTES;

    private static final byte NOT_ASCII = (byte) '?';

    private final RfqBestExecutionEncoder encoder = new RfqBestExecutionEncoder();
    private final RfqBestExecutionDecoder decoder = new RfqBestExecutionDecoder();
    private final UnsafeBuffer scratch = new UnsafeBuffer(new byte[Math.max(MAX_TEXT_BYTES, MAX_STRATEGY_BYTES)]);

    /// Creates a codec.
    public RfqBestExecutionCodec() {
    }

    /// Encodes a record.
    ///
    /// @param view the record
    /// @param buffer where to write, with room for [#MAX_LENGTH]
    /// @param offset the offset to write at
    /// @return the encoded length
    /// @throws IllegalArgumentException if the record lists more than [#MAX_DEALERS] dealers or
    ///     [#MAX_QUOTES] quotes
    public int encode(final RfqBestExecutionView view, final MutableDirectBuffer buffer, final int offset) {
        int dealerCount = view.dealerCount();
        int quoteCount = view.quoteCount();
        if (dealerCount > MAX_DEALERS || quoteCount > MAX_QUOTES) {
            throw new IllegalArgumentException("best-execution record of RFQ " + view.rfqId() + " lists "
                    + dealerCount + " dealers and " + quoteCount + " quotes; the most kept are " + MAX_DEALERS
                    + " and " + MAX_QUOTES);
        }
        encoder.wrap(buffer, offset)
                .venueStartTimeMs(view.venueStartTimeMs())
                .rfqId(view.rfqId())
                .quantity(view.quantity())
                .openTimeMs(view.openTimeMs())
                .quotingClosedTimeMs(view.quotingClosedTimeMs())
                .endTimeMs(view.endTimeMs())
                .timeInCompetitionMs(view.timeInCompetitionMs())
                .tradeId(view.tradeId())
                .executedQuoteId(view.executedQuoteId())
                .tradePrice(view.tradePrice())
                .tradeQuantity(view.tradeQuantity())
                .coverPrice(view.coverPrice())
                .coverQuoteId(view.coverQuoteId())
                .instrumentId(view.instrumentId())
                .requesterParticipantId(view.requesterParticipantId())
                .requesterFirmId(view.requesterFirmId())
                .requesterAccountId(view.requesterAccountId())
                .dealersAsked(view.dealersAsked())
                .firmsAsked(view.firmsAsked())
                .dealersAnswering(view.dealersAnswering())
                .dealersQuoting(view.dealersQuoting())
                .dealersPassing(view.dealersPassing())
                .quotesNotListed(view.quotesNotListed())
                .side((byte) view.side())
                .quoteType((byte) view.quoteType())
                .executionMode((short) view.executionMode())
                .presentation((short) view.presentation())
                .outcome((short) view.outcome())
                .incomplete((short) (view.incomplete() ? 1 : 0))
                .tradeSide((byte) view.tradeSide());
        RfqBestExecutionEncoder.DealersEncoder dealers = encoder.dealersCount(dealerCount);
        for (int i = 0; i < dealerCount; i++) {
            dealers.next()
                    .firstResponseTimeMs(view.dealerFirstResponseTimeMs(i))
                    .participantId(view.dealerParticipantId(i))
                    .firmId(view.dealerFirmId(i))
                    .quoted((short) (view.dealerQuoted(i) ? 1 : 0))
                    .passed((short) (view.dealerPassed(i) ? 1 : 0));
        }
        RfqBestExecutionEncoder.QuotesEncoder quotes = encoder.quotesCount(quoteCount);
        for (int i = 0; i < quoteCount; i++) {
            quotes.next()
                    .quoteId(view.quoteId(i))
                    .bidPrice(view.bidPrice(i))
                    .offerPrice(view.offerPrice(i))
                    .bidSize(view.bidSize(i))
                    .offerSize(view.offerSize(i))
                    .validUntilTimeMs(view.validUntilTimeMs(i))
                    .receivedTimeMs(view.receivedTimeMs(i))
                    .endedTimeMs(view.endedTimeMs(i))
                    .dealerParticipantId(view.quoteDealerParticipantId(i))
                    .dealerFirmId(view.quoteDealerFirmId(i))
                    .bidRank(view.bidRank(i))
                    .offerRank(view.offerRank(i))
                    .strategyRank(view.strategyRank(i))
                    .quoteType((byte) view.quoteTypeOf(i))
                    .end((short) view.quoteEnd(i));
        }
        int length = ascii(view.endText(), MAX_TEXT_BYTES);
        encoder.putEndText(scratch, 0, length);
        length = ascii(view.selectionStrategy(), MAX_STRATEGY_BYTES);
        encoder.putSelectionStrategy(scratch, 0, length);
        return encoder.encodedLength();
    }

    /// Decodes a record.
    ///
    /// @param buffer where to read
    /// @param offset the offset to read at
    /// @param version the schema version the entry was written under (11 or later)
    /// @return the record, its client ids null
    public RfqBestExecution decode(final DirectBuffer buffer, final int offset, final int version) {
        decoder.wrap(buffer, offset, RfqBestExecutionDecoder.BLOCK_LENGTH, version);
        long venueStartTimeMs = decoder.venueStartTimeMs();
        long rfqId = decoder.rfqId();
        long quantity = decoder.quantity();
        long openTimeMs = decoder.openTimeMs();
        long quotingClosedTimeMs = decoder.quotingClosedTimeMs();
        long endTimeMs = decoder.endTimeMs();
        long timeInCompetitionMs = decoder.timeInCompetitionMs();
        long tradeId = decoder.tradeId();
        long executedQuoteId = decoder.executedQuoteId();
        long tradePrice = decoder.tradePrice();
        long tradeQuantity = decoder.tradeQuantity();
        long coverPrice = decoder.coverPrice();
        long coverQuoteId = decoder.coverQuoteId();
        int instrumentId = decoder.instrumentId();
        int requesterParticipantId = decoder.requesterParticipantId();
        int requesterFirmId = decoder.requesterFirmId();
        int requesterAccountId = decoder.requesterAccountId();
        int dealersAsked = decoder.dealersAsked();
        int firmsAsked = decoder.firmsAsked();
        int dealersAnswering = decoder.dealersAnswering();
        int dealersQuoting = decoder.dealersQuoting();
        int dealersPassing = decoder.dealersPassing();
        int quotesNotListed = decoder.quotesNotListed();
        int side = decoder.side();
        int quoteType = decoder.quoteType();
        int executionMode = decoder.executionMode();
        int presentation = decoder.presentation();
        int outcome = decoder.outcome();
        boolean incomplete = decoder.incomplete() != 0;
        // T-0312: from a version 15 entry only; the decoder gives an older one the null value, read as none.
        int tradeSideRead = decoder.tradeSide();
        int tradeSide = tradeSideRead == RfqBestExecutionView.TRADE_SIDE_BUY
                || tradeSideRead == RfqBestExecutionView.TRADE_SIDE_SELL
                ? tradeSideRead : RfqBestExecutionView.TRADE_SIDE_NONE;
        RfqBestExecutionDecoder.DealersDecoder dealersIn = decoder.dealers();
        List<RfqBestExecution.Dealer> dealers = new ArrayList<>(dealersIn.count());
        while (dealersIn.hasNext()) {
            RfqBestExecutionDecoder.DealersDecoder d = dealersIn.next();
            dealers.add(new RfqBestExecution.Dealer(d.participantId(), d.firmId(), d.quoted() != 0,
                    d.passed() != 0, d.firstResponseTimeMs(), null));
        }
        RfqBestExecutionDecoder.QuotesDecoder quotesIn = decoder.quotes();
        List<RfqBestExecution.QuoteLine> quotes = new ArrayList<>(quotesIn.count());
        while (quotesIn.hasNext()) {
            RfqBestExecutionDecoder.QuotesDecoder q = quotesIn.next();
            quotes.add(new RfqBestExecution.QuoteLine(q.quoteId(), q.dealerParticipantId(), q.dealerFirmId(),
                    q.quoteType(), q.bidPrice(), q.offerPrice(), q.bidSize(), q.offerSize(), q.validUntilTimeMs(),
                    q.receivedTimeMs(), q.endedTimeMs(), q.end(), q.bidRank(), q.offerRank(), q.strategyRank(),
                    null, null, null));
        }
        String endText = decoder.endText();
        String selectionStrategy = decoder.selectionStrategy();
        return new RfqBestExecution(venueStartTimeMs, rfqId, instrumentId, side, quantity, quoteType,
                requesterParticipantId, requesterFirmId, requesterAccountId, executionMode, presentation,
                selectionStrategy, openTimeMs, quotingClosedTimeMs, endTimeMs, timeInCompetitionMs, outcome, endText,
                tradeId, executedQuoteId, tradePrice, tradeQuantity, tradeSide, coverPrice, coverQuoteId,
                dealersAsked, firmsAsked, dealersAnswering, dealersQuoting, dealersPassing, quotesNotListed,
                incomplete, null, null, null, dealers, quotes);
    }

    /// Writes `value` into the scratch buffer as ASCII, at most `cap` bytes.
    private int ascii(final String value, final int cap) {
        int length = Math.min(value.length(), cap);
        for (int i = 0; i < length; i++) {
            char c = value.charAt(i);
            scratch.putByte(i, c < 0x80 ? (byte) c : NOT_ASCII);
        }
        return length;
    }
}
