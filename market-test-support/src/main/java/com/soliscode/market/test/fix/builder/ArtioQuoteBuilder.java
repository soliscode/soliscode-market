/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix.builder;

import java.math.BigDecimal;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.session.artiogen.builder.QuoteEncoder;

/// Artio-native fluent builder for FIX 4.4 `Quote (35=S)` messages.
///
/// T-0131 / T-0136 — RFQ test-harness Artio migration.
public final class ArtioQuoteBuilder {

    private String quoteReqId = "";
    private String quoteId = "";
    private String symbol = "";
    private @Nullable BigDecimal bidPx;
    private @Nullable BigDecimal offerPx;
    private @Nullable BigDecimal orderQty;
    private int quoteType = Integer.MIN_VALUE;

    private ArtioQuoteBuilder() { }

    /// Creates a fresh builder.
    /// @return a new builder
    public static ArtioQuoteBuilder create() {
        return new ArtioQuoteBuilder();
    }

    /// `QuoteReqID (131)` — echoed back from the broadcast QuoteRequest.
    /// @param value the QuoteReqID
    /// @return this builder
    public ArtioQuoteBuilder quoteReqId(final String value) {
        this.quoteReqId = value;
        return this;
    }

    /// `QuoteID (117)` — dealer-chosen unique quote identifier.
    /// @param value the QuoteID
    /// @return this builder
    public ArtioQuoteBuilder quoteId(final String value) {
        this.quoteId = value;
        return this;
    }

    /// `Symbol (55)` via `Instrument` block.
    /// @param value the symbol
    /// @return this builder
    public ArtioQuoteBuilder symbol(final String value) {
        this.symbol = value;
        return this;
    }

    /// `BidPx (132)` — dealer's bid price.
    /// @param value the bid price
    /// @return this builder
    public ArtioQuoteBuilder bidPx(final String value) {
        this.bidPx = new BigDecimal(value);
        return this;
    }

    /// `OfferPx (133)` — dealer's offer price.
    /// @param value the offer price
    /// @return this builder
    public ArtioQuoteBuilder offerPx(final String value) {
        this.offerPx = new BigDecimal(value);
        return this;
    }

    /// `OrderQty (38)` via `OrderQtyData` block (whole-number / scale 0).
    /// @param value the quoted quantity
    /// @return this builder
    public ArtioQuoteBuilder orderQty(final long value) {
        this.orderQty = BigDecimal.valueOf(value);
        return this;
    }

    /// `QuoteType (537)`. Use `1` for TRADEABLE.
    /// @param value the QuoteType int
    /// @return this builder
    public ArtioQuoteBuilder quoteType(final int value) {
        this.quoteType = value;
        return this;
    }

    /// Builds the Artio `QuoteEncoder`.
    /// @return the populated encoder
    public QuoteEncoder build() {
        QuoteEncoder encoder = new QuoteEncoder();
        encoder.quoteReqID(quoteReqId);
        encoder.quoteID(quoteId);
        encoder.instrument().symbol(symbol);
        if (bidPx != null) {
            encoder.bidPx(bidPx.unscaledValue().longValueExact(), bidPx.scale());
        }
        if (offerPx != null) {
            encoder.offerPx(offerPx.unscaledValue().longValueExact(), offerPx.scale());
        }
        if (orderQty != null) {
            encoder.orderQtyData().orderQty(
                    orderQty.unscaledValue().longValueExact(), orderQty.scale());
        }
        if (quoteType != Integer.MIN_VALUE) {
            encoder.quoteType(quoteType);
        }
        return encoder;
    }
}
