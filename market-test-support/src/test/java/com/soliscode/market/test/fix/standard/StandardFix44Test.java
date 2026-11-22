/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix.standard;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0351: the standard FIX 4.4 dictionary tells a standard message from one that leaves it.
@Tag("unit")
class StandardFix44Test {

    private static final String HEADER = "8=FIX.4.4|9=100|35=%s|49=MARKET|56=CLIENT|34=2|52=20261102-00:00:00.000|";

    @Test
    @DisplayName("a quote response as fix 44 has it is standard")
    void aQuoteResponseAsFix44HasItIsStandard() {
        assertThat(problems("AJ", "693=R1-N1|117=DLR-Q|694=5|55=UST10Y|")).isEmpty();
    }

    @Test
    @DisplayName("a quote response with quote req id leaves the standard")
    void aQuoteResponseWithQuoteReqIdLeavesTheStandard() {
        assertThat(problems("AJ", "693=R1-N1|131=R1|117=DLR-Q|694=5|55=UST10Y|"))
                .containsExactly("QuoteReqID (131) is not in FIX 4.4's QuoteResponse (35=AJ)");
    }

    @Test
    @DisplayName("a quote status report without quote id or instrument leaves the standard")
    void aQuoteStatusReportWithoutQuoteIdOrInstrumentLeavesTheStandard() {
        assertThat(problems("AI", "131=MY-QR|297=0|"))
                .containsExactlyInAnyOrder("QuoteID (117), required in FIX 4.4's QuoteStatusReport, is missing",
                        "Symbol (55), required in FIX 4.4's QuoteStatusReport, is missing");
        assertThat(problems("AI", "131=MY-QR|117=R1|55=UST10Y|297=0|")).isEmpty();
    }

    @Test
    @DisplayName("fields inside a repeating group are allowed")
    void fieldsInsideARepeatingGroupAreAllowed() {
        assertThat(problems("R", "131=R1|146=1|55=UST10Y|54=1|38=100|126=20261102-00:00:00|")).isEmpty();
    }

    @Test
    @DisplayName("an unknown msg type is reported")
    void anUnknownMsgTypeIsReported() {
        assertThat(problems("ZZ", "")).containsExactly("MsgType ZZ is not in FIX 4.4");
    }

    private static List<String> problems(final String msgType, final String body) {
        String wire = (String.format(HEADER, msgType) + body + "10=000|").replace('|', '\u0001');
        return StandardFix44.dictionary().problems(wire.getBytes(StandardCharsets.US_ASCII));
    }
}
