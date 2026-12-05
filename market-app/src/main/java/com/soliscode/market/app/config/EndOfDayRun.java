/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.LongPredicate;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.BreakState;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

/// The venue's end of day (ADR-040 decision 5, Feature 029): one run per business date, started
/// by the schedule, by an operator, or at start-up for a day that was missed.
///
/// **What a run does**, for business date `D`:
///
///   1. cancels every resting Day order (`CANCEL_ALL_DAY`); GTC and later-dated GTD orders stay,
///      then marks the end of `D` in the matching event stream (`EOD_CUT`, T-0247): every event
///      before the marker is `D`'s or an earlier date's, every one after it a later date's,
///   2. runs the settlement cut for `D` up to that marker, where settlement is configured,
///   3. resets the daily volume counters,
///   4. moves each instrument that is outside its trading hours to `PRE_OPEN`, for its next
///      trading day, unless its schedule's break state is `CLOSED` (T-0291),
///   5. records `D` in the [EndOfDayLedger].
///
/// A run for a date the ledger already holds does nothing and says so. That is what makes the
/// three triggers safe together, and a restart on the same day harmless.
///
/// **The triggers.**
///
///   - *The schedule* ([#onInstrumentClosed]): the session layer reports each instrument's
///     `PHASE_CHANGE` to `CLOSED`. When that comes at or after the end of the instrument's
///     trading day, the instrument's Day orders are cancelled at once; when every instrument's
///     trading day has ended, the run for that date is started. Off with trigger `MANUAL`.
///   - *The administrative cut* ([#onAdminCutCheck], T-0248, trigger `ADMIN_CUT`): at
///     `market.eod.admin-cut-time` on each trading day of the calendar, in the venue's zone and on
///     the venue clock, the run for that date starts, while the instruments keep trading. It is
///     for a market that never closes, whose trading days do not end by the schedule. A cut that
///     passed while the venue was down is caught up, once per business date.
///   - *An operator* ([#run]), at any time, for any date.
///   - *Start-up* ([#catchUp]): if the ledger's date is earlier than the latest trading day that
///     has ended, every trading day after the ledger's date up to that one is run, oldest first
///     (T-0254).
///
/// **Catching up** (T-0254, ADR-040 "Catch up"). The schedule's trigger and start-up run every
/// trading day the ledger is behind, in date order, each with its own cut and settlement file,
/// and stop at the first that fails (the next trigger resumes there). The events after the last
/// cut are the first missed day's: right when the venue was down on the days after it. The
/// matching events carry no date, so a venue that traded through several days without an end
/// of day has that backlog settled on the first of them.
///
/// **Continuous trading** (T-0256): an instrument that trades continuously has no trading day
/// that ends, so it plays no part in the schedule's and the start-up triggers, which wait on the
/// instruments that follow the daily schedule only. A venue whose instruments all trade
/// continuously has an end of day only when an operator runs one, for the venue-zone calendar
/// date unless another is named. A run cancels Day orders and resets the counters on every
/// instrument; it moves none that trades continuously, which keeps trading.
///
/// It lives in the session layer's process: that is where the daily volume counters and the
/// settlement are, and an instrument's close reaches it there whichever process runs the
/// trading scheduler (ADR-040 rule 2.3).
///
/// Thread safety: [#run] is serialised; [#onInstrumentClosed] does not block.
public final class EndOfDayRun {

    private static final Logger LOG = LoggerFactory.getLogger(EndOfDayRun.class);
    /// T-0248: how far a search for a trading day goes (a calendar with no trading day for a year
    /// has no administrative cut).
    private static final int MAX_DAYS_TO_A_TRADING_DAY = 400;
    /// `quantity` of a `CANCEL_ALL_DAY` for one instrument (`MatchingInstruments.ONE_INSTRUMENT`).
    private static final long ONE_INSTRUMENT = 1L;

