/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0423: the instruments and schedules `TradingScheduleConfiguration` gives the trading scheduler.
@Tag("unit")
class TradingScheduleConfigurationTest {

    private static final TradingScheduleProperties VENUE = new TradingScheduleProperties(null, null, null, null,
            null, null, null, null, null, null, null, null, null);

    private static InstrumentsProperties.InstrumentConfig instrument(final int id) {
        return new InstrumentsProperties.InstrumentConfig(id, "SYM" + id, null, null, null, null, null, null, null,
                null, 0, null, null, null, null, null, null, null, null, "0.01", null, null, null);
    }

    @Test
    @DisplayName("the scheduler gets every configured instrument, in order, each with the venue's schedule")
    void everyInstrumentWithItsSchedule() {
        InstrumentsProperties props = new InstrumentsProperties(List.of(instrument(7), instrument(3)));

        assertThat(TradingScheduleConfiguration.instrumentIds(props)).containsExactly(7, 3);
        Map<Integer, InstrumentsProperties.InstrumentConfig.Schedule> schedules =
                TradingScheduleConfiguration.schedules(props, VENUE);
        assertThat(schedules.keySet()).containsExactly(7, 3);
        assertThat(schedules.get(7)).isEqualTo(instrument(7).scheduleWith(VENUE));
    }

    @Test
    @DisplayName("with no instruments configured the scheduler gets none")
    void noInstruments() {
        InstrumentsProperties props = new InstrumentsProperties(null);
        assertThat(TradingScheduleConfiguration.instrumentIds(props)).isEmpty();
        assertThat(TradingScheduleConfiguration.schedules(props, VENUE)).isEmpty();
    }
}
