/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.matching.AuctionUncrossDeadlineCalculator;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

/// Drives instruments through the daily trading schedule by submitting
/// `STATE_TRANSITION` commands to the matching engine's inbound
/// transport.
///
/// Each transition is a `MatchingCommand` with:
///
///   - `commandType = STATE_TRANSITION`
///   - `quantity = TradingState.ordinal()`
///   - `displayQuantity = AuctionSubPhase.ordinal() + 1` (sentinel encoding;
///       wire 0 = "not set / NONE", 1 = COLLECTING, 2 = UNCROSSING,
///       3 = NONE — the +1 shift keeps the default-zero wire value
///       safe regardless of the underlying enum declaration order)
///   - `instrumentId` = target instrument (or -1 for all)
///   - `price` = `auctionUncrossDeadlineNanos` (Feature 035 / TD-22) —
///       absolute `System.nanoTime()` deadline for the upcoming
///       uncross. Zero outside auction COLLECTING.
///
///
/// The scheduler also mirrors each state change to the
/// `SessionTradingStateCache` so `PreTradeValidator` sees the
/// new state immediately (same pattern as the admin bridge from Phase C).
///
/// In production, transitions are fired by a `ScheduledExecutorService`
/// at the configured times. In tests, transitions are fired directly via
/// `.transition(int, TradingState, AuctionSubPhase)` — or by injecting
/// `Clock.fixed(...)` for deterministic deadline computation.
///
/// Thread safety: transitions are submitted to the MPSC inbound transport,
/// which is safe for multiple producers. The session cache update runs on the
/// caller's thread (acceptable for low-frequency schedule transitions).
public class TradingScheduler {

    /// `minQuantity` of the schedule's other moves (T-0250); the matching layer's
    /// `ScheduleReconcile.SCHEDULED`. The schedule's moves do not move an instrument that is halted
    /// or suspended.
    static final long SCHEDULED_MARKER = 3L;

    private static final Logger LOG = LoggerFactory.getLogger(TradingScheduler.class);
    /// How many days ahead a boundary's next occurrence is looked for.
    private static final int DAYS_AHEAD = 366;
    /// How long [#moveTo] waits for the session layer to apply a move.
    private static final Duration MOVE_APPLY_TIMEOUT = Duration.ofSeconds(2);
    /// `minQuantity` of a `STATE_TRANSITION` that reconciles an instrument to its schedule; the
    /// matching layer's `ScheduleReconcile.MARKER`.
    private static final long RECONCILE_MARKER = 1L;
    /// `minQuantity` of a `STATE_TRANSITION` that is a scheduled open; the matching layer's
    /// `ScheduleReconcile.VIA_PRE_OPEN`.
    private static final long VIA_PRE_OPEN_MARKER = 2L;

    private final Transport<MatchingCommand, MatchingEvent> matchingTransport;
    private final SessionTradingStateCache sessionTradingStateCache;
    private final List<Integer> allInstrumentIds;
    @SuppressWarnings("UnusedVariable") // reserved for future GTD expiry scan / GTC re-validation
    private final OrderContextStore orderContextStore;
    /// ADR-040 — the trading calendar; see [#setTradingCalendar].
    private volatile TradingCalendar calendar = TradingCalendar.WEEKDAYS;
    /// ADR-040 — the schedules and the calendar, asked about a moment in time.
    private final TradingSessions sessions;
    /// T-0242 — whether [#start] reconciles each instrument's state to its schedule.
    private volatile boolean reconcileOnStart;
    /// T-0256 — the instruments that trade continuously; see [#setContinuousInstruments].
    private volatile Set<Integer> continuousInstruments = Set.of();
    /// T-0242 — what each timed task last did; see [#timedTasks].
    private final Map<String, LastFiring> lastFirings = new ConcurrentHashMap<>();

    /// F-035 / TD-22 — per-instrument schedule (resolved from
    /// `market.instruments[*].schedule`, falling back to
    /// `Schedule.equityDefaults()` per instrument). Empty for the
    /// pre-Feature-035 constructor.
    private final Map<Integer, InstrumentsProperties.InstrumentConfig.Schedule> schedules;

    /// F-035 / TD-22 — wall-clock source. `Clock.systemUTC()` (or
    /// equivalent) in production, `Clock.fixed(...)` /
    /// `Clock.offset(...)` in tests.
    private final Clock clock;
    /// T-0218 — the venue clock `clock` is a view of.
    private final VenueClock venueClock;
    /// T-0218 — counts re-arms after clock adjustments; see `scheduleBoundary`.
    private final AtomicInteger armGeneration = new AtomicInteger();

    /// F-035 / TD-22 — venue zone (e.g. `America/New_York`); paired
    /// with `clock` to materialise wall-clock target times.
    private final ZoneId zoneId;

    /// F-035 / TD-23 — uncross-deadline calculator. Built once at
    /// construction and reused across all instruments and threads.
    private final AuctionUncrossDeadlineCalculator deadlineCalculator;

    /// F-035 / TD-22 — single-thread daemon executor used to fire
    /// scheduled boundaries. Null when `start()` has not yet been
    /// invoked (or the scheduler runs in test-only mode).
    private @Nullable ScheduledExecutorService executor;

    private final List<ScheduledFuture<?>> scheduledTasks = new ArrayList<>();

    /// T-0091 Phase C-3 — optional `AdminBroadcastChannel` for publishing
    /// `MARKET_STATE_OPEN` / `MARKET_STATE_CLOSE` admin commands to
    /// `session-active` consumers. Null when no admin broadcast is wired
    /// (single-JVM tests, or admin broadcast disabled in config). When
    /// present, the scheduler publishes market-wide state changes to the
    /// channel; per-instrument trading-state commands continue to go
    /// matching-direct via `matchingTransport`.
    private final @Nullable AdminBroadcastChannel
            adminBroadcastChannel;

    /// Monotonic correlation-id source for `MARKET_STATE_*` admin records.
    private final AtomicLong marketStateCorrelationId =
            new AtomicLong();

    /// T-0091 Phase C-7 — when set, `start()` immediately publishes
    /// `MARKET_STATE_OPEN` via the admin broadcast channel. Used by the
    /// multi-process integration test to open the venue without waiting
    /// for the scheduled opening time. Defaults to false; production
    /// deployments rely on schedule-driven firing.
    private volatile boolean publishMarketOpenOnStart = false;

