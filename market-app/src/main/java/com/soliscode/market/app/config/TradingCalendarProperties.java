/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.trading-calendar.*` — the venue's trading calendar (ADR-040), as read from the
/// config files. Values are kept as text here and read by [TradingCalendarConfiguration], so
/// that an unreadable date or time is reported with its key and value.
///
/// @param tradingDays the days of the week the market trades on (`MONDAY` … `SUNDAY`); absent
///        for Monday to Friday
/// @param closedDates dates (`YYYY-MM-DD`, venue time zone) the market does not trade on
/// @param specialSessions dates on which the market opens or closes at another time than usual
@ConfigurationProperties(prefix = "market.trading-calendar")
public record TradingCalendarProperties(
        @Nullable List<String> tradingDays,
        @Nullable List<String> closedDates,
        @Nullable List<SpecialSession> specialSessions
) {
    /// A date on which the market opens or closes at another time than usual.
    ///
    /// @param date the date (`YYYY-MM-DD`, venue time zone)
    /// @param open the time continuous trading starts that day (`HH:MM[:SS]`); absent for the
    ///        usual time
    /// @param close the time of the closing uncross that day (`HH:MM[:SS]`); absent for the
    ///        usual time
    public record SpecialSession(
            @Nullable String date,
            @Nullable String open,
            @Nullable String close
    ) {}
}
