/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.ByteOrder;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeExecInst;
import com.soliscode.market.api.fixoe.spi.OeMassCancelRequestType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelSide;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeOrdType;
import com.soliscode.market.api.fixoe.spi.OePriceType;
import com.soliscode.market.api.fixoe.spi.OeQtyType;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.api.fixoe.spi.OeTimeInForce;
import com.soliscode.market.session.fixoe.OeExecInsts;
import com.soliscode.market.session.fixoe.OeNumericCodes;
import com.soliscode.market.session.fixp.sbe.oe.generated.MessageHeaderDecoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.NewOrderSingleDecoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.OrderCancelReplaceRequestDecoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.OrderCancelRequestDecoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.OrderMassCancelRequestDecoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.PriceNULLDecoder;

/// The inbound application messages of the venue's SBE schema (Feature 042 design §5.2, templates 1
/// to 4) read in place as the order-entry request views (tech design decision 6), and the
/// identifiers a reject echoes (design §4.1).
///
/// **Equality (design §5.3).** Enumerations are FIX 4.4's characters and are mapped to the
/// canonical codes as FIX's own decoder maps their tag values: a digit to its value, any other
/// character to its code, so an unknown value reaches the venue's validation and gets FIX's reject.
/// A character field is absent when 0, a character array when empty, a number when it holds its
/// type's null value. Prices are already at the venue's scale, so the "inexact" rejects cannot arise.
///
/// Thread safety: none; one per request handler, on the acceptor's thread. Nothing is allocated per
/// message: the views and their character sequences are flyweights over the frame.
final class SbeRequestViews {

    /// The NewOrderSingle's template id.
    static final int NEW_ORDER_SINGLE = NewOrderSingleDecoder.TEMPLATE_ID;

    /// The OrderCancelRequest's template id.
    static final int ORDER_CANCEL_REQUEST = OrderCancelRequestDecoder.TEMPLATE_ID;

    /// The OrderCancelReplaceRequest's template id.
    static final int ORDER_CANCEL_REPLACE_REQUEST = OrderCancelReplaceRequestDecoder.TEMPLATE_ID;

    /// The OrderMassCancelRequest's template id.
    static final int ORDER_MASS_CANCEL_REQUEST = OrderMassCancelRequestDecoder.TEMPLATE_ID;

    /// The code of an enumeration byte that is not a printable character.
    static final int INVALID_CODE = -1;

    private static final int BLOCK_OFFSET = Sofh.HEADER_LENGTH + MessageHeaderDecoder.ENCODED_LENGTH;
    private static final int BLOCK_LENGTH_OFFSET =
            Sofh.HEADER_LENGTH + MessageHeaderDecoder.blockLengthEncodingOffset();
    private static final long NULL_PRICE = PriceNULLDecoder.mantissaNullValue();
    private static final long NULL_QTY = NewOrderSingleDecoder.orderQtyNullValue();
    private static final int NULL_INT = NewOrderSingleDecoder.pegOffsetValueNullValue();
    private static final int CL_ORD_ID_LENGTH = NewOrderSingleDecoder.clOrdIdLength();
    private static final int SYMBOL_LENGTH = NewOrderSingleDecoder.symbolLength();
    private static final int SECURITY_ID_LENGTH = NewOrderSingleDecoder.securityIdLength();

    private static final Layout NEW_ORDER = new Layout(NewOrderSingleDecoder.BLOCK_LENGTH,
            NewOrderSingleDecoder.clOrdIdEncodingOffset(), -1, NewOrderSingleDecoder.accountEncodingOffset(),
            NewOrderSingleDecoder.symbolEncodingOffset(), NewOrderSingleDecoder.securityIdEncodingOffset(),
            NewOrderSingleDecoder.securityIdSourceEncodingOffset(), NewOrderSingleDecoder.sideEncodingOffset(),
            NewOrderSingleDecoder.ordTypeEncodingOffset(), NewOrderSingleDecoder.timeInForceEncodingOffset(),
            NewOrderSingleDecoder.priceEncodingOffset(), NewOrderSingleDecoder.stopPxEncodingOffset(),
            NewOrderSingleDecoder.orderQtyEncodingOffset(), NewOrderSingleDecoder.maxFloorEncodingOffset(),
            NewOrderSingleDecoder.minQtyEncodingOffset(), NewOrderSingleDecoder.execInstEncodingOffset(),
            NewOrderSingleDecoder.pegPriceTypeEncodingOffset(), NewOrderSingleDecoder.pegOffsetValueEncodingOffset(),
            NewOrderSingleDecoder.pegLimitPriceEncodingOffset(), NewOrderSingleDecoder.expireDateEncodingOffset(),
            NewOrderSingleDecoder.expireTimeEncodingOffset(), NewOrderSingleDecoder.handlInstEncodingOffset());