    /// T-0195 — this JVM's own market state, when it hosts the session layer and no admin broadcast
    /// consumer applies `MARKET_STATE_*` to it (single-JVM Topology B: the broadcast consumer runs only
    /// in role-driven deployments). Market open / close then also apply here directly.
    private volatile @Nullable MarketStateManager localMarketState;

    /// Pre-Feature-035 constructor — kept for source compatibility with
    /// existing call sites and tests. Defaults to `Clock.systemUTC()`,
    /// `ZoneId.of("UTC")`, and empty per-instrument schedules (no
    /// boundaries are scheduled by `start()`).
    ///
    /// @param matchingTransportArg matching transport
    /// @param sessionTradingStateCacheArg session trading state cache
    /// @param allInstrumentIdsArg all instrument IDs
    /// @param orderContextStoreArg order context store
    /// @param dailyVolumeStoreArg daily volume store (T-0523: not used; the volumes are reset at each shard's
    ///        close, from the log)
    public TradingScheduler(
            final Transport<MatchingCommand, MatchingEvent> matchingTransportArg,
            final SessionTradingStateCache sessionTradingStateCacheArg,
            final List<Integer> allInstrumentIdsArg,
            final OrderContextStore orderContextStoreArg,
            final DailyVolumeStore dailyVolumeStoreArg) {
        this(matchingTransportArg, sessionTradingStateCacheArg, allInstrumentIdsArg,
                orderContextStoreArg, dailyVolumeStoreArg,
                Map.of(), ZoneId.of("UTC"), VenueClock.SYSTEM.asClock(ZoneId.of("UTC")));
    }

    /// Feature 035 constructor variant accepting per-instrument
    /// schedules, a venue `ZoneId`, and an injected `Clock` for
    /// deterministic test advancement.
    ///
    /// @param matchingTransportArg matching transport
    /// @param sessionTradingStateCacheArg session trading state cache
    /// @param allInstrumentIdsArg all instrument IDs
    /// @param orderContextStoreArg order context store
    /// @param dailyVolumeStoreArg daily volume store (T-0523: not used; the volumes are reset at each shard's
    ///        close, from the log)
    /// @param schedulesArg per-instrument schedule map (empty = no
    ///        boundaries are scheduled by `start()`)
    /// @param zoneIdArg venue zone for the schedule
    /// @param clockArg wall-clock source (`Clock.systemUTC()` in
    ///        production, `Clock.fixed(...)` in tests)
    public TradingScheduler(
            final Transport<MatchingCommand, MatchingEvent> matchingTransportArg,
            final SessionTradingStateCache sessionTradingStateCacheArg,
            final List<Integer> allInstrumentIdsArg,
            final OrderContextStore orderContextStoreArg,
            final DailyVolumeStore dailyVolumeStoreArg,
            final Map<Integer, InstrumentsProperties.InstrumentConfig.Schedule> schedulesArg,
            final ZoneId zoneIdArg,
            final Clock clockArg) {
        this(matchingTransportArg, sessionTradingStateCacheArg, allInstrumentIdsArg,
                orderContextStoreArg, dailyVolumeStoreArg, schedulesArg, zoneIdArg, clockArg,
                /*adminBroadcastChannel*/ null);
    }

    /// T-0091 Phase C-3 constructor variant accepting an optional
    /// `AdminBroadcastChannel` for publishing `MARKET_STATE_OPEN` /
    /// `MARKET_STATE_CLOSE` admin commands. Null channel ⇒ market-state
    /// publishes are no-ops (single-JVM mode where tests flip
    /// `MarketStateManager.open()` directly).
    ///
    /// @param matchingTransportArg        matching transport for boundary commands
    /// @param sessionTradingStateCacheArg session trading-state cache
    /// @param allInstrumentIdsArg         all instrument ids the scheduler arms
    /// @param orderContextStoreArg        order context store
    /// @param dailyVolumeStoreArg         daily volume store (T-0523: not used)
    /// @param schedulesArg                per-instrument schedules
    /// @param zoneIdArg                   venue time zone
    /// @param clockArg                    wall-clock source
    /// @param adminBroadcastChannelArg    optional admin broadcast channel for
    ///                                    market-state commands (null = no-op)
    public TradingScheduler(
            final Transport<MatchingCommand, MatchingEvent> matchingTransportArg,
            final SessionTradingStateCache sessionTradingStateCacheArg,
            final List<Integer> allInstrumentIdsArg,
            final OrderContextStore orderContextStoreArg,
            final DailyVolumeStore dailyVolumeStoreArg,
            final Map<Integer, InstrumentsProperties.InstrumentConfig.Schedule> schedulesArg,
            final ZoneId zoneIdArg,
            final Clock clockArg,
            final @Nullable AdminBroadcastChannel
                    adminBroadcastChannelArg) {
        this(matchingTransportArg, sessionTradingStateCacheArg, allInstrumentIdsArg, orderContextStoreArg,
                dailyVolumeStoreArg, schedulesArg, zoneIdArg, VenueClock.of(clockArg), adminBroadcastChannelArg);
    }

    /// Full-fidelity constructor on the venue clock (T-0218). Boundaries are points in venue
    /// time: on a clock that runs at another speed they fire when the venue clock reaches them,
    /// and they are re-armed whenever the clock is moved.
    ///
    /// @param matchingTransportArg        transport to matching layer
    /// @param sessionTradingStateCacheArg session-layer trading state cache
    /// @param allInstrumentIdsArg         all known instrument IDs
    /// @param orderContextStoreArg        order context store
    /// @param dailyVolumeStoreArg         daily volume store (T-0523: not used)
    /// @param schedulesArg                per-instrument schedules
    /// @param zoneIdArg                   venue time zone
    /// @param venueClockArg               the venue clock
    /// @param adminBroadcastChannelArg    optional admin broadcast channel for
    ///                                    market-state commands (null = no-op)
    public TradingScheduler(
            final Transport<MatchingCommand, MatchingEvent> matchingTransportArg,
            final SessionTradingStateCache sessionTradingStateCacheArg,
            final List<Integer> allInstrumentIdsArg,
            final OrderContextStore orderContextStoreArg,
            final DailyVolumeStore dailyVolumeStoreArg,
            final Map<Integer, InstrumentsProperties.InstrumentConfig.Schedule> schedulesArg,
            final ZoneId zoneIdArg,
            final VenueClock venueClockArg,
            final @Nullable AdminBroadcastChannel
                    adminBroadcastChannelArg) {
        this.matchingTransport = matchingTransportArg;
        this.sessionTradingStateCache = sessionTradingStateCacheArg;
        this.allInstrumentIds = List.copyOf(allInstrumentIdsArg);
        this.orderContextStore = orderContextStoreArg;
        this.schedules = new ConcurrentHashMap<>(schedulesArg);
        this.zoneId = zoneIdArg;
        this.venueClock = venueClockArg;
        this.clock = venueClockArg.asClock(zoneIdArg);
        this.deadlineCalculator = new AuctionUncrossDeadlineCalculator(zoneIdArg, venueClockArg);
        this.adminBroadcastChannel = adminBroadcastChannelArg;
        this.sessions = new TradingSessions(this::scheduleFor, zoneIdArg, () -> calendar,
                instrumentId -> continuousInstruments.contains(instrumentId));
        venueClockArg.onAdjust(this::rearm);
    }

