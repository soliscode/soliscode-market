package com.soliscode.market.app.instrument;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0258: a configured price (fixed point, four decimals) as the start-up log shows it, in the
/// unit a participant sends.
@Tag("unit")
class InstrumentWirePriceTest {

    @Test
    void aConfiguredPrice_isShownAsTheWirePrice() {
        assertThat(InstrumentConfiguration.InstrumentBootstrap.wirePrice(100L)).isEqualTo("0.01");
        assertThat(InstrumentConfiguration.InstrumentBootstrap.wirePrice(10_000L)).isEqualTo("1");
        assertThat(InstrumentConfiguration.InstrumentBootstrap.wirePrice(15_000_000L)).isEqualTo("1500");
        assertThat(InstrumentConfiguration.InstrumentBootstrap.wirePrice(1L)).isEqualTo("0.0001");
        assertThat(InstrumentConfiguration.InstrumentBootstrap.wirePrice(2_301_550L)).isEqualTo("230.155");
    }
}
