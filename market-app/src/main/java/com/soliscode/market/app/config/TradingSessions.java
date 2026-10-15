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
public final class TradingSessions {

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
    ///   - `CLOSED` on a day that does not trade, before the day's open, and from the day's
    ///     closing uncross on.
    ///   - `CONTINUOUS` from the open until the pre-close.
    ///   - `CLOSING_AUCTION` (collecting) from the pre-close until the closing uncross.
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
        LocalDate date = at.atZone(zone).toLocalDate();
        if (!calendar.get().isTradingDay(date)) {
            return ScheduledState.CLOSED;
        }
        Schedule day;
        try {
            day = scheduleOn(instrumentId, date);
        } catch (IllegalArgumentException e) {
            return ScheduledState.CLOSED;
        }
        LocalTime time = at.atZone(zone).toLocalTime();
        if (time.isBefore(day.openTime())) {
            return ScheduledState.CLOSED;
        }
        if (time.isBefore(day.preCloseTime())) {
            return ScheduledState.CONTINUOUS;
        }
        if (time.isBefore(day.closingUncrossTime())) {
            return new ScheduledState(TradingState.CLOSING_AUCTION, AuctionSubPhase.COLLECTING,
                    day.closingUncrossTime());
        }
        return ScheduledState.CLOSED;
    }

    /// The next time the instrument opens for continuous trading, later than `after`: on a
    /// trading day, at that day's open.
    ///
    /// @param instrumentId the instrument
    /// @param after the moment to look from
    /// @return the next open, in epoch milliseconds; `Long.MAX_VALUE` if no trading day is ahead,
    ///         or if the instrument trades continuously and so never opens
    public long nextOpenMillis(final int instrumentId, final Instant after) {
        if (continuous.test(instrumentId)) {
            return Long.MAX_VALUE;
        }
        TradingCalendar days = calendar.get();
        LocalDate date = after.atZone(zone).toLocalDate();
        for (int i = 0; i <= DAYS_AHEAD; i++, date = date.plusDays(1)) {
            if (!days.isTradingDay(date)) {
                continue;
            }
            LocalTime open;
            try {
                open = scheduleOn(instrumentId, date).openTime();
            } catch (IllegalArgumentException e) {
                continue;
            }
            Instant at = date.atTime(open).atZone(zone).toInstant();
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
        TradingCalendar days = calendar.get();
        LocalDate date = at.atZone(zone).toLocalDate();
        for (int i = 0; i <= DAYS_AHEAD; i++, date = date.minusDays(1)) {
            if (!days.isTradingDay(date)) {
                continue;
            }
            LocalTime end;
            try {
                end = scheduleOn(instrumentId, date).postCloseEndTime();
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (!date.atTime(end).atZone(zone).toInstant().isAfter(at)) {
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
    public Instant sessionEnd(final int instrumentId, final LocalDate date) {
        return date.atTime(scheduleOn(instrumentId, date).postCloseEndTime()).atZone(zone).toInstant();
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
