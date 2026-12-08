/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixoe.spi.OeDecimals;

import uk.co.real_logic.artio.ValidationError;
import uk.co.real_logic.artio.fields.AsciiFieldFlyweight;
import uk.co.real_logic.artio.fields.DecimalFloat;
import uk.co.real_logic.artio.otf.MessageControl;
import uk.co.real_logic.artio.otf.OtfMessageAcceptor;
import uk.co.real_logic.artio.util.AsciiBuffer;

/// Package-private support types for [ArtioFixTranslator]'s **RFQ** messages: per-message
/// `OtfMessageAcceptor` snapshot classes + shared parsing helpers + the FIX 4.4 tag
/// constants they use. The order messages (35=D/F/G/q) are decoded by the session's
/// order-entry dialect plugin instead (F-040 / ADR-036).
///
/// Each acceptor extends [AbstractAcceptor] (no-op for group/error
/// callbacks) and overrides `onField` to snapshot the tags its
/// corresponding [ArtioFixTranslator] `translate*` method consumes.
/// `reset()` is called by the translator before each parser run so the
/// acceptor instance is reusable across translate calls.
///
/// Split out of [ArtioFixTranslator] for the checkstyle 2,000-line
/// `FileLength` cap; logically these are private inner classes of the
/// translator.
final class ArtioFixDecoders {

    // FIX 4.4 tag numbers (subset consumed by the inbound translator).
    /// T-0307: Account (1), on a QuoteRequest (inside NoRelatedSym) and a Quote.
    static final int TAG_ACCOUNT          = 1;
    static final int TAG_ORDER_QTY        = 38;
    static final int TAG_SIDE             = 54;
    /// T-0357: Price (44), a counter's price on a QuoteResponse.
    static final int TAG_PRICE            = 44;
    static final int TAG_SYMBOL           = 55;
    /// Feature 041: SecurityID (48) and SecurityIDSource (22), alternatives to Symbol.
    static final int TAG_SECURITY_ID      = 48;
    static final int TAG_SECURITY_ID_SOURCE = 22;
    static final int TAG_QUOTE_ID         = 117;
    static final int TAG_QUOTE_REQ_ID     = 131;
    static final int TAG_BID_PX           = 132;
    static final int TAG_OFFER_PX         = 133;
    static final int TAG_BID_SIZE         = 134;
    static final int TAG_OFFER_SIZE       = 135;
    static final int TAG_QUOTE_TYPE       = 537;
    /// T-0311: Parties (453, 448, 447, 452), the dealers a QuoteRequest names.
    static final int TAG_PARTY_ID         = 448;
    static final int TAG_PARTY_ID_SOURCE  = 447;
    static final int TAG_PARTY_ROLE       = 452;
    static final int TAG_QUOTE_RESP_TYPE  = 694;
    static final int TAG_QUOTE_RESP_ID    = 693;
    static final int TAG_QUOTE_CANCEL_TYPE = 298;
    /// T-0303: ExpireTime (126), ValidUntilTime (62), QuoteRequestRejectReason (658),
    /// QuoteStatusReqID (649).
    static final int TAG_EXPIRE_TIME      = 126;
    static final int TAG_VALID_UNTIL_TIME = 62;
    static final int TAG_QUOTE_REQUEST_REJECT_REASON = 658;
    static final int TAG_QUOTE_STATUS_REQ_ID = 649;
    /// T-0363: SubscriptionRequestType (263) on a QuoteStatusRequest.
    static final int TAG_SUBSCRIPTION_REQUEST_TYPE = 263;

    /// The most bytes kept of a field. ADR 065 (T-0310): one more than the longest client id the RFQ command
    /// log holds ([com.soliscode.market.api.RfqCommand#MAX_CLIENT_ID_LENGTH]), so that a longer id reads as
    /// too long, and is refused, rather than cut to fit.
    static final int FIELD_BUFFER_SIZE = com.soliscode.market.api.RfqCommand.MAX_CLIENT_ID_LENGTH + 1;

    private ArtioFixDecoders() { }

    /// Reads a FIX decimal field exactly into units of `10^-decimals` ([OeDecimals#toFixedPoint]):
    /// 0 for an empty field, [OeDecimals#TOO_LARGE] for more digits than a `long` holds.
    ///
    /// @param df       reusable `DecimalFloat`
    /// @param buffer   ASCII buffer holding the field
    /// @param offset   start offset within `buffer`
    /// @param length   field length in bytes
    /// @param decimals the decimals the result holds
    /// @return the value, or [OeDecimals#INEXACT] / [OeDecimals#TOO_LARGE]
    static long exact(final DecimalFloat df, final AsciiBuffer buffer, final int offset, final int length,
            final int decimals) {
        if (length <= 0) {
            return 0L;
        }
        df.reset();
        try {
            buffer.getFloat(df, offset, length);
        } catch (final ArithmeticException e) {
            return OeDecimals.TOO_LARGE;
        }
        return OeDecimals.toFixedPoint(df.value(), df.scale(), decimals);
    }

    // ==================================================================
    // AbstractAcceptor — no-op base for OtfMessageAcceptor lifecycle /
    // group / error callbacks. Subclasses override `onField` only.
    // ==================================================================

