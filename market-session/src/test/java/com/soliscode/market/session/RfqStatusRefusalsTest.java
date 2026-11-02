package com.soliscode.market.session;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0351: the session layer's own QuoteStatusReports always carry QuoteID (117) and the
/// Instrument, both required by FIX 4.4.
@Tag("unit")
class RfqStatusRefusalsTest {

    @Test
    void aRefusedQuote_echoesItsIds_andItsSymbol() {
        String fix = fix(RfqStatusRefusals.quoteRefused("R5", "DLR-Q", "UST10Y", 5, "Quoting closed"));

        assertThat(fix).contains("|35=AI|", "|131=R5|", "|117=DLR-Q|", "|55=UST10Y|", "|297=5|",
                "|58=Quoting closed|");
    }

    @Test
    void aRefusedQuote_withoutAQuoteIdOrSymbol_carriesTheNoneValues() {
        String fix = fix(RfqStatusRefusals.quoteRefused("NOPE", null, null, 5, "Unknown QuoteReqID: NOPE"));

        assertThat(fix).contains("|131=NOPE|", "|117=" + RfqIds.NO_RFQ_ID + "|", "|55=" + RfqIds.NO_SYMBOL + "|");
    }

    @Test
    void aStatusRequestNotFound_echoesTheQuoteIdItNamed() {
        String fix = fix(RfqStatusRefusals.statusNotFound("SR-1", "Q9", "UST10Y", "Unknown QuoteID: Q9"));

        assertThat(fix).contains("|649=SR-1|", "|117=Q9|", "|55=UST10Y|", "|297=9|").doesNotContain("|131=");
    }

    @Test
    void aStatusRequestNotFound_namingNothing_carriesTheNoneValues() {
        String fix = fix(RfqStatusRefusals.statusNotFound("SR-2", "", "", "Unknown instrument"));

        assertThat(fix).contains("|117=" + RfqIds.NO_RFQ_ID + "|", "|55=" + RfqIds.NO_SYMBOL + "|", "|297=9|");
    }

    private static String fix(final Encoder enc) {
        return "|" + ArtioOutboundTestSupport.encode(enc).toString().replace('\u0001', '|');
    }
}
