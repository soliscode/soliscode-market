/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0351: the session layer's own QuoteStatusReports always carry QuoteID (117) and the
/// Instrument, both required by FIX 4.4.
@Tag("unit")
class RfqStatusRefusalsTest {

    @Test
    @DisplayName("a refused quote echoes its ids and its symbol")
    void aRefusedQuoteEchoesItsIdsAndItsSymbol() {
        String fix = fix(RfqStatusRefusals.quoteRefused("R5", "DLR-Q", "UST10Y", 5, "Quoting closed"));

        assertThat(fix).contains("|35=AI|", "|131=R5|", "|117=DLR-Q|", "|55=UST10Y|", "|297=5|",
                "|58=Quoting closed|");
    }

    @Test
    @DisplayName("a refused quote without a quote id or symbol carries the none values")
    void aRefusedQuoteWithoutAQuoteIdOrSymbolCarriesTheNoneValues() {
        String fix = fix(RfqStatusRefusals.quoteRefused("NOPE", null, null, 5, "Unknown QuoteReqID: NOPE"));

        assertThat(fix).contains("|131=NOPE|", "|117=" + RfqIds.NO_RFQ_ID + "|", "|55=" + RfqIds.NO_SYMBOL + "|");
    }

    @Test
    @DisplayName("a status request not found echoes the quote id it named")
    void aStatusRequestNotFoundEchoesTheQuoteIdItNamed() {
        String fix = fix(RfqStatusRefusals.statusNotFound("SR-1", "Q9", "UST10Y", "Unknown QuoteID: Q9"));

        assertThat(fix).contains("|649=SR-1|", "|117=Q9|", "|55=UST10Y|", "|297=9|").doesNotContain("|131=");
    }

    @Test
    @DisplayName("a status request not found naming nothing carries the none values")
    void aStatusRequestNotFoundNamingNothingCarriesTheNoneValues() {
        String fix = fix(RfqStatusRefusals.statusNotFound("SR-2", "", "", "Unknown instrument"));

        assertThat(fix).contains("|117=" + RfqIds.NO_RFQ_ID + "|", "|55=" + RfqIds.NO_SYMBOL + "|", "|297=9|");
    }

    private static String fix(final Encoder enc) {
        return "|" + ArtioOutboundTestSupport.encode(enc).toString().replace('\u0001', '|');
    }
}