    abstract static class AbstractAcceptor implements OtfMessageAcceptor {
        /// T-0288: why a price or quantity in the message cannot be held exactly, or `null`.
        @Nullable String inexact;
        /// T-0288: whether [#inexact] is a value too large to hold.
        boolean inexactTooLarge;
        private final DecimalFloat exactDecimal = new DecimalFloat();

        /// Clears the problem kept from the previous message.
        void resetInexact() {
            inexact = null;
            inexactTooLarge = false;
        }

        /// A price, exactly; on failure 0, and the problem kept for the reject.
        long price(final String field, final AsciiBuffer buffer, final int offset, final int length) {
            long v = exact(exactDecimal, buffer, offset, length, OeDecimals.PRICE_DECIMALS);
            if (OeDecimals.isValue(v)) {
                return v;
            }
            String sent = buffer.getAscii(offset, length);
            note(v == OeDecimals.TOO_LARGE ? OeDecimals.tooLarge(field, sent)
                    : OeDecimals.tooManyDecimals(field, sent), v == OeDecimals.TOO_LARGE);
            return 0L;
        }

        /// A quantity, exactly; on failure 0, and the problem kept for the reject.
        long quantity(final String field, final AsciiBuffer buffer, final int offset, final int length) {
            long v = exact(exactDecimal, buffer, offset, length, 0);
            if (OeDecimals.isValue(v)) {
                return v;
            }
            String sent = buffer.getAscii(offset, length);
            note(v == OeDecimals.TOO_LARGE ? OeDecimals.tooLarge(field, sent) : OeDecimals.notWhole(field, sent),
                    v == OeDecimals.TOO_LARGE);
            return 0L;
        }

        private void note(final String text, final boolean tooLarge) {
            if (inexact == null) {
                inexact = text;
                inexactTooLarge = tooLarge;
            }
        }