    private static final Layout REPLACE = new Layout(OrderCancelReplaceRequestDecoder.BLOCK_LENGTH,
            OrderCancelReplaceRequestDecoder.clOrdIdEncodingOffset(),
            OrderCancelReplaceRequestDecoder.origClOrdIdEncodingOffset(),
            OrderCancelReplaceRequestDecoder.accountEncodingOffset(),
            OrderCancelReplaceRequestDecoder.symbolEncodingOffset(),
            OrderCancelReplaceRequestDecoder.securityIdEncodingOffset(),
            OrderCancelReplaceRequestDecoder.securityIdSourceEncodingOffset(),
            OrderCancelReplaceRequestDecoder.sideEncodingOffset(),
            OrderCancelReplaceRequestDecoder.ordTypeEncodingOffset(),
            OrderCancelReplaceRequestDecoder.timeInForceEncodingOffset(),
            OrderCancelReplaceRequestDecoder.priceEncodingOffset(),
            OrderCancelReplaceRequestDecoder.stopPxEncodingOffset(),
            OrderCancelReplaceRequestDecoder.orderQtyEncodingOffset(),
            OrderCancelReplaceRequestDecoder.maxFloorEncodingOffset(),
            OrderCancelReplaceRequestDecoder.minQtyEncodingOffset(),
            OrderCancelReplaceRequestDecoder.execInstEncodingOffset(),
            OrderCancelReplaceRequestDecoder.pegPriceTypeEncodingOffset(),
            OrderCancelReplaceRequestDecoder.pegOffsetValueEncodingOffset(),
            OrderCancelReplaceRequestDecoder.pegLimitPriceEncodingOffset(),
            OrderCancelReplaceRequestDecoder.expireDateEncodingOffset(),
            OrderCancelReplaceRequestDecoder.expireTimeEncodingOffset(),
            OrderCancelReplaceRequestDecoder.handlInstEncodingOffset());

    private final OrderView order = new OrderView();
    private final CancelView cancel = new CancelView();
    private final MassCancelView massCancel = new MassCancelView();
    private final SbeChars echoClOrdId = new SbeChars();
    private final SbeChars echoOrigClOrdId = new SbeChars();
    private final SbeChars echoSymbol = new SbeChars();
    private int templateId;
    private int echoSide;
    private boolean echoSidePresent;
    private char echoMassCancelRequestType;

    /// Wraps a frame of the application schema, whole (its SOFH included).
    ///
    /// @param templateIdArg its template id
    /// @param buffer holds it
    /// @param frameOffset where it starts
    /// @return [Wrap#UNKNOWN] for a template that is not a request, [Wrap#SHORT] for a block shorter
    ///     than the template's, else [Wrap#OK]
    Wrap wrap(final int templateIdArg, final DirectBuffer buffer, final int frameOffset) {
        int blockLength = buffer.getShort(frameOffset + BLOCK_LENGTH_OFFSET, ByteOrder.LITTLE_ENDIAN) & 0xFFFF;
        int block = frameOffset + BLOCK_OFFSET;
        this.templateId = templateIdArg;
        switch (templateIdArg) {
            case NewOrderSingleDecoder.TEMPLATE_ID -> {
                if (blockLength < NEW_ORDER.blockLength) {
                    return Wrap.SHORT;
                }
                order.wrap(NEW_ORDER, buffer, block);
                echo(buffer, block + NEW_ORDER.clOrdId, -1, block + NEW_ORDER.symbol, order.rawSide(),
                        buffer.getByte(block + NEW_ORDER.side) != 0);
            }
            case OrderCancelReplaceRequestDecoder.TEMPLATE_ID -> {
                if (blockLength < REPLACE.blockLength) {
                    return Wrap.SHORT;
                }
                order.wrap(REPLACE, buffer, block);
                echo(buffer, block + REPLACE.clOrdId, block + REPLACE.origClOrdId, block + REPLACE.symbol,
                        order.rawSide(), buffer.getByte(block + REPLACE.side) != 0);
            }
            case OrderCancelRequestDecoder.TEMPLATE_ID -> {
                if (blockLength < OrderCancelRequestDecoder.BLOCK_LENGTH) {
                    return Wrap.SHORT;
                }
                cancel.wrap(buffer, block);
                echo(buffer, block + OrderCancelRequestDecoder.clOrdIdEncodingOffset(),
                        block + OrderCancelRequestDecoder.origClOrdIdEncodingOffset(),
                        block + OrderCancelRequestDecoder.symbolEncodingOffset(),
                        code(buffer.getByte(block + OrderCancelRequestDecoder.sideEncodingOffset())),
                        buffer.getByte(block + OrderCancelRequestDecoder.sideEncodingOffset()) != 0);
            }
            case OrderMassCancelRequestDecoder.TEMPLATE_ID -> {
                if (blockLength < OrderMassCancelRequestDecoder.BLOCK_LENGTH) {
                    return Wrap.SHORT;
                }
                massCancel.wrap(buffer, block);
                echo(buffer, block + OrderMassCancelRequestDecoder.clOrdIdEncodingOffset(), -1,
                        block + OrderMassCancelRequestDecoder.symbolEncodingOffset(), 0, false);
                echoMassCancelRequestType = massCancel.rawType();
                return Wrap.OK;
            }
            default -> {
                return Wrap.UNKNOWN;
            }
        }
        echoMassCancelRequestType = 0;
        return Wrap.OK;
    }

