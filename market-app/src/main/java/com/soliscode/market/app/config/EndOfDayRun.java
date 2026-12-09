/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.BreakState;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

/// The venue's end of day (ADR-040 decision 5, Feature 029; T-0523, ADR 061 section 3): started by the
/// schedule, by an operator, by the administrative cut, or at start-up for a day that was missed.
///
/// It has two jobs that do not depend on each other *(user, 2026-12-06: "Settlement owns its catch-up")*:
///
///   - **Closing a date in every shard** ([#run]): one `CLOSE_DAY(D)`, a venue command
///     ([VenueCommandSender]), that every shard applies once. The shard decides: a date it has closed
///     changes nothing, a later one closes every date up to it and cancels its Day orders. The date is in
///     each shard's state; nothing here saves one. What the run knows of each shard comes from the
///     shards' `DAY_CLOSED` records ([ShardDays]).
///   - **Settling every date that every shard has closed** ([#settleClosedDates]): each trading date that
///     has no settlement file, from the shards' first settled date up to the latest date every shard has
///     closed (`C`), oldest first, stopping at the first that fails. The files and the shards' state are
///     durable, so every path (a run, a trigger, an operator, a start-up after any failure) finds the same
///     dates.
///
/// **RFQ cuts go out in date order** ([#sendRfqCuts]): with a date's close, the RFQ engine's cut for it,
/// and before it the cut of every trading date after the RFQ source's latest marker; a refused one stops
/// the rest.
///
/// **The triggers.** The schedule ([#onInstrumentClosed]), the administrative cut ([#onAdminCutCheck]),
/// an operator ([#run]) and start-up ([#catchUp]). The triggers send no close for a date every shard has
/// closed, and settle what is owed.
///
/// **Followers** (gateways other than gateway 1 on a matching cluster, ADR 057 section 5) run nothing:
/// every gateway resets its daily volumes and sessions from the shards' records.
///
/// Thread safety: [#run] is serialised; [#onInstrumentClosed] does not block.
public final class EndOfDayRun {

    private static final Logger LOG = LoggerFactory.getLogger(EndOfDayRun.class);
    /// T-0248: how far a search for a trading day goes (a calendar with no trading day for a year has no
    /// administrative cut).
    private static final int MAX_DAYS_TO_A_TRADING_DAY = 400;
    /// `quantity` of a `CANCEL_ALL_DAY` for one instrument (`MatchingInstruments.ONE_INSTRUMENT`).
    private static final long ONE_INSTRUMENT = 1L;
    /// T-0617: how often a run looks whether RFQ's settlement source has caught up.
    private static final long RFQ_SOURCE_POLL_NANOS = 20_000_000L;

    /// Settlement as the run uses it.
    public interface Settlement {

        /// Settles a business date (writes nothing when its file exists).
        ///
        /// @param businessDate the date
        /// @param firstSettled the first date this log settles (T-0599, ADR 062 section 1)
        void settle(LocalDate businessDate, LocalDate firstSettled);

        /// Whether a date is settled: its settlement file is there, or a record its file needs was let go of.
        ///
        /// @param businessDate the date
        /// @param firstSettled the first date this log settles
        /// @return `true` if it is settled
        boolean isSettled(LocalDate businessDate, LocalDate firstSettled);

        /// T-0599 (ADR 062, section 2): starts reading the records, at the run's start-up; `caughtUp` is called
        /// once, on a thread of settlement's, when every source has read what it found when it started. Sources
        /// that read nothing of their own (off a matching cluster) never call it.
        ///
        /// @param caughtUp called once the sources have caught up
        default void start(final Runnable caughtUp) {
            // nothing to read
        }
    }

