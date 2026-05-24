package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;

import uk.co.real_logic.artio.ValidationError;
import uk.co.real_logic.artio.fields.AsciiFieldFlyweight;
import uk.co.real_logic.artio.fields.DecimalFloat;
import uk.co.real_logic.artio.otf.MessageControl;
import uk.co.real_logic.artio.otf.OtfMessageAcceptor;
import uk.co.real_logic.artio.util.AsciiBuffer;

/// Package-private support types for [ArtioFixTranslator]: per-message
/// `OtfMessageAcceptor` snapshot classes + shared parsing helpers +
/// FIX 4.4 tag constants used by the inbound decoder path.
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
    static final int TAG_ACCOUNT          = 1;
    static final int TAG_CL_ORD_ID        = 11;
    static final int TAG_EXEC_INST        = 18;
    static final int TAG_HANDL_INST       = 21;
    static final int TAG_ORDER_QTY        = 38;
    static final int TAG_ORD_TYPE         = 40;
    static final int TAG_ORIG_CL_ORD_ID   = 41;
    static final int TAG_PRICE            = 44;
    static final int TAG_SIDE             = 54;
    static final int TAG_SYMBOL           = 55;
    static final int TAG_TIME_IN_FORCE    = 59;
    static final int TAG_STOP_PX          = 99;
    static final int TAG_MIN_QTY          = 110;
    static final int TAG_MAX_FLOOR        = 111;
    static final int TAG_QUOTE_ID         = 117;
    static final int TAG_QUOTE_REQ_ID     = 131;
    static final int TAG_BID_PX           = 132;
    static final int TAG_OFFER_PX         = 133;
    static final int TAG_BID_SIZE         = 134;
    static final int TAG_OFFER_SIZE       = 135;
    static final int TAG_PEG_OFFSET_VALUE = 211;
    static final int TAG_EXPIRE_DATE      = 432;
    static final int TAG_MASS_CANCEL_REQ_TYPE = 530;
    static final int TAG_QUOTE_TYPE       = 537;
    static final int TAG_QUOTE_RESP_TYPE  = 694;
    static final int TAG_PEG_PRICE_TYPE   = 1094;
    static final int TAG_PEG_PRICE_LIMIT  = 1096;

    static final int FIELD_BUFFER_SIZE = 64;

    private ArtioFixDecoders() { }

    /// Parses FIX 4.4 `OrdType` (tag 40). Supports the numeric `'1'`-`'4'`
    /// values (returned as ints 1-4) and the Feature 035 legacy letters
    /// `'M'` and `'C'` (returned as the char's int value).
    ///
    /// @param buffer ASCII buffer holding the field
    /// @param offset start offset within `buffer`
    /// @param length field length in bytes
    /// @return the parsed OrdType wire value
    static int parseOrdType(final AsciiBuffer buffer, final int offset, final int length) {
        if (length == 1) {
            char c = (char) buffer.getByte(offset);
            if (c >= '0' && c <= '9') {
                return c - '0';
            }
            return c;
        }
        return buffer.getInt(offset, offset + length);
    }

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
    // 35=D NewOrderSingle
    // ==================================================================

    /// Snapshot acceptor for `NewOrderSingle (35=D)`.
    static final class NewOrderAcceptor extends AbstractAcceptor {
        final byte[] symbolBuf = new byte[FIELD_BUFFER_SIZE];
        int symbolLen;
        boolean symbolSet;
        final byte[] clOrdIdBuf = new byte[FIELD_BUFFER_SIZE];
        int clOrdIdLen;
        final byte[] accountBuf = new byte[FIELD_BUFFER_SIZE];
        int accountLen;
        boolean accountSet;
        final byte[] expireDateBuf = new byte[FIELD_BUFFER_SIZE];
        int expireDateLen;
        boolean expireDateSet;
        final byte[] execInstBuf = new byte[FIELD_BUFFER_SIZE];
        int execInstLen;
        boolean execInstSet;
        int side;
        int ordType;
        boolean handlInstSet;
        int handlInst;
        boolean tifSet;
        int tif;
        boolean priceSet;
        long price;
        boolean stopPxSet;
        long stopPx;
        long orderQty;
        boolean maxFloorSet;
        long maxFloor;
        boolean minQtySet;
        long minQty;
        boolean pegPriceTypeSet;
        int pegPriceType;
        boolean pegOffsetSet;
        int pegOffset;
        boolean pegPriceLimitSet;
        long pegPriceLimit;

        private final DecimalFloat decimal = new DecimalFloat();

        void reset() {
            symbolLen = 0;
            symbolSet = false;
            clOrdIdLen = 0;
            accountLen = 0;
            accountSet = false;
            expireDateLen = 0;
            expireDateSet = false;
            execInstLen = 0;
            execInstSet = false;
            side = 0;
            ordType = 0;
            handlInstSet = false;
            handlInst = 0;
            tifSet = false;
            tif = 0;
            priceSet = false;
            price = 0L;
            stopPxSet = false;
            stopPx = 0L;
            orderQty = 0L;
            maxFloorSet = false;
            maxFloor = 0L;
            minQtySet = false;
            minQty = 0L;
            pegPriceTypeSet = false;
            pegPriceType = 0;
            pegOffsetSet = false;
            pegOffset = 0;
            pegPriceLimitSet = false;
            pegPriceLimit = 0L;
        }

        String symbol() { return new String(symbolBuf, 0, symbolLen, StandardCharsets.US_ASCII); }
        String clOrdId() { return new String(clOrdIdBuf, 0, clOrdIdLen, StandardCharsets.US_ASCII); }
        String account() { return new String(accountBuf, 0, accountLen, StandardCharsets.US_ASCII); }
        String expireDate() { return new String(expireDateBuf, 0, expireDateLen, StandardCharsets.US_ASCII); }
        String execInst() { return new String(execInstBuf, 0, execInstLen, StandardCharsets.US_ASCII); }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            switch (tag) {
                case TAG_SYMBOL -> {
                    symbolLen = Math.min(length, symbolBuf.length);
                    buffer.getBytes(symbolBuf, offset, symbolLen);
                    symbolSet = true;
                }
                case TAG_CL_ORD_ID -> {
                    clOrdIdLen = Math.min(length, clOrdIdBuf.length);
                    buffer.getBytes(clOrdIdBuf, offset, clOrdIdLen);
                }
                case TAG_ACCOUNT -> {
                    accountLen = Math.min(length, accountBuf.length);
                    buffer.getBytes(accountBuf, offset, accountLen);
                    accountSet = true;
                }
                case TAG_EXPIRE_DATE -> {
                    expireDateLen = Math.min(length, expireDateBuf.length);
                    buffer.getBytes(expireDateBuf, offset, expireDateLen);
                    expireDateSet = true;
                }
                case TAG_EXEC_INST -> {
                    execInstLen = Math.min(length, execInstBuf.length);
                    buffer.getBytes(execInstBuf, offset, execInstLen);
                    execInstSet = true;
                }
                case TAG_SIDE -> side = buffer.getInt(offset, offset + length);
                case TAG_ORD_TYPE -> ordType = parseOrdType(buffer, offset, length);
                case TAG_HANDL_INST -> {
                    handlInst = buffer.getInt(offset, offset + length);
                    handlInstSet = true;
                }
                case TAG_TIME_IN_FORCE -> {
                    tif = buffer.getInt(offset, offset + length);
                    tifSet = true;
                }
                case TAG_PRICE -> {
                    price = toFixedPoint(decimal, buffer, offset, length);
                    priceSet = true;
                }
                case TAG_STOP_PX -> {
                    stopPx = toFixedPoint(decimal, buffer, offset, length);
                    stopPxSet = true;
                }
                case TAG_ORDER_QTY -> orderQty = (long) parseDouble(buffer, offset, length);
                case TAG_MAX_FLOOR -> {
                    maxFloor = (long) parseDouble(buffer, offset, length);
                    maxFloorSet = true;
                }
                case TAG_MIN_QTY -> {
                    minQty = (long) parseDouble(buffer, offset, length);
                    minQtySet = true;
                }
                case TAG_PEG_PRICE_TYPE -> {
                    pegPriceType = buffer.getInt(offset, offset + length);
                    pegPriceTypeSet = true;
                }
                case TAG_PEG_OFFSET_VALUE -> {
                    pegOffset = (int) Math.round(parseDouble(buffer, offset, length));
                    pegOffsetSet = true;
                }
                case TAG_PEG_PRICE_LIMIT -> {
                    pegPriceLimit = toFixedPoint(decimal, buffer, offset, length);
                    pegPriceLimitSet = true;
                }
                default -> {
                    // ignored
                }
            }
            return MessageControl.CONTINUE;
        }
    }

    // ==================================================================
    // 35=F OrderCancelRequest
    // ==================================================================

    /// Snapshot acceptor for `OrderCancelRequest (35=F)`.
    static final class CancelAcceptor extends AbstractAcceptor {
        final byte[] symbolBuf = new byte[FIELD_BUFFER_SIZE];
        int symbolLen;
        final byte[] clOrdIdBuf = new byte[FIELD_BUFFER_SIZE];
        int clOrdIdLen;
        final byte[] origClOrdIdBuf = new byte[FIELD_BUFFER_SIZE];
        int origClOrdIdLen;

        void reset() {
            symbolLen = 0;
            clOrdIdLen = 0;
            origClOrdIdLen = 0;
        }

        String symbol() { return new String(symbolBuf, 0, symbolLen, StandardCharsets.US_ASCII); }
        String clOrdId() { return new String(clOrdIdBuf, 0, clOrdIdLen, StandardCharsets.US_ASCII); }
        String origClOrdId() {
            return new String(origClOrdIdBuf, 0, origClOrdIdLen, StandardCharsets.US_ASCII);
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            switch (tag) {
                case TAG_SYMBOL -> {
                    symbolLen = Math.min(length, symbolBuf.length);
                    buffer.getBytes(symbolBuf, offset, symbolLen);
                }
                case TAG_CL_ORD_ID -> {
                    clOrdIdLen = Math.min(length, clOrdIdBuf.length);
                    buffer.getBytes(clOrdIdBuf, offset, clOrdIdLen);
                }
                case TAG_ORIG_CL_ORD_ID -> {
                    origClOrdIdLen = Math.min(length, origClOrdIdBuf.length);
                    buffer.getBytes(origClOrdIdBuf, offset, origClOrdIdLen);
                }
                default -> {
                    // ignored
                }
            }
            return MessageControl.CONTINUE;
        }
    }

    // ==================================================================
    // 35=G OrderCancelReplaceRequest
    // ==================================================================

    /// Snapshot acceptor for `OrderCancelReplaceRequest (35=G)`.
    static final class CancelReplaceAcceptor extends AbstractAcceptor {
        final byte[] symbolBuf = new byte[FIELD_BUFFER_SIZE];
        int symbolLen;
        final byte[] clOrdIdBuf = new byte[FIELD_BUFFER_SIZE];
        int clOrdIdLen;
        final byte[] origClOrdIdBuf = new byte[FIELD_BUFFER_SIZE];
        int origClOrdIdLen;
        final byte[] accountBuf = new byte[FIELD_BUFFER_SIZE];
        int accountLen;
        boolean accountSet;
        final byte[] expireDateBuf = new byte[FIELD_BUFFER_SIZE];
        int expireDateLen;
        boolean expireDateSet;
        final byte[] execInstBuf = new byte[FIELD_BUFFER_SIZE];
        int execInstLen;
        boolean execInstSet;
        int side;
        boolean ordTypeSet;
        int ordType;
        boolean tifSet;
        int tif;
        boolean priceSet;
        long price;
        boolean stopPxSet;
        long stopPx;
        long orderQty;
        boolean maxFloorSet;
        long maxFloor;
        boolean minQtySet;
        long minQty;
        boolean pegPriceTypeSet;
        int pegPriceType;
        boolean pegOffsetSet;
        int pegOffset;
        boolean pegPriceLimitSet;
        long pegPriceLimit;

        private final DecimalFloat decimal = new DecimalFloat();

        void reset() {
            symbolLen = 0;
            clOrdIdLen = 0;
            origClOrdIdLen = 0;
            accountLen = 0;
            accountSet = false;
            expireDateLen = 0;
            expireDateSet = false;
            execInstLen = 0;
            execInstSet = false;
            side = 0;
            ordTypeSet = false;
            ordType = 0;
            tifSet = false;
            tif = 0;
            priceSet = false;
            price = 0L;
            stopPxSet = false;
            stopPx = 0L;
            orderQty = 0L;
            maxFloorSet = false;
            maxFloor = 0L;
            minQtySet = false;
            minQty = 0L;
            pegPriceTypeSet = false;
            pegPriceType = 0;
            pegOffsetSet = false;
            pegOffset = 0;
            pegPriceLimitSet = false;
            pegPriceLimit = 0L;
        }

        String symbol() { return new String(symbolBuf, 0, symbolLen, StandardCharsets.US_ASCII); }
        String clOrdId() { return new String(clOrdIdBuf, 0, clOrdIdLen, StandardCharsets.US_ASCII); }
        String origClOrdId() {
            return new String(origClOrdIdBuf, 0, origClOrdIdLen, StandardCharsets.US_ASCII);
        }
        String account() { return new String(accountBuf, 0, accountLen, StandardCharsets.US_ASCII); }
        String expireDate() {
            return new String(expireDateBuf, 0, expireDateLen, StandardCharsets.US_ASCII);
        }
        String execInst() { return new String(execInstBuf, 0, execInstLen, StandardCharsets.US_ASCII); }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            switch (tag) {
                case TAG_SYMBOL -> {
                    symbolLen = Math.min(length, symbolBuf.length);
                    buffer.getBytes(symbolBuf, offset, symbolLen);
                }
                case TAG_CL_ORD_ID -> {
                    clOrdIdLen = Math.min(length, clOrdIdBuf.length);
                    buffer.getBytes(clOrdIdBuf, offset, clOrdIdLen);
                }
                case TAG_ORIG_CL_ORD_ID -> {
                    origClOrdIdLen = Math.min(length, origClOrdIdBuf.length);
                    buffer.getBytes(origClOrdIdBuf, offset, origClOrdIdLen);
                }
                case TAG_ACCOUNT -> {
                    accountLen = Math.min(length, accountBuf.length);
                    buffer.getBytes(accountBuf, offset, accountLen);
                    accountSet = true;
                }
                case TAG_EXPIRE_DATE -> {
                    expireDateLen = Math.min(length, expireDateBuf.length);
                    buffer.getBytes(expireDateBuf, offset, expireDateLen);
                    expireDateSet = true;
                }
                case TAG_EXEC_INST -> {
                    execInstLen = Math.min(length, execInstBuf.length);
                    buffer.getBytes(execInstBuf, offset, execInstLen);
                    execInstSet = true;
                }
                case TAG_SIDE -> side = buffer.getInt(offset, offset + length);
                case TAG_ORD_TYPE -> {
                    ordType = parseOrdType(buffer, offset, length);
                    ordTypeSet = true;
                }
                case TAG_TIME_IN_FORCE -> {
                    tif = buffer.getInt(offset, offset + length);
                    tifSet = true;
                }
                case TAG_PRICE -> {
                    price = toFixedPoint(decimal, buffer, offset, length);
                    priceSet = true;
                }
                case TAG_STOP_PX -> {
                    stopPx = toFixedPoint(decimal, buffer, offset, length);
                    stopPxSet = true;
                }
                case TAG_ORDER_QTY -> orderQty = (long) parseDouble(buffer, offset, length);
                case TAG_MAX_FLOOR -> {
                    maxFloor = (long) parseDouble(buffer, offset, length);
                    maxFloorSet = true;
                }
                case TAG_MIN_QTY -> {
                    minQty = (long) parseDouble(buffer, offset, length);
                    minQtySet = true;
                }
                case TAG_PEG_PRICE_TYPE -> {
                    pegPriceType = buffer.getInt(offset, offset + length);
                    pegPriceTypeSet = true;
                }
                case TAG_PEG_OFFSET_VALUE -> {
                    pegOffset = (int) Math.round(parseDouble(buffer, offset, length));
                    pegOffsetSet = true;
                }
                case TAG_PEG_PRICE_LIMIT -> {
                    pegPriceLimit = toFixedPoint(decimal, buffer, offset, length);
                    pegPriceLimitSet = true;
                }
                default -> {
                    // ignored
                }
            }
            return MessageControl.CONTINUE;
        }
    }

    // ==================================================================
    // 35=q OrderMassCancelRequest
    // ==================================================================

    /// Snapshot acceptor for `OrderMassCancelRequest (35=q)`.
    static final class MassCancelAcceptor extends AbstractAcceptor {
        final byte[] symbolBuf = new byte[FIELD_BUFFER_SIZE];
        int symbolLen;
        boolean symbolSet;
        final byte[] clOrdIdBuf = new byte[FIELD_BUFFER_SIZE];
        int clOrdIdLen;
        char massCancelRequestType;

        void reset() {
            symbolLen = 0;
            symbolSet = false;
            clOrdIdLen = 0;
            massCancelRequestType = 0;
        }

        String symbol() { return new String(symbolBuf, 0, symbolLen, StandardCharsets.US_ASCII); }
        String clOrdId() { return new String(clOrdIdBuf, 0, clOrdIdLen, StandardCharsets.US_ASCII); }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            switch (tag) {
                case TAG_SYMBOL -> {
                    symbolLen = Math.min(length, symbolBuf.length);
                    buffer.getBytes(symbolBuf, offset, symbolLen);
                    symbolSet = true;
                }
                case TAG_CL_ORD_ID -> {
                    clOrdIdLen = Math.min(length, clOrdIdBuf.length);
                    buffer.getBytes(clOrdIdBuf, offset, clOrdIdLen);
                }
                case TAG_MASS_CANCEL_REQ_TYPE -> {
                    if (length > 0) {
                        massCancelRequestType = (char) buffer.getByte(offset);
                    }
                }
                default -> {
                    // ignored
                }
            }
            return MessageControl.CONTINUE;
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
