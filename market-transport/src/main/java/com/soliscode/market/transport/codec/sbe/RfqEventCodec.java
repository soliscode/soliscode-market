/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.codec.sbe;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;

import com.soliscode.market.api.RfqBestExecutionEvent;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.transport.codec.sbe.generated.RfqEventDecoder;
import com.soliscode.market.transport.codec.sbe.generated.RfqEventEncoder;

/// ADR 048 (T-0306): the SBE form of an `RfqEvent` as the RFQ event journal keeps it (template 6,
/// schema version [#SCHEMA_VERSION]; T-0357: version 14 adds a counter's price).
///
/// T-0307 (ADR 049): an entry has no message header, and the text follows the block, so a block that
/// grows would read an older entry's text as its new fields. An entry written from version 10 on
/// therefore starts with [#MARKER] and the schema version, then the block and the text; an entry
/// that does not start with the marker was written under version 9 (release 0.1.28 and before): a
/// 96-byte block read at version 9, its account and time 0.
///
/// T-0309 (RQ-9): a `BEST_EXECUTION` entry (schema version 11) is an ordinary entry, type 15 with an
/// empty text and target and participant 0, followed by the record's body ([RfqBestExecutionCodec]).
/// A reader of version 10 decodes the ordinary part, which it does not act on, and never reads the
/// body; this one decodes it as an [RfqBestExecutionEvent]. Encoding such an entry allocates nothing.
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
    /// The schema version of the first entries that can carry a best-execution body (T-0309).
    public static final int BEST_EXECUTION_VERSION = 11;
    /// T-0355: the schema version of the first entries that carry an event's group fields.
    public static final int GROUP_VERSION = 12;
    /// T-0313: the schema version of the first entries that carry the counterparty a message names,
    /// and whose block is [RfqEventEncoder#BLOCK_LENGTH]; versions 10 to 12 have the shorter
    /// [#VERSION_10_BLOCK_LENGTH].
    public static final int COUNTERPARTY_VERSION = 13;
    /// T-0313: the block length of an entry written under schema version 10, 11 or 12.
    public static final int VERSION_10_BLOCK_LENGTH = 112;
    /// T-0357: the schema version of the first entries that carry a counter's price, and whose block
    /// is [RfqEventEncoder#BLOCK_LENGTH]; version 13 has the shorter [#VERSION_13_BLOCK_LENGTH].
    public static final int COUNTER_PRICE_VERSION = 14;
    /// T-0357: the block length of an entry written under schema version 13.
    public static final int VERSION_13_BLOCK_LENGTH = 120;
    /// T-0355: the schema version this codec writes.
    public static final int SCHEMA_VERSION = RfqEventEncoder.SCHEMA_VERSION;
    /// The longest encoding of an entry without a best-execution body (T-0309: the longest of
    /// release 0.1.29 and before, which its readers sized their buffers to).
    public static final int MAX_EVENT_LENGTH = PREFIX_LENGTH + RfqEventEncoder.BLOCK_LENGTH
            + RfqEventEncoder.textHeaderLength() + MAX_TEXT_BYTES;
    /// The longest encoding: a best-execution entry at its caps (T-0309). Every reader of the journal
    /// sizes its buffer from it, so that it reads whole entries.
    public static final int MAX_LENGTH = Math.max(MAX_EVENT_LENGTH, PREFIX_LENGTH + RfqEventEncoder.BLOCK_LENGTH
            + RfqEventEncoder.textHeaderLength() + RfqBestExecutionCodec.MAX_LENGTH);

    private final RfqEventEncoder encoder = new RfqEventEncoder();
    private final RfqEventDecoder decoder = new RfqEventDecoder();
    private final RfqBestExecutionCodec bestExecution = new RfqBestExecutionCodec();

    /// Creates a codec.
    public RfqEventCodec() {
    }

    /// Encodes an event.
    ///
    /// @param event the event
    /// @param buffer where to write, with room for [#MAX_LENGTH]
    /// @param offset the offset to write at
    /// @return the encoded length
    /// @throws IllegalArgumentException for a `BEST_EXECUTION` event without its record, or a record
    ///     over [RfqBestExecutionCodec]'s caps
    public int encode(final RfqEvent event, final MutableDirectBuffer buffer, final int offset) {
        if (event.eventType() == RfqEvent.BEST_EXECUTION) {
            RfqBestExecutionView record = event.bestExecution();
            if (record == null) {
                throw new IllegalArgumentException("a best-execution event without its record: RFQ " + event.rfqId());
            }
            return encodeBestExecution(record, buffer, offset);
        }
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
                .groupIndex(event.groupIndex())
                .groupSize(event.groupSize())
                .transactTimeMs(event.transactTimeMs())
                .counterpartyId(event.counterpartyId())
                .counterPrice(event.counterPrice());
        String text = event.text();
        if (text.length() * 3 > MAX_TEXT_BYTES) {
            text = text.substring(0, MAX_TEXT_BYTES / 3);
        }
        encoder.text(text);
        return PREFIX_LENGTH + encoder.encodedLength();
    }

    /// T-0309: the ordinary part (type 15, the record's RFQ, instrument and end time, everything else
    /// 0, an empty text), then the record's body. Allocates nothing.
    private int encodeBestExecution(final RfqBestExecutionView record, final MutableDirectBuffer buffer,
            final int offset) {
        buffer.putByte(offset, (byte) MARKER);
        buffer.putByte(offset + 1, (byte) RfqEventEncoder.SCHEMA_VERSION);
        encoder.wrap(buffer, offset + PREFIX_LENGTH)
                .eventType((short) RfqEvent.BEST_EXECUTION)
                .status((short) 0)
                .side((byte) 0)
                .quoteType((byte) 0)
                .targetSessionId(0)
                .rfqId(record.rfqId())
                .quoteId(0L)
                .instrumentId(record.instrumentId())
                .participantId(0)
                .price(0L)
                .quantity(0L)
                .offerPrice(0L)
                .bidSize(0L)
                .offerSize(0L)
                .expireTimeMs(0L)
                .requestRef(0L)
                .tradeId(0L)
                .accountId(0)
                .groupIndex(0)
                .groupSize(0)
                .transactTimeMs(record.endTimeMs())
                .counterpartyId(0)
                .counterPrice(0L);
        encoder.putText(buffer, 0, 0);
        int body = encoder.limit();
        return body - offset + bestExecution.encode(record, buffer, body);
    }

    /// Decodes an event.
    ///
    /// @param buffer where to read
    /// @param offset the offset to read at
    /// @return the event: a [Journaled], or (T-0309) an [RfqBestExecutionEvent] for a best-execution entry
    /// @throws IllegalStateException (T-0313) for an entry of a schema version above [#SCHEMA_VERSION],
    ///     whose block length this codec cannot know
    public RfqEvent decode(final DirectBuffer buffer, final int offset) {
        final int version = wrapDecoder(buffer, offset);
        if (decoder.eventType() == RfqEvent.BEST_EXECUTION && version >= BEST_EXECUTION_VERSION) {
            decoder.skipText();
            return new RfqBestExecutionEvent(bestExecution.decode(buffer, decoder.limit(), version), version);
        }
        return decodeJournaled(version);
    }

    /// Wraps the decoder over the entry at `offset` by its schema version's block length.
    ///
    /// @param buffer where to read
    /// @param offset the offset to read at
    /// @return the entry's schema version, 9 for an entry without the marker
    private int wrapDecoder(final DirectBuffer buffer, final int offset) {
        final int version;
        if ((buffer.getByte(offset) & 0xFF) == MARKER) {
            version = buffer.getByte(offset + 1) & 0xFF;
            if (version > SCHEMA_VERSION) {
                throw new IllegalStateException("RFQ event journal entry of schema version " + version
                        + ", newer than this release reads (" + SCHEMA_VERSION + ")");
            }
            // T-0313: entries carry no header, so each is read by its own version's block length.
            int blockLength = version >= COUNTER_PRICE_VERSION ? RfqEventDecoder.BLOCK_LENGTH
                    : version >= COUNTERPARTY_VERSION ? VERSION_13_BLOCK_LENGTH : VERSION_10_BLOCK_LENGTH;
            decoder.wrap(buffer, offset + PREFIX_LENGTH, blockLength, version);
        } else {
            // T-0307: written under version 9, without the marker: the old block, then the text.
            version = 9;
            decoder.wrap(buffer, offset, VERSION_9_BLOCK_LENGTH, 9);
        }
        return version;
    }

    /// Reads the wrapped entry, other than a best-execution entry, as a [Journaled].
    ///
    /// @param version the entry's schema version
    /// @return the event
    private Journaled decodeJournaled(final int version) {
        int accountId = decoder.accountId();
        if (accountId == RfqEventDecoder.accountIdNullValue()) {
            accountId = 0;
        }
        long transactTimeMs = decoder.transactTimeMs();
        if (transactTimeMs == RfqEventDecoder.transactTimeMsNullValue()) {
            transactTimeMs = 0L;
        }
        // T-0355: the group fields, in the block's former padding, are their null value before version 12.
        int groupIndex = decoder.groupIndex();
        int groupSize = decoder.groupSize();
        if (version < GROUP_VERSION) {
            groupIndex = 0;
            groupSize = 0;
        }
        // T-0313: the counterparty, after the block of version 12 and before, is 0 before version 13.
        int counterpartyId = version >= COUNTERPARTY_VERSION ? decoder.counterpartyId() : 0;
        // T-0357: the counter's price, after the block of version 13 and before, is 0 before version 14.
        long counterPrice = version >= COUNTER_PRICE_VERSION ? decoder.counterPrice() : 0L;
        return new Journaled(decoder.eventType(), decoder.targetSessionId(), decoder.status(), decoder.rfqId(),
                decoder.quoteId(), decoder.instrumentId(), decoder.side(), decoder.price(), decoder.quantity(),
                decoder.offerPrice(), decoder.bidSize(), decoder.offerSize(), decoder.expireTimeMs(),
                decoder.quoteType(), decoder.requestRef(), decoder.participantId(), decoder.tradeId(),
                decoder.text(), accountId, transactTimeMs, version, groupIndex, groupSize, counterpartyId,
                counterPrice);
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
    /// @param schemaVersion the schema version the entry was written under (T-0309): its prefix's, 9 for
    ///     an entry without one, 0 for an event never encoded
    /// @param groupIndex the event's place in its group (T-0355), 0 when not grouped
    /// @param groupSize its group's size (T-0355), 0 when not grouped
    /// @param counterpartyId the counterparty the message names (T-0313), 0 when none
    /// @param counterPrice a counter's price on a dealer's status answer (T-0357), 0 when none
    public record Journaled(int eventType, int targetSessionId, int status, long rfqId, long quoteId,
                            int instrumentId, int side, long price, long quantity, long offerPrice, long bidSize,
                            long offerSize, long expireTimeMs, int quoteType, long requestRef, int participantId,
                            long tradeId, String text, int accountId, long transactTimeMs, int schemaVersion,
                            int groupIndex, int groupSize, int counterpartyId, long counterPrice)
            implements RfqEvent {

        /// An event carrying no counter's price (before T-0357).
        ///
        /// @param eventTypeArg the event type
        /// @param targetSessionIdArg the target
        /// @param statusArg the FIX code
        /// @param rfqIdArg the RFQ
        /// @param quoteIdArg the quote
        /// @param instrumentIdArg the instrument
        /// @param sideArg the side
        /// @param priceArg the bid or single price
        /// @param quantityArg the quantity
        /// @param offerPriceArg the offer
        /// @param bidSizeArg the bid size
        /// @param offerSizeArg the offer size
        /// @param expireTimeMsArg the expiry
        /// @param quoteTypeArg the QuoteType, or -1
        /// @param requestRefArg the reference of the request answered
        /// @param participantIdArg the target's participant id
        /// @param tradeIdArg the trade id
        /// @param textArg the text
        /// @param accountIdArg a fill leg's account, 0 when none
        /// @param transactTimeMsArg a fill's venue time, 0 when not known
        /// @param schemaVersionArg the schema version the entry was written under
        /// @param groupIndexArg the event's place in its group, 0 when not grouped
        /// @param groupSizeArg its group's size, 0 when not grouped
        /// @param counterpartyIdArg the counterparty the message names, 0 when none
        public Journaled(final int eventTypeArg, final int targetSessionIdArg, final int statusArg,
                final long rfqIdArg, final long quoteIdArg, final int instrumentIdArg, final int sideArg,
                final long priceArg, final long quantityArg, final long offerPriceArg, final long bidSizeArg,
                final long offerSizeArg, final long expireTimeMsArg, final int quoteTypeArg,
                final long requestRefArg, final int participantIdArg, final long tradeIdArg, final String textArg,
                final int accountIdArg, final long transactTimeMsArg, final int schemaVersionArg,
                final int groupIndexArg, final int groupSizeArg, final int counterpartyIdArg) {
            this(eventTypeArg, targetSessionIdArg, statusArg, rfqIdArg, quoteIdArg, instrumentIdArg, sideArg,
                    priceArg, quantityArg, offerPriceArg, bidSizeArg, offerSizeArg, expireTimeMsArg, quoteTypeArg,
                    requestRefArg, participantIdArg, tradeIdArg, textArg, accountIdArg, transactTimeMsArg,
                    schemaVersionArg, groupIndexArg, groupSizeArg, counterpartyIdArg, 0L);
        }

        /// An event naming no counterparty (before T-0313).
        ///
        /// @param eventTypeArg the event type
        /// @param targetSessionIdArg the target
        /// @param statusArg the FIX code
        /// @param rfqIdArg the RFQ
        /// @param quoteIdArg the quote
        /// @param instrumentIdArg the instrument
        /// @param sideArg the side
        /// @param priceArg the bid or single price
        /// @param quantityArg the quantity
        /// @param offerPriceArg the offer
        /// @param bidSizeArg the bid size
        /// @param offerSizeArg the offer size
        /// @param expireTimeMsArg the expiry
        /// @param quoteTypeArg the QuoteType, or -1
        /// @param requestRefArg the reference of the request answered
        /// @param participantIdArg the target's participant id
        /// @param tradeIdArg the trade id
        /// @param textArg the text
        /// @param accountIdArg a fill leg's account, 0 when none
        /// @param transactTimeMsArg a fill's venue time, 0 when not known
        /// @param schemaVersionArg the schema version the entry was written under
        /// @param groupIndexArg the event's place in its group, 0 when not grouped
        /// @param groupSizeArg its group's size, 0 when not grouped
        public Journaled(final int eventTypeArg, final int targetSessionIdArg, final int statusArg,
                final long rfqIdArg, final long quoteIdArg, final int instrumentIdArg, final int sideArg,
                final long priceArg, final long quantityArg, final long offerPriceArg, final long bidSizeArg,
                final long offerSizeArg, final long expireTimeMsArg, final int quoteTypeArg,
                final long requestRefArg, final int participantIdArg, final long tradeIdArg, final String textArg,
                final int accountIdArg, final long transactTimeMsArg, final int schemaVersionArg,
                final int groupIndexArg, final int groupSizeArg) {
            this(eventTypeArg, targetSessionIdArg, statusArg, rfqIdArg, quoteIdArg, instrumentIdArg, sideArg,
                    priceArg, quantityArg, offerPriceArg, bidSizeArg, offerSizeArg, expireTimeMsArg, quoteTypeArg,
                    requestRefArg, participantIdArg, tradeIdArg, textArg, accountIdArg, transactTimeMsArg,
                    schemaVersionArg, groupIndexArg, groupSizeArg, 0);
        }

        /// An event of no group, read under `schemaVersionArg`.
        ///
        /// @param eventTypeArg the event type
        /// @param targetSessionIdArg the target
        /// @param statusArg the FIX code
        /// @param rfqIdArg the RFQ
        /// @param quoteIdArg the quote
        /// @param instrumentIdArg the instrument
        /// @param sideArg the side
        /// @param priceArg the bid or single price
        /// @param quantityArg the quantity
        /// @param offerPriceArg the offer
        /// @param bidSizeArg the bid size
        /// @param offerSizeArg the offer size
        /// @param expireTimeMsArg the expiry
        /// @param quoteTypeArg the QuoteType, or -1
        /// @param requestRefArg the reference of the request answered
        /// @param participantIdArg the target's participant id
        /// @param tradeIdArg the trade id
        /// @param textArg the text
        /// @param accountIdArg a fill leg's account, 0 when none
        /// @param transactTimeMsArg a fill's venue time, 0 when not known
        /// @param schemaVersionArg the schema version the entry was written under
        public Journaled(final int eventTypeArg, final int targetSessionIdArg, final int statusArg,
                final long rfqIdArg, final long quoteIdArg, final int instrumentIdArg, final int sideArg,
                final long priceArg, final long quantityArg, final long offerPriceArg, final long bidSizeArg,
                final long offerSizeArg, final long expireTimeMsArg, final int quoteTypeArg,
                final long requestRefArg, final int participantIdArg, final long tradeIdArg, final String textArg,
                final int accountIdArg, final long transactTimeMsArg, final int schemaVersionArg) {
            this(eventTypeArg, targetSessionIdArg, statusArg, rfqIdArg, quoteIdArg, instrumentIdArg, sideArg,
                    priceArg, quantityArg, offerPriceArg, bidSizeArg, offerSizeArg, expireTimeMsArg, quoteTypeArg,
                    requestRefArg, participantIdArg, tradeIdArg, textArg, accountIdArg, transactTimeMsArg,
                    schemaVersionArg, 0, 0);
        }

        /// An event never encoded: its schema version 0.
        ///
        /// @param eventTypeArg the event type
        /// @param targetSessionIdArg the target
        /// @param statusArg the FIX code
        /// @param rfqIdArg the RFQ
        /// @param quoteIdArg the quote
        /// @param instrumentIdArg the instrument
        /// @param sideArg the side
        /// @param priceArg the bid or single price
        /// @param quantityArg the quantity
        /// @param offerPriceArg the offer
        /// @param bidSizeArg the bid size
        /// @param offerSizeArg the offer size
        /// @param expireTimeMsArg the expiry
        /// @param quoteTypeArg the QuoteType, or -1
        /// @param requestRefArg the reference of the request answered
        /// @param participantIdArg the target's participant id
        /// @param tradeIdArg the trade id
        /// @param textArg the text
        /// @param accountIdArg a fill leg's account, 0 when none
        /// @param transactTimeMsArg a fill's venue time, 0 when not known
        public Journaled(final int eventTypeArg, final int targetSessionIdArg, final int statusArg,
                final long rfqIdArg, final long quoteIdArg, final int instrumentIdArg, final int sideArg,
                final long priceArg, final long quantityArg, final long offerPriceArg, final long bidSizeArg,
                final long offerSizeArg, final long expireTimeMsArg, final int quoteTypeArg,
                final long requestRefArg, final int participantIdArg, final long tradeIdArg, final String textArg,
                final int accountIdArg, final long transactTimeMsArg) {
            this(eventTypeArg, targetSessionIdArg, statusArg, rfqIdArg, quoteIdArg, instrumentIdArg, sideArg,
                    priceArg, quantityArg, offerPriceArg, bidSizeArg, offerSizeArg, expireTimeMsArg, quoteTypeArg,
                    requestRefArg, participantIdArg, tradeIdArg, textArg, accountIdArg, transactTimeMsArg, 0, 0, 0);
        }
    }
}