    private final Transport<MatchingCommand, MatchingEvent> matchingTransport;
    private final VenueCommandSender venue;
    private final ShardDays days;
    private final List<Integer> instrumentIds;
    /// The instruments that follow the daily schedule (T-0256): the ones whose close ends a day.
    private final List<Integer> dailyInstrumentIds;
    private final TradingSessions sessions;
    private final VenueClock venueClock;
    private final @Nullable Settlement settlement;
    /// T-0599: whether settlement's sources were started.
    private boolean settlementStarted;
    private final Trigger trigger;
    /// T-0248: the administrative cut's time of day, with trigger `ADMIN_CUT`.
    private final @Nullable LocalTime adminCutTime;
    private final Duration closeTimeout;
    /// T-0307: sends the RFQ engine its end-of-day cut (`yyyymmdd`); `null` where RFQ does not run.
    private volatile @Nullable LongPredicate rfqCut;
    /// T-0523: the latest date of any RFQ marker the RFQ source holds (`yyyymmdd`, 0 if none).
    private volatile LongSupplier rfqLatestMarker = () -> 0L;
    /// The latest date whose RFQ cut this process has sent and the engine took (`yyyymmdd`, 0 if none).
    private long rfqCutThrough;
    private volatile boolean follower;

    private final Object closedLock = new Object();
    private @Nullable LocalDate closingDate;
    private final Set<Integer> closedInstruments = new HashSet<>();
    private final Object executorLock = new Object();
    private @Nullable ExecutorService executor;
    private volatile @Nullable Result lastResult;
    private volatile @Nullable Instant lastRunAt;
    /// The close a run is waiting on: its date and venue id; 0 for none.
    /// The closes a run waits on, by venue id: each one's date (review of T-0523: a later date's close does
    /// not replace an earlier one's, whose late answers then complete its own run).
    private final java.util.concurrent.ConcurrentHashMap<Long, LocalDate> waiting =
            new java.util.concurrent.ConcurrentHashMap<>();
    /// T-0617 (Codex's branch review): the RFQ note of each close waited on, so that a close completed by a late answer
    /// keeps an RFQ cut not sent (the run then fails until a trigger sends it).
    private final java.util.concurrent.ConcurrentHashMap<Long, String> waitingRfq =
            new java.util.concurrent.ConcurrentHashMap<>();

    /// Creates the end-of-day run.
    ///
    /// @param matchingTransportArg the session-side matching transport (one instrument's Day-order
    ///        cancel, the moves to `PRE_OPEN`)
    /// @param venueArg sends the close to every shard
    /// @param daysArg what the run knows of each shard's date
    /// @param instrumentIdsArg every instrument of the venue
    /// @param sessionsArg the schedules and the trading calendar
    /// @param venueClockArg the venue clock
    /// @param settlementArg settlement, or `null` where it is not configured
    /// @param triggerArg what starts the run
    /// @param adminCutTimeArg the administrative cut's time of day; required with trigger `ADMIN_CUT`
    /// @param closeTimeoutArg how long a run waits for every shard's answer (`market.eod.close-timeout`)
    public EndOfDayRun(
            final Transport<MatchingCommand, MatchingEvent> matchingTransportArg,
            final VenueCommandSender venueArg,
            final ShardDays daysArg,
            final List<Integer> instrumentIdsArg,
            final TradingSessions sessionsArg,
            final VenueClock venueClockArg,
            final @Nullable Settlement settlementArg,
            final Trigger triggerArg,
            final @Nullable LocalTime adminCutTimeArg,
            final Duration closeTimeoutArg) {
        if (triggerArg == Trigger.ADMIN_CUT && adminCutTimeArg == null) {
            throw new IllegalArgumentException("trigger ADMIN_CUT needs market.eod.admin-cut-time");
        }
        this.adminCutTime = triggerArg == Trigger.ADMIN_CUT ? adminCutTimeArg : null;
        this.matchingTransport = matchingTransportArg;
        this.venue = venueArg;
        this.days = daysArg;
        this.instrumentIds = List.copyOf(instrumentIdsArg);
        this.dailyInstrumentIds = instrumentIdsArg.stream().filter(id -> !sessionsArg.isContinuous(id)).toList();
        this.sessions = sessionsArg;
        this.venueClock = venueClockArg;
        this.settlement = settlementArg;
        this.trigger = triggerArg;
        this.closeTimeout = closeTimeoutArg;
        daysArg.onComplete(this::closeCompleted);
    }

    /// Closes `businessDate` in every shard, and settles what every shard has closed.
    ///
    /// @param businessDate the business date
    /// @param principal who started it (an operator, `schedule`, `start-up`)
    /// @param reason why
    /// @return what happened
    public synchronized Result run(final LocalDate businessDate, final String principal, final String reason) {
        return close(businessDate, false, false, principal, reason);
    }