    private final Transport<MatchingCommand, MatchingEvent> matchingTransport;
    private final DailyVolumeStore dailyVolumeStore;
    private final List<Integer> instrumentIds;
    /// The instruments that follow the daily schedule (T-0256): the ones whose close ends a day.
    private final List<Integer> dailyInstrumentIds;
    private final TradingSessions sessions;
    private final VenueClock venueClock;
    private final EndOfDayLedger ledger;
    private final @Nullable Consumer<LocalDate> settlement;
    /// T-0307: sends the RFQ engine its end-of-day cut; `null` where RFQ does not run.
    private volatile @Nullable LongPredicate rfqCut;
    /// T-0522 (ADR 057, section 5): another gateway (gateway 1) sends the end of day's commands; this
    /// one only runs the local steps when it sees the cut ([#onCut]).
    private volatile boolean follower;
    private final Trigger trigger;
    /// T-0248: the administrative cut's time of day, with trigger `ADMIN_CUT`.
    private final @Nullable LocalTime adminCutTime;

    private final Object closedLock = new Object();
    /// The business date the instruments in [#closedInstruments] have ended.
    private @Nullable LocalDate closingDate;
    private final Set<Integer> closedInstruments = new HashSet<>();
    private @Nullable ExecutorService executor;
    private volatile @Nullable Result lastResult;
    private volatile @Nullable Instant lastRunAt;

    /// Creates the end-of-day run.
    ///
    /// @param matchingTransportArg the session-side matching transport
    /// @param dailyVolumeStoreArg the daily volume counters
    /// @param instrumentIdsArg every instrument of the venue
    /// @param sessionsArg the schedules and the trading calendar
    /// @param venueClockArg the venue clock
    /// @param ledgerArg the record of the last completed business date
    /// @param settlementArg runs the settlement cut for a business date, or `null` where
    ///        settlement is not configured
    /// @param triggerArg whether the schedule starts the run
    public EndOfDayRun(
            final Transport<MatchingCommand, MatchingEvent> matchingTransportArg,
            final DailyVolumeStore dailyVolumeStoreArg,
            final List<Integer> instrumentIdsArg,
            final TradingSessions sessionsArg,
            final VenueClock venueClockArg,
            final EndOfDayLedger ledgerArg,
            final @Nullable Consumer<LocalDate> settlementArg,
            final Trigger triggerArg) {
        this(matchingTransportArg, dailyVolumeStoreArg, instrumentIdsArg, sessionsArg, venueClockArg, ledgerArg,
                settlementArg, triggerArg, null);
    }

    /// Creates the end-of-day run, with the administrative cut's time (T-0248).
    ///
    /// @param matchingTransportArg the session-side matching transport
    /// @param dailyVolumeStoreArg the daily volume counters
    /// @param instrumentIdsArg every instrument of the venue
    /// @param sessionsArg the schedules and the trading calendar
    /// @param venueClockArg the venue clock
    /// @param ledgerArg the record of the last completed business date
    /// @param settlementArg runs the settlement cut for a business date, or `null` where
    ///        settlement is not configured
    /// @param triggerArg what starts the run
    /// @param adminCutTimeArg the administrative cut's time of day in the venue's zone; required
    ///        with trigger `ADMIN_CUT`, ignored otherwise
    public EndOfDayRun(
            final Transport<MatchingCommand, MatchingEvent> matchingTransportArg,
            final DailyVolumeStore dailyVolumeStoreArg,
            final List<Integer> instrumentIdsArg,
            final TradingSessions sessionsArg,
            final VenueClock venueClockArg,
            final EndOfDayLedger ledgerArg,
            final @Nullable Consumer<LocalDate> settlementArg,
            final Trigger triggerArg,
            final @Nullable LocalTime adminCutTimeArg) {
        if (triggerArg == Trigger.ADMIN_CUT && adminCutTimeArg == null) {
            throw new IllegalArgumentException("trigger ADMIN_CUT needs market.eod.admin-cut-time");
        }
        this.adminCutTime = triggerArg == Trigger.ADMIN_CUT ? adminCutTimeArg : null;
        this.matchingTransport = matchingTransportArg;
        this.dailyVolumeStore = dailyVolumeStoreArg;
        this.instrumentIds = List.copyOf(instrumentIdsArg);
        this.dailyInstrumentIds = instrumentIdsArg.stream().filter(id -> !sessionsArg.isContinuous(id)).toList();
        this.sessions = sessionsArg;
        this.venueClock = venueClockArg;
        this.ledger = ledgerArg;
        this.settlement = settlementArg;
        this.trigger = triggerArg;
    }