    /// Returns whether a frame of the application schema is a request whose block is shorter than its
    /// template's: a decoding error, whatever gate it would meet next.
    ///
    /// @param templateId its template id
    /// @param buffer holds it
    /// @param frameOffset where it starts
    /// @return whether it is
    static boolean shortBlock(final int templateId, final DirectBuffer buffer, final int frameOffset) {
        int blockLength = buffer.getShort(frameOffset + BLOCK_LENGTH_OFFSET, ByteOrder.LITTLE_ENDIAN) & 0xFFFF;
        return switch (templateId) {
            case NewOrderSingleDecoder.TEMPLATE_ID -> blockLength < NewOrderSingleDecoder.BLOCK_LENGTH;
            case OrderCancelRequestDecoder.TEMPLATE_ID -> blockLength < OrderCancelRequestDecoder.BLOCK_LENGTH;
            case OrderCancelReplaceRequestDecoder.TEMPLATE_ID ->
                    blockLength < OrderCancelReplaceRequestDecoder.BLOCK_LENGTH;
            case OrderMassCancelRequestDecoder.TEMPLATE_ID -> blockLength < OrderMassCancelRequestDecoder.BLOCK_LENGTH;
            default -> false;
        };
    }

    private void echo(final DirectBuffer buffer, final int clOrdId, final int origClOrdId, final int symbol,
            final int side, final boolean sidePresent) {
        echoClOrdId.wrap(buffer, clOrdId, CL_ORD_ID_LENGTH);
        if (origClOrdId >= 0) {
            echoOrigClOrdId.wrap(buffer, origClOrdId, CL_ORD_ID_LENGTH);
        } else {
            echoOrigClOrdId.wrap(buffer, clOrdId, 0);
        }
        echoSymbol.wrap(buffer, symbol, SYMBOL_LENGTH);
        echoSide = side;
        echoSidePresent = sidePresent;
    }

    /// What [#wrap] found.
    enum Wrap {
        /// A request, wrapped.
        OK,
        /// Not one of the requests (Rule APP-5).
        UNKNOWN,
        /// A request whose block is shorter than its template's: a decoding error.
        SHORT
    }

    /// Returns the template last wrapped.
    ///
    /// @return its id
    int templateId() {
        return templateId;
    }

    /// Returns the new order or cancel/replace last wrapped.
    ///
    /// @return the view
    OeCancelReplaceView order() {
        return order;
    }

    /// Returns the cancel last wrapped.
    ///
    /// @return the view
    OeCancelView cancel() {
        return cancel;
    }

    /// Returns the mass cancel last wrapped.
    ///
    /// @return the view
    OeMassCancelView massCancel() {
        return massCancel;
    }

    /// Returns the request's ClOrdID, for a reject's echo.
    ///
    /// @return it, empty when absent
    CharSequence clOrdId() {
        return echoClOrdId;
    }

    /// Returns the request's OrigClOrdID, for a reject's echo.
    ///
    /// @return it, empty when absent or not carried
    CharSequence origClOrdId() {
        return echoOrigClOrdId;
    }