    private synchronized Result close(final LocalDate businessDate, final boolean start, final boolean startUp,
            final String principal, final String reason) {
        Instant now = venueClock.instant();
        Result result;
        if (!venue.ready()) {
            result = new Result(Outcome.FAILED, businessDate, "this gateway has not read its state back (a spare): "
                    + "the end of day runs on the gateway that holds the binding");
            LOG.warn("END_OF_DAY: businessDate={} principal={}: {}", businessDate, principal, result.detail());
        } else if (follower) {
            result = new Result(Outcome.FAILED, businessDate, "gateway 1 runs the end of day; this gateway follows "
                    + "the shards' records (ADR 057)");
            LOG.warn("END_OF_DAY: businessDate={} principal={}: {}", businessDate, principal, result.detail());
        } else if (waitingFor(businessDate) != 0L) {
            result = new Result(Outcome.WAITING, businessDate, "waiting for shard(s) "
                    + days.missing(waitingFor(businessDate))
                    + " to report the close of " + businessDate + "; the rest follows when they do");
        } else {
            result = doClose(businessDate, start, startUp, principal, reason, now);
        }
        lastResult = result;
        lastRunAt = now;
        return result;
    }

    private Result doClose(final LocalDate businessDate, final boolean start, final boolean startUp,
            final String principal, final String reason, final Instant now) {
        LOG.info("END_OF_DAY: businessDate={} principal={} reason='{}': close sent{}", businessDate, principal,
                reason, start ? " as a start" : "");
        long date = DayClose.toNumber(businessDate);
        long id;
        MutableMatchingCommand command = new MutableMatchingCommand().commandType(CommandType.CLOSE_DAY.wireValue())
                .instrumentId(-1).price(date).quantity(start ? 1L : 0L).clOrdId("");
        long[] given = new long[1];
        id = venue.send(command, expected -> { // the answers are expected before they can come
            given[0] = expected;
            days.expect(expected);
        });
        if (id < 0) {
            days.forget(given[0]);
            return new Result(Outcome.FAILED, businessDate, "the close was not taken (queue full); try again");
        }
        String rfq = sendRfqCuts(businessDate);
        // What the run waits on is set before it waits: an answer that completes the close as the wait times
        // out finds it, and its completion task runs once this run has let go of the monitor.
        waitingRfq.put(id, rfq);
        waiting.put(id, businessDate);
        int[] answers = days.await(id, closeTimeout);
        if (answers == null) {
            LOG.warn("END_OF_DAY: businessDate={}: shard(s) {} have not reported the close in {}; the rest follows "
                    + "when they do", businessDate, days.missing(id), closeTimeout);
            return new Result(Outcome.WAITING, businessDate, "waiting for shard(s) " + days.missing(id)
                    + " to report the close; the rest follows when they do" + rfq);
        }
        waiting.remove(id);
        waitingRfq.remove(id);
        days.forget(id);
        return afterClose(businessDate, answers, startUp, rfq, now);
    }

    private Result afterClose(final LocalDate businessDate, final int[] answers, final boolean startUp,
            final String rfq, final Instant now) {
        boolean closed = false;
        boolean started = true;
        for (final int outcome : answers) {
            closed |= outcome == DayClose.CLOSED;
            started &= outcome == DayClose.STARTED || outcome == DayClose.ALREADY_AT_START;
        }
        if (started && !closed) {
            // T-0617 (Codex's branch review): the starting point stands in the shards, but an RFQ cut not sent leaves
            // the run failed until a trigger sends it.
            Outcome atStart = rfq.isEmpty() ? Outcome.STARTED : Outcome.FAILED;
            LOG.info("END_OF_DAY: businessDate={}: a starting point; nothing to settle ({})", businessDate, atStart);
            return new Result(atStart, businessDate, "starting point " + businessDate + rfq);
        }
        int preOpened = closed || startUp ? preOpen(now) : 0;
        String settled = settleClosedDates();
        // a refused RFQ cut leaves the run incomplete until a trigger sends it again (Codex's branch review)
        boolean failed = settled.startsWith("settlement failed") || !rfq.isEmpty();
        Outcome outcome = failed ? Outcome.FAILED : closed ? Outcome.COMPLETED : Outcome.ALREADY_COMPLETED;
        String detail = (closed ? "closed in every shard" : "every shard had closed " + businessDate)
                + rfq + "; " + settled + (preOpened > 0 ? "; " + preOpened + " instrument(s) moved to PRE_OPEN" : "");
        LOG.info("END_OF_DAY: businessDate={}: {} ({})", businessDate, outcome, detail);
        return new Result(outcome, businessDate, detail);
    }

