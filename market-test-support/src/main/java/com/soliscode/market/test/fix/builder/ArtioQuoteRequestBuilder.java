/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix.builder;

import com.soliscode.market.session.artiogen.builder.QuoteRequestEncoder;

/// Artio-native fluent builder for FIX 4.4 `QuoteRequest (35=R)` messages
/// covering the minimum field set used by the system-test suite:
/// `QuoteReqID (131)`, the single `NoRelatedSym` group entry with
/// `Symbol (55) / Side (54) / OrderQty (38)`.
///
/// API-compatible with the QFJ-shape so the RFQ system tests can switch to
/// Artio without changing the calling shape.
///
/// T-0131 / T-0136 — RFQ test-harness Artio migration.
public final class ArtioQuoteRequestBuilder {

    private String quoteReqId = "";
    private String symbol = "";
    private char side;
    private long orderQty;
    private int orderQtyScale;
    private int quoteType = -1;

    private ArtioQuoteRequestBuilder() { }

    /// Creates a fresh builder.
    /// @return a new builder
    public static ArtioQuoteRequestBuilder create() {
        return new ArtioQuoteRequestBuilder();
    }

    /// `QuoteReqID (131)`. Required — the venue keys the RFQ on it.
    /// @param value the QuoteReqID
    /// @return this builder
    public ArtioQuoteRequestBuilder quoteReqId(final String value) {
        this.quoteReqId = value;
        return this;
    }

    /// `Symbol (55)` — populated inside the first `NoRelatedSym` entry.
    /// @param value the symbol
    /// @return this builder
    public ArtioQuoteRequestBuilder symbol(final String value) {
        this.symbol = value;
        return this;
    }

    /// `Side (54)` — populated inside the first `NoRelatedSym` entry.
    /// @param value FIX side char (`'1'` Buy, `'2'` Sell)
    /// @return this builder
    public ArtioQuoteRequestBuilder side(final char value) {
        this.side = value;
        return this;
    }

    /// `OrderQty (38)` — populated inside the first `NoRelatedSym` entry's
    /// `OrderQtyData` block. Accepts a whole-number quantity (scale 0).
    /// @param value the quantity
    /// @return this builder
    public ArtioQuoteRequestBuilder orderQty(final long value) {
        this.orderQty = value;
        this.orderQtyScale = 0;
        return this;
    }

    /// `QuoteType (537)` — in the first `NoRelatedSym` entry (T-0342): 0 Indicative, 1 Tradeable.
    /// Not sent unless set.
    /// @param value the QuoteType
    /// @return this builder
    public ArtioQuoteRequestBuilder quoteType(final int value) {
        this.quoteType = value;
        return this;
    }

    /// Builds the populated `QuoteRequestEncoder`.
    /// @return the populated encoder
    public QuoteRequestEncoder build() {
        QuoteRequestEncoder encoder = new QuoteRequestEncoder();
        encoder.quoteReqID(quoteReqId);
        // Artio's relatedSymGroup(int) parameter is the group COUNT (not
        // an index); passing 1 allocates one entry and returns the first
        // encoder. Calling noRelatedSymGroupCounter(1) before this is
        // unnecessary and harmful — it sets the counter to 1 but if
        // relatedSymGroup is then called with 0, the wire emits 146=0.
        QuoteRequestEncoder.RelatedSymGroupEncoder group = encoder.relatedSymGroup(1);
        group.instrument().symbol(symbol);
        if (side != 0) {
            group.side(side);
        }
        group.orderQtyData().orderQty(orderQty, orderQtyScale);
        if (quoteType >= 0) {
            group.quoteType(quoteType);
        }
        return encoder;
    }
}
