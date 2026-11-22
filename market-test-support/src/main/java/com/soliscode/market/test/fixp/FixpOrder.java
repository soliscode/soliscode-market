/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fixp;

import java.math.BigDecimal;

import com.soliscode.market.test.fixp.sbe.oe.generated.NewOrderSingleEncoder;
import com.soliscode.market.test.fixp.sbe.oe.generated.OrderCancelReplaceRequestEncoder;

/// The fields of a NewOrderSingle or an OrderCancelReplaceRequest a [FixpTestClient] sends, in the
/// venue's application schema's terms (T-0434): characters with FIX 4.4's values, prices as decimals
/// (sent as mantissas at the exponent -9), quantities in whole units. A field not set is sent null or
/// empty. Mutable, for one request at a time.
public final class FixpOrder {

    /// A quantity or price not given.
    static final long NULL = Long.MIN_VALUE;

    private static final int PRICE_SCALE = 9;

    private String clOrdId = "";
    private String origClOrdId = "";
    private String account = "";
    private String symbol = "";
    private String securityId = "";
    private char securityIdSource;
    private char side;
    private char ordType;
    private char timeInForce;
    private long price = NULL;
    private long stopPx = NULL;
    private long orderQty = NULL;
    private long maxFloor = NULL;
    private long minQty = NULL;
    private String execInst = "";
    private String expireDate = "";
    private String expireTime = "";
    private char handlInst;

    private FixpOrder() { }

    /// A limit order: ClOrdID, Symbol, Side, OrdType `2` (limit), Price and OrderQty.
    ///
    /// @param clOrdId the ClOrdID (11)
    /// @param symbol the Symbol (55)
    /// @param side the Side (54), `1` buy or `2` sell
    /// @param quantity the OrderQty (38)
    /// @param price the Price (44), a decimal
    /// @return the order
    public static FixpOrder limit(final String clOrdId, final String symbol, final char side, final long quantity,
            final String price) {
        return create().clOrdId(clOrdId).symbol(symbol).side(side).ordType('2').orderQty(quantity).price(price);
    }

    /// An order with nothing set.
    ///
    /// @return the order
    public static FixpOrder create() {
        return new FixpOrder();
    }

    /// Sets the ClOrdID (11).
    ///
    /// @param value the ClOrdID
    /// @return this
    public FixpOrder clOrdId(final String value) {
        this.clOrdId = value;
        return this;
    }

    /// Sets the OrigClOrdID (41), read on a replace only.
    ///
    /// @param value the OrigClOrdID
    /// @return this
    public FixpOrder origClOrdId(final String value) {
        this.origClOrdId = value;
        return this;
    }

    /// Sets the Account (1).
    ///
    /// @param value the Account
    /// @return this
    public FixpOrder account(final String value) {
        this.account = value;
        return this;
    }

    /// Sets the Symbol (55).
    ///
    /// @param value the Symbol
    /// @return this
    public FixpOrder symbol(final String value) {
        this.symbol = value;
        return this;
    }

    /// Sets the SecurityID (48) and SecurityIDSource (22).
    ///
    /// @param id the SecurityID
    /// @param source the SecurityIDSource
    /// @return this
    public FixpOrder securityId(final String id, final char source) {
        this.securityId = id;
        this.securityIdSource = source;
        return this;
    }

    /// Sets the Side (54).
    ///
    /// @param value the Side
    /// @return this
    public FixpOrder side(final char value) {
        this.side = value;
        return this;
    }

    /// Sets the OrdType (40).
    ///
    /// @param value the OrdType
    /// @return this
    public FixpOrder ordType(final char value) {
        this.ordType = value;
        return this;
    }

    /// Sets the TimeInForce (59).
    ///
    /// @param value the TimeInForce
    /// @return this
    public FixpOrder timeInForce(final char value) {
        this.timeInForce = value;
        return this;
    }

    /// Sets the Price (44).
    ///
    /// @param value a decimal with at most nine places
    /// @return this
    public FixpOrder price(final String value) {
        this.price = mantissa(value);
        return this;
    }

