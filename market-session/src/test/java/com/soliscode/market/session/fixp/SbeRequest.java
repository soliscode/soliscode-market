/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.charset.StandardCharsets;

import org.agrona.concurrent.UnsafeBuffer;

import com.soliscode.market.session.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.market.session.artiogen.builder.OrderCancelReplaceRequestEncoder;
import com.soliscode.market.session.artiogen.builder.OrderCancelRequestEncoder;
import com.soliscode.market.session.artiogen.builder.OrderMassCancelRequestEncoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.MessageHeaderEncoder;

/// One order-entry request, written once and rendered both as the FIX 4.4 message the FIX path takes
/// and as the venue's SBE frame (Feature 042 design §5.2), for the parity tests (TST-2). Prices are
/// at the venue's scale (10^-9); a field set to its "absent" value is left out of the FIX message
/// and written as its null value in SBE.
final class SbeRequest {

    static final long NONE = Long.MIN_VALUE;
    private static final byte[] TRANSACT_TIME = "20260101-00:00:00.000".getBytes(StandardCharsets.US_ASCII);

    String clOrdId = "C1";
    String origClOrdId = "";
    String symbol = "AAPL";
    String securityId = "";
    char securityIdSource;
    char side = '1';
    char ordType = '2';
    char timeInForce;
    long price = 10_000_000_000L;
    long stopPx = NONE;
    long orderQty = 100;
    long maxFloor = NONE;
    long minQty = NONE;
    String execInst = "";
    int pegPriceType;
    int pegOffset = Integer.MIN_VALUE;
    long pegLimitPrice = NONE;
    String expireDate = "";
    String expireTime = "";
    char handlInst = '1';
    String account = "";
    char massCancelRequestType = '7';

    SbeRequest clOrdId(final String value) {
        clOrdId = value;
        return this;
    }

    SbeRequest origClOrdId(final String value) {
        origClOrdId = value;
        return this;
    }

    SbeRequest symbol(final String value) {
        symbol = value;
        return this;
    }

    // --- FIX ---

    NewOrderSingleEncoder fixNewOrder() {
        NewOrderSingleEncoder e = new NewOrderSingleEncoder();
        e.clOrdID(clOrdId);
        if (handlInst != 0) {
            e.handlInst(handlInst);
        }
        if (!symbol.isEmpty()) {
            e.instrument().symbol(symbol);
        }
        if (!securityId.isEmpty()) {
            e.instrument().securityID(securityId);
        }
        if (securityIdSource != 0) {
            e.instrument().securityIDSource(String.valueOf(securityIdSource));
        }
        e.side(side);
        e.ordType(ordType);
        if (timeInForce != 0) {
            e.timeInForce(timeInForce);
        }
        if (price != NONE) {
            e.price(price, 9);
        }
        if (stopPx != NONE) {
            e.stopPx(stopPx, 9);
        }
        e.orderQtyData().orderQty(orderQty, 0);
        fixOptions(e);
        e.transactTime(TRANSACT_TIME);
        return e;
    }

    private void fixOptions(final NewOrderSingleEncoder e) {
        if (maxFloor != NONE) {
            e.maxFloor(maxFloor, 0);
        }
        if (minQty != NONE) {
            e.minQty(minQty, 0);
        }
        if (!execInst.isEmpty()) {
            e.execInst(String.join(" ", execInst.split("")));
        }
        if (pegOffset != Integer.MIN_VALUE) {
            e.pegInstructions().pegOffsetValue(pegOffset, 0);
        }
        if (pegPriceType != 0) {
            e.pegPriceType(pegPriceType);
        }
        if (pegLimitPrice != NONE) {
            e.pegLimitPrice(pegLimitPrice, 9);
        }
        fixExpiry(e);
    }

    private void fixExpiry(final NewOrderSingleEncoder e) {
        if (!expireDate.isEmpty()) {
            e.expireDate(expireDate.getBytes(StandardCharsets.US_ASCII));
        }
        if (!expireTime.isEmpty()) {
            e.expireTime(expireTime.getBytes(StandardCharsets.US_ASCII));
        }
        if (!account.isEmpty()) {
            e.account(account);
        }
    }

    OrderCancelReplaceRequestEncoder fixReplace() {
        OrderCancelReplaceRequestEncoder e = new OrderCancelReplaceRequestEncoder();
        e.clOrdID(clOrdId);
        e.origClOrdID(origClOrdId);
        if (handlInst != 0) {
            e.handlInst(handlInst);
        }
        if (!symbol.isEmpty()) {
            e.instrument().symbol(symbol);
        }
        e.side(side);
        e.ordType(ordType);
        if (timeInForce != 0) {
            e.timeInForce(timeInForce);
        }
        if (price != NONE) {
            e.price(price, 9);
        }
        e.orderQtyData().orderQty(orderQty, 0);
        if (!account.isEmpty()) {
            e.account(account);
        }
        e.transactTime(TRANSACT_TIME);
        return e;
    }

