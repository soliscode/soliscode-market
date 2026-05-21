package com.soliscode.market.test.fix.builder;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

import org.jspecify.annotations.Nullable;

import quickfix.field.ClOrdID;
import quickfix.field.OrigClOrdID;
import quickfix.field.Side;
import quickfix.field.Symbol;
import quickfix.field.TransactTime;
import quickfix.fix44.OrderCancelRequest;

/// Fluent builder for FIX 4.4 OrderCancelRequest (35=F) messages.
public final class OrderCancelRequestBuilder {

    private String origClOrdId = "";
    private String clOrdId = "";
    private String symbol = "";
    private char side;
    private @Nullable LocalDateTime transactTime;

    private OrderCancelRequestBuilder() {}

    /// Creates a new builder instance.
    ///
    /// @return a new builder
    public static OrderCancelRequestBuilder create() {
        return new OrderCancelRequestBuilder();
    }

    /// Sets the OrigClOrdID (tag 41).
    ///
    /// @param value the original client order ID
    /// @return this builder for chaining
    public OrderCancelRequestBuilder origClOrdId(final String value) {
        this.origClOrdId = value;
        return this;
    }

    /// Sets the ClOrdID (tag 11).
    ///
    /// @param value the new client order ID for the cancel
    /// @return this builder for chaining
    public OrderCancelRequestBuilder clOrdId(final String value) {
        this.clOrdId = value;
        return this;
    }

    /// Sets the Symbol (tag 55).
    ///
    /// @param value the instrument symbol
    /// @return this builder for chaining
    public OrderCancelRequestBuilder symbol(final String value) {
        this.symbol = value;
        return this;
    }

    /// Sets the Side (tag 54).
    ///
    /// @param value the order side character
    /// @return this builder for chaining
    public OrderCancelRequestBuilder side(final char value) {
        this.side = value;
        return this;
    }

    /// Sets the TransactTime (tag 60).
    ///
    /// @param value the transaction time
    /// @return this builder for chaining
    public OrderCancelRequestBuilder transactTime(final LocalDateTime value) {
        this.transactTime = value;
        return this;
    }

    /// Builds the OrderCancelRequest FIX message.
    ///
    /// @return a well-formed OrderCancelRequest message
    public OrderCancelRequest build() {
        OrderCancelRequest ocr = new OrderCancelRequest();
        ocr.set(new OrigClOrdID(origClOrdId));
        ocr.set(new ClOrdID(clOrdId));
        ocr.set(new Symbol(symbol));
        ocr.set(new Side(side));

        LocalDateTime tt = transactTime != null
            ? transactTime
            : LocalDateTime.now(ZoneOffset.UTC);
        ocr.set(new TransactTime(tt));

        return ocr;
    }
}
