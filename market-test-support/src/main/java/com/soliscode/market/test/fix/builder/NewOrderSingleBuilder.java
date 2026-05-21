package com.soliscode.market.test.fix.builder;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import org.jspecify.annotations.Nullable;

import quickfix.field.ClOrdID;
import quickfix.field.ExecInst;
import quickfix.field.OrdType;
import quickfix.field.OrderQty;
import quickfix.field.Price;
import quickfix.field.Side;
import quickfix.field.StopPx;
import quickfix.field.Symbol;
import quickfix.field.TimeInForce;
import quickfix.field.TransactTime;
import quickfix.fix44.NewOrderSingle;

/// Fluent builder for FIX 4.4 NewOrderSingle (35=D) messages.
///
/// Test code supplies only the fields specific to the scenario.
/// Required fields that are not set will cause QuickFIX/J validation
/// failures, catching omissions early.
public final class NewOrderSingleBuilder {

    private String clOrdId = "";
    private String symbol = "";
    private char side;
    private char orderType;
    private BigDecimal quantity = BigDecimal.ZERO;
    private @Nullable BigDecimal price;
    private @Nullable BigDecimal stopPx;
    private char timeInForce = '0'; // Day
    private @Nullable LocalDateTime transactTime;
    private @Nullable String execInst;

    private NewOrderSingleBuilder() {}

    /// Creates a new builder instance.
    ///
    /// @return a new builder
    public static NewOrderSingleBuilder create() {
        return new NewOrderSingleBuilder();
    }

    /// Sets the ClOrdID (tag 11).
    ///
    /// @param value the client order ID
    /// @return this builder for chaining
    public NewOrderSingleBuilder clOrdId(final String value) {
        this.clOrdId = value;
        return this;
    }

    /// Sets the Symbol (tag 55).
    ///
    /// @param value the instrument symbol
    /// @return this builder for chaining
    public NewOrderSingleBuilder symbol(final String value) {
        this.symbol = value;
        return this;
    }

    /// Sets the Side (tag 54).
    ///
    /// @param value the order side character
    /// @return this builder for chaining
    public NewOrderSingleBuilder side(final char value) {
        this.side = value;
        return this;
    }

    /// Sets the OrdType (tag 40).
    ///
    /// @param value the order type character
    /// @return this builder for chaining
    public NewOrderSingleBuilder orderType(final char value) {
        this.orderType = value;
        return this;
    }

    /// Sets the OrderQty (tag 38) from a BigDecimal.
    ///
    /// @param value the order quantity
    /// @return this builder for chaining
    public NewOrderSingleBuilder quantity(final BigDecimal value) {
        this.quantity = value;
        return this;
    }

    /// Sets the OrderQty (tag 38) from a string.
    ///
    /// @param value the order quantity as a decimal string
    /// @return this builder for chaining
    public NewOrderSingleBuilder quantity(final String value) {
        this.quantity = new BigDecimal(value);
        return this;
    }

    /// Sets the Price (tag 44) from a BigDecimal.
    ///
    /// @param value the limit price
    /// @return this builder for chaining
    public NewOrderSingleBuilder price(final BigDecimal value) {
        this.price = value;
        return this;
    }

    /// Sets the Price (tag 44) from a string.
    ///
    /// @param value the limit price as a decimal string
    /// @return this builder for chaining
    public NewOrderSingleBuilder price(final String value) {
        this.price = new BigDecimal(value);
        return this;
    }

    /// Sets the StopPx (tag 99).
    ///
    /// @param value the stop price
    /// @return this builder for chaining
    public NewOrderSingleBuilder stopPx(final BigDecimal value) {
        this.stopPx = value;
        return this;
    }

    /// Sets the TimeInForce (tag 59).
    ///
    /// @param value the time-in-force character
    /// @return this builder for chaining
    public NewOrderSingleBuilder timeInForce(final char value) {
        this.timeInForce = value;
        return this;
    }

    /// Sets the TransactTime (tag 60).
    ///
    /// @param value the transaction time
    /// @return this builder for chaining
    public NewOrderSingleBuilder transactTime(final LocalDateTime value) {
        this.transactTime = value;
        return this;
    }

    /// Sets the ExecInst (tag 18) — space-delimited list of single-character flags.
    ///
    /// @param value the FIX ExecInst wire string
    /// @return this builder for chaining
    public NewOrderSingleBuilder execInst(final String value) {
        this.execInst = value;
        return this;
    }

    /// Builds the NewOrderSingle FIX message.
    ///
    /// @return a well-formed NewOrderSingle message
    public NewOrderSingle build() {
        NewOrderSingle nos = new NewOrderSingle();
        nos.set(new ClOrdID(clOrdId));
        nos.set(new Symbol(symbol));
        nos.set(new Side(side));
        nos.set(new OrdType(orderType));
        nos.set(new OrderQty(quantity.doubleValue()));
        nos.set(new TimeInForce(timeInForce));

        if (price != null) {
            nos.set(new Price(price.doubleValue()));
        }
        if (stopPx != null) {
            nos.set(new StopPx(stopPx.doubleValue()));
        }
        if (execInst != null) {
            nos.set(new ExecInst(execInst));
        }

        LocalDateTime tt = transactTime != null
            ? transactTime
            : LocalDateTime.now(ZoneOffset.UTC);
        nos.set(new TransactTime(tt));

        return nos;
    }
}
