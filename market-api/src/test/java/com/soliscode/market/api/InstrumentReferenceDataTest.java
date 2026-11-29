/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.math.BigDecimal;
import java.time.LocalDate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 041 (T-0294): an [Instrument]'s reference data (split from `InstrumentReferenceTest`
/// when [InstrumentReference] moved to market-plugin-api, T-0413).
@Tag("unit")
class InstrumentReferenceDataTest {

    private static InstrumentReference treasury(final String cusip) {
        return new InstrumentReference("TNOTE", cusip, SecurityIdSource.CUSIP, new BigDecimal("4.125"),
                LocalDate.of(2033, 11, 15), LocalDate.of(2023, 11, 15), "USD");
    }

    @Test
    @DisplayName("an instrument normalizes a missing reference")
    void anInstrumentNormalizesAMissingReference() {
        Instrument i = new Instrument(1, "UST10Y", PriceScale.UNIT, 0L, 0L, 1L, 0L, TradingMode.ORDER, 1L, 0L,
                false, null, 0, 0L, false, false, "DEFAULT", 0L, 0L, InstrumentConfigOverrides.NONE, null);
        assertThat(i.reference()).isSameAs(InstrumentReference.NONE);
        Instrument withRef = i.withReference(treasury("91282CJL6"), 5L);
        assertThat(withRef.reference().securityId()).isEqualTo("91282CJL6");
        assertThat(withRef.withHalted(6L).reference()).as("copies keep it").isEqualTo(withRef.reference());
    }
}