    /// Returns the request's Symbol, for a reject's echo.
    ///
    /// @return it, empty when absent
    CharSequence symbol() {
        return echoSymbol;
    }

    /// Returns the request's side code, for a reject's echo.
    ///
    /// @return it, 0 when absent or not carried
    int side() {
        return echoSide;
    }

    /// Returns whether the request carried a Side at all (its byte not 0; a `'0'` is present, its
    /// value the validation's to refuse).
    ///
    /// @return whether it did
    boolean hasSide() {
        return echoSidePresent;
    }

    /// Returns a mass cancel's MassCancelRequestType.
    ///
    /// @return it, 0 for another request or when absent
    char massCancelRequestType() {
        return echoMassCancelRequestType;
    }

    /// A FIX 4.4 enumeration's character as the canonical code FIX's decoder gives its tag value: a
    /// digit its value, any other printable character its code, 0 for none. A byte that is not a
    /// printable character is [#INVALID_CODE], which no valid value has, so that the validation
    /// refuses it (a control byte 0x01 must not read as `'1'`).
    static int code(final byte value) {
        if (value >= '0' && value <= '9') {
            return value - '0';
        }
        if (value == 0) {
            return 0;
        }
        return value > ' ' && value < 0x7F ? value : INVALID_CODE;
    }

    /// Where a new order's or a cancel/replace's fields are in its block; `origClOrdId` is -1 on a new
    /// order.
    private record Layout(int blockLength, int clOrdId, int origClOrdId, int account, int symbol, int securityId,
            int securityIdSource, int side, int ordType, int timeInForce, int price, int stopPx, int orderQty,
            int maxFloor, int minQty, int execInst, int pegPriceType, int pegOffset, int pegLimitPrice,
            int expireDate, int expireTime, int handlInst) {
    }

    /// A NewOrderSingle or an OrderCancelReplaceRequest as the order-entry view.
    private static final class OrderView implements OeCancelReplaceView {
        private final SbeChars clOrdId = new SbeChars();
        private final SbeChars origClOrdId = new SbeChars();
        private final SbeChars account = new SbeChars();
        private final SbeChars symbol = new SbeChars();
        private final SbeChars securityId = new SbeChars();
        private final SbeChars securityIdSource = new SbeChars();
        private final SbeChars execInstValues = new SbeChars();
        private final SbeExecInst execInst = new SbeExecInst();
        private final SbeChars expireDate = new SbeChars();
        private final SbeChars expireTime = new SbeChars();
        private boolean execInstRead;
        private int execInstFlags;
        private Layout layout = NEW_ORDER;
        private @Nullable DirectBuffer buffer;
        private int block;

        void wrap(final Layout layoutArg, final DirectBuffer bufferArg, final int blockArg) {
            this.layout = layoutArg;
            this.buffer = bufferArg;
            this.block = blockArg;
            clOrdId.wrap(bufferArg, blockArg + layoutArg.clOrdId, CL_ORD_ID_LENGTH);
            origClOrdId.wrap(bufferArg, blockArg + Math.max(layoutArg.origClOrdId, 0),
                    layoutArg.origClOrdId >= 0 ? CL_ORD_ID_LENGTH : 0);
            account.wrap(bufferArg, blockArg + layoutArg.account, NewOrderSingleDecoder.accountLength());
            symbol.wrap(bufferArg, blockArg + layoutArg.symbol, SYMBOL_LENGTH);
            securityId.wrap(bufferArg, blockArg + layoutArg.securityId, SECURITY_ID_LENGTH);
            securityIdSource.wrap(bufferArg, blockArg + layoutArg.securityIdSource, 1);
            execInstValues.wrap(bufferArg, blockArg + layoutArg.execInst, NewOrderSingleDecoder.execInstLength());
            execInst.wrap(execInstValues);
            execInstRead = false;
            expireDate.wrap(bufferArg, blockArg + layoutArg.expireDate, NewOrderSingleDecoder.expireDateLength());
            expireTime.wrap(bufferArg, blockArg + layoutArg.expireTime, NewOrderSingleDecoder.expireTimeLength());
        }

        private DirectBuffer buffer() {
            DirectBuffer b = buffer;
            if (b == null) {
                throw new IllegalStateException("FIXP: no request wrapped");
            }
            return b;
        }

        private byte charAt(final int field) {
            return buffer().getByte(block + field);
        }

        private long longAt(final int field) {
            return buffer().getLong(block + field, ByteOrder.LITTLE_ENDIAN);
        }