    /// Runs end of day for `businessDate`, unless it was already completed for that date or a
    /// later one.
    ///
    /// @param businessDate the business date
    /// @param principal who started it (an operator, `schedule`, `start-up`)
    /// @param reason why
    /// @return what happened
    public synchronized Result run(final LocalDate businessDate, final String principal, final String reason) {
        Instant now = venueClock.instant();
        Result result;
        if (follower) {
            result = new Result(Outcome.FAILED, businessDate, "gateway 1 runs the end of day; this gateway follows "
                    + "its cut (ADR 057)");
            LOG.warn("END_OF_DAY: businessDate={} principal={}: {}", businessDate, principal, result.detail());
        } else if (ledger.isCompleted(businessDate)) {
            result = new Result(Outcome.ALREADY_COMPLETED, businessDate,
                    "end of day was already completed for " + ledger.lastCompleted());
            LOG.info("END_OF_DAY: businessDate={} principal={} reason='{}': {}", businessDate, principal, reason,
                    result.detail());
        } else {
            result = doRun(businessDate, principal, reason, now);
        }
        lastResult = result;
        lastRunAt = now;
        return result;
    }

    /// T-0522 (ADR 057, section 5): makes this run a follower: on a matching cluster with several
    /// gateways only gateway 1 sends the end of day's commands, and every other gateway runs the
    /// local steps when it sees the cut ([#onCut]). Its triggers do nothing, and an operator's run
    /// is refused.
    public void follow() {
        this.follower = true;
    }

    /// Whether this run follows gateway 1's end of day (T-0522).
    ///
    /// @return whether a follower
    public boolean isFollower() {
        return follower;
    }

    /// T-0522 (ADR 057, section 5): a follower's local steps at the end of `businessDate`, when it sees
    /// the cut that gateway 1 sent: its daily volume counters are reset and the date is recorded.
    /// Called on the outbound poller's thread; does nothing on gateway 1, whose run did both.
    ///
    /// @param businessDate the cut's business date
    public synchronized void onCut(final LocalDate businessDate) {
        if (!follower || ledger.isCompleted(businessDate)) {
            return;
        }
        dailyVolumeStore.resetAll();
        ledger.markCompleted(businessDate);
        lastResult = new Result(Outcome.COMPLETED, businessDate, "followed gateway 1's cut: daily volumes reset");
        lastRunAt = venueClock.instant();
        LOG.info("END_OF_DAY: businessDate={}: followed gateway 1's cut (daily volumes reset)", businessDate);
    }

    /// T-0307 (ADR 049): where the run sends the RFQ engine its `EOD_CUT`, where RFQ runs: told the
    /// business date (`yyyymmdd`), returns whether the engine took it.
    ///
    /// @param cut sends the RFQ cut, or `null` where RFQ does not run
    public void setRfqCut(final @Nullable LongPredicate cut) {
        this.rfqCut = cut;
    }

