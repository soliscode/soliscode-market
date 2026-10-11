package com.soliscode.market.session.fixoe.plugins.fix44standard;

import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;

import uk.co.real_logic.artio.ValidationError;
import uk.co.real_logic.artio.fields.AsciiFieldFlyweight;
import uk.co.real_logic.artio.fields.DecimalFloat;
import uk.co.real_logic.artio.otf.MessageControl;
import uk.co.real_logic.artio.otf.OtfMessageAcceptor;
import uk.co.real_logic.artio.util.AsciiBuffer;

/// The FIX 4.4 inbound order-entry decoders: one reusable on-the-fly tag-walk acceptor per
/// message type, each of which is also the dialect-agnostic view the platform reads (F-040,
/// Rules DEC-1 / DEC-2). Re-homed from the pre-plugin `ArtioFixDecoders`; the parsing is
/// unchanged, so the same input yields the same values.
///
/// FIX 4.4's wire values are the canonical codes of
/// [com.soliscode.market.api.fixoe.spi.OeCodes], so enumerated fields map by identity.
///
/// Thread safety: not thread-safe; one set per plugin, used on the Artio library poll thread.
final class Fix44OeDecoders {

    private static final int TAG_ACCOUNT = 1;
    private static final int TAG_CL_ORD_ID = 11;
    private static final int TAG_EXEC_INST = 18;
    private static final int TAG_HANDL_INST = 21;
    private static final int TAG_ORDER_QTY = 38;
    private static final int TAG_ORD_TYPE = 40;
    private static final int TAG_ORIG_CL_ORD_ID = 41;
    private static final int TAG_PRICE = 44;
    private static final int TAG_SIDE = 54;
    private static final int TAG_SYMBOL = 55;
    private static final int TAG_TIME_IN_FORCE = 59;
    private static final int TAG_STOP_PX = 99;
    private static final int TAG_MIN_QTY = 110;
    private static final int TAG_MAX_FLOOR = 111;
    private static final int TAG_PEG_OFFSET_VALUE = 211;
    private static final int TAG_EXPIRE_DATE = 432;
    private static final int TAG_EXPIRE_TIME = 126;
    private static final int TAG_MASS_CANCEL_REQ_TYPE = 530;
    private static final int TAG_PEG_PRICE_TYPE = 1094;
    private static final int TAG_PEG_PRICE_LIMIT = 1096;

    private static final int PRICE_DECIMALS = 4;

    private Fix44OeDecoders() { }

    /// Parses `OrdType (40)`: a single digit is its numeric value, any other single character
    /// is its character code (so the letter forms `M`, `C`, `P` are their canonical codes).
    private static int parseOrdType(final AsciiBuffer buffer, final int offset, final int length) {
        if (length == 1) {
            char c = (char) buffer.getByte(offset);
            if (c >= '0' && c <= '9') {
                return c - '0';
            }
            return c;
        }
        return buffer.getInt(offset, offset + length);
    }

    private static double parseDouble(final AsciiBuffer buffer, final int offset, final int length) {
        return Double.parseDouble(buffer.getAscii(offset, length));
    }

    private static long toFixedPoint(final DecimalFloat df, final AsciiBuffer buffer,
                                     final int offset, final int length) {
        if (length <= 0) {
            return 0L;
        }
        df.reset();
        buffer.getFloat(df, offset, length);
        long mantissa = df.value();
        int scale = df.scale();
        if (scale == PRICE_DECIMALS) {
            return mantissa;
        }
        if (scale < PRICE_DECIMALS) {
            return mantissa * pow10(PRICE_DECIMALS - scale);
        }
        return mantissa / pow10(scale - PRICE_DECIMALS);
    }

    private static long pow10(final int exp) {
        long v = 1L;
        for (int i = 0; i < exp; i++) {
            v *= 10L;
        }
        return v;
    }

    /// No-op base for the acceptor lifecycle, group and error callbacks.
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

    /// Decoder and view for `NewOrderSingle (35=D)` and `OrderCancelReplaceRequest (35=G)`:
    /// the two share their order fields; `OrigClOrdID (41)` is only on the replace.
    static final class OrderDecoder extends AbstractAcceptor implements OeCancelReplaceView {
        private final AsciiField symbol = new AsciiField();
        private final AsciiField clOrdId = new AsciiField();
        private final AsciiField origClOrdId = new AsciiField();
        private final AsciiField account = new AsciiField();
        private final AsciiField expireDate = new AsciiField();
        private final AsciiField expireTime = new AsciiField();
        private final AsciiField execInst = new AsciiField();
        private final DecimalFloat decimal = new DecimalFloat();
        private int side;
        private boolean ordTypeSet;
        private int ordType;
        private boolean handlInstSet;
        private int handlInst;
        private boolean tifSet;
        private int tif;
        private boolean priceSet;
        private long price;
        private boolean stopPxSet;
        private long stopPx;
        private long orderQty;
        private boolean maxFloorSet;
        private long maxFloor;
        private boolean minQtySet;
        private long minQty;
        private boolean pegPriceTypeSet;
        private int pegPriceType;
        private boolean pegOffsetSet;
        private int pegOffset;
        private boolean pegPriceLimitSet;
        private long pegPriceLimit;

