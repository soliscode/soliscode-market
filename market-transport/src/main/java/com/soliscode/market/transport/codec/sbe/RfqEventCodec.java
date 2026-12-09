/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.codec.sbe;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;

import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.RfqBestExecutionEvent;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.transport.codec.sbe.generated.RfqEventDecoder;
import com.soliscode.market.transport.codec.sbe.generated.RfqEventEncoder;

/// ADR 048 (T-0306): the SBE form of an `RfqEvent` as the RFQ event journal keeps it (template 6,
/// schema version [#SCHEMA_VERSION]).
///
/// T-0307 (ADR 049): an entry has no message header; it starts with [#MARKER] and the schema version,
/// then the block and the text.
///
/// T-0309 (RQ-9): a `BEST_EXECUTION` entry is an ordinary entry, type 15 with an empty text and target
/// and participant 0, followed by the record's body ([RfqBestExecutionCodec]), decoded as an
/// [RfqBestExecutionEvent]. Encoding such an entry allocates nothing.
///
/// ADR 065 (T-0310, schema version 19): the block carries a risk check's id and legs and a context
/// record's command number, venue id and client id kind. Before 1.0.0 nothing older is read (the
/// venue's rule: never misread old data): an entry without the marker (version 9) or of another
/// version is refused, naming its version.
///
/// ADR 067 (T-0617, schema version 21): every entry carries a notional basis, a trade leg's the RFQ's and every
/// other event's the default (per unit, multiplier 1); the price basis travels as [#PRICE_BASIS_PER_UNIT] or
/// [#PRICE_BASIS_PERCENT_OF_PAR] (the client block's codes), and an entry with another code, or a multiplier below
/// 1, is refused.
///
/// Thread safety: not thread-safe; one instance per thread.
public final class RfqEventCodec {