    private Result doRun(final LocalDate businessDate, final String principal, final String reason,
            final Instant now) {
        LOG.info("END_OF_DAY: businessDate={} principal={} reason='{}': started", businessDate, principal, reason);
        if (!matchingTransport.send(new MutableMatchingCommand()
                .commandType(CommandType.CANCEL_ALL_DAY.wireValue()))) {
            LOG.error("END_OF_DAY: businessDate={}: the Day-order cancel was not taken (queue full); not completed",
                    businessDate);
            return new Result(Outcome.FAILED, businessDate, "the Day-order cancel was not taken; try again");
        }
        // T-0247: the end of the day in the command log and the event stream, after the cancel.
        if (!matchingTransport.send(new MutableMatchingCommand()
                .commandType(CommandType.EOD_CUT.wireValue())
                .price(businessDate.getYear() * 10_000L + businessDate.getMonthValue() * 100L
                        + businessDate.getDayOfMonth()))) {
            LOG.error("END_OF_DAY: businessDate={}: the EOD_CUT marker was not taken (queue full); not completed",
                    businessDate);
            return new Result(Outcome.FAILED, businessDate, "the end-of-day marker was not taken; try again");
        }
        // T-0307 (ADR 049): the end of the day in the RFQ engine's log and journal too, after matching's.
        LongPredicate rfq = rfqCut;
        if (rfq != null && !rfq.test(businessDate.getYear() * 10_000L + businessDate.getMonthValue() * 100L
                + businessDate.getDayOfMonth())) {
            LOG.error("END_OF_DAY: businessDate={}: the RFQ EOD_CUT marker was not taken (queue full); not completed",
                    businessDate);
            return new Result(Outcome.FAILED, businessDate, "the RFQ end-of-day marker was not taken; try again");
        }
        Consumer<LocalDate> settle = settlement;
        if (settle != null) {
            try {
                settle.accept(businessDate);
            } catch (final RuntimeException e) {
                LOG.error("END_OF_DAY: businessDate={}: settlement failed; not completed", businessDate, e);
                return new Result(Outcome.FAILED, businessDate, "settlement failed: " + e);
            }
        }
        dailyVolumeStore.resetAll();
        int preOpened = 0;
        for (final Integer instrumentId : instrumentIds) {
            // An instrument still in its session (an operator ran end of day early, or a day
            // that was missed is caught up mid-session) keeps trading; the schedule moves it.
            // T-0250: marked as the schedule's move, so that a halted instrument stays halted.
            // T-0291: an instrument whose break is CLOSED stays closed until its open.
            if (sessions.stateAt(instrumentId, now).state() == TradingState.CLOSED
                    && sessions.breakState(instrumentId) == BreakState.PRE_OPEN) {
                MutableMatchingCommand preOpen = new MutableMatchingCommand()
                        .commandType(CommandType.STATE_TRANSITION.wireValue())
                        .instrumentId(instrumentId)
                        .quantity(TradingState.PRE_OPEN.wireValue())
                        .displayQuantity(AuctionSubPhase.NONE.wireValue() + 1L)
                        .minQuantity(TradingScheduler.SCHEDULED_MARKER);
                if (matchingTransport.send(preOpen)) {
                    preOpened++;
                }
            }
        }
        ledger.markCompleted(businessDate);
        String detail = "Day orders cancelled" + (settle != null ? ", settlement cut run" : "")
                + ", daily volumes reset, " + preOpened + " instrument(s) moved to PRE_OPEN";
        LOG.info("END_OF_DAY: businessDate={}: completed ({})", businessDate, detail);
        return new Result(Outcome.COMPLETED, businessDate, detail);
    }