    /// Sets the StopPx (99).
    ///
    /// @param value a decimal with at most nine places
    /// @return this
    public FixpOrder stopPx(final String value) {
        this.stopPx = mantissa(value);
        return this;
    }

    /// Sets the OrderQty (38).
    ///
    /// @param value the quantity
    /// @return this
    public FixpOrder orderQty(final long value) {
        this.orderQty = value;
        return this;
    }

    /// Sets the MaxFloor (111).
    ///
    /// @param value the quantity
    /// @return this
    public FixpOrder maxFloor(final long value) {
        this.maxFloor = value;
        return this;
    }

    /// Sets the MinQty (110).
    ///
    /// @param value the quantity
    /// @return this
    public FixpOrder minQty(final long value) {
        this.minQty = value;
        return this;
    }

    /// Sets the ExecInst (18): one FIX 4.4 value per character, without spaces.
    ///
    /// @param value the values
    /// @return this
    public FixpOrder execInst(final String value) {
        this.execInst = value;
        return this;
    }

    /// Sets the ExpireDate (432), `YYYYMMDD`.
    ///
    /// @param value the date
    /// @return this
    public FixpOrder expireDate(final String value) {
        this.expireDate = value;
        return this;
    }

    /// Sets the ExpireTime (126), `YYYYMMDD-HH:MM:SS[.sss]`.
    ///
    /// @param value the time
    /// @return this
    public FixpOrder expireTime(final String value) {
        this.expireTime = value;
        return this;
    }

    /// Sets the HandlInst (21).
    ///
    /// @param value the HandlInst
    /// @return this
    public FixpOrder handlInst(final char value) {
        this.handlInst = value;
        return this;
    }

    /// The ClOrdID set.
    ///
    /// @return it, empty if not set
    public String clOrdId() {
        return clOrdId;
    }

    /// Writes the fields into a NewOrderSingle whose block is zeroed.
    ///
    /// @param e the encoder, wrapped
    void encode(final NewOrderSingleEncoder e) {
        e.clOrdId(clOrdId).account(account).symbol(symbol).securityId(securityId)
                .securityIdSource((byte) securityIdSource).side((byte) side).ordType((byte) ordType)
                .timeInForce((byte) timeInForce);
        e.price().mantissa(price);
        e.stopPx().mantissa(stopPx);
        e.orderQty(orderQty).maxFloor(maxFloor).minQty(minQty).execInst(execInst)
                .pegOffsetValue(NewOrderSingleEncoder.pegOffsetValueNullValue());
        e.pegLimitPrice().mantissa(NULL);
        e.expireDate(expireDate).expireTime(expireTime).handlInst((byte) handlInst);
    }

    /// Writes the fields into an OrderCancelReplaceRequest whose block is zeroed.
    ///
    /// @param e the encoder, wrapped
    void encode(final OrderCancelReplaceRequestEncoder e) {
        e.clOrdId(clOrdId).origClOrdId(origClOrdId).orderId(OrderCancelReplaceRequestEncoder.orderIdNullValue())
                .account(account).symbol(symbol).securityId(securityId)
                .securityIdSource((byte) securityIdSource).side((byte) side).ordType((byte) ordType)
                .timeInForce((byte) timeInForce);
        e.price().mantissa(price);
        e.stopPx().mantissa(stopPx);
        e.orderQty(orderQty).maxFloor(maxFloor).minQty(minQty).execInst(execInst)
                .pegOffsetValue(OrderCancelReplaceRequestEncoder.pegOffsetValueNullValue());
        e.pegLimitPrice().mantissa(NULL);
        e.expireDate(expireDate).expireTime(expireTime).handlInst((byte) handlInst);
    }

    /// A decimal price as a mantissa at the exponent -9.
    ///
    /// @param decimal the price
    /// @return its mantissa
    /// @throws ArithmeticException if it has more than nine places
    static long mantissa(final String decimal) {
        return new BigDecimal(decimal).setScale(PRICE_SCALE).unscaledValue().longValueExact();
    }
}