    /// The close the run stopped waiting on has been reported by every shard: the rest of its run.
    private void closeCompleted(final long id) {
        if (!waiting.containsKey(id)) {
            return;
        }
        submitTask(() -> {
            synchronized (this) {
                LocalDate date = waiting.remove(id);
                String rfq = waitingRfq.remove(id);
                if (date == null) {
                    return;
                }
                int[] answers = days.forget(id);
                if (answers != null) {
                    Result result = afterClose(date, answers, false, rfq == null ? "" : rfq, venueClock.instant());
                    lastResult = result;
                    lastRunAt = venueClock.instant();
                }
            }
        });
    }

    /// The venue id of the close a run waits on for `date`, 0 for none.
    private long waitingFor(final LocalDate date) {
        for (final java.util.Map.Entry<Long, LocalDate> each : waiting.entrySet()) {
            if (each.getValue().equals(date)) {
                return each.getKey();
            }
        }
        return 0L;
    }

    /// T-0523 (ADR 061, section 3): sends the RFQ engine its cut for `businessDate`, and before it the
    /// cut of every trading date after the RFQ source's latest marker, oldest first; a refused one stops
    /// the rest.
    ///
    /// @return a note for the result, empty if all went
    private String sendRfqCuts(final LocalDate businessDate) {
        LongPredicate cut = rfqCut;
        long wanted = DayClose.toNumber(businessDate);
        if (cut == null || rfqCutThrough >= wanted) {
            return ""; // taken in this process already: no scan of the RFQ source (the triggers poll)
        }
        long latest = awaitRfqLatestMarker();
        if (latest < 0L) {
            // T-0617 (ADR 067, section 6): RFQ's settlement source has not read RFQ's output to its end, so the cuts
            // it has not read yet would be sent again: none is sent; the run fails until a later one sends them.
            LOG.error("END_OF_DAY: RFQ's settlement source has not read RFQ's output to its end in {}: no RFQ cut is "
                    + "sent for {}", closeTimeout, businessDate);
            return "; RFQ's settlement source has not read RFQ's output to its end: the RFQ cut for " + businessDate
                    + " was not sent (it is sent by the next run)";
        }
        // With no marker yet, from the shards' first settled date, so a refused first cut is sent again before a
        // later date's (Codex's branch review).
        LocalDate firstOwed = firstSettled(businessDate);
        LocalDate from = latest > 0L ? DayClose.toDate(latest).plusDays(1)
                : firstOwed != null && firstOwed.isBefore(businessDate) ? firstOwed : businessDate;
        for (LocalDate date = from; !date.isAfter(businessDate); date = date.plusDays(1)) {
            if (!date.equals(businessDate) && !sessions.isTradingDay(date)) {
                continue;
            }
            if (!cut.test(DayClose.toNumber(date))) {
                LOG.error("END_OF_DAY: the RFQ end-of-day marker for {} was not taken (queue full)", date);
                return "; the RFQ cut for " + date + " was not taken (it is sent again by the next run)";
            }
        }
        rfqCutThrough = wanted;
        return "";
    }

    /// T-0617 (ADR 067, section 6): the RFQ source's latest marker date, once it has read RFQ's output to its end,
    /// waited for up to `market.eod.close-timeout`.
    ///
    /// @return the date (`yyyymmdd`, 0 if none), or a negative value if the source has not caught up in time
    private long awaitRfqLatestMarker() {
        long deadline = System.nanoTime() + closeTimeout.toNanos();
        long latest = rfqLatestMarker.getAsLong();
        while (latest < 0L && System.nanoTime() - deadline < 0) {
            java.util.concurrent.locks.LockSupport.parkNanos(RFQ_SOURCE_POLL_NANOS);
            if (Thread.currentThread().isInterrupted()) {
                return latest;
            }
            latest = rfqLatestMarker.getAsLong();
        }
        return latest;
    }

