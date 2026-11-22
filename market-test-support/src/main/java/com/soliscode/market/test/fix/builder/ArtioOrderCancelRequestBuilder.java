/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix.builder;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.session.artiogen.builder.OrderCancelRequestEncoder;

/// Artio-native fluent builder for FIX 4.4 `OrderCancelRequest (35=F)`
/// messages. API-compatible with {@code OrderCancelRequestBuilder} (the QFJ-backed
/// sibling) so test call sites migrate via a class rename, with
/// `build()` returning an Artio `OrderCancelRequestEncoder` ready for
/// [com.soliscode.market.test.fix.ArtioFixTestClient#send(uk.co.real_logic.artio.builder.Encoder,String)].
///
/// See [ArtioNewOrderSingleBuilder] for the rationale, numeric-encoding
/// strategy, and the FIX 4.4 wire-format notes that apply here too.
public final class ArtioOrderCancelRequestBuilder {

    private static final DateTimeFormatter UTC_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS");

    private String origClOrdId = "";
    private String clOrdId = "";
    private String symbol = "";
    private char side;
    private @Nullable LocalDateTime transactTime;

    private ArtioOrderCancelRequestBuilder() { }

    /// {@return a new builder}
    public static ArtioOrderCancelRequestBuilder create() {
        return new ArtioOrderCancelRequestBuilder();
    }

    /// Sets the `OrigClOrdID` (tag 41).
    ///
    /// @param value the original client order ID
    /// @return this builder for chaining
    public ArtioOrderCancelRequestBuilder origClOrdId(final String value) {
        this.origClOrdId = value;
        return this;
    }

    /// Sets the `ClOrdID` (tag 11) — the cancel's own ClOrdID.
    ///
    /// @param value the cancel's client order ID
    /// @return this builder for chaining
    public ArtioOrderCancelRequestBuilder clOrdId(final String value) {
        this.clOrdId = value;
        return this;
    }

    /// Sets the `Symbol` (tag 55).
    ///
    /// @param value the instrument symbol
    /// @return this builder for chaining
    public ArtioOrderCancelRequestBuilder symbol(final String value) {
        this.symbol = value;
        return this;
    }

    /// Sets the `Side` (tag 54).
    ///
    /// @param value the order side character
    /// @return this builder for chaining
    public ArtioOrderCancelRequestBuilder side(final char value) {
        this.side = value;
        return this;
    }

    /// Sets the `TransactTime` (tag 60). UTC.
    ///
    /// @param value the transaction time
    /// @return this builder for chaining
    public ArtioOrderCancelRequestBuilder transactTime(final LocalDateTime value) {
        this.transactTime = value;
        return this;
    }

    /// Builds the Artio `OrderCancelRequestEncoder`.
    ///
    /// @return an Artio encoder populated with the configured fields
    public OrderCancelRequestEncoder build() {
        final OrderCancelRequestEncoder ocr = new OrderCancelRequestEncoder();
        ocr.origClOrdID(origClOrdId);
        ocr.clOrdID(clOrdId);
        ocr.instrument().symbol(symbol);
        ocr.side(side);

        final LocalDateTime tt = transactTime != null
                ? transactTime
                : LocalDateTime.now(ZoneOffset.UTC);
        ocr.transactTime(UTC_TIMESTAMP.format(tt).getBytes(StandardCharsets.US_ASCII));

        return ocr;
    }
}