    /// T-0218: the venue clock was moved or its speed changed, so every armed boundary is now
    /// due at a different real time. Cancels them and arms them again. A boundary the clock was
    /// moved past is not fired for the skipped time; it is armed for its next occurrence.
    private synchronized void rearm() {
        if (executor == null) {
            return;
        }
        armGeneration.incrementAndGet();
        for (final ScheduledFuture<?> task : scheduledTasks) {
            task.cancel(false);
        }
        scheduledTasks.clear();
        for (final Integer instrumentId : allInstrumentIds) {
            scheduleAllBoundariesFor(instrumentId);
        }
        LOG.info("TradingScheduler re-armed after a venue clock adjustment: venue time {} rate {}",
                venueClock.instant(), venueClock.rate());
    }

    /// Returns the resolved per-instrument schedule for the given
    /// instrument, or `equityDefaults()` when not configured.
    ///
    /// @param instrumentId the instrument id
    /// @return the configured schedule, or equity-style defaults when unset
    public InstrumentsProperties.InstrumentConfig.Schedule scheduleFor(final int instrumentId) {
        InstrumentsProperties.InstrumentConfig.Schedule s = schedules.get(instrumentId);
        return s != null ? s : InstrumentsProperties.InstrumentConfig.Schedule.equityDefaults();
    }

    /// The instrument's schedule on `date` (ADR-040): its usual schedule, with that date's
    /// special open or close applied.
    ///
    /// @param instrumentId the instrument id
    /// @param date a date in the venue's time zone
    /// @return the schedule for that date
    /// @throws IllegalArgumentException if the special session leaves the instrument no valid day
    public InstrumentsProperties.InstrumentConfig.Schedule scheduleFor(final int instrumentId, final LocalDate date) {
        return DailySchedule.on(scheduleFor(instrumentId), calendar, date);
    }

    /// Sets the trading calendar (ADR-040): boundaries are armed on trading days only, at the
    /// times each day's schedule gives. Monday to Friday until set. Every special session is
    /// checked against every instrument's schedule first.
    ///
    /// @param calendarArg the calendar
    /// @throws IllegalStateException if a special session leaves an instrument no valid day
    public synchronized void setTradingCalendar(final TradingCalendar calendarArg) {
        for (final LocalDate date : new TreeSet<>(calendarArg.specialSessionDates())) {
            for (final Integer instrumentId : allInstrumentIds) {
                try {
                    DailySchedule.on(scheduleFor(instrumentId), calendarArg, date);
                } catch (final IllegalArgumentException e) {
                    throw new IllegalStateException("Trading calendar: the special session on " + date
                            + " does not fit instrument " + instrumentId + ": " + e.getMessage(), e);
                }
            }
        }
        this.calendar = calendarArg;
        if (executor != null) {
            rearm();
        }
    }

    /// T-0256 — the instruments that trade continuously ([ScheduleMode#CONTINUOUS]): none of
    /// their boundaries is armed, and [#start] puts them in `CONTINUOUS` whatever the time, the
    /// calendar and `reconcile-on-start`, and opens the market. Set before [#start].
    ///
    /// @param instrumentIds their ids
    public void setContinuousInstruments(final Set<Integer> instrumentIds) {
        this.continuousInstruments = Set.copyOf(instrumentIds);
    }

    /// The trading calendar in use.
    ///
    /// @return the calendar
    public TradingCalendar tradingCalendar() {
        return calendar;
    }

    /// Returns the venue zone the scheduler is bound to. Test-only.
    ///
    /// @return the venue time zone
    public ZoneId zoneId() { return zoneId; }

    /// Returns the wall-clock source. Test-only.
    ///
    /// @return the wall-clock source
    public Clock clock() { return clock; }

    /// Returns the number of scheduled tasks currently armed. Test-only.
    ///
    /// @return the count of armed scheduled tasks
    public int scheduledTaskCount() { return scheduledTasks.size(); }

    /// T-0091 Phase C-7 — toggles the bootstrap MARKET_STATE_OPEN publish
    /// at `start()`. Wired from
    /// `market.trading-scheduler.publish-market-open-on-start` in
    /// `TradingScheduleConfiguration`.
    ///
    /// @param enabled true to bootstrap `MARKET_STATE_OPEN` at `start()`
    public void setPublishMarketOpenOnStart(final boolean enabled) {
        this.publishMarketOpenOnStart = enabled;
    }

    /// T-0195 — makes market open / close apply to this JVM's own market state as well as being
    /// published, for a JVM that hosts the session layer without a broadcast consumer (single-JVM
    /// Topology B). Without it such a venue's market can only be opened in-process.
    ///
    /// @param manager the local market state, or `null` for none
    public void setLocalMarketState(final @Nullable MarketStateManager manager) {
        this.localMarketState = manager;
    }