    /// T-0523 (ADR 061, section 3): settles every trading date with no settlement file from the shards'
    /// first settled date up to `C`, oldest first, stopping at the first that fails.
    ///
    /// @return what was done, for the result: "settlement failed ..." on a failure
    synchronized String settleClosedDates() {
        Settlement settle = settlement;
        LocalDate upTo = days.closedByAll();
        if (settle == null || upTo == null) {
            return settle == null ? "no settlement configured" : "nothing every shard has closed yet";
        }
        LocalDate first = firstSettled(upTo);
        if (first == null) {
            return "settled up to " + upTo;
        }
        int done = 0;
        for (LocalDate date = first; !date.isAfter(upTo); date = date.plusDays(1)) {
            if (!sessions.isTradingDay(date) || settle.isSettled(date, first)) {
                continue;
            }
            try {
                settle.settle(date, first);
                done++;
            } catch (final RuntimeException e) {
                LOG.error("END_OF_DAY: settlement of {} failed; it is retried by the next trigger", date, e);
                return "settlement failed for " + date + ": " + e.getMessage();
            }
        }
        return done == 0 ? "settled up to " + upTo : done + " date(s) settled up to " + upTo;
    }

    /// The first date this log can settle: the latest of the shards' first settled dates (the trading day
    /// after a starting point, or the date of a first close); a date before it has no record in this log, so
    /// an older log's file, or one a test left, does not reach back into it. `null` if a shard is unknown.
    private @Nullable LocalDate firstSettled(final LocalDate upTo) {
        return days.firstSettled(upTo);
    }

    /// Moves each instrument outside its trading hours to `PRE_OPEN`, as the schedule's move (T-0250: a
    /// halted one stays; T-0291: one whose break is `CLOSED` stays closed until its open).
    private int preOpen(final Instant now) {
        int preOpened = 0;
        for (final Integer instrumentId : instrumentIds) {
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
        return preOpened;
    }

    /// T-0522 (ADR 057, section 5): makes this run a follower: on a matching cluster with several
    /// gateways only gateway 1 sends the close. Its triggers do nothing, and an operator's run is refused.
    public void follow() {
        this.follower = true;
    }

    /// Whether this run follows gateway 1's end of day (T-0522).
    ///
    /// @return whether a follower
    public boolean isFollower() {
        return follower;
    }

    /// T-0307 (ADR 049): where the run sends the RFQ engine its `EOD_CUT`, where RFQ runs: told the
    /// business date (`yyyymmdd`), returns whether the engine took it.
    ///
    /// @param cut sends the RFQ cut, or `null` where RFQ does not run
    public void setRfqCut(final @Nullable LongPredicate cut) {
        this.rfqCut = cut;
    }

    /// T-0523: the latest date of any RFQ marker the RFQ source holds.
    ///
    /// @param latest gives it (`yyyymmdd`, 0 if none)
    public void setRfqLatestMarker(final LongSupplier latest) {
        this.rfqLatestMarker = latest;
    }

    /// The schedule's trigger: the matching layer has reported the instrument `CLOSED`, or held halted or
    /// suspended at the end of its trading day (T-0250). Called on the thread that delivers the
    /// instrument's `PHASE_CHANGE`; does not block. Nothing happens unless its trading day has ended by
    /// the schedule.
    ///
    /// @param instrumentId the instrument that closed
    public void onInstrumentClosed(final int instrumentId) {
        if (follower || trigger != Trigger.SCHEDULE || !venue.ready()) {
            return;
        }
        Instant now = venueClock.instant();
        if (sessions.stateAt(instrumentId, now).state() != TradingState.CLOSED) {
            return;
        }
        LocalDate ended = sessions.lastSessionEnded(instrumentId, now);
        if (ended == null || days.reached(ended)) {
            return;
        }
        // A later session has opened since that day ended: this close belongs to the session now running.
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
            matchingTransport.send(new MutableMatchingCommand()
                    .commandType(CommandType.CANCEL_ALL_DAY.wireValue())
                    .instrumentId(instrumentId).quantity(ONE_INSTRUMENT));
            LOG.info("END_OF_DAY: instrument {} closed for {}; its Day orders are cancelled", instrumentId, ended);
        }
        if (all) {
            submitTask(() -> trigger(ended, "schedule", "every instrument's trading day has ended"));
        }
    }

