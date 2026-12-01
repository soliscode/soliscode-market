/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins.fix44standard;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeDecimals;
import com.soliscode.market.api.fixoe.spi.OeExecInst;
import com.soliscode.market.api.fixoe.spi.OeMassCancelRequestType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeOrdType;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.api.fixoe.spi.OeTimeInForce;
import com.soliscode.market.session.fixoe.OeExecInsts;
import com.soliscode.market.session.fixoe.OeNumericCodes;
import com.soliscode.market.session.fixoe.plugins.AsciiField;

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
/// The numbers it reads for the codes are [OeNumericCodes]', and the raw value is kept beside each.
/// It finds no [OeRequestProblem] and has no throttle fields: it answers as it did before both.
///
/// Thread safety: not thread-safe; one set per plugin, used on the Artio library poll thread.
final class Fix44OeDecoders {

    private static final int TAG_ACCOUNT = 1;
    private static final int TAG_CL_ORD_ID = 11;
    private static final int TAG_EXEC_INST = 18;
    private static final int TAG_HANDL_INST = 21;
    private static final int TAG_SECURITY_ID_SOURCE = 22;
    private static final int TAG_ORDER_QTY = 38;
    private static final int TAG_ORD_TYPE = 40;
    private static final int TAG_ORIG_CL_ORD_ID = 41;
    private static final int TAG_PRICE = 44;
    private static final int TAG_SECURITY_ID = 48;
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

    /// Reads a FIX decimal field exactly into units of `10^-decimals` ([OeDecimals#toFixedPoint]):
    /// 0 for an empty field, [OeDecimals#TOO_LARGE] for more digits than a `long` holds.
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
        private final AsciiField securityId = new AsciiField();
        private final AsciiField securityIdSource = new AsciiField();
        private final AsciiField clOrdId = new AsciiField();
        private final AsciiField origClOrdId = new AsciiField();
        private final AsciiField account = new AsciiField();
        private final AsciiField expireDate = new AsciiField();
        private final AsciiField expireTime = new AsciiField();
        private final AsciiField execInst = new AsciiField();
        private final DecimalFloat decimal = new DecimalFloat();
        private boolean execInstRead;
        private int execInstFlags;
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
        private @Nullable String inexact;
        private boolean inexactTooLarge;

        void reset() {
            symbol.reset();
            securityId.reset();
            securityIdSource.reset();
            clOrdId.reset();
            origClOrdId.reset();
            account.reset();
            expireDate.reset();
            expireTime.reset();
            execInst.reset();
            execInstRead = false;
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
            inexact = null;
            inexactTooLarge = false;
        }

        /// A price, exactly; on failure 0, and the problem kept for the reject.
        private long price(final String field, final AsciiBuffer buffer, final int offset, final int length) {
            long v = exact(decimal, buffer, offset, length, OeDecimals.PRICE_DECIMALS);
            if (OeDecimals.isValue(v)) {
                return v;
            }
            String sent = buffer.getAscii(offset, length);
            note(v == OeDecimals.TOO_LARGE ? OeDecimals.tooLarge(field, sent)
                    : OeDecimals.tooManyDecimals(field, sent), v == OeDecimals.TOO_LARGE);
            return 0L;
        }

        /// A quantity, exactly; on failure 0, and the problem kept for the reject.
        private long quantity(final String field, final AsciiBuffer buffer, final int offset, final int length) {
            long v = exact(decimal, buffer, offset, length, 0);
            if (OeDecimals.isValue(v)) {
                return v;
            }
            String sent = buffer.getAscii(offset, length);
            note(v == OeDecimals.TOO_LARGE ? OeDecimals.tooLarge(field, sent) : OeDecimals.notWhole(field, sent),
                    v == OeDecimals.TOO_LARGE);
            return 0L;
        }

        /// The peg offset in whole ticks; on failure 0, and the problem kept for the reject.
        private int pegOffset(final AsciiBuffer buffer, final int offset, final int length) {
            long v = exact(decimal, buffer, offset, length, 0);
            if (v == OeDecimals.INEXACT) {
                note(OeDecimals.PEG_OFFSET_NOT_WHOLE_TICKS, false);
                return 0;
            }
            if (!OeDecimals.isValue(v) || v > Integer.MAX_VALUE || v < Integer.MIN_VALUE) {
                note(OeDecimals.tooLarge("PegOffsetValue", buffer.getAscii(offset, length)), true);
                return 0;
            }
            return (int) v;
        }

        private void note(final String text, final boolean tooLarge) {
            if (inexact == null) {
                inexact = text;
                inexactTooLarge = tooLarge;
            }
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                      final int offset, final int length) {
            if (!textField(tag, buffer, offset, length)) {
                valueField(tag, buffer, offset, length);
            }
            return MessageControl.CONTINUE;
        }

        /// Keeps a text field's bytes.
        ///
        /// @return `false` when the tag is not one of the text fields
        private boolean textField(final int tag, final AsciiBuffer buffer, final int offset, final int length) {
            switch (tag) {
                case TAG_SYMBOL -> symbol.set(buffer, offset, length);
                case TAG_SECURITY_ID -> securityId.set(buffer, offset, length);
                case TAG_SECURITY_ID_SOURCE -> securityIdSource.set(buffer, offset, length);
                case TAG_CL_ORD_ID -> clOrdId.set(buffer, offset, length);
                case TAG_ORIG_CL_ORD_ID -> origClOrdId.set(buffer, offset, length);
                case TAG_ACCOUNT -> account.set(buffer, offset, length);
                case TAG_EXPIRE_DATE -> expireDate.set(buffer, offset, length);
                case TAG_EXPIRE_TIME -> expireTime.set(buffer, offset, length);
                case TAG_EXEC_INST -> execInst.set(buffer, offset, length);
                default -> {
                    return false;
                }
            }
            return true;
        }