        void reset() {
            symbol.reset();
            clOrdId.reset();
            origClOrdId.reset();
            account.reset();
            expireDate.reset();
            expireTime.reset();
            execInst.reset();
            side = 0;
            ordTypeSet = false;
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

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                      final int offset, final int length) {
            switch (tag) {
                case TAG_SYMBOL -> symbol.set(buffer, offset, length);
                case TAG_CL_ORD_ID -> clOrdId.set(buffer, offset, length);
                case TAG_ORIG_CL_ORD_ID -> origClOrdId.set(buffer, offset, length);
                case TAG_ACCOUNT -> account.set(buffer, offset, length);
                case TAG_EXPIRE_DATE -> expireDate.set(buffer, offset, length);
                case TAG_EXPIRE_TIME -> expireTime.set(buffer, offset, length);
                case TAG_EXEC_INST -> execInst.set(buffer, offset, length);
                case TAG_SIDE -> side = buffer.getInt(offset, offset + length);
                case TAG_ORD_TYPE -> {
                    ordType = parseOrdType(buffer, offset, length);
                    ordTypeSet = true;
                }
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
                    // not an order field this dialect maps
                }
            }
            return MessageControl.CONTINUE;
        }

        @Override public CharSequence clOrdId() { return clOrdId; }

        @Override public CharSequence origClOrdId() { return origClOrdId; }

        @Override public boolean hasSymbol() { return symbol.present(); }

        @Override public CharSequence symbol() { return symbol; }

        @Override public int side() { return side; }

        @Override public boolean hasOrderType() { return ordTypeSet; }

        @Override public int orderType() { return ordType; }

        @Override public boolean hasHandlInst() { return handlInstSet; }

        @Override public int handlInst() { return handlInst; }

        @Override public boolean hasTimeInForce() { return tifSet; }

        @Override public int timeInForce() { return tif; }

        @Override public boolean hasPrice() { return priceSet; }

        @Override public long price() { return price; }

        @Override public boolean hasStopPx() { return stopPxSet; }

        @Override public long stopPx() { return stopPx; }

        @Override public long orderQty() { return orderQty; }

        @Override public boolean hasDisplayQty() { return maxFloorSet; }

        @Override public long displayQty() { return maxFloor; }

        @Override public boolean hasMinQty() { return minQtySet; }

        @Override public long minQty() { return minQty; }

        @Override public boolean hasAccount() { return account.present(); }

        @Override public CharSequence account() { return account; }

        @Override public boolean hasExecInst() { return execInst.present(); }

        @Override public CharSequence execInst() { return execInst; }

        @Override public boolean hasPegPriceType() { return pegPriceTypeSet; }

        @Override public int pegPriceType() { return pegPriceType; }

        @Override public boolean hasPegOffset() { return pegOffsetSet; }

        @Override public int pegOffset() { return pegOffset; }

        @Override public boolean hasPegLimitPrice() { return pegPriceLimitSet; }

        @Override public long pegLimitPrice() { return pegPriceLimit; }

        @Override public boolean hasExpireDate() { return expireDate.present(); }

        @Override public CharSequence expireDate() { return expireDate; }

        @Override public boolean hasExpireTime() { return expireTime.present(); }

        @Override public CharSequence expireTime() { return expireTime; }
    }

    /// Decoder and view for `OrderCancelRequest (35=F)`.
    static final class CancelDecoder extends AbstractAcceptor implements OeCancelView {
        private final AsciiField symbol = new AsciiField();
        private final AsciiField clOrdId = new AsciiField();
        private final AsciiField origClOrdId = new AsciiField();

        void reset() {
            symbol.reset();
            clOrdId.reset();
            origClOrdId.reset();
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                      final int offset, final int length) {
            switch (tag) {
                case TAG_SYMBOL -> symbol.set(buffer, offset, length);
                case TAG_CL_ORD_ID -> clOrdId.set(buffer, offset, length);
                case TAG_ORIG_CL_ORD_ID -> origClOrdId.set(buffer, offset, length);
                default -> {
                    // not a cancel field this dialect maps
                }
            }
            return MessageControl.CONTINUE;
        }

        @Override public CharSequence clOrdId() { return clOrdId; }

        @Override public CharSequence origClOrdId() { return origClOrdId; }

        @Override public CharSequence symbol() { return symbol; }
    }

    /// Decoder and view for `OrderMassCancelRequest (35=q)`.
    static final class MassCancelDecoder extends AbstractAcceptor implements OeMassCancelView {
        private final AsciiField symbol = new AsciiField();
        private final AsciiField clOrdId = new AsciiField();
        private char massCancelRequestType;

        void reset() {
            symbol.reset();
            clOrdId.reset();
            massCancelRequestType = 0;
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                      final int offset, final int length) {
            switch (tag) {
                case TAG_SYMBOL -> symbol.set(buffer, offset, length);
                case TAG_CL_ORD_ID -> clOrdId.set(buffer, offset, length);
                case TAG_MASS_CANCEL_REQ_TYPE -> {
                    if (length > 0) {
                        massCancelRequestType = (char) buffer.getByte(offset);
                    }
                }
                default -> {
                    // not a mass-cancel field this dialect maps
                }
            }
            return MessageControl.CONTINUE;
        }

        @Override public CharSequence clOrdId() { return clOrdId; }

        @Override public char massCancelRequestType() { return massCancelRequestType; }

        @Override public boolean hasSymbol() { return symbol.present(); }

        @Override public CharSequence symbol() { return symbol; }
    }
}
