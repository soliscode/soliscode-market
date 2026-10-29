package com.soliscode.market.test.fix.builder;

import java.util.UUID;

import com.soliscode.market.session.artiogen.builder.QuoteResponseEncoder;

/// Artio-native fluent builder for FIX 4.4 `QuoteResponse (35=AJ)` —
/// the requester's hit/lift of a winning quote.
///
/// `QuoteResponse` per the FIX 4.4 spec requires `QuoteRespID (693)` but
/// does NOT define `QuoteReqID (131)`. Our venue's
/// `ArtioFixTranslator.translateQuoteResponse` reads tag 131 as the
/// authoritative RFQ-correlation key (matching the QFJ-side tests'
/// wire shape); we therefore extend the local `FIX44.xml` dictionary
/// to add `QuoteReqID` to `QuoteResponse` so the Artio strict encoder
/// can stamp it.
///
/// T-0131 / T-0136 — RFQ test-harness Artio migration.
public final class ArtioQuoteResponseBuilder {

    /// T-0301: a QuoteRespID (693) is the requester's own id and may not be reused by its session
    /// (one id space with its ClOrdIDs and QuoteIDs), so each builder has its own unless one is set.
    private String quoteRespId = "QR-RESP-" + UUID.randomUUID();
    private String quoteReqId = "";
    private String quoteId = "";
    private int quoteRespType = Integer.MIN_VALUE;

    private ArtioQuoteResponseBuilder() { }

    /// Creates a fresh builder.
    /// @return a new builder
    public static ArtioQuoteResponseBuilder create() {
        return new ArtioQuoteResponseBuilder();
    }

    /// `QuoteRespID (693)` — the requester's id for this response.
    /// @param value the QuoteRespID
    /// @return this builder
    public ArtioQuoteResponseBuilder quoteRespId(final String value) {
        this.quoteRespId = value;
        return this;
    }

    /// `QuoteReqID (131)` — the RFQ session being responded to.
    /// @param value the QuoteReqID
    /// @return this builder
    public ArtioQuoteResponseBuilder quoteReqId(final String value) {
        this.quoteReqId = value;
        return this;
    }

    /// `QuoteID (117)` — the specific quote the requester is hitting/lifting.
    /// @param value the QuoteID
    /// @return this builder
    public ArtioQuoteResponseBuilder quoteId(final String value) {
        this.quoteId = value;
        return this;
    }

    /// `QuoteRespType (694)`. Use `1` for HIT_LIFT.
    /// @param value the QuoteRespType int
    /// @return this builder
    public ArtioQuoteResponseBuilder quoteRespType(final int value) {
        this.quoteRespType = value;
        return this;
    }

    /// Builds the populated `QuoteResponseEncoder`.
    /// @return the populated encoder
    public QuoteResponseEncoder build() {
        QuoteResponseEncoder encoder = new QuoteResponseEncoder();
        encoder.quoteRespID(quoteRespId);
        encoder.quoteReqID(quoteReqId);
        encoder.quoteID(quoteId);
        if (quoteRespType != Integer.MIN_VALUE) {
            encoder.quoteRespType(quoteRespType);
        }
        return encoder;
    }
}