    /// A trigger's run: no close for a date every shard has closed; otherwise a close. The settlement
    /// catch-up runs either way while it owes dates.
    private synchronized @Nullable Result trigger(final LocalDate due, final String principal, final String reason) {
        if (follower) {
            return null;
        }
        if (days.reached(due)) {
            String rfq = sendRfqCuts(due); // a cut refused earlier goes again before settlement needs it
            String settled = settleClosedDates();
            if (settled.startsWith("settlement failed") || !rfq.isEmpty()) {
                Result failed = new Result(Outcome.FAILED, due, settled + rfq);
                lastResult = failed;
                lastRunAt = venueClock.instant();
                return failed;
            }
            return null;
        }
        return run(due, principal, reason);
    }

    /// The start-up trigger (ADR-040 "Catch up"): closes the latest trading day that has ended, as a
    /// start when the venue starts inside trading hours or with the administrative cut, then moves the
    /// closed instruments to `PRE_OPEN` and settles what every shard has closed.
    ///
    /// @return what was done, or `null` if nothing was due
    public synchronized @Nullable Result catchUp() {
        if (follower) {
            return null;
        }
        startSettlement();
        Instant now = venueClock.instant();
        LocalDate due = lastDayEnded(now);
        if (due == null) {
            return null;
        }
        boolean allClosed = true;
        for (final Integer instrumentId : dailyInstrumentIds) {
            allClosed &= sessions.stateAt(instrumentId, now).state() == TradingState.CLOSED;
        }
        if (days.reached(due)) {
            // Every shard is known to be at or past the date (the schedule's trigger closed it as the venue
            // came up): no close; the steps the process cannot know were done, and the result stays.
            if (!days.closedByAll(due)) {
                return lastResult;
            }
            preOpen(now);
            String settled = settleClosedDates();
            if (settled.startsWith("settlement failed")) {
                lastResult = new Result(Outcome.FAILED, due, settled);
                lastRunAt = now;
            }
            return lastResult;
        }
        boolean start = trigger == Trigger.ADMIN_CUT || !allClosed;
        return close(due, start, true, "start-up", "the venue started");
    }

    /// T-0599 (ADR 062, section 2): starts settlement's sources once, at the first start-up; when they have read
    /// what they found, the settlement catch-up runs again on the end-of-day thread, so a start settles what is
    /// owed without waiting for the next trigger.
    private void startSettlement() {
        Settlement settle = settlement;
        if (settle == null || settlementStarted) {
            return;
        }
        settlementStarted = true;
        try {
            settle.start(() -> submitTask(() -> {
                String settled = settleClosedDates();
                LOG.info("END_OF_DAY: settlement's sources have caught up: {}", settled);
            }));
        } catch (final RuntimeException e) {
            // Review of T-0599: the rest of the start-up (the close, the move to PRE_OPEN) goes on; settlement then
            // fails each date, as its sources read nothing.
            LOG.error("END_OF_DAY: settlement's sources could not be started: {}", e.getMessage(), e);
        }
    }

    /// T-0523: the start-up trigger on the end-of-day thread, for a gateway on a matching cluster once it
    /// has read its state back (it holds its epochs in every shard then).
    public void catchUpLater() {
        submitTask(this::catchUp);
    }

    /// The latest trading day that has ended for every instrument that follows the daily schedule.
    ///
    /// @param at the moment
    /// @return that date, or `null` if there is none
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

    /// The trading days that have ended after the latest date every shard is known to have closed.
    ///
    /// @param at the moment
    /// @return how many, or -1 if a shard's date is not known yet
    public int tradingDaysBehind(final Instant at) {
        LocalDate known = days.lowestKnown();
        LocalDate ended = lastDayEnded(at);
        if (known == null) {
            return -1;
        }
        if (ended == null) {
            return 0;
        }
        int behind = 0;
        for (LocalDate date = known.plusDays(1); !date.isAfter(ended); date = date.plusDays(1)) {
            if (sessions.isTradingDay(date)) {
                behind++;
            }
        }
        return behind;
    }

