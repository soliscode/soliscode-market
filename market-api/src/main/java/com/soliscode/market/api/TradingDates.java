/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.time.Instant;
import java.time.LocalDate;

import org.jspecify.annotations.Nullable;

/// T-0291: an instrument's trading dates, from its schedule and the trading calendar. A session
/// may open the evening before its trading date (U.S. Treasuries trade from Sunday evening for
/// Monday), so the trading date of an instant is not always its calendar date.
///
/// The session layer uses it for what is dated by the trading day: a TradeCaptureReport's
/// `TradeDate (75)` and the expiry of a good-till-date order given only an `ExpireDate (432)`.
public interface TradingDates {

    /// The trading date of `at`: the earliest trading day whose session has not ended by `at`.
    /// A trade belongs to the session it happens in; an instant in the break between sessions,
    /// to the next one.
    ///
    /// @param instrumentId the instrument
    /// @param at the moment
    /// @return the trading date
    LocalDate tradingDateAt(int instrumentId, Instant at);

    /// When the session of trading date `date` ends: its post-close end.
    ///
    /// @param instrumentId the instrument
    /// @param date a date
    /// @return the instant, or `null` if `date` is not a trading day or the instrument has no
    ///         daily schedule
    @Nullable Instant sessionEnd(int instrumentId, LocalDate date);
}
