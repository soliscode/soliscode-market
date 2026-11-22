/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix.builder;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.session.artiogen.builder.OrderCancelReplaceRequestEncoder;

/// Artio-native fluent builder for FIX 4.4 `OrderCancelReplaceRequest (35=G)`
/// messages. API-compatible with {@code OrderCancelReplaceRequestBuilder} (the
/// QFJ-backed sibling) so test call sites migrate via a class rename, with
/// `build()` returning an Artio `OrderCancelReplaceRequestEncoder` ready for
/// [com.soliscode.market.test.fix.ArtioFixTestClient#send(uk.co.real_logic.artio.builder.Encoder,String)].
///
/// See [ArtioNewOrderSingleBuilder] for the rationale, numeric-encoding
/// strategy (`BigDecimal` → `(mantissa, scale)`), and the FIX 4.4 wire-format
/// notes that apply here too.
public final class ArtioOrderCancelReplaceRequestBuilder {

    private static final DateTimeFormatter UTC_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS");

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

    private ArtioOrderCancelReplaceRequestBuilder() { }

    /// {@return a new builder}
    public static ArtioOrderCancelReplaceRequestBuilder create() {
        return new ArtioOrderCancelReplaceRequestBuilder();
    }

    /// Sets the `OrigClOrdID` (tag 41).
    ///
    /// @param value the original client order ID
    /// @return this builder for chaining
    public ArtioOrderCancelReplaceRequestBuilder origClOrdId(final String value) {
        this.origClOrdId = value;
        return this;
    }

    /// Sets the `ClOrdID` (tag 11) — the replace's own ClOrdID.
    ///
    /// @param value the replace's client order ID
    /// @return this builder for chaining
    public ArtioOrderCancelReplaceRequestBuilder clOrdId(final String value) {
        this.clOrdId = value;
        return this;
    }

    /// Sets the `Symbol` (tag 55).
    ///
    /// @param value the instrument symbol
    /// @return this builder for chaining
    public ArtioOrderCancelReplaceRequestBuilder symbol(final String value) {
        this.symbol = value;
        return this;
    }

    /// Sets the `Side` (tag 54).
    ///
    /// @param value the order side character
    /// @return this builder for chaining
    public ArtioOrderCancelReplaceRequestBuilder side(final char value) {
        this.side = value;
        return this;
    }

    /// Sets the `OrdType` (tag 40).
    ///
    /// @param value the order type character
    /// @return this builder for chaining
    public ArtioOrderCancelReplaceRequestBuilder orderType(final char value) {
        this.orderType = value;
        return this;
    }

    /// Sets the `OrderQty` (tag 38).
    ///
    /// @param value the new order quantity
    /// @return this builder for chaining
    public ArtioOrderCancelReplaceRequestBuilder quantity(final BigDecimal value) {
        this.quantity = value;
        return this;
    }

    /// Sets the `Price` (tag 44).
    ///
    /// @param value the new limit price
    /// @return this builder for chaining
    public ArtioOrderCancelReplaceRequestBuilder price(final BigDecimal value) {
        this.price = value;
        return this;
    }

    /// Sets the `TimeInForce` (tag 59).
    ///
    /// @param value the time-in-force character
    /// @return this builder for chaining
    public ArtioOrderCancelReplaceRequestBuilder timeInForce(final char value) {
        this.timeInForce = value;
        return this;
    }

    /// Sets the `TransactTime` (tag 60). UTC.
    ///
    /// @param value the transaction time
    /// @return this builder for chaining
    public ArtioOrderCancelReplaceRequestBuilder transactTime(final LocalDateTime value) {
        this.transactTime = value;
        return this;
    }

    /// Sets the `ExecInst` (tag 18).
    ///
    /// @param value the FIX `ExecInst` wire string
    /// @return this builder for chaining
    public ArtioOrderCancelReplaceRequestBuilder execInst(final String value) {
        this.execInst = value;
        return this;
    }

    /// Builds the Artio `OrderCancelReplaceRequestEncoder`.
    ///
    /// @return an Artio encoder populated with the configured fields
    public OrderCancelReplaceRequestEncoder build() {
        final OrderCancelReplaceRequestEncoder ocrr = new OrderCancelReplaceRequestEncoder();
        ocrr.origClOrdID(origClOrdId);
        ocrr.clOrdID(clOrdId);
        ocrr.instrument().symbol(symbol);
        ocrr.side(side);
        ocrr.ordType(orderType);
        ocrr.orderQtyData().orderQty(quantity.unscaledValue().longValueExact(), quantity.scale());
        ocrr.timeInForce(timeInForce);

        if (price != null) {
            ocrr.price(price.unscaledValue().longValueExact(), price.scale());
        }
        if (execInst != null) {
            ocrr.execInst(execInst);
        }

        final LocalDateTime tt = transactTime != null
                ? transactTime
                : LocalDateTime.now(ZoneOffset.UTC);
        ocrr.transactTime(UTC_TIMESTAMP.format(tt).getBytes(StandardCharsets.US_ASCII));

        return ocrr;
    }
}