    /// The longest text kept, in bytes; a longer one is cut.
    public static final int MAX_TEXT_BYTES = 1024;
    /// The first byte of an entry written from schema version 10 on: no event type has this value.
    public static final int MARKER = 0xFF;
    /// The bytes before the block of such an entry: the marker and the schema version.
    public static final int PREFIX_LENGTH = 2;
    /// ADR 067: the wire code of [PriceBasis#PER_UNIT].
    public static final int PRICE_BASIS_PER_UNIT = 1;
    /// ADR 067: the wire code of [PriceBasis#PERCENT_OF_PAR].
    public static final int PRICE_BASIS_PERCENT_OF_PAR = 2;
    /// The schema version this codec writes, and the only one it reads.
    public static final int SCHEMA_VERSION = RfqEventEncoder.SCHEMA_VERSION;
    /// The longest encoding of an entry without a best-execution body.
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
            return encodeBestExecution(record, event.recordNumber(), event.logIncarnation(), buffer, offset);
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
                .counterPrice(event.counterPrice())
                .checkId(event.checkId())
                .commandSeqNo(event.commandSeqNo())
                .venueId(event.venueId())
                .counterpartyPrice(event.counterpartyPrice())
                .counterpartyQuantity(event.counterpartyQuantity())
                .firmId(event.firmId())
                .counterpartyFirmId(event.counterpartyFirmId())
                .counterpartyAccountId(event.counterpartyAccountId())
                .clientIdKind((short) event.clientIdKind())
                .counterpartySide((byte) event.counterpartySide())
                .recordNumber(event.recordNumber())
                .logIncarnation(event.logIncarnation())
                .priceBasis((short) priceBasisCode(event.priceBasis()))
                .multiplier(event.multiplier());
        String text = event.text();
        if (text.length() * 3 > MAX_TEXT_BYTES) {
            text = text.substring(0, MAX_TEXT_BYTES / 3);
        }
        encoder.text(text);
        return PREFIX_LENGTH + encoder.encodedLength();
    }

    /// ADR 066 (T-0614): encodes an event as the copy of the output record `(logIncarnation, recordNumber)`: the
    /// gateway's copier writes each record's event so, and [RfqEvent#recordNumber] and
    /// [RfqEvent#logIncarnation] read them back.
    ///
    /// @param event the event
    /// @param recordNumber the output record's number
    /// @param logIncarnation the output record's log incarnation
    /// @param buffer where to write, with room for [#MAX_LENGTH]
    /// @param offset the offset to write at
    /// @return the encoded length
    public int encode(final RfqEvent event, final long recordNumber, final long logIncarnation,
            final MutableDirectBuffer buffer, final int offset) {
        int length = encode(event, buffer, offset);
        stampRecord(buffer, offset, recordNumber, logIncarnation);
        return length;
    }

    /// T-0309: the ordinary part (type 15, the record's RFQ, instrument and end time, everything else
    /// 0, an empty text), then the record's body. Allocates nothing. T-0614: with the output record the event
    /// is a copy of (both 0 for none), as every other event keeps it, so that a gateway's copy resumes after it.
    private int encodeBestExecution(final RfqBestExecutionView record, final long recordNumber,
            final long logIncarnation, final MutableDirectBuffer buffer, final int offset) {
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
                .counterPrice(0L)
                .checkId(0L)
                .commandSeqNo(0L)
                .venueId(0L)
                .counterpartyPrice(0L)
                .counterpartyQuantity(0L)
                .firmId(0)
                .counterpartyFirmId(0)
                .counterpartyAccountId(0)
                .clientIdKind((short) 0)
                .counterpartySide((byte) 0)
                .recordNumber(recordNumber)
                .logIncarnation(logIncarnation)
                .priceBasis((short) PRICE_BASIS_PER_UNIT)
                .multiplier(NotionalBasis.DEFAULT.multiplier());
        encoder.putText(buffer, 0, 0);
        int body = encoder.limit();
        return body - offset + bestExecution.encode(record, buffer, body);
    }

    /// Decodes an event.
    ///
    /// @param buffer where to read
    /// @param offset the offset to read at
    /// @return the event: a [Journaled], or (T-0309) an [RfqBestExecutionEvent] for a best-execution entry
    /// @throws IllegalStateException for an entry of another schema version than [#SCHEMA_VERSION], or one
    ///     without the marker (written under version 9)
    public RfqEvent decode(final DirectBuffer buffer, final int offset) {
        if ((buffer.getByte(offset) & 0xFF) != MARKER) {
            throw new IllegalStateException("RFQ event journal entry without a schema version (written under "
                    + "version 9); this release reads only version " + SCHEMA_VERSION);
        }
        int version = buffer.getByte(offset + 1) & 0xFF;
        if (version != SCHEMA_VERSION) {
            throw new IllegalStateException("RFQ event journal entry of schema version " + version
                    + "; this release reads only version " + SCHEMA_VERSION);
        }
        decoder.wrap(buffer, offset + PREFIX_LENGTH, RfqEventDecoder.BLOCK_LENGTH, version);
        if (decoder.eventType() == RfqEvent.BEST_EXECUTION) {
            long recordNumber = decoder.recordNumber();
            long logIncarnation = decoder.logIncarnation();
            decoder.skipText();
            return new RfqBestExecutionEvent(bestExecution.decode(buffer, decoder.limit(), version), version,
                    recordNumber, logIncarnation);
        }
        return decodeJournaled(version);
    }

    /// Reads the wrapped entry, other than a best-execution entry, as a [Journaled].
    ///
    /// @param version the entry's schema version
    /// @return the event
    private Journaled decodeJournaled(final int version) {
        return new Journaled(decoder.eventType(), decoder.targetSessionId(), decoder.status(), decoder.rfqId(),
                decoder.quoteId(), decoder.instrumentId(), decoder.side(), decoder.price(), decoder.quantity(),
                decoder.offerPrice(), decoder.bidSize(), decoder.offerSize(), decoder.expireTimeMs(),
                decoder.quoteType(), decoder.requestRef(), decoder.participantId(), decoder.tradeId(),
                decoder.text(), decoder.accountId(), decoder.transactTimeMs(), version, decoder.groupIndex(),
                decoder.groupSize(), decoder.counterpartyId(), decoder.counterPrice(), decoder.checkId(),
                decoder.commandSeqNo(), decoder.venueId(), decoder.clientIdKind(), decoder.firmId(),
                decoder.counterpartySide(), decoder.counterpartyPrice(), decoder.counterpartyQuantity(),
                decoder.counterpartyFirmId(), decoder.counterpartyAccountId(), decoder.recordNumber(),
                decoder.logIncarnation(), priceBasisOf(decoder.priceBasis()), multiplierOf(decoder.multiplier()));
    }

    /// ADR 067: the wire code of a price basis.
    ///
    /// @param basis the price basis
    /// @return its code
    public static int priceBasisCode(final PriceBasis basis) {
        return switch (basis) {
            case PER_UNIT -> PRICE_BASIS_PER_UNIT;
            case PERCENT_OF_PAR -> PRICE_BASIS_PERCENT_OF_PAR;
        };
    }

    /// ADR 067: the price basis of a wire code.
    ///
    /// @param code the code
    /// @return the price basis
    /// @throws IllegalStateException for a code that names none (never misread)
    public static PriceBasis priceBasisOf(final int code) {
        return switch (code) {
            case PRICE_BASIS_PER_UNIT -> PriceBasis.PER_UNIT;
            case PRICE_BASIS_PERCENT_OF_PAR -> PriceBasis.PERCENT_OF_PAR;
            default -> throw new IllegalStateException("RFQ event entry with price basis code " + code);
        };
    }

    private static long multiplierOf(final long multiplier) {
        if (multiplier < 1) {
            throw new IllegalStateException("RFQ event entry with contract multiplier " + multiplier);
        }
        return multiplier;
    }

    /// ADR 066 (T-0614): stamps an encoded entry (written by [#encode]) in place with the output record it is
    /// a copy of: the gateway's copier writes each record's event with its record number and log
    /// incarnation, as [RfqEvent#recordNumber] and [RfqEvent#logIncarnation] read them back.
    ///
    /// @param buffer the entry's buffer
    /// @param offset the entry's offset (its marker)
    /// @param recordNumber the output record's number
    /// @param logIncarnation the output record's log incarnation
    public static void stampRecord(final MutableDirectBuffer buffer, final int offset, final long recordNumber,
            final long logIncarnation) {
        RfqEventEncoder stamp = new RfqEventEncoder().wrap(buffer, offset + PREFIX_LENGTH);
        stamp.recordNumber(recordNumber).logIncarnation(logIncarnation);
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
    /// @param checkId a risk check's id (ADR 065), 0 when none
    /// @param commandSeqNo a context record's command number (ADR 065), 0 when none
    /// @param venueId the venue id a context record names (ADR 065), 0 when none
    /// @param clientIdKind a context record's client id kind (ADR 065), 0 when none
    /// @param firmId a risk check's requester firm (ADR 065), 0 when none
    /// @param counterpartySide a risk check's dealer side (ADR 065)
    /// @param counterpartyPrice a risk check's dealer price (ADR 065), 0 when none
    /// @param counterpartyQuantity a risk check's dealer quantity (ADR 065), 0 when none
    /// @param counterpartyFirmId a risk check's dealer firm (ADR 065), 0 when none
    /// @param counterpartyAccountId a risk check's dealer account (ADR 065), 0 when none
    /// @param recordNumber the output record the entry was copied from on a cluster (ADR 066), 0 elsewhere
    /// @param logIncarnation that record's log incarnation (ADR 066), 0 elsewhere
    /// @param priceBasis a trade leg's price basis (ADR 067), the default's on every other event
    /// @param multiplier a trade leg's contract multiplier (ADR 067), 1 on every other event
    public record Journaled(int eventType, int targetSessionId, int status, long rfqId, long quoteId,
                            int instrumentId, int side, long price, long quantity, long offerPrice, long bidSize,
                            long offerSize, long expireTimeMs, int quoteType, long requestRef, int participantId,
                            long tradeId, String text, int accountId, long transactTimeMs, int schemaVersion,
                            int groupIndex, int groupSize, int counterpartyId, long counterPrice, long checkId,
                            long commandSeqNo, long venueId, int clientIdKind, int firmId, int counterpartySide,
                            long counterpartyPrice, long counterpartyQuantity, int counterpartyFirmId,
                            int counterpartyAccountId, long recordNumber, long logIncarnation,
                            PriceBasis priceBasis, long multiplier)
            implements RfqEvent {

        /// An event on the default notional basis (before ADR 067).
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
        /// @param counterPriceArg a counter's price on a dealer's status answer, 0 when none
        /// @param checkIdArg a risk check's id, 0 when none
        /// @param commandSeqNoArg a context record's command number, 0 when none
        /// @param venueIdArg the venue id a context record names, 0 when none
        /// @param clientIdKindArg a context record's client id kind, 0 when none
        /// @param firmIdArg a risk check's requester firm, 0 when none
        /// @param counterpartySideArg a risk check's dealer side
        /// @param counterpartyPriceArg a risk check's dealer price, 0 when none
        /// @param counterpartyQuantityArg a risk check's dealer quantity, 0 when none
        /// @param counterpartyFirmIdArg a risk check's dealer firm, 0 when none
        /// @param counterpartyAccountIdArg a risk check's dealer account, 0 when none
        /// @param recordNumberArg the output record the entry was copied from, 0 elsewhere
        /// @param logIncarnationArg that record's log incarnation, 0 elsewhere
        public Journaled(final int eventTypeArg, final int targetSessionIdArg, final int statusArg, final long
                rfqIdArg, final long quoteIdArg, final int instrumentIdArg, final int sideArg, final long
                priceArg, final long quantityArg, final long offerPriceArg, final long bidSizeArg, final long
                offerSizeArg, final long expireTimeMsArg, final int quoteTypeArg, final long requestRefArg,
                final int participantIdArg, final long tradeIdArg, final String textArg, final int accountIdArg,
                final long transactTimeMsArg, final int schemaVersionArg, final int groupIndexArg, final int
                groupSizeArg, final int counterpartyIdArg, final long counterPriceArg, final long checkIdArg,
                final long commandSeqNoArg, final long venueIdArg, final int clientIdKindArg, final int
                firmIdArg, final int counterpartySideArg, final long counterpartyPriceArg, final long
                counterpartyQuantityArg, final int counterpartyFirmIdArg, final int counterpartyAccountIdArg,
                final long recordNumberArg, final long logIncarnationArg) {
            this(eventTypeArg, targetSessionIdArg, statusArg, rfqIdArg, quoteIdArg, instrumentIdArg, sideArg,
                    priceArg, quantityArg, offerPriceArg, bidSizeArg, offerSizeArg, expireTimeMsArg,
                    quoteTypeArg, requestRefArg, participantIdArg, tradeIdArg, textArg, accountIdArg,
                    transactTimeMsArg, schemaVersionArg, groupIndexArg, groupSizeArg, counterpartyIdArg,
                    counterPriceArg, checkIdArg, commandSeqNoArg, venueIdArg, clientIdKindArg, firmIdArg,
                    counterpartySideArg, counterpartyPriceArg, counterpartyQuantityArg, counterpartyFirmIdArg,
                    counterpartyAccountIdArg, recordNumberArg, logIncarnationArg, NotionalBasis.DEFAULT.priceBasis(),
                    NotionalBasis.DEFAULT.multiplier());
        }

        /// An event from no cluster's record (before ADR 066).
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
        /// @param counterPriceArg a counter's price on a dealer's status answer, 0 when none
        /// @param checkIdArg a risk check's id, 0 when none
        /// @param commandSeqNoArg a context record's command number, 0 when none
        /// @param venueIdArg the venue id a context record names, 0 when none
        /// @param clientIdKindArg a context record's client id kind, 0 when none
        /// @param firmIdArg a risk check's requester firm, 0 when none
        /// @param counterpartySideArg a risk check's dealer side
        /// @param counterpartyPriceArg a risk check's dealer price, 0 when none
        /// @param counterpartyQuantityArg a risk check's dealer quantity, 0 when none
        /// @param counterpartyFirmIdArg a risk check's dealer firm, 0 when none
        /// @param counterpartyAccountIdArg a risk check's dealer account, 0 when none
        public Journaled(final int eventTypeArg, final int targetSessionIdArg, final int statusArg, final long
                rfqIdArg, final long quoteIdArg, final int instrumentIdArg, final int sideArg, final long
                priceArg, final long quantityArg, final long offerPriceArg, final long bidSizeArg, final long
                offerSizeArg, final long expireTimeMsArg, final int quoteTypeArg, final long requestRefArg,
                final int participantIdArg, final long tradeIdArg, final String textArg, final int accountIdArg,
                final long transactTimeMsArg, final int schemaVersionArg, final int groupIndexArg, final int
                groupSizeArg, final int counterpartyIdArg, final long counterPriceArg, final long checkIdArg,
                final long commandSeqNoArg, final long venueIdArg, final int clientIdKindArg, final int
                firmIdArg, final int counterpartySideArg, final long counterpartyPriceArg, final long
                counterpartyQuantityArg, final int counterpartyFirmIdArg, final int counterpartyAccountIdArg) {
            this(eventTypeArg, targetSessionIdArg, statusArg, rfqIdArg, quoteIdArg, instrumentIdArg, sideArg,
                    priceArg, quantityArg, offerPriceArg, bidSizeArg, offerSizeArg, expireTimeMsArg,
                    quoteTypeArg, requestRefArg, participantIdArg, tradeIdArg, textArg, accountIdArg,
                    transactTimeMsArg, schemaVersionArg, groupIndexArg, groupSizeArg, counterpartyIdArg,
                    counterPriceArg, checkIdArg, commandSeqNoArg, venueIdArg, clientIdKindArg, firmIdArg,
                    counterpartySideArg, counterpartyPriceArg, counterpartyQuantityArg, counterpartyFirmIdArg,
                    counterpartyAccountIdArg, 0L, 0L);
        }

        /// An event carrying none of the fields ADR 065 adds.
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
        /// @param counterPriceArg a counter's price on a dealer's status answer, 0 when none
        public Journaled(final int eventTypeArg, final int targetSessionIdArg, final int statusArg,
                final long rfqIdArg, final long quoteIdArg, final int instrumentIdArg, final int sideArg,
                final long priceArg, final long quantityArg, final long offerPriceArg, final long bidSizeArg,
                final long offerSizeArg, final long expireTimeMsArg, final int quoteTypeArg,
                final long requestRefArg, final int participantIdArg, final long tradeIdArg, final String textArg,
                final int accountIdArg, final long transactTimeMsArg, final int schemaVersionArg,
                final int groupIndexArg, final int groupSizeArg, final int counterpartyIdArg,
                final long counterPriceArg) {
            this(eventTypeArg, targetSessionIdArg, statusArg, rfqIdArg, quoteIdArg, instrumentIdArg, sideArg,
                    priceArg, quantityArg, offerPriceArg, bidSizeArg, offerSizeArg, expireTimeMsArg, quoteTypeArg,
                    requestRefArg, participantIdArg, tradeIdArg, textArg, accountIdArg, transactTimeMsArg,
                    schemaVersionArg, groupIndexArg, groupSizeArg, counterpartyIdArg, counterPriceArg, 0L, 0L, 0L,
                    0, 0, 0, 0L, 0L, 0, 0, 0L, 0L);
        }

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
