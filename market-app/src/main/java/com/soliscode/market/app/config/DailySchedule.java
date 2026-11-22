/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Schedule;

/// An instrument's schedule for one date (ADR-040): its usual schedule, with the date's
/// special open or special close applied.
///
///   - A special close is the day's closing uncross. The instrument's pre-close starts as long
///     before it, and its post-close ends as long after it, as on a usual day.
///   - A special open is the day's start of continuous trading. The instrument's opening
///     uncross moves by the same amount.
///   - On a day with either, an intraday auction is held only if it falls at or after the
///     day's open and before its pre-close.
///
/// Thread safety: stateless.
final class DailySchedule {

    private DailySchedule() {
    }

    /// The instrument's schedule on `date`.
    ///
    /// @param usual the instrument's usual schedule
    /// @param calendar the trading calendar
    /// @param date a date in the venue's time zone
    /// @return `usual` itself if the date has no special session, otherwise the moved schedule
    /// @throws IllegalArgumentException if the moved schedule is not a valid day: a time moved
    ///         past midnight, or an open that is not earlier than the pre-close
    static Schedule on(final Schedule usual, final TradingCalendar calendar, final LocalDate date) {
        return of(usual, calendar.specialOpen(date), calendar.specialClose(date));
    }

    /// `usual` with a special open and a special close applied.
    ///
    /// @param usual the instrument's usual schedule
    /// @param specialOpen the day's open, or `null` for the usual one
    /// @param specialClose the day's close, or `null` for the usual one
    /// @return `usual` itself if both are `null`, otherwise the moved schedule
    /// @throws IllegalArgumentException if the moved schedule is not a valid day
    static Schedule of(final Schedule usual, final @Nullable LocalTime specialOpen,
            final @Nullable LocalTime specialClose) {
        if (specialOpen == null && specialClose == null) {
            return usual;
        }
        LocalTime open = usual.openTime();
        LocalTime openingUncross = usual.openingUncross();
        if (specialOpen != null) {
            Duration moved = Duration.between(usual.openTime(), specialOpen);
            open = specialOpen;
            openingUncross = shift(usual.openingUncross(), moved, "opening uncross");
        }
        LocalTime preClose = usual.preClose();
        LocalTime closingUncross = usual.closingUncross();
        LocalTime postCloseEnd = usual.postCloseEndTime();
        if (specialClose != null) {
            Duration moved = Duration.between(usual.closingUncross(), specialClose);
            preClose = shift(usual.preClose(), moved, "pre-close");
            closingUncross = specialClose;
            postCloseEnd = shift(usual.postCloseEndTime(), moved, "post-close end");
        }
        // T-0291: in a session that opens the previous day, the open is in the evening and the
        // pre-close the next day, so a pre-close earlier in the day than the open is in order.
        if (!usual.previousDay() && !open.isBefore(preClose)) {
            throw new IllegalArgumentException("the open (" + open + ") is not earlier than the pre-close ("
                    + preClose + ")");
        }
        List<LocalTime> intraday = new ArrayList<>();
        for (final LocalTime auction : usual.intradayAuctionTimesOrEmpty()) {
            if (usual.previousDay() || (!auction.isBefore(open) && auction.isBefore(preClose))) {
                intraday.add(auction);
            }
        }
        return new Schedule(open, openingUncross, preClose, closingUncross, postCloseEnd, List.copyOf(intraday),
                usual.opensPreviousDay(), usual.auctions(), usual.breakState());
    }

    private static LocalTime shift(final LocalTime time, final Duration by, final String what) {
        long nanos = time.toNanoOfDay() + by.toNanos();
        if (nanos < 0 || nanos >= Duration.ofDays(1).toNanos()) {
            throw new IllegalArgumentException("the " + what + " would be moved past midnight");
        }
        return LocalTime.ofNanoOfDay(nanos);
    }
}