        @Override public CharSequence clOrdId() { return clOrdId; }

        @Override public CharSequence origClOrdId() { return origClOrdId; }

        @Override public boolean hasSymbol() { return symbol.length() > 0; }

        @Override public CharSequence symbol() { return symbol; }

        @Override public CharSequence securityId() { return securityId; }

        @Override public CharSequence securityIdSource() { return securityIdSource; }

        @Override public OeSide side() { return OeNumericCodes.side(rawSide()); }

        @Override public int rawSide() { return code(charAt(layout.side)); }

        @Override public boolean hasOrderType() { return charAt(layout.ordType) != 0; }

        @Override public OeOrdType orderType() { return OeNumericCodes.ordType(rawOrderType()); }

        @Override public int rawOrderType() { return code(charAt(layout.ordType)); }

        @Override public boolean hasHandlInst() { return charAt(layout.handlInst) != 0; }

        @Override public int handlInst() { return code(charAt(layout.handlInst)); }

        @Override public boolean hasTimeInForce() { return charAt(layout.timeInForce) != 0; }

        @Override public OeTimeInForce timeInForce() {
            return hasTimeInForce() ? OeNumericCodes.timeInForce(rawTimeInForce()) : OeTimeInForce.UNKNOWN;
        }

        @Override public int rawTimeInForce() { return code(charAt(layout.timeInForce)); }

        @Override public boolean hasPrice() { return longAt(layout.price) != NULL_PRICE; }

        @Override public long price() { return hasPrice() ? longAt(layout.price) : 0L; }

        @Override public boolean hasStopPx() { return longAt(layout.stopPx) != NULL_PRICE; }

        @Override public long stopPx() { return hasStopPx() ? longAt(layout.stopPx) : 0L; }

        @Override public long orderQty() { return quantity(layout.orderQty); }

        @Override public boolean hasDisplayQty() { return longAt(layout.maxFloor) != NULL_QTY; }

        @Override public long displayQty() { return quantity(layout.maxFloor); }

        @Override public boolean hasMinQty() { return longAt(layout.minQty) != NULL_QTY; }

        @Override public long minQty() { return quantity(layout.minQty); }

        @Override public boolean hasAccount() { return account.length() > 0; }

        @Override public CharSequence account() { return account; }

        @Override public boolean hasExecInst() { return execInstValues.length() > 0; }

        @Override public boolean execInst(final OeExecInst instruction) {
            if (!execInstRead) {
                execInstFlags = OeExecInsts.parse(execInst);
                execInstRead = true;
            }
            return OeExecInsts.has(execInstFlags, instruction);
        }

        @Override public CharSequence rawExecInst() { return execInst; }

        @Override public boolean hasThrottleInst() { return false; }

        @Override public int throttleInst() { return 0; }

        @Override public @Nullable OeRequestProblem problem() { return null; }

        @Override public @Nullable String inexactValue() { return null; }

        @Override public boolean inexactValueTooLarge() { return false; }

        @Override public boolean hasPriceType() { return false; } // T-0482: the schema has no 423

        @Override public OePriceType priceType() { return OePriceType.UNKNOWN; }

        @Override public CharSequence rawPriceType() { return ""; }

        @Override public boolean hasQtyType() { return false; } // T-0483: the schema has no 854

        @Override public OeQtyType qtyType() { return OeQtyType.UNKNOWN; }

        @Override public CharSequence rawQtyType() { return ""; }

        @Override public boolean hasContractMultiplier() { return false; } // T-0483: the schema has no 231

        @Override public CharSequence rawContractMultiplier() { return ""; }

        @Override public int noTradingSessionsCount() { return 0; } // T-0485: the schema has no 386 group

        @Override public CharSequence rawNoTradingSessions() { return ""; }

        @Override public int tradingSessionIdCount() { return 0; }

        @Override public CharSequence rawTradingSessionId() { return ""; }

        @Override public int tradingSessionSubIdCount() { return 0; }

        @Override public CharSequence rawTradingSessionSubId() { return ""; }

        @Override public boolean tradingSessionsInPlace() { return true; }

        @Override public boolean hasPegPriceType() { return charAt(layout.pegPriceType) != 0; }

        @Override public int pegPriceType() { return code(charAt(layout.pegPriceType)); }

        @Override public boolean hasPegOffset() {
            return buffer().getInt(block + layout.pegOffset, ByteOrder.LITTLE_ENDIAN) != NULL_INT;
        }