    /// The schedule's trigger: the matching layer has reported the instrument `CLOSED`, or held
    /// halted or suspended at the end of its trading day, whose day is closed out all the same
    /// (T-0250, Feature 016 Rule PH-9). Called on the thread that delivers the instrument's
    /// `PHASE_CHANGE`; does not block.
    ///
    /// Nothing happens unless the instrument's trading day has ended by the schedule: an
    /// instrument closed by an operator inside its session, or after the closing uncross but
    /// before the post-close end, is not at its end of day.
    ///
    /// @param instrumentId the instrument that closed
    public void onInstrumentClosed(final int instrumentId) {
        if (follower) {
            return;
        }
        if (trigger != Trigger.SCHEDULE) {
            return;
        }
        Instant now = venueClock.instant();
        if (sessions.stateAt(instrumentId, now).state() != TradingState.CLOSED) {
            return;
        }
        LocalDate ended = sessions.lastSessionEnded(instrumentId, now);
        if (ended == null || ledger.isCompleted(ended)) {
            return;
        }
        // A later session has opened since that day ended: this close belongs to the session
        // now running (its closing uncross, before its post-close end), not to that day.
        if (sessions.nextOpenMillis(instrumentId, sessions.sessionEndOf(instrumentId, ended)) <= now.toEpochMilli()) {
            return;
        }
        boolean first;
        boolean all;
        synchronized (closedLock) {
            if (!ended.equals(closingDate)) {
                closingDate = ended;
                closedInstruments.clear();
            }
            first = closedInstruments.add(instrumentId);
            all = closedInstruments.containsAll(dailyInstrumentIds);
        }
        if (first) {
            // The instrument's own Day orders go when it closes; the rest waits for the last one.
            matchingTransport.send(new MutableMatchingCommand()
                    .commandType(CommandType.CANCEL_ALL_DAY.wireValue())
                    .instrumentId(instrumentId).quantity(ONE_INSTRUMENT));
            LOG.info("END_OF_DAY: instrument {} closed for {}; its Day orders are cancelled", instrumentId, ended);
        }
        if (all) {
            submit(ended, "schedule", "every instrument's trading day has ended");
        }
    }

    /// The start-up trigger (ADR-040 "Catch up"): if a trading day ended while the venue was
    /// down, its end of day is run now.
    ///
    /// A venue with no record of a completed end of day has nothing to catch up. Started inside
    /// trading hours, it records the latest trading day that has ended as its starting point
    /// and runs nothing. Started outside them, it runs the end of day of the day that just
    /// ended: its instruments are about to be reported closed, and that day is closed out once.
    ///
    /// @return what was done, or `null` if nothing was due
    public @Nullable Result catchUp() {
        // T-0522: a follower catches nothing up; gateway 1 does.
        return follower ? null : catchUpDue();
    }

    private @Nullable Result catchUpDue() {
        LocalDate due = lastDayEnded(venueClock.instant());
        if (due == null) {
            return null;
        }
        if (ledger.lastCompleted() == null && trigger == Trigger.ADMIN_CUT) {
            // T-0248: a venue with no end of day on record starts from the last cut that passed.
            ledger.markCompleted(due);
            LOG.info("END_OF_DAY: no end of day on record; starting from {}, the last administrative cut ({})", due,
                    ledger.isDurable() ? "recorded" : "in memory only: a restart starts afresh");
            return null;
        }
        if (ledger.lastCompleted() == null) {
            Instant now = venueClock.instant();
            boolean allClosed = true;
            for (final Integer instrumentId : dailyInstrumentIds) {
                allClosed &= sessions.stateAt(instrumentId, now).state() == TradingState.CLOSED;
            }
            if (allClosed) {
                // Started outside trading hours with no record: the day that just ended is closed
                // out now, as its close would have done, instead of leaving it to chance whether
                // an instrument's CLOSED report gets here first.
                return run(due, "start-up", "started after the trading day ended, with no end of day on record");
            }
            ledger.markCompleted(due);
            LOG.info("END_OF_DAY: no end of day on record; starting from {} ({})", due,
                    ledger.isDurable() ? "recorded" : "in memory only: a restart starts afresh");
            return null;
        }
        if (ledger.isCompleted(due)) {
            return null;
        }
        List<Result> results = catchUpTo(due, "start-up", "end of day was missed");
        return results.isEmpty() ? null : results.get(results.size() - 1);
    }

    /// T-0254 — runs every trading day after the last completed one up to `upTo`, oldest first,
    /// and stops at the first that fails. With no completed day on record, runs `upTo` only.
    ///
    /// @param upTo the last business date to run
    /// @param principal who started it
    /// @param reason why
    /// @return what each run did, in date order
    public synchronized List<Result> catchUpTo(final LocalDate upTo, final String principal, final String reason) {
        List<Result> results = new ArrayList<>();
        LocalDate last = ledger.lastCompleted();
        if (last == null) {
            results.add(run(upTo, principal, reason));
            return results;
        }
        for (LocalDate date = last.plusDays(1); !date.isAfter(upTo); date = date.plusDays(1)) {
            if (!sessions.isTradingDay(date)) {
                continue;
            }
            String why = date.equals(upTo) ? reason : reason + " (catching up to " + upTo + ")";
            Result result = run(date, principal, why);
            results.add(result);
            if (result.outcome() == Outcome.FAILED) {
                LOG.warn("END_OF_DAY: catching up stopped at {}: {}", date, result.detail());
                break;
            }
        }
        return results;
    }

