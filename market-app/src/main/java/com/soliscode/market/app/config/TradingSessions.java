/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.api.TradingDates;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Schedule;

/// What the instruments' schedules and the trading calendar give for a moment in time
/// (ADR-040): an instrument's schedule on a date, the state it is in at an instant, and when it
/// next opens.
///
/// An instrument in [ScheduleMode#CONTINUOUS] (T-0256) has no schedule: it is `CONTINUOUS` at
/// every moment, never opens or closes, and no trading day of it ever ends.
///
/// Both the trading scheduler and the session layer ask these questions, and they may be in
/// different processes; each builds one of these from the same configuration.
///
/// Thread safety: safe for concurrent use; it holds no state of its own.
public final class TradingSessions implements TradingDates {

    /// How many days ahead the next open is looked for.
    private static final int DAYS_AHEAD = 366;

    private final IntFunction<Schedule> usualSchedules;
    private final ZoneId zone;
    private final Supplier<TradingCalendar> calendar;
    private final IntPredicate continuous;

    /// Creates the sessions view of a venue whose instruments all follow the daily schedule.
    ///
    /// @param usualSchedulesArg an instrument's usual schedule, by instrument id
    /// @param zoneArg the venue's time zone
    /// @param calendarArg the trading calendar in use
    public TradingSessions(final IntFunction<Schedule> usualSchedulesArg, final ZoneId zoneArg,
            final Supplier<TradingCalendar> calendarArg) {
        this(usualSchedulesArg, zoneArg, calendarArg, instrumentId -> false);
    }

    /// Creates the sessions view.
    ///
    /// @param usualSchedulesArg an instrument's usual schedule, by instrument id
    /// @param zoneArg the venue's time zone
    /// @param calendarArg the trading calendar in use
    /// @param continuousArg whether an instrument, by id, trades continuously (T-0256)
    public TradingSessions(final IntFunction<Schedule> usualSchedulesArg, final ZoneId zoneArg,
            final Supplier<TradingCalendar> calendarArg, final IntPredicate continuousArg) {
        this.usualSchedules = usualSchedulesArg;
        this.zone = zoneArg;
        this.calendar = calendarArg;
        this.continuous = continuousArg;
    }

    /// Whether the instrument trades continuously, with no schedule (T-0256).
    ///
    /// @param instrumentId the instrument
    /// @return `true` in [ScheduleMode#CONTINUOUS]
    public boolean isContinuous(final int instrumentId) {
        return continuous.test(instrumentId);
    }

    /// The instrument's schedule on `date`: its usual schedule, with that date's special open or
    /// close applied.
    ///
    /// @param instrumentId the instrument
    /// @param date a date in the venue's time zone
    /// @return the schedule for that date
    /// @throws IllegalArgumentException if the special session leaves the instrument no valid day
    public Schedule scheduleOn(final int instrumentId, final LocalDate date) {
        return DailySchedule.on(usualSchedules.apply(instrumentId), calendar.get(), date);
    }

    /// The state the schedule gives the instrument at `at`.
    ///
    ///   - `CLOSED` outside every trading day's session: on a day that does not trade, before a
    ///     session's open, and from its closing uncross on.
    ///   - `CONTINUOUS` from the open until the pre-close; on a day without auctions (T-0291),
    ///     until the post-close end.
    ///   - `CLOSING_AUCTION` (collecting) from the pre-close until the closing uncross.
    ///
    /// The session of trading date D runs from its open, on D−1 in a session that opens the
    /// previous day (T-0291), to its post-close end on D.
    ///
    /// An opening or intraday auction is not a state the schedule "gives": a call that was not
    /// opened at its time is not opened late. An instrument that trades continuously is
    /// `CONTINUOUS` at every moment.
    ///
    /// @param instrumentId the instrument
    /// @param at the moment
    /// @return the scheduled state
    public ScheduledState stateAt(final int instrumentId, final Instant at) {
        if (continuous.test(instrumentId)) {
            return ScheduledState.CONTINUOUS;
        }
        LocalDate local = at.atZone(zone).toLocalDate();
        for (LocalDate date = local; !date.isAfter(local.plusDays(1)); date = date.plusDays(1)) {
            Schedule day = tradingDaySchedule(instrumentId, date);
            if (day == null) {
                continue;
            }
            Instant open = day.at(date, day.openTime(), zone);
            Instant end = day.at(date, day.postCloseEndTime(), zone);
            if (at.isBefore(open) || !at.isBefore(end)) {
                continue;
            }
            if (day.noAuctions() || at.isBefore(day.at(date, day.preClose(), zone))) {
                return ScheduledState.CONTINUOUS;
            }
            if (at.isBefore(day.at(date, day.closingUncross(), zone))) {
                return new ScheduledState(TradingState.CLOSING_AUCTION, AuctionSubPhase.COLLECTING,
                        day.closingUncross());
            }
            return ScheduledState.CLOSED;
        }
        return ScheduledState.CLOSED;
    }

