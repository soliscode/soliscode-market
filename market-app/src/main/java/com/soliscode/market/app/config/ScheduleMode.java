/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import org.jspecify.annotations.Nullable;

/// T-0256 — how an instrument's trading day is driven.
///
/// The venue's mode is `market.trading-schedule.mode`; an instrument may override it with
/// `market.instruments[*].schedule-mode`.
public enum ScheduleMode {
    /// The daily schedule (the default): pre-open, the opening, continuous trading, the closing
    /// auction and the close, on each trading day of the calendar.
    DAILY,
    /// Continuous trading from start to stop, whatever the time and the calendar: no auction, no
    /// close, and no end of day started by the schedule or at start-up.
    CONTINUOUS;

    /// Parses a configured mode.
    ///
    /// @param value the configured value, or `null` / blank for none
    /// @param key the configuration key, for the error
    /// @return the mode, or `null` if none is configured
    /// @throws IllegalStateException if the value is neither `DAILY` nor `CONTINUOUS`
    static @Nullable ScheduleMode parse(final @Nullable String value, final String key) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException e) {
            throw new IllegalStateException(key + ": '" + value + "' is not DAILY or CONTINUOUS", e);
        }
    }

    /// The instruments that trade continuously: those whose own mode, or failing that the
    /// venue's, is [#CONTINUOUS].
    ///
    /// @param schedule the venue's trading schedule
    /// @param instruments the instrument catalog
    /// @return their ids
    /// @throws IllegalStateException if a configured mode is neither `DAILY` nor `CONTINUOUS`
    static Set<Integer> continuousInstruments(final TradingScheduleProperties schedule,
            final InstrumentsProperties instruments) {
        ScheduleMode venue = parse(schedule.mode(), "market.trading-schedule.mode");
        Set<Integer> continuous = new HashSet<>();
        if (instruments.instruments() == null) {
            return continuous;
        }
        for (final InstrumentsProperties.InstrumentConfig cfg : instruments.instruments()) {
            ScheduleMode own = parse(cfg.scheduleMode(),
                    "market.instruments[" + cfg.symbol() + "].schedule-mode");
            ScheduleMode mode = own != null ? own : venue != null ? venue : DAILY;
            if (mode == CONTINUOUS) {
                continuous.add(cfg.id());
            }
        }
        return continuous;
    }
}