    /// T-0248 — the trigger `ADMIN_CUT`, polled every `market.eod.admin-cut-check-interval-ms`.
    ///
    /// @return what a run did, or `null` if none was due (or the trigger is another)
    public @Nullable Result onAdminCutCheck() {
        LocalTime cutTime = adminCutTime;
        if (follower || cutTime == null || !venue.ready()) {
            return null; // a spare (no read-back yet) sends nothing: its close would fence the gateway
        }
        if (days.lowestKnown() == null) {
            // Before the start-up's close has been answered (a poll that comes first): the start-up's rule,
            // so that a venue on a new log takes the last cut as its starting point.
            return catchUp();
        }
        LocalDate due = lastCut(venueClock.instant(), cutTime);
        if (due == null) {
            return null;
        }
        return trigger(due, "admin-cut", "the administrative cut at " + cutTime);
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

    /// The business date an operator's run is for when none is named: the latest trading day that has
    /// ended, or today if none has.
    ///
    /// @return the date
    public LocalDate defaultBusinessDate() {
        Instant now = venueClock.instant();
        LocalDate ended = lastDayEnded(now);
        return ended != null ? ended : now.atZone(sessions.zone()).toLocalDate();
    }

    /// What starts the run.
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
        LocalDate closed = days.closedByAll();
        int behind = tradingDaysBehind(venueClock.instant());
        String state = behind < 0 ? "not known yet" : behind == 0 ? "up to date"
                : "behind: " + behind + " trading day(s) not closed";
        return new TimedTaskStatus(
                "end-of-day/run/" + trigger + "/closed-by-every-shard-" + (closed == null ? "none" : closed),
                nextAdminCut(venueClock.instant()), lastRunAt,
                last == null && behind <= 0 ? TimedTaskStatus.NOT_YET : lastOutcome(last) + "; " + state);
    }

    private static String lastOutcome(final @Nullable Result last) {
        return last == null ? TimedTaskStatus.NOT_YET
                : last.outcome() + " for " + last.businessDate() + ": " + last.detail();
    }

    /// Forgets every close seen and every shard's date (the test reset between system tests, which also
    /// resets the shards' dates with `RESET`); never called in a venue that is not under test.
    public synchronized void reset() {
        synchronized (closedLock) {
            closingDate = null;
            closedInstruments.clear();
        }
        days.reset();
        waiting.keySet().forEach(days::forget);
        waiting.clear();
        waitingRfq.clear();
        rfqCutThrough = 0L;
        lastResult = null;
        lastRunAt = null;
    }

    /// Stops the thread that runs schedule-triggered end of days.
    public void stop() {
        synchronized (executorLock) {
            ExecutorService running = executor;
            if (running != null) {
                running.shutdownNow();
                executor = null;
            }
        }
    }

    /// Hands a task to the end-of-day thread. Under a lock of its own, not the run's monitor: it is called on
    /// the outbound poller's thread (a close's completion, an instrument's close), which must not wait while a
    /// run settles (review of T-0523).
    private void submitTask(final Runnable task) {
        synchronized (executorLock) {
            submitLocked(task);
        }
    }

    private void submitLocked(final Runnable task) {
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
                task.run();
            } catch (final RuntimeException e) {
                LOG.error("END_OF_DAY: failed", e);
            }
        });
    }

    /// What starts the end-of-day run (`market.eod.trigger`).
    public enum Trigger {
        /// The run starts when every instrument's trading day has ended.
        SCHEDULE,
        /// Only an operator (or a scheduler outside the venue, through the admin API) starts it.
        MANUAL,
        /// T-0248: the administrative cut, at `market.eod.admin-cut-time` on each trading day, while the
        /// instruments keep trading (Feature 029 Rule EOD-1).
        ADMIN_CUT
    }

    /// How a run ended.
    public enum Outcome {
        /// Some shard closed the date, and what every shard has closed is settled.
        COMPLETED,
        /// Every shard had closed the date: nothing changed in any shard (what was owed is settled).
        ALREADY_COMPLETED,
        /// T-0523: a starting point (a venue on a new log); nothing to settle.
        STARTED,
        /// T-0523: a shard has not reported the close in time; the rest follows when it does.
        WAITING,
        /// The run did not complete (the close not taken, settlement failed); it is retried.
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
