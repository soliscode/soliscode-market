/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.app.config.TradingCalendarProperties.SpecialSession;
import com.soliscode.market.refdata.InMemoryTradingCalendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0240 / ADR-040 — the trading calendar read from `market.trading-calendar.*`.
@Tag("unit")
class TradingCalendarConfigurationTest {

    @Test
    @DisplayName("with nothing configured the market trades monday to friday")
    void withNothingConfiguredTheMarketTradesMondayToFriday() {
        InMemoryTradingCalendar calendar = TradingCalendarConfiguration.fromProperties(
                new TradingCalendarProperties(null, null, null));

        assertThat(calendar.tradingDays()).containsExactly(DayOfWeek.MONDAY, DayOfWeek.TUESDAY,
                DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY);
        assertThat(calendar.closedDates()).isEmpty();
        assertThat(calendar.specialSessions()).isEmpty();
    }

    @Test
    @DisplayName("the configured calendar is read")
    void theConfiguredCalendarIsRead() {
        InMemoryTradingCalendar calendar = TradingCalendarConfiguration.fromProperties(new TradingCalendarProperties(
                List.of("sunday", "MONDAY", " Tuesday "),
                List.of("2026-01-13", "2026-12-25"),
                List.of(new SpecialSession("2026-01-12", null, "13:00"),
                        new SpecialSession("2026-01-18", "11:00:30", null))));

        assertThat(calendar.tradingDays()).containsExactly(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.SUNDAY);
        assertThat(calendar.isTradingDay(LocalDate.of(2026, 1, 13))).as("a closed Tuesday").isFalse();
        assertThat(calendar.specialClose(LocalDate.of(2026, 1, 12))).isEqualTo(LocalTime.of(13, 0));
        assertThat(calendar.specialOpen(LocalDate.of(2026, 1, 12))).isNull();
        assertThat(calendar.specialOpen(LocalDate.of(2026, 1, 18))).isEqualTo(LocalTime.of(11, 0, 30));
    }

    @Test
    @DisplayName("an unreadable value is reported with its key")
    void anUnreadableValueIsReportedWithItsKey() {
        assertThatThrownBy(() -> read(List.of("FUNDAY"), null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.trading-calendar.trading-days").hasMessageContaining("FUNDAY");
        assertThatThrownBy(() -> read(null, List.of("13/01/2026"), null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.trading-calendar.closed-dates").hasMessageContaining("13/01/2026");
        assertThatThrownBy(() -> read(null, null, List.of(new SpecialSession("2026-01-12", "1pm", null))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("special-sessions[].open")
                .hasMessageContaining("1pm");
        assertThatThrownBy(() -> read(null, null, List.of(new SpecialSession(null, null, "13:00"))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("a date is required");
    }

    @Test
    @DisplayName("a calendar that is not valid is refused")
    void aCalendarThatIsNotValidIsRefused() {
        assertThatThrownBy(() -> read(List.of(), null, null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("at least one trading day");
        assertThatThrownBy(() -> read(null, null, List.of(new SpecialSession("2026-01-12", null, null))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("an open, a close, or both");
        assertThatThrownBy(() -> read(null, null, List.of(new SpecialSession("2026-01-10", null, "13:00"))))
                .as("a Saturday").isInstanceOf(IllegalStateException.class).hasMessageContaining("not a trading day");
        assertThatThrownBy(() -> read(null, null, List.of(new SpecialSession("2026-01-12", null, "13:00"),
                new SpecialSession("2026-01-12", "11:00", null))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("listed twice");
    }

    private static InMemoryTradingCalendar read(final List<String> days, final List<String> closed,
            final List<SpecialSession> special) {
        return TradingCalendarConfiguration.fromProperties(new TradingCalendarProperties(days, closed, special));
    }
}