    /// T-0254 — the trading days that have ended and have no end of day yet.
    ///
    /// @param at the moment
    /// @return how many; 0 when up to date or with no completed day on record
    public int tradingDaysBehind(final Instant at) {
        LocalDate last = ledger.lastCompleted();
        LocalDate ended = lastDayEnded(at);
        if (last == null || ended == null) {
            return 0;
        }
        int behind = 0;
        for (LocalDate date = last.plusDays(1); !date.isAfter(ended); date = date.plusDays(1)) {
            if (sessions.isTradingDay(date)) {
                behind++;
            }
        }
        return behind;
    }

    /// The latest trading day that has ended for every instrument that follows the daily
    /// schedule by `at`.
    ///
    /// @param at the moment
    /// @return that date, or `null` if there is none (as in a venue whose instruments all trade
    ///         continuously)
    public @Nullable LocalDate lastDayEnded(final Instant at) {
        LocalTime cutTime = adminCutTime;
        if (cutTime != null) {
            return lastCut(at, cutTime);
        }
        LocalDate latest = null;
        for (final Integer instrumentId : dailyInstrumentIds) {
            LocalDate ended = sessions.lastSessionEnded(instrumentId, at);
            if (ended == null) {
                return null;
            }
            if (latest == null || ended.isBefore(latest)) {
                latest = ended;
            }
        }
        return latest;
    }

    /// T-0248 — the trigger `ADMIN_CUT`: runs the end of day of each trading day whose
    /// administrative cut has passed and has none yet, oldest first (ADR-040: catch up, once per
    /// business date). Called by a poll every `market.eod.admin-cut-check-interval-ms` (default
    /// 60 s), so a cut is run within that of its time.
    ///
    /// @return what the last run did, or `null` if none was due (or the trigger is another)
    public @Nullable Result onAdminCutCheck() {
        if (follower) {
            return null;
        }
        LocalTime cutTime = adminCutTime;
        if (cutTime == null) {
            return null;
        }
        LocalDate due = lastCut(venueClock.instant(), cutTime);
        if (due == null || ledger.isCompleted(due)) {
            return null;
        }
        if (ledger.lastCompleted() == null) {
            return catchUp();
        }
        List<Result> results = catchUpTo(due, "admin-cut", "the administrative cut at " + cutTime);
        return results.isEmpty() ? null : results.get(results.size() - 1);
    }

    /// T-0248 — the next administrative cut after `at`.
    ///
    /// @param at the moment
    /// @return when it is, or `null` with another trigger
    public @Nullable Instant nextAdminCut(final Instant at) {
        LocalTime cutTime = adminCutTime;
        if (cutTime == null) {
            return null;
        }
        LocalDate date = at.atZone(sessions.zone()).toLocalDate();
        for (int i = 0; i < MAX_DAYS_TO_A_TRADING_DAY; i++, date = date.plusDays(1)) {
            Instant cut = date.atTime(cutTime).atZone(sessions.zone()).toInstant();
            if (cut.isAfter(at) && sessions.isTradingDay(date)) {
                return cut;
            }
        }
        return null;
    }

    /// The latest trading day whose administrative cut is at or before `at`.
    private @Nullable LocalDate lastCut(final Instant at, final LocalTime cutTime) {
        ZonedDateTime local = at.atZone(sessions.zone());
        LocalDate date = local.toLocalDate();
        if (local.toLocalTime().isBefore(cutTime)) {
            date = date.minusDays(1);
        }
        for (int i = 0; i < MAX_DAYS_TO_A_TRADING_DAY; i++, date = date.minusDays(1)) {
            if (sessions.isTradingDay(date)) {
                return date;
            }
        }
        return null;
    }

