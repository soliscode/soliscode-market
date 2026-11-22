/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.refdata.InMemoryTradingCalendar;
import com.soliscode.market.refdata.InMemoryTradingCalendar.SpecialSession;

/// Wires the venue's trading calendar (ADR-040) from `market.trading-calendar.*`. With nothing
/// configured the market trades Monday to Friday, with no closed dates and no special sessions.
///
/// The calendar is fixed for the life of the process: a change to the config files takes
/// effect at the next start.
@Configuration
@EnableConfigurationProperties(TradingCalendarProperties.class)
public class TradingCalendarConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(TradingCalendarConfiguration.class);
    private static final String PREFIX = "market.trading-calendar";

    /// Creates the trading calendar configuration.
    public TradingCalendarConfiguration() {}

    /// Creates the trading calendar.
    ///
    /// @param properties `market.trading-calendar.*`
    /// @return the calendar
    /// @throws IllegalStateException if a value cannot be read or the calendar is not valid
    @Bean
    public TradingCalendar tradingCalendar(final TradingCalendarProperties properties) {
        InMemoryTradingCalendar calendar = fromProperties(properties);
        LOG.info("Trading calendar: trading days {}, {} closed date(s), {} special session(s)",
                calendar.tradingDays(), calendar.closedDates().size(), calendar.specialSessions().size());
        return calendar;
    }

    /// Reads the calendar from its properties.
    ///
    /// @param properties `market.trading-calendar.*`
    /// @return the calendar
    /// @throws IllegalStateException naming the key and the value that cannot be used
    static InMemoryTradingCalendar fromProperties(final TradingCalendarProperties properties) {
        Set<DayOfWeek> tradingDays = EnumSet.noneOf(DayOfWeek.class);
        if (properties.tradingDays() == null) {
            tradingDays.addAll(EnumSet.range(DayOfWeek.MONDAY, DayOfWeek.FRIDAY));
        } else {
            for (final String day : properties.tradingDays()) {
                tradingDays.add(dayOfWeek(day));
            }
        }
        Set<LocalDate> closedDates = new HashSet<>();
        for (final String date : orEmpty(properties.closedDates())) {
            closedDates.add(date(PREFIX + ".closed-dates", date));
        }
        Map<LocalDate, SpecialSession> specialSessions = new HashMap<>();
        for (final TradingCalendarProperties.SpecialSession session : orEmpty(properties.specialSessions())) {
            LocalDate date = date(PREFIX + ".special-sessions[].date", session.date());
            try {
                SpecialSession previous = specialSessions.put(date, new SpecialSession(
                        time(PREFIX + ".special-sessions[].open", session.open()),
                        time(PREFIX + ".special-sessions[].close", session.close())));
                if (previous != null) {
                    throw new IllegalStateException(PREFIX + ".special-sessions: " + date + " is listed twice");
                }
            } catch (final IllegalArgumentException e) {
                throw new IllegalStateException(PREFIX + ".special-sessions: " + date + ": " + e.getMessage(), e);
            }
        }
        try {
            return new InMemoryTradingCalendar(tradingDays, closedDates, specialSessions);
        } catch (final IllegalArgumentException e) {
            throw new IllegalStateException(PREFIX + ": " + e.getMessage(), e);
        }
    }

    private static <T> List<T> orEmpty(final @Nullable List<T> list) {
        return list == null ? List.of() : list;
    }

    private static DayOfWeek dayOfWeek(final @Nullable String text) {
        try {
            return DayOfWeek.valueOf(String.valueOf(text).trim().toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException e) {
            throw new IllegalStateException(
                    PREFIX + ".trading-days: '" + text + "' is not a day of the week (MONDAY … SUNDAY)", e);
        }
    }

    private static LocalDate date(final String key, final @Nullable String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalStateException(key + ": a date is required (YYYY-MM-DD)");
        }
        try {
            return LocalDate.parse(text.trim());
        } catch (final DateTimeParseException e) {
            throw new IllegalStateException(key + ": '" + text + "' is not a date (YYYY-MM-DD)", e);
        }
    }

    private static @Nullable LocalTime time(final String key, final @Nullable String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return LocalTime.parse(text.trim());
        } catch (final DateTimeParseException e) {
            throw new IllegalStateException(key + ": '" + text + "' is not a time (HH:MM or HH:MM:SS)", e);
        }
    }
}
