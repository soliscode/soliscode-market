/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentConfigOverrides;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.TradingMode;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 042 design §5.3 (T-0433): the venue's symbols, security ids and types, and accounts, that
/// the SBE schema's fixed-length fields cannot hold are named; those that fit are not.
@Tag("unit")
class FixpFieldLimitsTest {

    private static Instrument instrument(final String symbol, final InstrumentReference reference) {
        return new Instrument(1, symbol, 1, 0, 0, 1, 0, TradingMode.ORDER, 0, 0, false, null, 0, 0, false, false,
                "DEFAULT", 0, 0, InstrumentConfigOverrides.NONE, reference);
    }

    @Test
    @DisplayName("values at the limits fit; one character more is named with its length and the limit")
    void limits() {
        InstrumentReference fits = new InstrumentReference("T".repeat(16), "9".repeat(12), SecurityIdSource.CUSIP,
                null, null, null, "USD");
        InstrumentReference over = new InstrumentReference("T".repeat(17), "9".repeat(13), SecurityIdSource.CUSIP,
                null, null, null, "USD");
        assertThat(FixpFieldLimits.problems(List.of(instrument("S".repeat(16), fits),
                instrument("AAPL", InstrumentReference.NONE)), List.of("A".repeat(16)))).isEmpty();

        assertThat(FixpFieldLimits.problems(List.of(instrument("S".repeat(17), over)), List.of("A".repeat(17))))
                .containsExactly(
                        "instrument " + "S".repeat(17) + ": symbol is 17 characters, over the binary order-entry"
                                + " field's 16",
                        "instrument " + "S".repeat(17) + ": security-id is 13 characters, over the binary order-entry"
                                + " field's 12",
                        "instrument " + "S".repeat(17) + ": security-type is 17 characters, over the binary"
                                + " order-entry field's 16",
                        "account " + "A".repeat(17) + ": name is 17 characters, over the binary order-entry field's"
                                + " 16");
    }
}