        /// Reads a value field: a code, a price or a quantity.
        private void valueField(final int tag, final AsciiBuffer buffer, final int offset, final int length) {
            switch (tag) {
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
                    price = price("Price", buffer, offset, length);
                    priceSet = true;
                }
                case TAG_STOP_PX -> {
                    stopPx = price("StopPx", buffer, offset, length);
                    stopPxSet = true;
                }
                case TAG_ORDER_QTY -> orderQty = quantity("OrderQty", buffer, offset, length);
                case TAG_MAX_FLOOR -> {
                    maxFloor = quantity("MaxFloor", buffer, offset, length);
                    maxFloorSet = true;
                }
                case TAG_MIN_QTY -> {
                    minQty = quantity("MinQty", buffer, offset, length);
                    minQtySet = true;
                }
                case TAG_PEG_PRICE_TYPE -> {
                    pegPriceType = buffer.getInt(offset, offset + length);
                    pegPriceTypeSet = true;
                }
                case TAG_PEG_OFFSET_VALUE -> {
                    pegOffset = pegOffset(buffer, offset, length);
                    pegOffsetSet = true;
                }
                case TAG_PEG_PRICE_LIMIT -> {
                    pegPriceLimit = price("PegPriceLimit", buffer, offset, length);
                    pegPriceLimitSet = true;
                }
                default -> {
                    // not an order field this dialect maps
                }
            }
        }

        @Override public CharSequence clOrdId() { return clOrdId; }

        @Override public CharSequence origClOrdId() { return origClOrdId; }

        @Override public boolean hasSymbol() { return symbol.present(); }

        @Override public CharSequence symbol() { return symbol; }

        @Override public CharSequence securityId() { return securityId; }

        @Override public CharSequence securityIdSource() { return securityIdSource; }

        @Override public OeSide side() { return OeNumericCodes.side(side); }

        @Override public int rawSide() { return side; }

        @Override public boolean hasOrderType() { return ordTypeSet; }

        @Override public OeOrdType orderType() { return OeNumericCodes.ordType(ordType); }

        @Override public int rawOrderType() { return ordType; }

        @Override public boolean hasHandlInst() { return handlInstSet; }

        @Override public int handlInst() { return handlInst; }

        @Override public boolean hasTimeInForce() { return tifSet; }

        @Override public OeTimeInForce timeInForce() {
            return tifSet ? OeNumericCodes.timeInForce(tif) : OeTimeInForce.UNKNOWN;
        }

        @Override public int rawTimeInForce() { return tif; }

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

        @Override public boolean execInst(final OeExecInst instruction) {
            if (!execInstRead) {
                execInstFlags = OeExecInsts.parse(execInst);
                execInstRead = true;
            }
            return OeExecInsts.has(execInstFlags, instruction);
        }

        @Override public CharSequence rawExecInst() { return execInst; }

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

        @Override public @Nullable String inexactValue() { return inexact; }

        @Override public boolean inexactValueTooLarge() { return inexactTooLarge; }

        @Override public boolean hasThrottleInst() { return false; }

        @Override public int throttleInst() { return 0; }

        @Override public @Nullable OeRequestProblem problem() { return null; }
    }

    /// Decoder and view for `OrderCancelRequest (35=F)`.
    static final class CancelDecoder extends AbstractAcceptor implements OeCancelView {
        private final AsciiField symbol = new AsciiField();
        private final AsciiField securityId = new AsciiField();
        private final AsciiField securityIdSource = new AsciiField();
        private final AsciiField clOrdId = new AsciiField();
        private final AsciiField origClOrdId = new AsciiField();

        void reset() {
            symbol.reset();
            securityId.reset();
            securityIdSource.reset();
            clOrdId.reset();
            origClOrdId.reset();
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                      final int offset, final int length) {
            switch (tag) {
                case TAG_SYMBOL -> symbol.set(buffer, offset, length);
                case TAG_SECURITY_ID -> securityId.set(buffer, offset, length);
                case TAG_SECURITY_ID_SOURCE -> securityIdSource.set(buffer, offset, length);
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

        @Override public CharSequence securityId() { return securityId; }

        @Override public CharSequence securityIdSource() { return securityIdSource; }

        @Override public @Nullable OeRequestProblem problem() { return null; }
    }

    /// Decoder and view for `OrderMassCancelRequest (35=q)`.
    static final class MassCancelDecoder extends AbstractAcceptor implements OeMassCancelView {
        private final AsciiField symbol = new AsciiField();
        private final AsciiField securityId = new AsciiField();
        private final AsciiField securityIdSource = new AsciiField();
        private final AsciiField clOrdId = new AsciiField();
        private char massCancelRequestType;

        void reset() {
            symbol.reset();
            securityId.reset();
            securityIdSource.reset();
            clOrdId.reset();
            massCancelRequestType = 0;
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                      final int offset, final int length) {
            switch (tag) {
                case TAG_SYMBOL -> symbol.set(buffer, offset, length);
                case TAG_SECURITY_ID -> securityId.set(buffer, offset, length);
                case TAG_SECURITY_ID_SOURCE -> securityIdSource.set(buffer, offset, length);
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

        @Override public OeMassCancelRequestType massCancelRequestType() {
            return massCancelRequestType == 0 ? OeMassCancelRequestType.MISSING
                    : OeMassCancelRequestType.of(String.valueOf(massCancelRequestType));
        }

        @Override public @Nullable OeRequestProblem problem() { return null; }

        @Override public boolean hasSymbol() { return symbol.present(); }

        @Override public CharSequence symbol() { return symbol; }

        @Override public CharSequence securityId() { return securityId; }

        @Override public CharSequence securityIdSource() { return securityIdSource; }
    }
}
