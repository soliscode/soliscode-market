/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.instrument;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0258: a configured price (fixed point, four decimals) as the start-up log shows it, in the
/// unit a participant sends.
@Tag("unit")
class InstrumentWirePriceTest {

    @Test
    @DisplayName("a configured price is shown as the wire price")
    void aConfiguredPriceIsShownAsTheWirePrice() {
        assertThat(InstrumentConfiguration.InstrumentBootstrap.wirePrice(10_000_000L)).isEqualTo("0.01");
        assertThat(InstrumentConfiguration.InstrumentBootstrap.wirePrice(1_000_000_000L)).isEqualTo("1");
        assertThat(InstrumentConfiguration.InstrumentBootstrap.wirePrice(1_500_000_000_000L)).isEqualTo("1500");
        assertThat(InstrumentConfiguration.InstrumentBootstrap.wirePrice(1L)).isEqualTo("0.000000001");
        assertThat(InstrumentConfiguration.InstrumentBootstrap.wirePrice(3_906_250L)).isEqualTo("0.00390625");
    }
}
