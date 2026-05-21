package com.soliscode.market.test.fix.builder;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import org.jspecify.annotations.Nullable;

import quickfix.field.ClOrdID;
import quickfix.field.ExecInst;
import quickfix.field.OrdType;
import quickfix.field.OrderQty;
import quickfix.field.OrigClOrdID;
import quickfix.field.Price;
import quickfix.field.Side;
import quickfix.field.Symbol;
import quickfix.field.TimeInForce;
import quickfix.field.TransactTime;
import quickfix.fix44.OrderCancelReplaceRequest;

/// Fluent builder for FIX 4.4 OrderCancelReplaceRequest (35=G) messages.
public final class OrderCancelReplaceRequestBuilder {

    private String origClOrdId = "";
    private String clOrdId = "";
    private String symbol = "";
    private char side;
    private char orderType;
    private BigDecimal quantity = BigDecimal.ZERO;
    private @Nullable BigDecimal price;
    private char timeInForce = '0'; // Day
    private @Nullable LocalDateTime transactTime;
    private @Nullable String execInst;

    private OrderCancelReplaceRequestBuilder() {}

    /// Creates a new builder instance.
    ///
    /// @return a new builder
    public static OrderCancelReplaceRequestBuilder create() {
        return new OrderCancelReplaceRequestBuilder();
    }

    /// Sets the OrigClOrdID (tag 41).
    ///
    /// @param value the original client order ID
    /// @return this builder for chaining
    public OrderCancelReplaceRequestBuilder origClOrdId(final String value) {
        this.origClOrdId = value;
        return this;
    }

    /// Sets the ClOrdID (tag 11).
    ///
    /// @param value the new client order ID
    /// @return this builder for chaining
    public OrderCancelReplaceRequestBuilder clOrdId(final String value) {
        this.clOrdId = value;
        return this;
    }

    /// Sets the Symbol (tag 55).
    ///
    /// @param value the instrument symbol
    /// @return this builder for chaining
    public OrderCancelReplaceRequestBuilder symbol(final String value) {
        this.symbol = value;
        return this;
    }

    /// Sets the Side (tag 54).
    ///
    /// @param value the order side character
    /// @return this builder for chaining
    public OrderCancelReplaceRequestBuilder side(final char value) {
        this.side = value;
        return this;
    }

    /// Sets the OrdType (tag 40).
    ///
    /// @param value the order type character
    /// @return this builder for chaining
    public OrderCancelReplaceRequestBuilder orderType(final char value) {
        this.orderType = value;
        return this;
    }

    /// Sets the OrderQty (tag 38).
    ///
    /// @param value the order quantity
    /// @return this builder for chaining
    public OrderCancelReplaceRequestBuilder quantity(final BigDecimal value) {
        this.quantity = value;
        return this;
    }

    /// Sets the Price (tag 44).
    ///
    /// @param value the limit price
    /// @return this builder for chaining
    public OrderCancelReplaceRequestBuilder price(final BigDecimal value) {
        this.price = value;
        return this;
    }

    /// Sets the TimeInForce (tag 59).
    ///
    /// @param value the time-in-force character
    /// @return this builder for chaining
    public OrderCancelReplaceRequestBuilder timeInForce(final char value) {
        this.timeInForce = value;
        return this;
    }

    /// Sets the TransactTime (tag 60).
    ///
    /// @param value the transaction time
    /// @return this builder for chaining
    public OrderCancelReplaceRequestBuilder transactTime(final LocalDateTime value) {
        this.transactTime = value;
        return this;
    }

    /// Sets the ExecInst (tag 18) — space-delimited list of single-character flags.
    ///
    /// @param value the FIX ExecInst wire string
    /// @return this builder for chaining
    public OrderCancelReplaceRequestBuilder execInst(final String value) {
        this.execInst = value;
        return this;
    }

    /// Builds the OrderCancelReplaceRequest FIX message.
    ///
    /// @return a well-formed OrderCancelReplaceRequest message
    public OrderCancelReplaceRequest build() {
        OrderCancelReplaceRequest ocrr = new OrderCancelReplaceRequest();
        ocrr.set(new OrigClOrdID(origClOrdId));
        ocrr.set(new ClOrdID(clOrdId));
        ocrr.set(new Symbol(symbol));
        ocrr.set(new Side(side));
        ocrr.set(new OrdType(orderType));
        ocrr.set(new OrderQty(quantity.doubleValue()));
        ocrr.set(new TimeInForce(timeInForce));

        if (price != null) {
            ocrr.set(new Price(price.doubleValue()));
        }
        if (execInst != null) {
            ocrr.set(new ExecInst(execInst));
        }

        LocalDateTime tt = transactTime != null
            ? transactTime
            : LocalDateTime.now(ZoneOffset.UTC);
        ocrr.set(new TransactTime(tt));

        return ocrr;
    }
}