    OrderCancelRequestEncoder fixCancel() {
        OrderCancelRequestEncoder e = new OrderCancelRequestEncoder();
        e.clOrdID(clOrdId);
        e.origClOrdID(origClOrdId);
        if (!symbol.isEmpty()) {
            e.instrument().symbol(symbol);
        }
        if (!securityId.isEmpty()) {
            e.instrument().securityID(securityId);
        }
        if (securityIdSource != 0) {
            e.instrument().securityIDSource(String.valueOf(securityIdSource));
        }
        e.side(side);
        e.transactTime(TRANSACT_TIME);
        return e;
    }

    OrderMassCancelRequestEncoder fixMassCancel() {
        OrderMassCancelRequestEncoder e = new OrderMassCancelRequestEncoder();
        e.clOrdID(clOrdId);
        e.massCancelRequestType(massCancelRequestType);
        if (!symbol.isEmpty()) {
            e.instrument().symbol(symbol);
        }
        if (!securityId.isEmpty()) {
            e.instrument().securityID(securityId);
        }
        if (securityIdSource != 0) {
            e.instrument().securityIDSource(String.valueOf(securityIdSource));
        }
        e.transactTime(TRANSACT_TIME);
        return e;
    }

    // --- SBE ---

    /// The frame of template 1 (`replace` false) or 3, at offset 0 of `buffer`.
    int sbeOrder(final UnsafeBuffer buffer, final boolean replace) {
        MessageHeaderEncoder header = new MessageHeaderEncoder();
        if (replace) {
            var e = new com.soliscode.market.session.fixp.sbe.oe.generated.OrderCancelReplaceRequestEncoder()
                    .wrapAndApplyHeader(buffer, Sofh.HEADER_LENGTH, header);
            e.clOrdId(clOrdId).origClOrdId(origClOrdId).orderId(
                    com.soliscode.market.session.fixp.sbe.oe.generated.OrderCancelReplaceRequestEncoder
                            .orderIdNullValue());
            e.account(account).symbol(symbol).securityId(securityId).securityIdSource((byte) securityIdSource)
                    .side((byte) side).ordType((byte) ordType).timeInForce((byte) timeInForce);
            e.price().mantissa(price);
            e.stopPx().mantissa(stopPx);
            e.orderQty(orderQty).maxFloor(maxFloor).minQty(minQty).execInst(execInst)
                    .pegPriceType(pegType()).pegOffsetValue(pegOffset);
            e.pegLimitPrice().mantissa(pegLimitPrice);
            e.expireDate(expireDate).expireTime(expireTime).handlInst((byte) handlInst);
            return frame(buffer, e.limit());
        }
        var e = new com.soliscode.market.session.fixp.sbe.oe.generated.NewOrderSingleEncoder()
                .wrapAndApplyHeader(buffer, Sofh.HEADER_LENGTH, header);
        e.clOrdId(clOrdId).account(account).symbol(symbol).securityId(securityId)
                .securityIdSource((byte) securityIdSource).side((byte) side).ordType((byte) ordType)
                .timeInForce((byte) timeInForce);
        e.price().mantissa(price);
        e.stopPx().mantissa(stopPx);
        e.orderQty(orderQty).maxFloor(maxFloor).minQty(minQty).execInst(execInst).pegPriceType(pegType())
                .pegOffsetValue(pegOffset);
        e.pegLimitPrice().mantissa(pegLimitPrice);
        e.expireDate(expireDate).expireTime(expireTime).handlInst((byte) handlInst);
        return frame(buffer, e.limit());
    }

    /// The frame of template 2.
    int sbeCancel(final UnsafeBuffer buffer) {
        var e = new com.soliscode.market.session.fixp.sbe.oe.generated.OrderCancelRequestEncoder()
                .wrapAndApplyHeader(buffer, Sofh.HEADER_LENGTH, new MessageHeaderEncoder());
        e.clOrdId(clOrdId).origClOrdId(origClOrdId)
                .orderId(
                        com.soliscode.market.session.fixp.sbe.oe.generated.OrderCancelRequestEncoder.orderIdNullValue())
                .symbol(symbol).securityId(securityId).securityIdSource((byte) securityIdSource).side((byte) side);
        return frame(buffer, e.limit());
    }

    /// The frame of template 4.
    int sbeMassCancel(final UnsafeBuffer buffer) {
        var e = new com.soliscode.market.session.fixp.sbe.oe.generated.OrderMassCancelRequestEncoder()
                .wrapAndApplyHeader(buffer, Sofh.HEADER_LENGTH, new MessageHeaderEncoder());
        e.clOrdId(clOrdId).massCancelRequestType((byte) massCancelRequestType).symbol(symbol).securityId(securityId)
                .securityIdSource((byte) securityIdSource);
        return frame(buffer, e.limit());
    }

    /// The whole frame as bytes, for a test client to send.
    static byte[] bytes(final UnsafeBuffer buffer, final int length) {
        byte[] copy = new byte[length];
        buffer.getBytes(0, copy);
        return copy;
    }

    private byte pegType() {
        return pegPriceType == 0 ? 0 : (byte) ('0' + pegPriceType);
    }

    private static int frame(final UnsafeBuffer buffer, final int limit) {
        Sofh.write(buffer, 0, limit);
        return limit;
    }

    @Override
    public String toString() {
        return clOrdId + " " + symbol + " side " + side + " type " + ordType + " tif " + (int) timeInForce;
    }
}
