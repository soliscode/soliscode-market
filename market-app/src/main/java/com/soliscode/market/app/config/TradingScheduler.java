package com.soliscode.market.app.config;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.matching.AuctionUncrossDeadlineCalculator;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.GtdExpiryMonitor;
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

    private static final Logger log = LoggerFactory.getLogger(TradingScheduler.class);

    private final Transport<MatchingCommand, MatchingEvent> matchingTransport;
    private final SessionTradingStateCache sessionTradingStateCache;
    private final List<Integer> allInstrumentIds;
    @SuppressWarnings("UnusedVariable") // reserved for future GTD expiry scan / GTC re-validation
    private final OrderContextStore orderContextStore;
    private final DailyVolumeStore dailyVolumeStore;
    /// T-0236 — told of each close; see [#expireGoodTillDateAtClose].
    private volatile @Nullable GtdExpiryMonitor gtdExpiryMonitor;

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
    /// @param dailyVolumeStoreArg daily volume store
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
    /// @param dailyVolumeStoreArg daily volume store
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
    /// @param dailyVolumeStoreArg         daily volume store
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
    /// @param dailyVolumeStoreArg         daily volume store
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
        this.dailyVolumeStore = dailyVolumeStoreArg;
        this.schedules = new ConcurrentHashMap<>(schedulesArg);
        this.zoneId = zoneIdArg;
        this.venueClock = venueClockArg;
        this.clock = venueClockArg.asClock(zoneIdArg);
        this.deadlineCalculator = new AuctionUncrossDeadlineCalculator(zoneIdArg, venueClockArg);
        this.adminBroadcastChannel = adminBroadcastChannelArg;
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
        for (ScheduledFuture<?> task : scheduledTasks) {
            task.cancel(false);
        }
        scheduledTasks.clear();
        for (Integer instrumentId : allInstrumentIds) {
            scheduleAllBoundariesFor(instrumentId);
        }
        log.info("TradingScheduler re-armed after a venue clock adjustment: venue time {} rate {}",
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
        for (Integer instrumentId : allInstrumentIds) {
            scheduleAllBoundariesFor(instrumentId);
        }
        log.info("TradingScheduler started — {} instruments, {} scheduled tasks",
                allInstrumentIds.size(), scheduledTasks.size());

        // T-0091 Phase C-7 — optional bootstrap. When set, publish
        // MARKET_STATE_OPEN immediately at boot so the session JVM accepts
        // FIX logons without waiting for the venue's scheduled opening
        // time. Used by `TopologyBMultiProcessSystemTest` and any deploy
        // where the market should be open the moment the scheduler is up.
        // Defaults to off — production deployments rely on schedule-driven
        // firing at the configured `Schedule.openTime`.
        if (publishMarketOpenOnStart && (adminBroadcastChannel != null || localMarketState != null)) {
            publishMarketStateOpen("trading-scheduler", "bootstrap-on-start");
        }
    }

    /// Cancels all scheduled tasks and shuts down the executor.
    /// Idempotent.
    public synchronized void stop() {
        for (ScheduledFuture<?> task : scheduledTasks) {
            task.cancel(false);
        }
        scheduledTasks.clear();
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    /// Schedules every boundary in the instrument's `Schedule` against
    /// the executor. Each task fires the corresponding transition and
    /// then re-arms itself for the next occurrence.
    private void scheduleAllBoundariesFor(final int instrumentId) {
        InstrumentsProperties.InstrumentConfig.Schedule s = scheduleFor(instrumentId);
        // Open continuous trading
        scheduleBoundary(instrumentId, s.openTime(),
                () -> transition(instrumentId, TradingState.CONTINUOUS,
                        AuctionSubPhase.NONE, 0L));
        // Opening uncross — emits the UNCROSSING transition; CONTINUOUS
        // auto-follows in the matching layer's handleStateTransition.
        scheduleBoundary(instrumentId, s.openingUncrossTime(),
                () -> transition(instrumentId, TradingState.OPENING_AUCTION,
                        AuctionSubPhase.UNCROSSING, 0L));
        // Pre-close — flips to PRE_CLOSE then CLOSING_AUCTION COLLECTING.
        scheduleBoundary(instrumentId, s.preCloseTime(),
                () -> {
                    transition(instrumentId, TradingState.PRE_CLOSE,
                            AuctionSubPhase.NONE, 0L);
                    long deadlineNanos = deadlineCalculator
                            .nextClosingUncrossNanos(s.closingUncrossTime());
                    transition(instrumentId, TradingState.CLOSING_AUCTION,
                            AuctionSubPhase.COLLECTING, deadlineNanos);
                });
        // Closing uncross
        scheduleBoundary(instrumentId, s.closingUncrossTime(),
                () -> transition(instrumentId, TradingState.CLOSING_AUCTION,
                        AuctionSubPhase.UNCROSSING, 0L));
        // Post-close end (CLOSED)
        scheduleBoundary(instrumentId, s.postCloseEndTime(),
                () -> {
                    transition(instrumentId, TradingState.CLOSED,
                            AuctionSubPhase.NONE, 0L);
                    expireGoodTillDateAtClose(instrumentId);
                });
        // Intraday auctions
        for (LocalTime t : s.intradayAuctionTimesOrEmpty()) {
            scheduleBoundary(instrumentId, t,
                    () -> {
                        long deadlineNanos = deadlineCalculator.nextDeadlineNanos(t);
                        transition(instrumentId, TradingState.INTRADAY_AUCTION,
                                AuctionSubPhase.COLLECTING, deadlineNanos);
                    });
        }
    }

    private synchronized void scheduleBoundary(final int instrumentId, final LocalTime targetTime,
                                   final Runnable action) {
        if (executor == null) {
            return;
        }
        long delayNanos = computeWallClockDelayNanos(targetTime);
        final int armedIn = armGeneration.get();
        Runnable task = () -> {
            try {
                action.run();
            } catch (RuntimeException e) {
                log.error("TradingScheduler boundary task failed for instrument {} at {}",
                        instrumentId, targetTime, e);
            } finally {
                // Re-arm for the next day's occurrence, unless a clock adjustment has re-armed
                // every boundary since this one was armed (T-0218).
                if (armedIn == armGeneration.get()) {
                    scheduleBoundary(instrumentId, targetTime, action);
                }
            }
        };
        ScheduledFuture<?> future = executor.schedule(
                task, delayNanos, TimeUnit.NANOSECONDS);
        scheduledTasks.add(future);
    }

    private long computeWallClockDelayNanos(final LocalTime targetTime) {
        Instant now = clock.instant();
        ZonedDateTime nowZoned = now.atZone(zoneId);
        ZonedDateTime targetZoned = nowZoned
                .withHour(targetTime.getHour())
                .withMinute(targetTime.getMinute())
                .withSecond(targetTime.getSecond())
                .withNano(targetTime.getNano());
        if (!targetZoned.isAfter(nowZoned)) {
            targetZoned = targetZoned.plusDays(1);
        }
        return venueClock.toRealNanos(Duration.between(now, targetZoned.toInstant()).toNanos());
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
        log.info("TradingScheduler: instrument={} -> {} ({}) deadlineNanos={}",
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

        if (!matchingTransport.send(cmd)) {
            log.error("TradingScheduler: failed to send STATE_TRANSITION (queue full) "
                    + "instrument={} state={}", instrumentId, state);
            return;
        }

        // Mirror to session-layer cache for PreTradeValidator visibility.
        // For auction states the validator doesn't block orders (the matching
        // layer's isBookFrozen() handles that), but for HALTED/SUSPENDED/CLOSED
        // the session-layer check fires first.
        if (instrumentId == -1) {
            for (int id : allInstrumentIds) {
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
        for (int instrumentId : allInstrumentIds) {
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
            log.info("Applied MARKET_STATE_{} to this JVM's session layer (principal={}, reason='{}')",
                open ? "OPEN" : "CLOSE", principal, reason);
        }
        if (adminBroadcastChannel == null) {
            log.debug("Market-state {} publish skipped — no AdminBroadcastChannel wired",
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
        log.info("Published {} (correlationId={}, principal={}, reason='{}', index={})",
            cmd.name(), corr, principal, reason, index);
        return index;
    }

    /// Convenience: triggers the opening auction collecting phase for one instrument.
    ///
    /// @param instrumentId instrument ID
    public void triggerOpeningAuctionCollecting(final int instrumentId) {
        long deadlineNanos = deadlineCalculator.nextOpeningUncrossNanos(
                scheduleFor(instrumentId).openingUncrossTime());
        transition(instrumentId, TradingState.OPENING_AUCTION,
                AuctionSubPhase.COLLECTING, deadlineNanos);
    }

    /// Convenience: triggers the opening auction uncrossing for one instrument.
    /// The matching engine will auto-transition to CONTINUOUS after fills.
    ///
    /// @param instrumentId instrument ID
    public void triggerOpeningAuctionUncrossing(final int instrumentId) {
        transition(instrumentId, TradingState.OPENING_AUCTION,
                AuctionSubPhase.UNCROSSING);
    }

    /// Convenience: triggers the closing auction collecting phase.
    ///
    /// @param instrumentId instrument ID
    public void triggerClosingAuctionCollecting(final int instrumentId) {
        long deadlineNanos = deadlineCalculator.nextClosingUncrossNanos(
                scheduleFor(instrumentId).closingUncrossTime());
        transition(instrumentId, TradingState.CLOSING_AUCTION,
                AuctionSubPhase.COLLECTING, deadlineNanos);
    }

    /// Convenience: triggers the closing auction uncrossing.
    /// The matching engine will auto-transition to CLOSED after fills.
    ///
    /// @param instrumentId instrument ID
    public void triggerClosingAuctionUncrossing(final int instrumentId) {
        transition(instrumentId, TradingState.CLOSING_AUCTION, AuctionSubPhase.UNCROSSING);
    }

    /// Convenience: transitions to POST_CLOSE.
    ///
    /// @param instrumentId instrument ID
    public void triggerPostClose(final int instrumentId) {
        transition(instrumentId, TradingState.POST_CLOSE, AuctionSubPhase.NONE);
    }

    /// Convenience: transitions to PRE_OPEN.
    ///
    /// @param instrumentId instrument ID
    public void triggerPreOpen(final int instrumentId) {
        transition(instrumentId, TradingState.PRE_OPEN, AuctionSubPhase.NONE);
    }

    // -------------------------------------------------------------------------
    // End-of-day reset
    // -------------------------------------------------------------------------

    /// T-0236 — sets the good-till-date expiry monitor told of each instrument's close.
    ///
    /// @param monitor the monitor, or `null` where this JVM does not host the session layer
    public void setGtdExpiryMonitor(final @Nullable GtdExpiryMonitor monitor) {
        this.gtdExpiryMonitor = monitor;
    }

    /// T-0236 (F-004 Rule TIF-2) — the instrument has closed: its good-till-date orders whose
    /// expiry falls before its next open are expired now, since they could not trade again.
    /// Later-dated orders stay in the book overnight, as good-till-cancel orders do.
    ///
    /// @param instrumentId the instrument that closed
    /// @return how many orders were expired
    public int expireGoodTillDateAtClose(final int instrumentId) {
        GtdExpiryMonitor monitor = gtdExpiryMonitor;
        if (monitor == null) {
            return 0;
        }
        return monitor.expireDueBefore(instrumentId, nextOpenMillis(instrumentId));
    }

    /// The next time the instrument opens for continuous trading, after now.
    ///
    /// @param instrumentId the instrument
    /// @return the next open, in epoch milliseconds
    long nextOpenMillis(final int instrumentId) {
        ZonedDateTime now = clock.instant().atZone(zoneId);
        ZonedDateTime open = now.with(scheduleFor(instrumentId).openTime());
        if (!open.isAfter(now)) {
            open = open.plusDays(1);
        }
        return open.toInstant().toEpochMilli();
    }

    /// Executes the end-of-day reset sequence:
    ///
    ///   - Send CANCEL_ALL_DAY to matching engine (fan-out to all processors,
    ///       cancels DAY orders while preserving GTC/GTD)
    ///   - Reset `DailyVolumeStore` counters
    ///   - Transition all instruments to PRE_OPEN (next-day init)
    ///
    ///
    ///   - Expire the good-till-date orders due before the next open (T-0236)
    ///
    /// Steps not yet implemented (stubbed as TODOs):
    /// GTC re-validation, stop list scan, OpenOrderTracker re-init.
    public void runEndOfDayReset() {
        log.info("TradingScheduler: running end-of-day reset");

        // 1. Send CANCEL_ALL_DAY to matching engine (fan-out).
        MutableMatchingCommand cancelAllDay = new MutableMatchingCommand();
        cancelAllDay.commandType(CommandType.CANCEL_ALL_DAY.wireValue());
        if (!matchingTransport.send(cancelAllDay)) {
            log.error("TradingScheduler: failed to send CANCEL_ALL_DAY (queue full)");
        } else {
            log.info("TradingScheduler: CANCEL_ALL_DAY sent to matching engine");
        }

        // 2. Reset daily volume counters.
        dailyVolumeStore.resetAll();
        log.info("TradingScheduler: DailyVolumeStore reset");

        // 3. T-0236: good-till-date orders due before the next open end with the day.
        for (Integer instrumentId : allInstrumentIds) {
            expireGoodTillDateAtClose(instrumentId);
        }
        // 4. TODO: GTC re-validation (not yet implemented)
        // 5. TODO: Stop list scan (not yet implemented)
        // 6. TODO: OpenOrderTracker re-init (not yet implemented)

        // 7. Transition all instruments to PRE_OPEN.
        transitionAll(TradingState.PRE_OPEN, AuctionSubPhase.NONE);
        log.info("TradingScheduler: end-of-day reset complete, all instruments PRE_OPEN");
    }
}
