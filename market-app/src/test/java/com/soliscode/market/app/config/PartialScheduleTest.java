/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.LocalTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Auctions;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Schedule;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0338: a time an instrument's `schedule` leaves out takes the venue's default schedule's
/// (`Schedule.equityDefaults()`), as when the whole block is left out. The schedules are bound as
/// Spring binds them from YAML, which leaves an omitted time null.
@Tag("unit")
class PartialScheduleTest {

    private static final String AT = "market.instruments[0].schedule.";

    @Test
    @DisplayName("times left out take the venue defaults")
    void timesLeftOutTakeTheVenueDefaults() {
        Schedule resolved = bind(Map.of(
                AT + "opening-uncross-time", "09:30:00",
                AT + "open-time", "09:30:01")).withVenueDefaults(venue(null));

        assertThat(resolved.openingUncross()).isEqualTo(LocalTime.of(9, 30));
        assertThat(resolved.openTime()).isEqualTo(LocalTime.of(9, 30, 1));
        assertThat(resolved.preClose()).isEqualTo(LocalTime.of(15, 55));
        assertThat(resolved.closingUncross()).isEqualTo(LocalTime.of(16, 0));
        assertThat(resolved.postCloseEndTime()).isEqualTo(LocalTime.of(16, 30));
        assertThat(resolved.problems()).isEmpty();
    }

    @Test
    @DisplayName("times left out are named by key")
    void timesLeftOutAreNamedByKey() {
        Schedule bound = bind(Map.of(AT + "opening-uncross-time", "09:30:00", AT + "open-time", "09:30:01"));

        assertThat(bound.timesLeftOut(venue(null)))
                .containsExactly("pre-close-time", "closing-uncross-time", "post-close-end-time");
        assertThat(bind(Map.of(AT + "open-time", "08:00")).timesLeftOut(venue(Auctions.NONE)))
                .containsExactly("post-close-end-time");
        assertThat(Schedule.equityDefaults().timesLeftOut(venue(null))).isEmpty();
    }

    @Test
    @DisplayName("an open and post close end left out take the venue defaults")
    void anOpenAndPostCloseEndLeftOutTakeTheVenueDefaults() {
        Schedule resolved = bind(Map.of(AT + "pre-close-time", "15:50")).withVenueDefaults(venue(null));

        assertThat(resolved.openTime()).isEqualTo(LocalTime.of(9, 30));
        assertThat(resolved.openingUncross()).isEqualTo(LocalTime.of(9, 30, 30));
        assertThat(resolved.preClose()).isEqualTo(LocalTime.of(15, 50));
        assertThat(resolved.postCloseEndTime()).isEqualTo(LocalTime.of(16, 30));
    }

    @Test
    @DisplayName("a whole schedule left out is the venue default")
    void aWholeScheduleLeftOutIsTheVenueDefault() {
        InstrumentsProperties.InstrumentConfig instrument = instruments(Map.of(
                "market.instruments[0].symbol", "MSFT")).getFirst();

        assertThat(instrument.schedule()).isNull();
        Schedule resolved = instrument.scheduleWith(venue(null));
        assertThat(List.of(resolved.openTime(), resolved.openingUncross(), resolved.preClose(),
                resolved.closingUncross(), resolved.postCloseEndTime())).containsExactly(
                LocalTime.of(9, 30), LocalTime.of(9, 30, 30), LocalTime.of(15, 55), LocalTime.of(16, 0),
                LocalTime.of(16, 30));
    }

    /// Without auctions, a call time left out is the open or the post-close end, not the default's.
    @Test
    @DisplayName("without auctions call times left out are the open and the end")
    void withoutAuctionsCallTimesLeftOutAreTheOpenAndTheEnd() {
        Map<String, String> times = Map.of(AT + "open-time", "08:00", AT + "post-close-end-time", "17:00");

        for (final Schedule resolved : List.of(
                bind(with(times, AT + "auctions", "NONE")).withVenueDefaults(venue(null)),
                bind(times).withVenueDefaults(venue(Auctions.NONE)))) {
            assertThat(resolved.noAuctions()).isTrue();
            assertThat(resolved.openingUncross()).isEqualTo(LocalTime.of(8, 0));
            assertThat(resolved.preClose()).isEqualTo(LocalTime.of(17, 0));
            assertThat(resolved.closingUncross()).isEqualTo(LocalTime.of(17, 0));
            assertThat(resolved.problems()).isEmpty();
        }
    }

    /// A time given that the defaults put out of order is reported by its key.
    @Test
    @DisplayName("a given time out of order with the defaults is a problem")
    void aGivenTimeOutOfOrderWithTheDefaultsIsAProblem() {
        Schedule resolved = bind(Map.of(AT + "open-time", "16:00")).withVenueDefaults(venue(null));

        assertThat(resolved.problems()).singleElement().asString().startsWith("pre-close-time 15:55");
    }

    private static Map<String, String> with(final Map<String, String> base, final String key, final String value) {
        Map<String, String> all = new HashMap<>(base);
        all.put(key, value);
        return all;
    }

    private static Schedule bind(final Map<String, String> schedule) {
        Map<String, String> all = with(schedule, "market.instruments[0].symbol", "MSFT");
        Schedule bound = instruments(all).getFirst().schedule();
        assertThat(bound).isNotNull();
        return bound;
    }

    private static List<InstrumentsProperties.InstrumentConfig> instruments(final Map<String, String> props) {
        InstrumentsProperties bound = new Binder(new MapConfigurationPropertySource(props))
                .bind("market", InstrumentsProperties.class).get();
        assertThat(bound.instruments()).isNotNull();
        return bound.instruments();
    }

    private static TradingScheduleProperties venue(final @Nullable Auctions auctions) {
        return new TradingScheduleProperties(null, null, null, null, null, null, null, null, null, null,
                null, auctions, null);
    }
}