        @Override
        public MessageControl onNext() {
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onComplete() {
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onGroupHeader(final int tag, final int numInGroup) {
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onGroupBegin(final int tag, final int numInGroup, final int index) {
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onGroupEnd(final int tag, final int numInGroup, final int index) {
            return MessageControl.CONTINUE;
        }

        @Override
        public boolean onError(final ValidationError error, final long messageType,
                                final int tagNumber, final AsciiFieldFlyweight value) {
            return false;
        }
    }

    // ==================================================================
    // 35=R QuoteRequest
    // ==================================================================

    /// Snapshot acceptor for `QuoteRequest (35=R)`.
    ///
    /// T-0355 (RQ-21): read with the message's repeating groups ([FixGroupFields]), so each
    /// NoRelatedSym (146) entry arrives between `onGroupBegin` and `onGroupEnd` and is kept as a
    /// [RequestLine] of its own. A request of one entry (or none) is read into line 0 whatever the
    /// order of its fields, as before lists: a line's field met outside the group goes to line 0. Of a
    /// list (NoRelatedSym 2 or more), such a field is counted as stray, and the request is malformed.
    /// The accessors without a line (`symbol()`, `side`, `parties` and so on) are line 0's.
    static final class QuoteRequestAcceptor extends AbstractAcceptor {
        /// FIX NoRelatedSym (146).
        static final int TAG_NO_RELATED_SYM = 146;

        final byte[] quoteReqIdBuf = new byte[FIELD_BUFFER_SIZE];
        int quoteReqIdLen;
        /// T-0355: NoRelatedSym as sent; -1 when absent.
        int declaredLines;
        /// T-0355: the entries read.
        int linesRead;
        /// T-0355: a line's fields met outside the group of a list.
        int strayFields;

        // Line 0's fields, for the single request's translation (as before T-0355).
        boolean sideSet;
        int side;
        boolean orderQtySet;
        long orderQty;
        boolean quoteTypeSet;
        final PartiesReader parties;

        private boolean inGroup;
        private RequestLine[] lines = {new RequestLine()};
        private final DecimalFloat lineDecimal = new DecimalFloat();

        QuoteRequestAcceptor() {
            this.parties = lines[0].parties;
        }

        void reset() {
            resetInexact();
            quoteReqIdLen = 0;
            declaredLines = -1;
            linesRead = 0;
            strayFields = 0;
            inGroup = false;
            lines[0].reset();
            syncLineZero();
        }

        /// T-0355: whether the request is a list: NoRelatedSym 2 or more.
        ///
        /// @return `true` for a list
        boolean isList() {
            return declaredLines >= 2;
        }

        /// T-0355: a line read, from 0 to [#linesRead] less one (line 0 always exists).
        ///
        /// @param index the line's index
        /// @return the line
        RequestLine line(final int index) {
            return lines[index];
        }

        String quoteReqId() {
            return new String(quoteReqIdBuf, 0, quoteReqIdLen, StandardCharsets.US_ASCII);
        }

        String symbol() {
            return lines[0].symbol();
        }

        String securityId() {
            return lines[0].securityId();
        }

        String securityIdSource() {
            return lines[0].securityIdSource();
        }

        String account() {
            return lines[0].account();
        }

        String expireTime() {
            return lines[0].expireTime();
        }

        String quoteType() {
            return lines[0].quoteType();
        }

        /// T-0342: the QuoteType asked for on line 0: 0 Indicative, 1 Tradeable, 0xFF when absent, -1
        /// for any other value.
        int requestQuoteType() {
            return lines[0].requestQuoteType();
        }

        private void syncLineZero() {
            RequestLine l = lines[0];
            sideSet = l.sideSet;
            side = l.side;
            orderQtySet = l.orderQtySet;
            orderQty = l.orderQty;
            quoteTypeSet = l.quoteTypeSet;
            if (!isList()) {
                inexact = l.inexact;
                inexactTooLarge = l.inexactTooLarge;
            }
        }

        @Override
        public MessageControl onGroupHeader(final int tag, final int numInGroup) {
            if (tag == TAG_NO_RELATED_SYM) {
                declaredLines = numInGroup;
            }
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onGroupBegin(final int tag, final int numInGroup, final int index) {
            if (tag != TAG_NO_RELATED_SYM) {
                return MessageControl.CONTINUE;
            }
            inGroup = true;
            if (!isList()) {
                linesRead = 1;
                return MessageControl.CONTINUE;
            }
            if (index >= lines.length) {
                lines = Arrays.copyOf(lines, Math.max(lines.length * 2, index + 1));
            }
            RequestLine line = lines[index];
            if (line == null) {
                line = new RequestLine();
                lines[index] = line;
            }
            if (index > 0) {
                line.reset();
            }
            linesRead = index + 1;
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onGroupEnd(final int tag, final int numInGroup, final int index) {
            if (tag == TAG_NO_RELATED_SYM) {
                inGroup = false;
            }
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            if (tag == TAG_QUOTE_REQ_ID) {
                quoteReqIdLen = Math.min(length, quoteReqIdBuf.length);
                buffer.getBytes(quoteReqIdBuf, offset, quoteReqIdLen);
                return MessageControl.CONTINUE;
            }
            if (!RequestLine.isLineField(tag)) {
                return MessageControl.CONTINUE;
            }
            RequestLine target;
            if (!isList()) {
                target = lines[0];
                linesRead = Math.max(linesRead, 1);
            } else if (inGroup) {
                target = lines[linesRead - 1];
            } else {
                strayFields++;
                return MessageControl.CONTINUE;
            }
            target.onField(tag, buffer, offset, length, lineDecimal);
            if (isList() && target.repeated) {
                // T-0355: a field twice in one entry: the next entry's, sent before its Symbol, would
                // otherwise change this line. The list is refused as malformed.
                strayFields++;
                target.repeated = false;
            }
            if (target == lines[0]) {
                syncLineZero();
            }
            return MessageControl.CONTINUE;
        }
    }

    /// T-0355 (RQ-21): one NoRelatedSym entry of a QuoteRequest, as sent.
    ///
    /// Thread safety: not thread-safe; owned by its acceptor.
    static final class RequestLine {
        final byte[] symbolBuf = new byte[FIELD_BUFFER_SIZE];
        int symbolLen;
        final byte[] securityIdBuf = new byte[FIELD_BUFFER_SIZE];
        int securityIdLen;
        final byte[] securityIdSourceBuf = new byte[FIELD_BUFFER_SIZE];
        int securityIdSourceLen;
        boolean sideSet;
        int side;
        boolean orderQtySet;
        long orderQty;
        final byte[] expireTimeBuf = new byte[FIELD_BUFFER_SIZE];
        int expireTimeLen;
        boolean quoteTypeSet;
        final byte[] quoteTypeBuf = new byte[FIELD_BUFFER_SIZE];
        int quoteTypeLen;
        final byte[] accountBuf = new byte[FIELD_BUFFER_SIZE];
        int accountLen;
        /// The line's dealers named (Parties, PartyRole 35).
        final PartiesReader parties = new PartiesReader();
        /// Why the line's quantity cannot be held exactly, or `null`.
        @Nullable String inexact;
        /// Whether [#inexact] is a value too large to hold.
        boolean inexactTooLarge;
        /// T-0355: whether a field of the line came twice: in a list, a field of the next entry that
        /// arrived before its Symbol, which the parser counts in this entry.
        boolean repeated;

        void reset() {
            repeated = false;
            symbolLen = 0;
            securityIdLen = 0;
            securityIdSourceLen = 0;
            sideSet = false;
            side = 0;
            orderQtySet = false;
            orderQty = 0L;
            expireTimeLen = 0;
            quoteTypeSet = false;
            quoteTypeLen = 0;
            accountLen = 0;
            parties.reset();
            inexact = null;
            inexactTooLarge = false;
        }

        static boolean isLineField(final int tag) {
            return switch (tag) {
                case TAG_SYMBOL, TAG_SECURITY_ID, TAG_SECURITY_ID_SOURCE, TAG_SIDE, TAG_ORDER_QTY, TAG_EXPIRE_TIME,
                     TAG_QUOTE_TYPE, TAG_ACCOUNT, TAG_PARTY_ID, TAG_PARTY_ID_SOURCE, TAG_PARTY_ROLE -> true;
                default -> false;
            };
        }

        void onField(final int tag, final AsciiBuffer buffer, final int offset, final int length,
                     final DecimalFloat decimal) {
            if (isSet(tag)) {
                repeated = true;
            }
            switch (tag) {
                case TAG_QUOTE_TYPE -> {
                    quoteTypeLen = Math.min(length, quoteTypeBuf.length);
                    buffer.getBytes(quoteTypeBuf, offset, quoteTypeLen);
                    quoteTypeSet = true;
                }
                case TAG_PARTY_ID, TAG_PARTY_ID_SOURCE, TAG_PARTY_ROLE -> parties.onField(tag, buffer, offset, length);
                case TAG_ACCOUNT -> {
                    accountLen = Math.min(length, accountBuf.length);
                    buffer.getBytes(accountBuf, offset, accountLen);
                }
                case TAG_EXPIRE_TIME -> {
                    expireTimeLen = Math.min(length, expireTimeBuf.length);
                    buffer.getBytes(expireTimeBuf, offset, expireTimeLen);
                }
                case TAG_SECURITY_ID -> {
                    securityIdLen = Math.min(length, securityIdBuf.length);
                    buffer.getBytes(securityIdBuf, offset, securityIdLen);
                }
                case TAG_SECURITY_ID_SOURCE -> {
                    securityIdSourceLen = Math.min(length, securityIdSourceBuf.length);
                    buffer.getBytes(securityIdSourceBuf, offset, securityIdSourceLen);
                }
                case TAG_SYMBOL -> {
                    symbolLen = Math.min(length, symbolBuf.length);
                    buffer.getBytes(symbolBuf, offset, symbolLen);
                }
                case TAG_SIDE -> {
                    side = buffer.getInt(offset, offset + length);
                    sideSet = true;
                }
                case TAG_ORDER_QTY -> {
                    orderQty = quantity(buffer, offset, length, decimal);
                    orderQtySet = true;
                }
                default -> {
                    // not a line field
                }
            }
        }

        /// Whether the line already has the field (Parties, which repeat by entry, never).
        private boolean isSet(final int tag) {
            return switch (tag) {
                case TAG_SYMBOL -> symbolLen > 0;
                case TAG_SECURITY_ID -> securityIdLen > 0;
                case TAG_SECURITY_ID_SOURCE -> securityIdSourceLen > 0;
                case TAG_SIDE -> sideSet;
                case TAG_ORDER_QTY -> orderQtySet;
                case TAG_EXPIRE_TIME -> expireTimeLen > 0;
                case TAG_QUOTE_TYPE -> quoteTypeSet;
                case TAG_ACCOUNT -> accountLen > 0;
                default -> false;
            };
        }

        /// The quantity, exactly; on failure 0, and the problem kept for the line's refusal.
        private long quantity(final AsciiBuffer buffer, final int offset, final int length,
                              final DecimalFloat decimal) {
            long v = exact(decimal, buffer, offset, length, 0);
            if (OeDecimals.isValue(v)) {
                return v;
            }
            if (inexact == null) {
                String sent = buffer.getAscii(offset, length);
                inexactTooLarge = v == OeDecimals.TOO_LARGE;
                inexact = inexactTooLarge ? OeDecimals.tooLarge("OrderQty", sent)
                        : OeDecimals.notWhole("OrderQty", sent);
            }
            return 0L;
        }

        String symbol() {
            return new String(symbolBuf, 0, symbolLen, StandardCharsets.US_ASCII);
        }

        String securityId() {
            return new String(securityIdBuf, 0, securityIdLen, StandardCharsets.US_ASCII);
        }

        String securityIdSource() {
            return new String(securityIdSourceBuf, 0, securityIdSourceLen, StandardCharsets.US_ASCII);
        }

        String account() {
            return new String(accountBuf, 0, accountLen, StandardCharsets.US_ASCII);
        }

        String expireTime() {
            return new String(expireTimeBuf, 0, expireTimeLen, StandardCharsets.US_ASCII);
        }

        String quoteType() {
            return new String(quoteTypeBuf, 0, quoteTypeLen, StandardCharsets.US_ASCII);
        }

        /// The QuoteType asked for: 0 Indicative, 1 Tradeable, 0xFF when absent, -1 for any other value.
        int requestQuoteType() {
            if (!quoteTypeSet) {
                return 0xFF;
            }
            String sent = quoteType();
            return "0".equals(sent) ? 0 : "1".equals(sent) ? 1 : -1;
        }
    }

    /// T-0311 (RQ-11): reads a QuoteRequest's Parties entries as they arrive and keeps the dealer
    /// firms named (PartyRole 35, PartyIDSource `D`, PartyID the firm id), each once, or the first
    /// thing wrong with them (api-contracts "RFQ over FIX 4.4", 1. Request). Entries with another
    /// PartyRole are read and ignored.
    ///
    /// Thread safety: not thread-safe; one per acceptor.
    static final class PartiesReader {
        /// FIX PartyRole 35, Liquidity Provider: a dealer the requester names.
        static final int ROLE_LIQUIDITY_PROVIDER = 35;
        /// The most entries read; a request naming more is refused for naming too many.
        private static final int MAX_ENTRIES = 1024;

        private final byte[] idBuf = new byte[FIELD_BUFFER_SIZE];
        private int idLen;
        private boolean inEntry;
        private boolean sourceSet;
        private boolean sourceIsD;
        private int role = -1;
        private int[] named = new int[16];
        private int namedCount;
        private int distinctOverflow;
        private @Nullable String problem;

        void reset() {
            idLen = 0;
            inEntry = false;
            sourceSet = false;
            sourceIsD = false;
            role = -1;
            namedCount = 0;
            distinctOverflow = 0;
            problem = null;
        }

        void onField(final int tag, final AsciiBuffer buffer, final int offset, final int length) {
            if (problem != null) {
                return;
            }
            if (tag == TAG_PARTY_ID) {
                endEntry();
                if (problem != null) {
                    return;
                }
                inEntry = true;
                idLen = Math.min(length, idBuf.length);
                buffer.getBytes(idBuf, offset, idLen);
                sourceSet = false;
                sourceIsD = false;
                role = -1;
                return;
            }
            if (!inEntry) {
                problem = "PartyID (448) must begin each Parties entry";
                return;
            }
            if (tag == TAG_PARTY_ID_SOURCE) {
                sourceSet = true;
                sourceIsD = length == 1 && buffer.getByte(offset) == 'D';
            } else {
                role = digits(buffer, offset, length);
            }
        }

        /// Ends the message: the last entry is checked as the others were.
        void end() {
            if (problem == null) {
                endEntry();
            }
        }

        private void endEntry() {
            if (!inEntry) {
                return;
            }
            inEntry = false;
            if (role < 0) {
                problem = "PartyRole (452) is required on each Parties entry";
                return;
            }
            if (role == ROLE_LIQUIDITY_PROVIDER) {
                endDealerEntry();
            }
        }

        /// An entry naming a dealer: its PartyIDSource D and its PartyID a firm id, kept once.
        private void endDealerEntry() {
            if (!sourceSet || !sourceIsD) {
                problem = "PartyIDSource (447) of a named dealer must be D (the venue's firm id)";
                return;
            }
            int firm = firmId();
            if (firm <= 0) {
                problem = "PartyID (448) of a named dealer must be a firm id: "
                        + new String(idBuf, 0, idLen, StandardCharsets.US_ASCII);
                return;
            }
            for (int i = 0; i < namedCount; i++) {
                if (named[i] == firm) {
                    return;
                }
            }
            if (namedCount == MAX_ENTRIES) {
                distinctOverflow++;
                return;
            }
            if (namedCount == named.length) {
                named = Arrays.copyOf(named, named.length * 2);
            }
            named[namedCount++] = firm;
        }

        /// The firm id the entry's PartyID gives, from 1 to [Integer#MAX_VALUE]; 0 or less when it is
        /// not a decimal number in that range.
        private int firmId() {
            if (idLen == 0) {
                return 0;
            }
            long value = 0;
            for (int i = 0; i < idLen; i++) {
                byte b = idBuf[i];
                if (b < '0' || b > '9') {
                    return 0;
                }
                value = value * 10 + (b - '0');
                if (value > Integer.MAX_VALUE) {
                    return 0;
                }
            }
            return (int) value;
        }

        private static int digits(final AsciiBuffer buffer, final int offset, final int length) {
            if (length == 0 || length > 9) {
                return length == 0 ? -1 : Integer.MAX_VALUE;
            }
            int value = 0;
            for (int i = 0; i < length; i++) {
                byte b = buffer.getByte(offset + i);
                if (b < '0' || b > '9') {
                    return Integer.MAX_VALUE;
                }
                value = value * 10 + (b - '0');
            }
            return value;
        }

        /// The first thing wrong with the entries, or `null`.
        ///
        /// @return the refusal's Text, or `null`
        @Nullable String problem() {
            return problem;
        }

        /// The distinct dealer firms named, counting those beyond the most kept.
        ///
        /// @return the number of distinct named firms
        int distinctNamed() {
            return namedCount + distinctOverflow;
        }

        /// T-0379: whether these entries name the same dealer firms as `other`'s, in any order; firms
        /// beyond the most kept count by number alone.
        ///
        /// @param other another line's entries
        /// @return `true` when both name the same firms, or both none
        boolean namesTheSameAs(final PartiesReader other) {
            if (distinctNamed() != other.distinctNamed()) {
                return false;
            }
            for (int i = 0; i < namedCount; i++) {
                boolean found = false;
                for (int j = 0; j < other.namedCount; j++) {
                    if (other.named[j] == named[i]) {
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    return false;
                }
            }
            return true;
        }

        /// The dealer firms named, each once, in the order first named.
        ///
        /// @return a copy of the firm ids
        int[] named() {
            return Arrays.copyOf(named, namedCount);
        }
    }

    // ==================================================================
    // 35=S Quote
    // ==================================================================

    /// Snapshot acceptor for `Quote (35=S)`.
    static final class QuoteAcceptor extends AbstractAcceptor {
        final byte[] quoteReqIdBuf = new byte[FIELD_BUFFER_SIZE];
        int quoteReqIdLen;
        boolean quoteIdSet;
        /// T-0301: the QuoteID as sent; alphanumeric, as FIX allows.
        final byte[] quoteIdBuf = new byte[FIELD_BUFFER_SIZE];
        int quoteIdLen;
        boolean bidPxSet;
        long bidPx;
        boolean offerPxSet;
        long offerPx;
        boolean bidSizeSet;
        long bidSize;
        boolean offerSizeSet;
        long offerSize;
        boolean orderQtySet;
        long orderQty;
        boolean quoteTypeSet;
        int quoteType;
        /// T-0303: ValidUntilTime (62) as sent; empty when absent.
        final byte[] validUntilBuf = new byte[FIELD_BUFFER_SIZE];
        int validUntilLen;
        /// T-0307 (ADR 049): Account (1) as sent; empty when absent.
        final byte[] accountBuf = new byte[FIELD_BUFFER_SIZE];
        int accountLen;
        /// T-0355: the Instrument, which names the line of a list a Quote is for.
        final RequestLine instrument = new RequestLine();
        private final DecimalFloat instrumentDecimal = new DecimalFloat();

        void reset() {
            resetInexact();
            instrument.reset();
            accountLen = 0;
            quoteReqIdLen = 0;
            validUntilLen = 0;
            quoteIdSet = false;
            quoteIdLen = 0;
            bidPxSet = false;
            bidPx = 0L;
            offerPxSet = false;
            offerPx = 0L;
            bidSizeSet = false;
            bidSize = 0L;
            offerSizeSet = false;
            offerSize = 0L;
            orderQtySet = false;
            orderQty = 0L;
            quoteTypeSet = false;
            quoteType = 0;
        }

        String quoteReqId() {
            return new String(quoteReqIdBuf, 0, quoteReqIdLen, StandardCharsets.US_ASCII);
        }

        String quoteId() {
            return new String(quoteIdBuf, 0, quoteIdLen, StandardCharsets.US_ASCII);
        }

        String validUntilTime() {
            return new String(validUntilBuf, 0, validUntilLen, StandardCharsets.US_ASCII);
        }

        String account() {
            return new String(accountBuf, 0, accountLen, StandardCharsets.US_ASCII);
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            switch (tag) {
                case TAG_QUOTE_REQ_ID -> {
                    quoteReqIdLen = Math.min(length, quoteReqIdBuf.length);
                    buffer.getBytes(quoteReqIdBuf, offset, quoteReqIdLen);
                }
                case TAG_QUOTE_ID -> {
                    quoteIdLen = Math.min(length, quoteIdBuf.length);
                    buffer.getBytes(quoteIdBuf, offset, quoteIdLen);
                    quoteIdSet = true;
                }
                case TAG_VALID_UNTIL_TIME -> {
                    validUntilLen = Math.min(length, validUntilBuf.length);
                    buffer.getBytes(validUntilBuf, offset, validUntilLen);
                }
                case TAG_ACCOUNT -> {
                    accountLen = Math.min(length, accountBuf.length);
                    buffer.getBytes(accountBuf, offset, accountLen);
                }
                case TAG_BID_PX -> {
                    bidPx = price("BidPx", buffer, offset, length);
                    bidPxSet = true;
                }
                case TAG_OFFER_PX -> {
                    offerPx = price("OfferPx", buffer, offset, length);
                    offerPxSet = true;
                }
                case TAG_BID_SIZE -> {
                    bidSize = quantity("BidSize", buffer, offset, length);
                    bidSizeSet = true;
                }
                case TAG_OFFER_SIZE -> {
                    offerSize = quantity("OfferSize", buffer, offset, length);
                    offerSizeSet = true;
                }
                case TAG_ORDER_QTY -> {
                    orderQty = quantity("OrderQty", buffer, offset, length);
                    orderQtySet = true;
                }
                case TAG_QUOTE_TYPE -> {
                    quoteType = buffer.getInt(offset, offset + length);
                    quoteTypeSet = true;
                }
                case TAG_SYMBOL, TAG_SECURITY_ID, TAG_SECURITY_ID_SOURCE ->
                        instrument.onField(tag, buffer, offset, length, instrumentDecimal);
                default -> {
                    // ignored
                }
            }
            return MessageControl.CONTINUE;
        }
    }

    // ==================================================================
    // 35=AG QuoteRequestReject (inbound: a dealer's pass)
    // ==================================================================

    /// T-0303: snapshot acceptor for an inbound `QuoteRequestReject (35=AG)`, a dealer declining to
    /// quote (QuoteRequestRejectReason 10, Pass).
    static final class QuoteRequestRejectAcceptor extends AbstractAcceptor {
        final byte[] quoteReqIdBuf = new byte[FIELD_BUFFER_SIZE];
        int quoteReqIdLen;
        boolean reasonSet;
        int reason;
        /// T-0355: the NoRelatedSym entries' instruments (a pass of a list's lines), read with the
        /// message's groups ([FixGroupFields]); a field outside the group goes to entry 0.
        int entries;
        private boolean inGroup;
        private RequestLine[] lines = {new RequestLine()};
        private final DecimalFloat lineDecimal = new DecimalFloat();

        void reset() {
            resetInexact();
            quoteReqIdLen = 0;
            reasonSet = false;
            reason = 0;
            entries = 0;
            inGroup = false;
            lines[0].reset();
        }

        String quoteReqId() {
            return new String(quoteReqIdBuf, 0, quoteReqIdLen, StandardCharsets.US_ASCII);
        }

        /// T-0355: an entry read, from 0 to [#entries] less one.
        ///
        /// @param index the entry's index
        /// @return its instrument fields
        RequestLine entry(final int index) {
            return lines[index];
        }

        @Override
        public MessageControl onGroupBegin(final int tag, final int numInGroup, final int index) {
            if (tag != QuoteRequestAcceptor.TAG_NO_RELATED_SYM) {
                return MessageControl.CONTINUE;
            }
            inGroup = true;
            if (index >= lines.length) {
                lines = Arrays.copyOf(lines, Math.max(lines.length * 2, index + 1));
            }
            RequestLine line = lines[index];
            if (line == null) {
                line = new RequestLine();
                lines[index] = line;
            }
            if (index > 0) {
                line.reset();
            }
            entries = index + 1;
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onGroupEnd(final int tag, final int numInGroup, final int index) {
            if (tag == QuoteRequestAcceptor.TAG_NO_RELATED_SYM) {
                inGroup = false;
            }
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            switch (tag) {
                case TAG_QUOTE_REQ_ID -> {
                    quoteReqIdLen = Math.min(length, quoteReqIdBuf.length);
                    buffer.getBytes(quoteReqIdBuf, offset, quoteReqIdLen);
                }
                case TAG_QUOTE_REQUEST_REJECT_REASON -> {
                    reason = buffer.getInt(offset, offset + length);
                    reasonSet = true;
                }
                case TAG_SYMBOL, TAG_SECURITY_ID, TAG_SECURITY_ID_SOURCE -> {
                    RequestLine target = inGroup ? lines[entries - 1] : lines[0];
                    entries = Math.max(entries, 1);
                    target.onField(tag, buffer, offset, length, lineDecimal);
                }
                default -> {
                    // ignored
                }
            }
            return MessageControl.CONTINUE;
        }
    }

    // ==================================================================
    // 35=a QuoteStatusRequest
    // ==================================================================

    /// T-0303: snapshot acceptor for `QuoteStatusRequest (35=a)`.
    static final class QuoteStatusRequestAcceptor extends AbstractAcceptor {
        final byte[] statusReqIdBuf = new byte[FIELD_BUFFER_SIZE];
        int statusReqIdLen;
        final byte[] quoteIdBuf = new byte[FIELD_BUFFER_SIZE];
        int quoteIdLen;
        final byte[] symbolBuf = new byte[FIELD_BUFFER_SIZE];
        int symbolLen;
        final byte[] securityIdBuf = new byte[FIELD_BUFFER_SIZE];
        int securityIdLen;
        final byte[] securityIdSourceBuf = new byte[FIELD_BUFFER_SIZE];
        int securityIdSourceLen;
        /// T-0363: SubscriptionRequestType (263) as sent, or empty when absent.
        final byte[] subscriptionBuf = new byte[FIELD_BUFFER_SIZE];
        int subscriptionLen;

        void reset() {
            resetInexact();
            statusReqIdLen = 0;
            quoteIdLen = 0;
            symbolLen = 0;
            securityIdLen = 0;
            securityIdSourceLen = 0;
            subscriptionLen = 0;
        }

        /// T-0363: SubscriptionRequestType (263) as sent; empty when absent.
        String subscriptionRequestType() {
            return new String(subscriptionBuf, 0, subscriptionLen, StandardCharsets.US_ASCII);
        }

        String statusReqId() {
            return new String(statusReqIdBuf, 0, statusReqIdLen, StandardCharsets.US_ASCII);
        }

        String quoteId() { return new String(quoteIdBuf, 0, quoteIdLen, StandardCharsets.US_ASCII); }

        String symbol() { return new String(symbolBuf, 0, symbolLen, StandardCharsets.US_ASCII); }

        String securityId() { return new String(securityIdBuf, 0, securityIdLen, StandardCharsets.US_ASCII); }

        String securityIdSource() {
            return new String(securityIdSourceBuf, 0, securityIdSourceLen, StandardCharsets.US_ASCII);
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            switch (tag) {
                case TAG_QUOTE_STATUS_REQ_ID -> {
                    statusReqIdLen = Math.min(length, statusReqIdBuf.length);
                    buffer.getBytes(statusReqIdBuf, offset, statusReqIdLen);
                }
                case TAG_QUOTE_ID -> {
                    quoteIdLen = Math.min(length, quoteIdBuf.length);
                    buffer.getBytes(quoteIdBuf, offset, quoteIdLen);
                }
                case TAG_SYMBOL -> {
                    symbolLen = Math.min(length, symbolBuf.length);
                    buffer.getBytes(symbolBuf, offset, symbolLen);
                }
                case TAG_SECURITY_ID -> {
                    securityIdLen = Math.min(length, securityIdBuf.length);
                    buffer.getBytes(securityIdBuf, offset, securityIdLen);
                }
                case TAG_SECURITY_ID_SOURCE -> {
                    securityIdSourceLen = Math.min(length, securityIdSourceBuf.length);
                    buffer.getBytes(securityIdSourceBuf, offset, securityIdSourceLen);
                }
                case TAG_SUBSCRIPTION_REQUEST_TYPE -> {
                    subscriptionLen = Math.min(length, subscriptionBuf.length);
                    buffer.getBytes(subscriptionBuf, offset, subscriptionLen);
                }
                default -> {
                    // ignored
                }
            }
            return MessageControl.CONTINUE;
        }
    }

    // ==================================================================
    // 35=Z QuoteCancel
    // ==================================================================

    /// Snapshot acceptor for `QuoteCancel (35=Z)`.
    static final class QuoteCancelAcceptor extends AbstractAcceptor {
        final byte[] quoteReqIdBuf = new byte[FIELD_BUFFER_SIZE];
        int quoteReqIdLen;
        boolean quoteReqIdSet;
        /// T-0301: the quote withdrawn and how (1 one quote, 4 all the dealer's quotes).
        final byte[] quoteIdBuf = new byte[FIELD_BUFFER_SIZE];
        int quoteIdLen;
        int quoteCancelType;

        void reset() {
            resetInexact();
            quoteReqIdLen = 0;
            quoteReqIdSet = false;
            quoteIdLen = 0;
            quoteCancelType = 0;
        }

        String quoteReqId() {
            return new String(quoteReqIdBuf, 0, quoteReqIdLen, StandardCharsets.US_ASCII);
        }

        String quoteId() {
            return new String(quoteIdBuf, 0, quoteIdLen, StandardCharsets.US_ASCII);
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            switch (tag) {
                case TAG_QUOTE_REQ_ID -> {
                    quoteReqIdLen = Math.min(length, quoteReqIdBuf.length);
                    buffer.getBytes(quoteReqIdBuf, offset, quoteReqIdLen);
                    quoteReqIdSet = true;
                }
                case TAG_QUOTE_ID -> {
                    quoteIdLen = Math.min(length, quoteIdBuf.length);
                    buffer.getBytes(quoteIdBuf, offset, quoteIdLen);
                }
                case TAG_QUOTE_CANCEL_TYPE -> quoteCancelType = buffer.getInt(offset, offset + length);
                default -> {
                    // ignored
                }
            }
            return MessageControl.CONTINUE;
        }
    }

    // ==================================================================
    // 35=AJ QuoteResponse
    // ==================================================================

    /// Snapshot acceptor for `QuoteResponse (35=AJ)`.
    static final class QuoteResponseAcceptor extends AbstractAcceptor {
        final byte[] quoteReqIdBuf = new byte[FIELD_BUFFER_SIZE];
        int quoteReqIdLen;
        boolean quoteIdSet;
        /// T-0301: the QuoteID as sent; alphanumeric, as FIX allows.
        final byte[] quoteIdBuf = new byte[FIELD_BUFFER_SIZE];
        int quoteIdLen;
        boolean quoteRespTypeSet;
        int quoteRespType;
        /// T-0301: the requester's QuoteRespID.
        final byte[] quoteRespIdBuf = new byte[FIELD_BUFFER_SIZE];
        int quoteRespIdLen;
        boolean bidPxSet;
        long bidPx;
        boolean offerPxSet;
        long offerPx;
        boolean orderQtySet;
        long orderQty;
        /// T-0357: a counter's Price (44), and Side (54) as its digit. A Price the venue cannot hold exactly
        /// is kept in `priceProblem`, not `inexact`, so that it refuses only a message that uses Price (a
        /// counter, a dealer's accept), not a hit, which never read it.
        boolean priceSet;
        long price;
        @Nullable String priceProblem;
        boolean sideSet;
        int side;

        void reset() {
            resetInexact();
            priceSet = false;
            price = 0L;
            priceProblem = null;
            sideSet = false;
            side = 0;
            quoteReqIdLen = 0;
            quoteIdSet = false;
            quoteIdLen = 0;
            quoteRespTypeSet = false;
            quoteRespType = 0;
            quoteRespIdLen = 0;
            bidPxSet = false;
            bidPx = 0L;
            offerPxSet = false;
            offerPx = 0L;
            orderQtySet = false;
            orderQty = 0L;
        }

        String quoteReqId() {
            return new String(quoteReqIdBuf, 0, quoteReqIdLen, StandardCharsets.US_ASCII);
        }

        String quoteId() {
            return new String(quoteIdBuf, 0, quoteIdLen, StandardCharsets.US_ASCII);
        }

        String quoteRespId() {
            return new String(quoteRespIdBuf, 0, quoteRespIdLen, StandardCharsets.US_ASCII);
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            switch (tag) {
                case TAG_QUOTE_REQ_ID -> {
                    quoteReqIdLen = Math.min(length, quoteReqIdBuf.length);
                    buffer.getBytes(quoteReqIdBuf, offset, quoteReqIdLen);
                }
                case TAG_QUOTE_ID -> {
                    quoteIdLen = Math.min(length, quoteIdBuf.length);
                    buffer.getBytes(quoteIdBuf, offset, quoteIdLen);
                    quoteIdSet = true;
                }
                case TAG_QUOTE_RESP_TYPE -> {
                    quoteRespType = buffer.getInt(offset, offset + length);
                    quoteRespTypeSet = true;
                }
                case TAG_QUOTE_RESP_ID -> {
                    quoteRespIdLen = Math.min(length, quoteRespIdBuf.length);
                    buffer.getBytes(quoteRespIdBuf, offset, quoteRespIdLen);
                }
                case TAG_BID_PX -> {
                    bidPx = price("BidPx", buffer, offset, length);
                    bidPxSet = true;
                }
                case TAG_OFFER_PX -> {
                    offerPx = price("OfferPx", buffer, offset, length);
                    offerPxSet = true;
                }
                case TAG_PRICE -> {
                    String before = inexact;
                    boolean beforeTooLarge = inexactTooLarge;
                    price = price("Price", buffer, offset, length);
                    if (inexact != null && before == null) {
                        priceProblem = inexact;
                        inexact = null;
                        inexactTooLarge = beforeTooLarge;
                    }
                    priceSet = true;
                }
                case TAG_SIDE -> {
                    // A FIX Side is one character; any other value is kept as -1, which no check accepts.
                    side = length == 1 ? buffer.getByte(offset) - '0' : -1;
                    sideSet = true;
                }
                case TAG_ORDER_QTY -> {
                    orderQty = quantity("OrderQty", buffer, offset, length);
                    orderQtySet = true;
                }
                default -> {
                    // ignored
                }
            }
            return MessageControl.CONTINUE;
        }
    }
}