        @Override public int pegOffset() {
            return hasPegOffset() ? buffer().getInt(block + layout.pegOffset, ByteOrder.LITTLE_ENDIAN) : 0;
        }

        @Override public boolean hasPegLimitPrice() { return longAt(layout.pegLimitPrice) != NULL_PRICE; }

        @Override public long pegLimitPrice() { return hasPegLimitPrice() ? longAt(layout.pegLimitPrice) : 0L; }

        @Override public boolean hasExpireDate() { return expireDate.length() > 0; }

        @Override public CharSequence expireDate() { return expireDate; }

        @Override public boolean hasExpireTime() { return expireTime.length() > 0; }

        @Override public CharSequence expireTime() { return expireTime; }

        private long quantity(final int field) {
            long v = longAt(field);
            return v != NULL_QTY ? v : 0L;
        }
    }

    /// An OrderCancelRequest as the order-entry view.
    private static final class CancelView implements OeCancelView {
        private final SbeChars clOrdId = new SbeChars();
        private final SbeChars origClOrdId = new SbeChars();
        private final SbeChars symbol = new SbeChars();
        private final SbeChars securityId = new SbeChars();
        private final SbeChars securityIdSource = new SbeChars();

        void wrap(final DirectBuffer buffer, final int block) {
            clOrdId.wrap(buffer, block + OrderCancelRequestDecoder.clOrdIdEncodingOffset(), CL_ORD_ID_LENGTH);
            origClOrdId.wrap(buffer, block + OrderCancelRequestDecoder.origClOrdIdEncodingOffset(),
                    CL_ORD_ID_LENGTH);
            symbol.wrap(buffer, block + OrderCancelRequestDecoder.symbolEncodingOffset(), SYMBOL_LENGTH);
            securityId.wrap(buffer, block + OrderCancelRequestDecoder.securityIdEncodingOffset(), SECURITY_ID_LENGTH);
            securityIdSource.wrap(buffer, block + OrderCancelRequestDecoder.securityIdSourceEncodingOffset(), 1);
        }

        @Override public CharSequence clOrdId() { return clOrdId; }

        @Override public CharSequence origClOrdId() { return origClOrdId; }

        @Override public CharSequence symbol() { return symbol; }

        @Override public CharSequence securityId() { return securityId; }

        @Override public CharSequence securityIdSource() { return securityIdSource; }

        @Override public @Nullable OeRequestProblem problem() { return null; }
    }

    /// An OrderMassCancelRequest as the order-entry view.
    private static final class MassCancelView implements OeMassCancelView {
        private final SbeChars clOrdId = new SbeChars();
        private final SbeChars symbol = new SbeChars();
        private final SbeChars securityId = new SbeChars();
        private final SbeChars securityIdSource = new SbeChars();
        private char massCancelRequestType;

        void wrap(final DirectBuffer buffer, final int block) {
            clOrdId.wrap(buffer, block + OrderMassCancelRequestDecoder.clOrdIdEncodingOffset(), CL_ORD_ID_LENGTH);
            symbol.wrap(buffer, block + OrderMassCancelRequestDecoder.symbolEncodingOffset(), SYMBOL_LENGTH);
            securityId.wrap(buffer, block + OrderMassCancelRequestDecoder.securityIdEncodingOffset(),
                    SECURITY_ID_LENGTH);
            securityIdSource.wrap(buffer, block + OrderMassCancelRequestDecoder.securityIdSourceEncodingOffset(), 1);
            massCancelRequestType = (char) (buffer.getByte(block
                    + OrderMassCancelRequestDecoder.massCancelRequestTypeEncodingOffset()) & 0xFF);
        }

        @Override public CharSequence clOrdId() { return clOrdId; }

        char rawType() {
            return massCancelRequestType;
        }

        @Override public OeMassCancelRequestType massCancelRequestType() {
            return massCancelRequestType == 0 ? OeMassCancelRequestType.MISSING
                    : OeMassCancelRequestType.of(String.valueOf(massCancelRequestType));
        }

        @Override public OeMassCancelSide side() { return OeMassCancelSide.ABSENT; } // the template has none

        @Override public @Nullable OeRequestProblem problem() { return null; }

        @Override public boolean hasSymbol() { return symbol.length() > 0; }

        @Override public CharSequence symbol() { return symbol; }

        @Override public CharSequence securityId() { return securityId; }

        @Override public CharSequence securityIdSource() { return securityIdSource; }
    }
}