    /// The business date an operator's run is for when none is named: the latest trading day
    /// that has ended, or today if none has.
    ///
    /// @return the date
    public LocalDate defaultBusinessDate() {
        Instant now = venueClock.instant();
        LocalDate ended = lastDayEnded(now);
        return ended != null ? ended : now.atZone(sessions.zone()).toLocalDate();
    }

    /// Whether the schedule starts the run.
    ///
    /// @return the trigger
    public Trigger trigger() {
        return trigger;
    }

    /// The result of the last run in this process.
    ///
    /// @return the result, or `null` if none has run
    public @Nullable Result lastResult() {
        return lastResult;
    }

    /// The end-of-day run as a timed task (ADR-040 rule 2.7).
    ///
    /// @return its status
    public TimedTaskStatus timedTask() {
        Result last = lastResult;
        LocalDate completed = ledger.lastCompleted();
        // T-0254: whether it is behind, and by how much.
        int behind = tradingDaysBehind(venueClock.instant());
        String state = behind == 0 ? "up to date" : "behind: " + behind + " trading day(s) not run";
        return new TimedTaskStatus(
                "end-of-day/run/" + trigger + "/last-completed-" + (completed == null ? "none" : completed),
                nextAdminCut(venueClock.instant()), lastRunAt,
                last == null && behind == 0 ? TimedTaskStatus.NOT_YET : lastOutcome(last) + "; " + state);
    }

    private static String lastOutcome(final @Nullable Result last) {
        return last == null ? TimedTaskStatus.NOT_YET
                : last.outcome() + " for " + last.businessDate() + ": " + last.detail();
    }

    /// Forgets every completed end of day and every close seen. For the test reset between
    /// system tests (`TestResetService`), which move the venue clock across business dates in
    /// both directions; never called in a venue that is not under test.
    public synchronized void reset() {
        synchronized (closedLock) {
            closingDate = null;
            closedInstruments.clear();
        }
        ledger.reset();
        lastResult = null;
        lastRunAt = null;
    }

    /// Stops the thread that runs schedule-triggered end of days.
    public synchronized void stop() {
        ExecutorService running = executor;
        if (running != null) {
            running.shutdownNow();
            executor = null;
        }
    }

    private synchronized void submit(final LocalDate businessDate, final String principal, final String reason) {
        ExecutorService runOn = executor;
        if (runOn == null) {
            runOn = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "end-of-day");
                t.setDaemon(true);
                return t;
            });
            executor = runOn;
        }
        runOn.execute(() -> {
            try {
                // T-0254: and any day before it the ledger is behind on.
                catchUpTo(businessDate, principal, reason);
            } catch (final RuntimeException e) {
                LOG.error("END_OF_DAY: businessDate={}: failed", businessDate, e);
            }
        });
    }

    /// Whether the schedule starts the end-of-day run (`market.eod.trigger`).
    public enum Trigger {
        /// The run starts when every instrument's trading day has ended.
        SCHEDULE,
        /// Only an operator (or a scheduler outside the venue, through the admin API) starts it.
        MANUAL,
        /// T-0248: the administrative cut, at `market.eod.admin-cut-time` on each trading day, while
        /// the instruments keep trading (Feature 029 Rule EOD-1).
        ADMIN_CUT
    }

    /// How a run ended.
    public enum Outcome {
        /// The run was done.
        COMPLETED,
        /// End of day had already been completed for the date; nothing was done.
        ALREADY_COMPLETED,
        /// The run did not complete; it can be started again.
        FAILED
    }

    /// The result of a run.
    ///
    /// @param outcome how it ended
    /// @param businessDate the business date it was for
    /// @param detail what was done, or why not
    public record Result(Outcome outcome, LocalDate businessDate, String detail) {
    }
}