    /// Starts the scheduled-boundary executor and arms one task per
    /// `(instrument, boundary)` pair derived from the per-instrument
    /// `Schedule`. Idempotent (subsequent calls are no-ops). Test
    /// harnesses that drive transitions explicitly via
    /// `.transition(...)` need not invoke this method.
    public synchronized void start() {
        if (executor != null) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "trading-scheduler");
            t.setDaemon(true);
            return t;
        });
        for (final Integer instrumentId : allInstrumentIds) {
            scheduleAllBoundariesFor(instrumentId);
        }
        LOG.info("TradingScheduler started — {} instruments, {} scheduled tasks",
                allInstrumentIds.size(), scheduledTasks.size());
        Set<Integer> continuous = continuousInstruments;
        if (reconcileOnStart) {
            reconcileToSchedule();
        } else if (!continuous.isEmpty()) {
            // T-0256: an instrument that trades continuously is put in CONTINUOUS at start
            // whatever this setting: it has no schedule to keep to, and no boundary would ever
            // open it.
            reconcile(continuous);
        }

        // T-0091 Phase C-7 — optional bootstrap. When set, publish
        // MARKET_STATE_OPEN immediately at boot so the session JVM accepts
        // FIX logons without waiting for the venue's scheduled opening
        // time. Used by `TopologyBMultiProcessSystemTest` and any deploy
        // where the market should be open the moment the scheduler is up.
        // Defaults to off — production deployments rely on schedule-driven
        // firing at the configured `Schedule.openTime`.
        // T-0256: so is a venue with an instrument that trades continuously: it trades from start.
        if ((publishMarketOpenOnStart || !continuous.isEmpty())
                && (adminBroadcastChannel != null || localMarketState != null)) {
            publishMarketStateOpen("trading-scheduler", "bootstrap-on-start");
        }
    }

    /// Cancels all scheduled tasks and shuts down the executor.
    /// Idempotent.
    public synchronized void stop() {
        for (final ScheduledFuture<?> task : scheduledTasks) {
            task.cancel(false);
        }
        scheduledTasks.clear();
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    /// T-0242 — whether the scheduler, when it starts, brings each instrument to the state its
    /// schedule gives for that moment (ADR-040, misfire policy "Reconcile"). Off until set;
    /// `market.trading-scheduler.reconcile-on-start` (default `true`) sets it in a venue.
    ///
    /// @param enabled `true` to reconcile at start
    public void setReconcileOnStart(final boolean enabled) {
        this.reconcileOnStart = enabled;
    }

    /// T-0242 (ADR-040) — brings each instrument to the state its schedule and the trading
    /// calendar give for now: `CLOSED` outside its trading hours and on a day that does not
    /// trade, `CONTINUOUS` in its session, the closing auction call inside its closing window.
    /// Boundaries that passed while the venue was down are not replayed.
    ///
    /// The scheduler does not know the state an instrument is in, so it sends a
    /// `STATE_TRANSITION` marked as a reconciliation, and the matching layer decides: an
    /// instrument an operator halted or suspended stays so, and one already in the scheduled
    /// state is left alone. The session layer learns of a change from the `PHASE_CHANGE` the
    /// matching layer emits, not from here.
    ///
    /// An instrument that trades continuously (T-0256) is reconciled to `CONTINUOUS`.
    public void reconcileToSchedule() {
        reconcile(allInstrumentIds);
    }

    private void reconcile(final Iterable<Integer> instrumentIds) {
        Instant now = clock.instant();
        for (final Integer instrumentId : instrumentIds) {
            TradingSessions.ScheduledState scheduled = sessions.stateAt(instrumentId, now);
            long deadlineNanos = scheduled.closingUncross() == null ? 0L
                    : deadlineCalculator.nextClosingUncrossNanos(scheduled.closingUncross());
            MutableMatchingCommand cmd = new MutableMatchingCommand();
            cmd.commandType(CommandType.STATE_TRANSITION.wireValue());
            cmd.instrumentId(instrumentId);
            cmd.quantity(scheduled.state().wireValue());
            cmd.displayQuantity(scheduled.subPhase().wireValue() + 1L);
            cmd.price(deadlineNanos);
            cmd.minQuantity(RECONCILE_MARKER);
            boolean sent = matchingTransport.send(cmd);
            lastFirings.put("schedule/" + instrumentId + "/RECONCILE_AT_START", new LastFiring(now,
                    sent ? "reconcile to " + scheduled.state() + " sent" : "failed: queue full"));
            if (sent) {
                LOG.info("TradingScheduler: instrument={} reconcile to schedule: {} ({})",
                        instrumentId, scheduled.state(), scheduled.subPhase());
            } else {
                LOG.error("TradingScheduler: failed to send the schedule reconciliation (queue full) "
                        + "instrument={} state={}", instrumentId, scheduled.state());
            }
        }
    }

    /// The state the schedule gives the instrument now. For tests.
    ///
    /// @param instrumentId the instrument
    /// @return the scheduled state
    TradingSessions.ScheduledState scheduledState(final int instrumentId) {
        return sessions.stateAt(instrumentId, clock.instant());
    }

    /// T-0242 (ADR-040 rule 2.7) — the scheduler's timed tasks: for each instrument's boundaries,
    /// when each next fires and what its last firing did.
    ///
    /// @return one status per boundary of each instrument that follows the daily schedule, and
    ///         the start-up reconciliation
    public List<TimedTaskStatus> timedTasks() {
        List<TimedTaskStatus> tasks = new ArrayList<>();
        for (final Integer instrumentId : allInstrumentIds) {
            LastFiring reconciled = lastFirings.get("schedule/" + instrumentId + "/RECONCILE_AT_START");
            if (reconciled != null) {
                tasks.add(new TimedTaskStatus("schedule/" + instrumentId + "/RECONCILE_AT_START", null,
                        reconciled.at(), reconciled.outcome()));
            }
            if (continuousInstruments.contains(instrumentId)) {
                continue;
            }
            for (final Boundary boundary : Boundary.DAILY) {
                tasks.add(status(instrumentId, boundary, null));
            }
            for (final LocalTime auction : scheduleFor(instrumentId).intradayAuctionTimesOrEmpty()) {
                tasks.add(status(instrumentId, Boundary.INTRADAY_AUCTION, auction));
            }
        }
        return tasks;
    }

    private TimedTaskStatus status(final int instrumentId, final Boundary boundary,
            final @Nullable LocalTime intradayAuction) {
        String name = taskName(instrumentId, boundary, intradayAuction);
        LastFiring last = lastFirings.get(name);
        return new TimedTaskStatus(name, executor == null ? null : nextFiring(instrumentId, boundary, intradayAuction),
                last == null ? null : last.at(), last == null ? TimedTaskStatus.NOT_YET : last.outcome());
    }

    private static String taskName(final int instrumentId, final Boundary boundary,
            final @Nullable LocalTime intradayAuction) {
        return "schedule/" + instrumentId + "/" + boundary + (intradayAuction == null ? "" : "@" + intradayAuction);
    }

    /// What a timed task did when it last fired.
    private record LastFiring(Instant at, String outcome) {
    }

    /// Arms every boundary of the instrument's schedule: for each, its next occurrence on a
    /// trading day (ADR-040). Each task fires the corresponding transition and then arms the
    /// occurrence after it. An instrument that trades continuously has none (T-0256).
    private void scheduleAllBoundariesFor(final int instrumentId) {
        if (continuousInstruments.contains(instrumentId)) {
            return;
        }
        Instant now = clock.instant();
        for (final Boundary boundary : Boundary.DAILY) {
            arm(instrumentId, boundary, null, now);
        }
        for (final LocalTime auction : scheduleFor(instrumentId).intradayAuctionTimesOrEmpty()) {
            arm(instrumentId, Boundary.INTRADAY_AUCTION, auction, now);
        }
    }

    /// Arms the next occurrence of a boundary after `after`.
    private synchronized void arm(final int instrumentId, final Boundary boundary,
            final @Nullable LocalTime intradayAuction, final Instant after) {
        ScheduledExecutorService armOn = executor;
        if (armOn == null) {
            return;
        }
        Occurrence next = nextOccurrence(instrumentId, boundary, intradayAuction, after);
        if (next == null) {
            LOG.warn("TradingScheduler: no trading day ahead for {} of instrument {}; not armed",
                    boundary, instrumentId);
            return;
        }
        long venueNanos = Math.max(0L, Duration.between(clock.instant(), next.at()).toNanos());
        final int armedIn = armGeneration.get();
        Runnable task = () -> {
            String outcome = "fired";
            try {
                fire(instrumentId, boundary, next.schedule(), next.time());
            } catch (final RuntimeException e) {
                outcome = "failed: " + e;
                LOG.error("TradingScheduler boundary task failed for instrument {} at {} ({})",
                        instrumentId, next.at(), boundary, e);
            } finally {
                lastFirings.put(taskName(instrumentId, boundary, intradayAuction),
                        new LastFiring(next.at(), outcome));
                // Arm the occurrence after this one, unless a clock adjustment has re-armed every
                // boundary since this one was armed (T-0218).
                if (armedIn == armGeneration.get()) {
                    arm(instrumentId, boundary, intradayAuction, next.at());
                }
            }
        };
        scheduledTasks.removeIf(ScheduledFuture::isDone);
        scheduledTasks.add(armOn.schedule(task, venueClock.toRealNanos(venueNanos), TimeUnit.NANOSECONDS));
    }

    /// The first occurrence of a boundary later than `after`: on a trading day, at the time
    /// that day's schedule gives it (which a special open or close may have moved). A session that
    /// opens the previous day (T-0291) has its open on the evening before its trading date; the
    /// dates are looked at in order from `after`'s, and each one's boundaries are later than the
    /// day before's, so the first found is the next.
    ///
    /// @return the occurrence, or `null` if no trading day within a year holds it
    private @Nullable Occurrence nextOccurrence(final int instrumentId, final Boundary boundary,
            final @Nullable LocalTime intradayAuction, final Instant after) {
        TradingCalendar days = calendar;
        LocalDate date = after.atZone(zoneId).toLocalDate();
        for (int i = 0; i <= DAYS_AHEAD; i++, date = date.plusDays(1)) {
            if (!days.isTradingDay(date)) {
                continue;
            }
            InstrumentsProperties.InstrumentConfig.Schedule schedule;
            try {
                schedule = scheduleFor(instrumentId, date);
            } catch (final IllegalArgumentException e) {
                LOG.error("TradingScheduler: no valid schedule for instrument {} on {}: {}",
                        instrumentId, date, e.getMessage());
                continue;
            }
            LocalTime time = boundary.timeIn(schedule, intradayAuction);
            if (time == null) {
                continue;
            }
            // T-0291: on the trading date's calendar date, or the evening before it in a session
            // that opens the previous day.
            Instant at = schedule.at(date, time, zoneId);
            if (at.isAfter(after)) {
                return new Occurrence(at, schedule, time);
            }
        }
        return null;
    }

    /// When a boundary of the instrument next fires, after now. For tests and for showing what
    /// is armed.
    ///
    /// @param instrumentId the instrument
    /// @param boundary the boundary
    /// @param intradayAuction for [Boundary#INTRADAY_AUCTION], the auction's usual time
    /// @return the instant, or `null` if no trading day within a year holds it
    @Nullable Instant nextFiring(final int instrumentId, final Boundary boundary,
            final @Nullable LocalTime intradayAuction) {
        Occurrence next = nextOccurrence(instrumentId, boundary, intradayAuction, clock.instant());
        return next == null ? null : next.at();
    }

    /// Fires a boundary of an instrument's day: sends the transition it makes.
    ///
    /// @param instrumentId the instrument
    /// @param boundary the boundary
    /// @param schedule the day's schedule
    /// @param time the boundary's time in it (an intraday auction's)
    void fire(final int instrumentId, final Boundary boundary,
            final InstrumentsProperties.InstrumentConfig.Schedule schedule, final LocalTime time) {
        switch (boundary) {
            // Open continuous trading. T-0244: the two opening boundaries are marked, so that an
            // instrument still CLOSED (no end-of-day run left it in PRE_OPEN) is taken through
            // PRE_OPEN first: CLOSED leads nowhere else, and the open would be refused.
            case OPEN -> transition(instrumentId, TradingState.CONTINUOUS, AuctionSubPhase.NONE, 0L,
                    VIA_PRE_OPEN_MARKER);
            // Opening uncross — emits the UNCROSSING transition; CONTINUOUS
            // auto-follows in the matching layer's handleStateTransition. Where the schedule puts
            // it after the open (as the default one does) the instrument is trading already, and
            // the matching layer refuses it: there is no opening auction to run.
            case OPENING_UNCROSS -> transition(instrumentId, TradingState.OPENING_AUCTION,
                    AuctionSubPhase.UNCROSSING, 0L, VIA_PRE_OPEN_MARKER);
            // Pre-close — flips to PRE_CLOSE then CLOSING_AUCTION COLLECTING. T-0250: this and every
            // move below is marked as the schedule's, so that it does not move an instrument that
            // is halted or suspended (the two opens' marker says so too).
            case PRE_CLOSE -> {
                transition(instrumentId, TradingState.PRE_CLOSE, AuctionSubPhase.NONE, 0L, SCHEDULED_MARKER);
                long deadlineNanos = deadlineCalculator
                        .nextClosingUncrossNanos(schedule.closingUncross());
                transition(instrumentId, TradingState.CLOSING_AUCTION,
                        AuctionSubPhase.COLLECTING, deadlineNanos, SCHEDULED_MARKER);
            }
            case CLOSING_UNCROSS -> transition(instrumentId, TradingState.CLOSING_AUCTION,
                    AuctionSubPhase.UNCROSSING, 0L, SCHEDULED_MARKER);
            // Post-close end (CLOSED): the end of the instrument's trading day. A halted instrument
            // stays halted, and the matching layer says its day has ended.
            case POST_CLOSE_END -> {
                transition(instrumentId, TradingState.CLOSED, AuctionSubPhase.NONE, 0L, SCHEDULED_MARKER);
            }
            case INTRADAY_AUCTION -> {
                long deadlineNanos = deadlineCalculator.nextDeadlineNanos(time);
                transition(instrumentId, TradingState.INTRADAY_AUCTION,
                        AuctionSubPhase.COLLECTING, deadlineNanos, SCHEDULED_MARKER);
            }
            default -> throw new IllegalStateException("Unknown boundary " + boundary);
        }
    }

    /// A boundary of an instrument's trading day.
    enum Boundary {
        OPEN, OPENING_UNCROSS, PRE_CLOSE, CLOSING_UNCROSS, POST_CLOSE_END, INTRADAY_AUCTION;

        /// The boundaries every trading day has.
        static final List<Boundary> DAILY =
                List.of(OPEN, OPENING_UNCROSS, PRE_CLOSE, CLOSING_UNCROSS, POST_CLOSE_END);

        /// When this boundary falls in `schedule`, or `null` if that day does not hold it (an
        /// intraday auction outside a special session's hours, or any call on a day without
        /// auctions: T-0291).
        @Nullable LocalTime timeIn(final InstrumentsProperties.InstrumentConfig.Schedule schedule,
                final @Nullable LocalTime intradayAuction) {
            if (schedule.noAuctions() && this != OPEN && this != POST_CLOSE_END) {
                return null;
            }
            return switch (this) {
                case OPEN -> schedule.openTime();
                case OPENING_UNCROSS -> schedule.openingUncross();
                case PRE_CLOSE -> schedule.preClose();
                case CLOSING_UNCROSS -> schedule.closingUncross();
                case POST_CLOSE_END -> schedule.postCloseEndTime();
                case INTRADAY_AUCTION -> intradayAuction != null
                        && schedule.intradayAuctionTimesOrEmpty().contains(intradayAuction) ? intradayAuction : null;
            };
        }
    }

    /// One firing of a boundary: when, under which day's schedule, and at what time of day.
    private record Occurrence(Instant at, InstrumentsProperties.InstrumentConfig.Schedule schedule,
            LocalTime time) {
    }

    /// Transitions a single instrument to the given state + sub-phase.
    /// Called by the scheduled executor at the configured time, or directly
    /// by tests.
    ///
    /// @param instrumentId instrument ID (or -1 for all)
    /// @param state target trading state
    /// @param subPhase target auction sub-phase
    public void transition(final int instrumentId, final TradingState state, final AuctionSubPhase subPhase) {
        transition(instrumentId, state, subPhase, 0L);
    }

    /// Feature 035 variant accepting an explicit auction-uncross
    /// deadline (in `System.nanoTime()` units). Encoded into the
    /// outbound `STATE_TRANSITION` command's `price` field; the
    /// matching layer applies it to `InstrumentStateStore` when entering
    /// auction COLLECTING.
    ///
    /// @param instrumentId instrument ID (or -1 for all)
    /// @param state target trading state
    /// @param subPhase target auction sub-phase
    /// @param auctionUncrossDeadlineNanos absolute `System.nanoTime()`
    ///        deadline for the upcoming uncross; 0 outside COLLECTING
    public void transition(final int instrumentId, final TradingState state, final AuctionSubPhase subPhase,
                            final long auctionUncrossDeadlineNanos) {
        transition(instrumentId, state, subPhase, auctionUncrossDeadlineNanos, 0L);
    }

    /// As above, with the command's marker (`minQuantity`): 0 for an ordinary transition,
    /// [#VIA_PRE_OPEN_MARKER] for a scheduled open, [#SCHEDULED_MARKER] for the schedule's other
    /// moves.
    private void transition(final int instrumentId, final TradingState state, final AuctionSubPhase subPhase,
                            final long auctionUncrossDeadlineNanos, final long marker) {
        transition(instrumentId, state, subPhase, auctionUncrossDeadlineNanos, marker, 0L);
    }

    /// As above, with a transition token (`stopPrice`): the matching layer's `PHASE_CHANGE` for
    /// this transition carries it, and the session cache records when that has been applied.
    private void transition(final int instrumentId, final TradingState state, final AuctionSubPhase subPhase,
                            final long auctionUncrossDeadlineNanos, final long marker, final long token) {
        LOG.info("TradingScheduler: instrument={} -> {} ({}) deadlineNanos={}",
                instrumentId, state, subPhase, auctionUncrossDeadlineNanos);

        MutableMatchingCommand cmd = new MutableMatchingCommand();
        cmd.commandType(CommandType.STATE_TRANSITION.wireValue());
        cmd.instrumentId(instrumentId);
        cmd.quantity(state.wireValue());
        // Sentinel-encoded sub-phase: wire = ordinal + 1 so that
        // displayQuantity == 0 unambiguously means "not set / NONE",
        // independent of the AuctionSubPhase enum declaration order.
        // Decoded by InstrumentProcessor.processCommand STATE_TRANSITION
        // branch.
        long subPhaseWire = subPhase.wireValue() + 1L;
        cmd.displayQuantity(subPhaseWire);
        cmd.price(auctionUncrossDeadlineNanos);
        cmd.minQuantity(marker);
        cmd.stopPrice(token);

        if (!matchingTransport.send(cmd)) {
            LOG.error("TradingScheduler: failed to send STATE_TRANSITION (queue full) "
                    + "instrument={} state={}", instrumentId, state);
            return;
        }

        // Mirror to session-layer cache for PreTradeValidator visibility.
        // For auction states the validator doesn't block orders (the matching
        // layer's isBookFrozen() handles that), but for HALTED/SUSPENDED/CLOSED
        // the session-layer check fires first.
        // T-0250: a move of the schedule does not move a halted or suspended instrument, so the
        // cache keeps its halt (the matching layer announces it again).
        if (marker != 0L && instrumentId != -1 && isStopped(sessionTradingStateCache.getState(instrumentId))) {
            return;
        }
        if (instrumentId == -1) {
            for (final int id : allInstrumentIds) {
                sessionTradingStateCache.setState(id, state);
            }
        } else {
            sessionTradingStateCache.setState(instrumentId, state);
        }
    }

    /// Transitions all instruments to the given state + sub-phase.
    ///
    /// @param state target trading state
    /// @param subPhase target auction sub-phase
    public void transitionAll(final TradingState state, final AuctionSubPhase subPhase) {
        for (final int instrumentId : allInstrumentIds) {
            transition(instrumentId, state, subPhase);
        }
    }

    // ---------------------------------------------------------------------
    // T-0091 Phase C-3: market-wide state publish via admin broadcast
    // ---------------------------------------------------------------------

    /// Publishes a `MARKET_STATE_OPEN` admin command to the broadcast
    /// channel. `session-active` consumers receive this and call
    /// `MarketStateManager.open()`.
    ///
    /// **No-op when no admin broadcast channel is wired** — Topology A
    /// (single JVM, tests flip `MarketStateManager` directly via
    /// `@Autowired` injection) and any deployment where
    /// `market.admin.broadcast.mode` is unset. Production multi-process
    /// deploys wire the channel in the admin-active JVM (Phase C-4).
    ///
    /// Returns the Chronicle index of the appended record (opaque
    /// monotonic), or `-1` when the channel is absent.
    ///
    /// @param principal the audit principal recorded on the command
    /// @param reason    the reason recorded on the command
    /// @return the Chronicle index of the appended record, or `-1` when absent
    public long publishMarketStateOpen(final String principal, final String reason) {
        return publishMarketState(true, principal, reason);
    }

    /// Publishes a `MARKET_STATE_CLOSE` admin command. Symmetric
    /// counterpart of `publishMarketStateOpen`.
    ///
    /// @param principal the audit principal recorded on the command
    /// @param reason    the reason recorded on the command
    /// @return the Chronicle index of the appended record, or `-1` when absent
    public long publishMarketStateClose(final String principal, final String reason) {
        return publishMarketState(false, principal, reason);
    }

    private long publishMarketState(final boolean open, final String principal, final String reason) {
        MarketStateManager local = localMarketState;
        if (local != null) {
            if (open) {
                local.open();
            } else {
                local.close();
            }
            LOG.info("Applied MARKET_STATE_{} to this JVM's session layer (principal={}, reason='{}')",
                open ? "OPEN" : "CLOSE", principal, reason);
        }
        if (adminBroadcastChannel == null) {
            LOG.debug("Market-state {} publish skipped — no AdminBroadcastChannel wired",
                open ? "OPEN" : "CLOSE");
            return -1L;
        }
        AdminCommandType cmd = open
            ? AdminCommandType.MARKET_STATE_OPEN
            : AdminCommandType.MARKET_STATE_CLOSE;
        long corr = marketStateCorrelationId.incrementAndGet();
        byte[] scratch =
            new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
        int len = AdminBroadcastFrame.encode(
            scratch,
            (byte) cmd.wireValue(),
            corr,
            clock.millis() * 1_000_000L,
            principal,
            List.of("VENUE_OPERATOR"),
            reason,
            List.of(
                new AdminBroadcastFrame.Entry(
                    "market.state",
                    AdminBroadcastFrame.TypeTag.BOOLEAN,
                    AdminBroadcastFrame.encodeBoolean(open))));
        long index = adminBroadcastChannel.publish(scratch, 0, len);
        LOG.info("Published {} (correlationId={}, principal={}, reason='{}', index={})",
            cmd.name(), corr, principal, reason, index);
        return index;
    }

    /// Convenience: triggers the opening auction collecting phase for one instrument, from
    /// whatever state it is in (see [#moveTo]).
    ///
    /// @param instrumentId instrument ID
    public void triggerOpeningAuctionCollecting(final int instrumentId) {
        long deadlineNanos = deadlineCalculator.nextOpeningUncrossNanos(
                scheduleFor(instrumentId).openingUncross());
        moveTo(instrumentId, TradingState.OPENING_AUCTION,
                AuctionSubPhase.COLLECTING, deadlineNanos);
    }

    /// Convenience: triggers the opening auction uncrossing for one instrument.
    /// The matching engine will auto-transition to CONTINUOUS after fills.
    ///
    /// @param instrumentId instrument ID
    public void triggerOpeningAuctionUncrossing(final int instrumentId) {
        moveTo(instrumentId, TradingState.OPENING_AUCTION, AuctionSubPhase.UNCROSSING, 0L);
    }

    /// Convenience: triggers the closing auction collecting phase.
    ///
    /// @param instrumentId instrument ID
    public void triggerClosingAuctionCollecting(final int instrumentId) {
        long deadlineNanos = deadlineCalculator.nextClosingUncrossNanos(
                scheduleFor(instrumentId).closingUncross());
        moveTo(instrumentId, TradingState.CLOSING_AUCTION,
                AuctionSubPhase.COLLECTING, deadlineNanos);
    }

    /// Convenience: triggers the closing auction uncrossing.
    /// The matching engine will auto-transition to CLOSED after fills.
    ///
    /// @param instrumentId instrument ID
    public void triggerClosingAuctionUncrossing(final int instrumentId) {
        moveTo(instrumentId, TradingState.CLOSING_AUCTION, AuctionSubPhase.UNCROSSING, 0L);
    }

    /// Convenience: transitions to POST_CLOSE.
    ///
    /// @param instrumentId instrument ID
    public void triggerPostClose(final int instrumentId) {
        moveTo(instrumentId, TradingState.POST_CLOSE, AuctionSubPhase.NONE, 0L);
    }

    /// Convenience: transitions to PRE_OPEN.
    ///
    /// @param instrumentId instrument ID
    public void triggerPreOpen(final int instrumentId) {
        moveTo(instrumentId, TradingState.PRE_OPEN, AuctionSubPhase.NONE, 0L);
    }

    /// T-0244 — takes an instrument to a state from wherever it is, by transitions the matching
    /// layer's table allows: the matching layer refuses any other. The path is the shortest one
    /// from the state the session layer holds for the instrument ([TransitionPath]); the steps
    /// before the last are sent with no sub-phase. Used by the `trigger…` conveniences and the
    /// end-of-day reset, which are called with the instrument in any state; the scheduled
    /// boundaries send their one transition directly.
    ///
    /// Blocks, for at most two seconds, until the session layer has applied the move (T-0255;
    /// where the session cache is fed by the matching layer's `PHASE_CHANGE`s). Not to be called
    /// on the thread that delivers those.
    ///
    /// @param instrumentId the instrument
    /// @param target the state wanted
    /// @param subPhase the auction sub-phase wanted
    /// @param auctionUncrossDeadlineNanos for an auction call, the `nanoTime` of its uncross
    public void moveTo(final int instrumentId, final TradingState target, final AuctionSubPhase subPhase,
            final long auctionUncrossDeadlineNanos) {
        List<TradingState> path = TransitionPath.between(sessionTradingStateCache.getState(instrumentId), target);
        for (int i = 0; i < path.size() - 1; i++) {
            transition(instrumentId, path.get(i), AuctionSubPhase.NONE, 0L);
        }
        // T-0255: the caller goes on to act on the state it asked for (a test sends an order),
        // so this returns only when the session layer holds it for good. [#transition] writes
        // the state into the session cache at once, but the matching layer's `PHASE_CHANGE`s
        // for the steps before it are still on their way, and each overwrites the cache when it
        // arrives: an instrument taken from `CONTINUOUS` to `PRE_OPEN` by way of `CLOSED` was
        // `CLOSED` again for a moment, and an order sent then was rejected. The last step
        // carries a token; when its `PHASE_CHANGE` has been applied, so has every earlier one.
        boolean fed = sessionTradingStateCache.hasPhaseChangeFeed();
        long token = fed ? sessionTradingStateCache.nextTransitionToken() : 0L;
        transition(instrumentId, target, subPhase, auctionUncrossDeadlineNanos, 0L, token);
        if (fed && !sessionTradingStateCache.awaitTransitionToken(instrumentId, token, MOVE_APPLY_TIMEOUT)) {
            LOG.warn("TradingScheduler: instrument={} -> {}: the matching layer's PHASE_CHANGE was not seen "
                    + "within {}; the session layer may briefly hold an earlier state", instrumentId, target,
                    MOVE_APPLY_TIMEOUT);
        }
    }

    /// Whether an instrument is halted or suspended: only an operator moves it on (T-0250).
    private static boolean isStopped(final TradingState state) {
        return state == TradingState.HALTED || state == TradingState.SUSPENDED;
    }

    // -------------------------------------------------------------------------
    // End-of-day reset
    // -------------------------------------------------------------------------

    /// The next time the instrument opens for continuous trading, after now: on the next
    /// trading day, at that day's open (ADR-040).
    ///
    /// @param instrumentId the instrument
    /// @return the next open, in epoch milliseconds; `Long.MAX_VALUE` if no trading day is ahead
    long nextOpenMillis(final int instrumentId) {
        return sessions.nextOpenMillis(instrumentId, clock.instant());
    }

    /// The end-of-day reset, applied at once, from this process: cancels Day orders
    /// (`CANCEL_ALL_DAY`, which leaves GTC and GTD orders), resets the daily volume counters this
    /// process holds, and moves every instrument to `PRE_OPEN`.
    ///
    /// The venue's end of day is `EndOfDayRun` (T-0238), in the session layer's process: it is
    /// triggered by the instruments closing, by an operator or at start-up, runs once per
    /// business date, and settles what every shard has closed. This method is the bare reset, kept for
    /// callers that want it unconditionally (tests, and the settlement controller's callback).
    ///
    /// What is not done here, and why (Feature 029 Rule EOD-16):
    ///   - Good-till-date orders: expired by the session layer when an instrument closes (T-0242).
    ///   - `OpenOrderTracker`: kept up to date by the `Cancelled` events of the Day orders; it
    ///     needs no rebuilding.
    ///   - GTC re-validation and the stop list scan: not implemented (#245).
    public void runEndOfDayReset() {
        LOG.info("TradingScheduler: running end-of-day reset");

        // 1. Send CANCEL_ALL_DAY to matching engine (fan-out).
        MutableMatchingCommand cancelAllDay = new MutableMatchingCommand();
        cancelAllDay.commandType(CommandType.CANCEL_ALL_DAY.wireValue());
        if (!matchingTransport.send(cancelAllDay)) {
            LOG.error("TradingScheduler: failed to send CANCEL_ALL_DAY (queue full)");
        } else {
            LOG.info("TradingScheduler: CANCEL_ALL_DAY sent to matching engine");
        }

        // 2. T-0523 (ADR 061, section 4): the daily volume counters are reset at each shard's close
        //    (DAY_CLOSED), from the log, and nowhere else.

        // 3. Take all instruments to PRE_OPEN, by a path the matching layer allows from the state
        //    each is in (an instrument still trading is closed first). T-0250: an instrument that is
        //    halted or suspended stays so (Rule PH-9); the path would have lifted its halt.
        for (final int instrumentId : allInstrumentIds) {
            if (isStopped(sessionTradingStateCache.getState(instrumentId))) {
                LOG.info("TradingScheduler: end-of-day reset leaves instrument {} {}", instrumentId,
                        sessionTradingStateCache.getState(instrumentId));
                continue;
            }
            moveTo(instrumentId, TradingState.PRE_OPEN, AuctionSubPhase.NONE, 0L);
        }
        LOG.info("TradingScheduler: end-of-day reset complete, all instruments PRE_OPEN");
    }
}
