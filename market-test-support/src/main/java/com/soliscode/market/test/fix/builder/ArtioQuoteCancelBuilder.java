/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix.builder;

import com.soliscode.market.session.artiogen.builder.QuoteCancelEncoder;

/// Artio-native fluent builder for FIX 4.4 `QuoteCancel (35=Z)` messages.
/// Minimum field set used by the system-test suite: `QuoteReqID (131)`.
///
/// T-0131 / T-0136 — RFQ test-harness Artio migration.
public final class ArtioQuoteCancelBuilder {

    /// FIX 4.4 requires QuoteID (117). T-0301: with QuoteCancelType 1 it names the dealer's quote to
    /// withdraw; with 4 (cancel all, the default here) the venue ignores it.
    private String quoteId = "0";
    private String quoteReqId = "";
    private int quoteCancelType = Integer.MIN_VALUE;

    private ArtioQuoteCancelBuilder() { }

    /// Creates a fresh builder.
    /// @return a new builder
    public static ArtioQuoteCancelBuilder create() {
        return new ArtioQuoteCancelBuilder();
    }

    /// `QuoteReqID (131)` — the RFQ session to cancel.
    /// @param value the QuoteReqID
    /// @return this builder
    public ArtioQuoteCancelBuilder quoteReqId(final String value) {
        this.quoteReqId = value;
        return this;
    }

    /// `QuoteID (117)` — the dealer's own quote to withdraw (with QuoteCancelType 1).
    /// @param value the QuoteID
    /// @return this builder
    public ArtioQuoteCancelBuilder quoteId(final String value) {
        this.quoteId = value;
        return this;
    }

    /// `QuoteCancelType (298)`. Optional; venue defaults to per-session cancel.
    /// @param value the QuoteCancelType int
    /// @return this builder
    public ArtioQuoteCancelBuilder quoteCancelType(final int value) {
        this.quoteCancelType = value;
        return this;
    }

    /// Builds the populated `QuoteCancelEncoder`.
    /// @return the populated encoder
    public QuoteCancelEncoder build() {
        QuoteCancelEncoder encoder = new QuoteCancelEncoder();
        encoder.quoteReqID(quoteReqId);
        encoder.quoteID(quoteId);
        // QuoteCancelType (298) is required by FIX 4.4. The venue's
        // translateQuoteCancel ignores it (correlates on QuoteReqID); default
        // to '4' = Cancel all quotes for the QuoteReqID if the caller doesn't
        // pick a value, which matches the QFJ-side loose-field tests' intent.
        encoder.quoteCancelType(quoteCancelType != Integer.MIN_VALUE
                ? quoteCancelType : 4);
        return encoder;
    }
}