    /// The next time the instrument opens for continuous trading, later than `after`: a trading
    /// day's open, on the evening before it in a session that opens the previous day (T-0291).
    ///
    /// @param instrumentId the instrument
    /// @param after the moment to look from
    /// @return the next open, in epoch milliseconds; `Long.MAX_VALUE` if no trading day is ahead,
    ///         or if the instrument trades continuously and so never opens
    public long nextOpenMillis(final int instrumentId, final Instant after) {
        if (continuous.test(instrumentId)) {
            return Long.MAX_VALUE;
        }
        LocalDate date = after.atZone(zone).toLocalDate();
        for (int i = 0; i <= DAYS_AHEAD; i++, date = date.plusDays(1)) {
            Schedule day = tradingDaySchedule(instrumentId, date);
            if (day == null) {
                continue;
            }
            Instant at = day.at(date, day.openTime(), zone);
            if (at.isAfter(after)) {
                return at.toEpochMilli();
            }
        }
        return Long.MAX_VALUE;
    }

    /// The latest trading day whose session has ended for the instrument by `at`: the day's
    /// post-close end is not later than `at`.
    ///
    /// @param instrumentId the instrument
    /// @param at the moment
    /// @return that date, or `null` if there is none within a year back, or if the instrument
    ///         trades continuously
    public @Nullable LocalDate lastSessionEnded(final int instrumentId, final Instant at) {
        if (continuous.test(instrumentId)) {
            return null;
        }
        LocalDate date = at.atZone(zone).toLocalDate();
        for (int i = 0; i <= DAYS_AHEAD; i++, date = date.minusDays(1)) {
            Schedule day = tradingDaySchedule(instrumentId, date);
            if (day != null && !day.at(date, day.postCloseEndTime(), zone).isAfter(at)) {
                return date;
            }
        }
        return null;
    }

    /// When the instrument's trading day `date` ends: its post-close end on that date.
    ///
    /// @param instrumentId the instrument
    /// @param date a trading day
    /// @return the instant
    /// @throws IllegalArgumentException if the date's special session leaves the instrument no valid day
    public Instant sessionEndOf(final int instrumentId, final LocalDate date) {
        Schedule day = scheduleOn(instrumentId, date);
        return day.at(date, day.postCloseEndTime(), zone);
    }

    @Override
    public @Nullable Instant sessionEnd(final int instrumentId, final LocalDate date) {
        if (continuous.test(instrumentId)) {
            return null;
        }
        Schedule day = tradingDaySchedule(instrumentId, date);
        return day == null ? null : day.at(date, day.postCloseEndTime(), zone);
    }

    /// T-0291: the trading date of `at`, the earliest trading day whose session has not ended by
    /// then; an instrument that trades continuously, the calendar date in the venue's zone.
    ///
    /// @param instrumentId the instrument
    /// @param at the moment
    /// @return the trading date
    @Override
    public LocalDate tradingDateAt(final int instrumentId, final Instant at) {
        LocalDate local = at.atZone(zone).toLocalDate();
        if (continuous.test(instrumentId)) {
            return local;
        }
        LocalDate date = local;
        for (int i = 0; i <= DAYS_AHEAD; i++, date = date.plusDays(1)) {
            Schedule day = tradingDaySchedule(instrumentId, date);
            if (day != null && day.at(date, day.postCloseEndTime(), zone).isAfter(at)) {
                return date;
            }
        }
        return local;
    }

    /// T-0291: the state the instrument is in from its end of day until its next open.
    ///
    /// @param instrumentId the instrument
    /// @return the break state
    public InstrumentsProperties.InstrumentConfig.BreakState breakState(final int instrumentId) {
        return usualSchedules.apply(instrumentId).breakStateOrDefault();
    }

    /// The instrument's schedule on `date` if it is a trading day with a valid schedule.
    private @Nullable Schedule tradingDaySchedule(final int instrumentId, final LocalDate date) {
        if (!calendar.get().isTradingDay(date)) {
            return null;
        }
        try {
            return scheduleOn(instrumentId, date);
        } catch (final IllegalArgumentException e) {
            return null;
        }
    }

    /// Whether `date` is a trading day of the venue's calendar (T-0254).
    ///
    /// @param date a date in the venue's time zone
    /// @return `true` if the venue trades that day
    public boolean isTradingDay(final LocalDate date) {
        return calendar.get().isTradingDay(date);
    }

    /// The venue's time zone.
    ///
    /// @return the zone
    public ZoneId zone() {
        return zone;
    }

    /// A state the schedule gives an instrument.
    ///
    /// @param state the trading state
    /// @param subPhase the auction sub-phase
    /// @param closingUncross for a closing auction call, the time of its uncross that day
    public record ScheduledState(TradingState state, AuctionSubPhase subPhase, @Nullable LocalTime closingUncross) {

        /// Closed.
        static final ScheduledState CLOSED = new ScheduledState(TradingState.CLOSED, AuctionSubPhase.NONE, null);
        /// Continuous trading.
        static final ScheduledState CONTINUOUS =
                new ScheduledState(TradingState.CONTINUOUS, AuctionSubPhase.NONE, null);
    }
}
