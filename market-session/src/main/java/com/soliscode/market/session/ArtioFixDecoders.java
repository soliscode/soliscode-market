package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;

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
    static final int TAG_ORDER_QTY        = 38;
    static final int TAG_SIDE             = 54;
    static final int TAG_SYMBOL           = 55;
    static final int TAG_QUOTE_ID         = 117;
    static final int TAG_QUOTE_REQ_ID     = 131;
    static final int TAG_BID_PX           = 132;
    static final int TAG_OFFER_PX         = 133;
    static final int TAG_BID_SIZE         = 134;
    static final int TAG_OFFER_SIZE       = 135;
    static final int TAG_QUOTE_TYPE       = 537;
    static final int TAG_QUOTE_RESP_TYPE  = 694;

    static final int FIELD_BUFFER_SIZE = 64;

    private ArtioFixDecoders() { }

    /// Parses an ASCII numeric (integer or floating-point) into `double`.
    ///
    /// @param buffer ASCII buffer holding the field
    /// @param offset start offset within `buffer`
    /// @param length field length in bytes
    /// @return the parsed double
    static double parseDouble(final AsciiBuffer buffer, final int offset, final int length) {
        return Double.parseDouble(buffer.getAscii(offset, length));
    }

    /// Reads an ASCII decimal field into `df` and re-scales to fixed-point
    /// x 10,000.
    ///
    /// @param df reusable `DecimalFloat` (caller resets before passing)
    /// @param buffer ASCII buffer holding the field
    /// @param offset start offset within `buffer`
    /// @param length field length in bytes
    /// @return the fixed-point value
    static long toFixedPoint(final DecimalFloat df, final AsciiBuffer buffer,
                              final int offset, final int length) {
        if (length <= 0) {
            return 0L;
        }
        df.reset();
        buffer.getFloat(df, offset, length);
        long mantissa = df.value();
        int scale = df.scale();
        if (scale == 4) {
            return mantissa;
        }
        if (scale < 4) {
            return mantissa * pow10(4 - scale);
        }
        return mantissa / pow10(scale - 4);
    }

    static long pow10(final int exp) {
        long v = 1L;
        for (int i = 0; i < exp; i++) {
            v *= 10L;
        }
        return v;
    }

    // ==================================================================
    // AbstractAcceptor — no-op base for OtfMessageAcceptor lifecycle /
    // group / error callbacks. Subclasses override `onField` only.
    // ==================================================================

    abstract static class AbstractAcceptor implements OtfMessageAcceptor {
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
    static final class QuoteRequestAcceptor extends AbstractAcceptor {
        final byte[] quoteReqIdBuf = new byte[FIELD_BUFFER_SIZE];
        int quoteReqIdLen;
        final byte[] symbolBuf = new byte[FIELD_BUFFER_SIZE];
        int symbolLen;
        boolean sideSet;
        int side;
        boolean orderQtySet;
        long orderQty;

        void reset() {
            quoteReqIdLen = 0;
            symbolLen = 0;
            sideSet = false;
            side = 0;
            orderQtySet = false;
            orderQty = 0L;
        }

        String quoteReqId() {
            return new String(quoteReqIdBuf, 0, quoteReqIdLen, StandardCharsets.US_ASCII);
        }
        String symbol() { return new String(symbolBuf, 0, symbolLen, StandardCharsets.US_ASCII); }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            switch (tag) {
                case TAG_QUOTE_REQ_ID -> {
                    quoteReqIdLen = Math.min(length, quoteReqIdBuf.length);
                    buffer.getBytes(quoteReqIdBuf, offset, quoteReqIdLen);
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
                    orderQty = (long) parseDouble(buffer, offset, length);
                    orderQtySet = true;
                }
                default -> {
                    // ignored
                }
            }
            return MessageControl.CONTINUE;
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
        long quoteId;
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

        private final DecimalFloat decimal = new DecimalFloat();

        void reset() {
            quoteReqIdLen = 0;
            quoteIdSet = false;
            quoteId = 0L;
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

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            switch (tag) {
                case TAG_QUOTE_REQ_ID -> {
                    quoteReqIdLen = Math.min(length, quoteReqIdBuf.length);
                    buffer.getBytes(quoteReqIdBuf, offset, quoteReqIdLen);
                }
                case TAG_QUOTE_ID -> {
                    quoteId = Long.parseLong(buffer.getAscii(offset, length));
                    quoteIdSet = true;
                }
                case TAG_BID_PX -> {
                    bidPx = toFixedPoint(decimal, buffer, offset, length);
                    bidPxSet = true;
                }
                case TAG_OFFER_PX -> {
                    offerPx = toFixedPoint(decimal, buffer, offset, length);
                    offerPxSet = true;
                }
                case TAG_BID_SIZE -> {
                    bidSize = (long) parseDouble(buffer, offset, length);
                    bidSizeSet = true;
                }
                case TAG_OFFER_SIZE -> {
                    offerSize = (long) parseDouble(buffer, offset, length);
                    offerSizeSet = true;
                }
                case TAG_ORDER_QTY -> {
                    orderQty = (long) parseDouble(buffer, offset, length);
                    orderQtySet = true;
                }
                case TAG_QUOTE_TYPE -> {
                    quoteType = buffer.getInt(offset, offset + length);
                    quoteTypeSet = true;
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

        void reset() {
            quoteReqIdLen = 0;
            quoteReqIdSet = false;
        }

        String quoteReqId() {
            return new String(quoteReqIdBuf, 0, quoteReqIdLen, StandardCharsets.US_ASCII);
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            if (tag == TAG_QUOTE_REQ_ID) {
                quoteReqIdLen = Math.min(length, quoteReqIdBuf.length);
                buffer.getBytes(quoteReqIdBuf, offset, quoteReqIdLen);
                quoteReqIdSet = true;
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
        long quoteId;
        boolean quoteRespTypeSet;
        int quoteRespType;
        boolean bidPxSet;
        long bidPx;
        boolean offerPxSet;
        long offerPx;
        boolean orderQtySet;
        long orderQty;

        private final DecimalFloat decimal = new DecimalFloat();

        void reset() {
            quoteReqIdLen = 0;
            quoteIdSet = false;
            quoteId = 0L;
            quoteRespTypeSet = false;
            quoteRespType = 0;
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

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            switch (tag) {
                case TAG_QUOTE_REQ_ID -> {
                    quoteReqIdLen = Math.min(length, quoteReqIdBuf.length);
                    buffer.getBytes(quoteReqIdBuf, offset, quoteReqIdLen);
                }
                case TAG_QUOTE_ID -> {
                    quoteId = Long.parseLong(buffer.getAscii(offset, length));
                    quoteIdSet = true;
                }
                case TAG_QUOTE_RESP_TYPE -> {
                    quoteRespType = buffer.getInt(offset, offset + length);
                    quoteRespTypeSet = true;
                }
                case TAG_BID_PX -> {
                    bidPx = toFixedPoint(decimal, buffer, offset, length);
                    bidPxSet = true;
                }
                case TAG_OFFER_PX -> {
                    offerPx = toFixedPoint(decimal, buffer, offset, length);
                    offerPxSet = true;
                }
                case TAG_ORDER_QTY -> {
                    orderQty = (long) parseDouble(buffer, offset, length);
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
