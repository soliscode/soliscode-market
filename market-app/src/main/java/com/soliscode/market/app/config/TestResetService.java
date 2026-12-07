/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.fixmd.MarketDataArtioAcceptor;
import com.soliscode.market.matching.CollarKeys;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.DropCopyDispatcher;
import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.PendingCancelAllRegistry;
import com.soliscode.market.session.PositionStore;
import com.soliscode.market.session.RateLimitKeys;
import com.soliscode.market.session.RateLimitSettings;
import com.soliscode.market.session.TradePairingCoordinator;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

/// Coordinates a full state reset across all components for
/// test isolation. Gated by `market.testing.reset-enabled=true`.
///
/// **What is reset (T-0048):**
/// - `OrderContextStore`, `PendingCancelAllRegistry`, per-`SessionHandler`
///   counters, `TradePairingCoordinator` — see steps 3–5.
/// - Matching engine state (order books, stop lists, AON registry, the
///   auction pending queue's staged MOO/LOO/MOC/LOC orders, etc.) via two
///   `CommandType.RESET` commands — steps 6 + 8.
/// - `DepthCacheStore`, `MarketDataArtioAcceptor` subscriptions and pending
///   events — step 10 (skipped on topology-C primary; the relay owns MD
///   state independently).
/// - `PositionStore`, `DailyVolumeStore` — step 11.
/// - `KillSwitchRegistry` — step 12 (T-0048).
/// - Per-instrument trading state via `TradingScheduler.transitionAll(
///   CONTINUOUS, NONE)` — step 13 (T-0048). Replaces the manual
///   `@AfterEach` pattern many halt/auction tests had.
/// - Membership suspension state via `MembershipService.allFirms()` /
///   `resumeFirm` — step 14 (T-0048).
///
/// **What is NOT reset** (intentionally — these are loaded once at context
/// start and never mutated, OR mutation is a deliberate test fixture):
/// - YAML-loaded firms, accounts, instruments, sessions (Spring beans
///   with their own loader paths).
/// - `SessionRegistry` (FIX session bindings — managed by `MarketAcceptor`
///   logon/logout lifecycle).
/// - Drop-copy seqnum file store (file-based; some tests like
///   `DropCopySystemTest.dropCopyReconnectResendsRecentReports`
///   intentionally rely on cross-test continuity within one JVM).
///
/// **What IS reset as of T-0159:**
/// - Runtime rate-limit overrides — step 16. Each [RateLimitKeys] key is
///   reset through `SystemConfigService`, clearing the overlay back to the
///   booted caps and refreshing every token bucket via the settings
///   generation bump. (Other typed keys, e.g. risk limits, are left as
///   set — tests that mutate them own their own teardown.)
public class TestResetService implements VenueClockAware {

    private static final Logger LOG =
            LoggerFactory.getLogger(TestResetService.class);

    private volatile @Nullable EndOfDayRun endOfDayRun;
    /// T-0375: asks each session to reset its throttle state on its own thread.
    private volatile @Nullable RateLimitSettings rateLimitSettings;
    private volatile @Nullable Runnable settlementReset;
    /// T-0307: further settlement sources' resets (the RFQ trades').
    private final List<Runnable> moreSettlementResets = new CopyOnWriteArrayList<>();
    private volatile @Nullable Runnable openOrderReset;

    private final OrderContextStore orderContextStore;
    private final PendingCancelAllRegistry
            pendingCancelAllRegistry;
    private final Transport<MatchingCommand, MatchingEvent>
            matchingTransport;
    private final DepthCacheStore depthCacheStore;
    private final @Nullable MarketDataArtioAcceptor marketDataFIXAcceptor;
    private final PositionStore positionStore;
    private final DailyVolumeStore dailyVolumeStore;
    private final @Nullable TradePairingCoordinator
            tradePairingCoordinator;
    /// T-0129 slice 4c2m — cleared on reset so drop-copy subscriptions (which
    /// are now retained across transient disconnects) do not leak between
    /// system-test methods sharing one Spring context.
    private final @Nullable DropCopyDispatcher dropCopyDispatcher;
    /// T-0129 — the live Artio outbound poller (replaced the QFJ
    /// session-response poller). Paused during reset so the reset-drain
    /// is the SOLE consumer of the SPSC matching-event queue; otherwise
    /// the poller thread and the reset drain race the same queue, losing
    /// or misrouting events (a flaky "No ExecutionReport" source).
    private final @Nullable ArtioOutboundEventPoller
            artioOutboundEventPoller;
    /// T-0048: drops kill-switch entries set by admin commands so they
    /// don't leak between tests. Always present; reset is unconditional.
    private final KillSwitchRegistry killSwitchRegistry;
    private volatile @Nullable Runnable breachDecisionReset;
    /// T-0048: transitions every instrument back to `CONTINUOUS / NONE`
    /// so halt/auction tests no longer need a manual `@AfterEach`. Null
    /// when the scheduler bean is absent (some test profiles disable it).
    private final @Nullable TradingScheduler
            tradingScheduler;
    /// T-0048: clears admin-command-induced firm suspensions. The
    /// service iterates `allFirms()` and resumes any with
    /// `suspended=true`. YAML-loaded firms themselves stay; only the
    /// suspension flag is reverted.
    private final MembershipService membershipService;
    /// T-0159: the typed-config service used to revert runtime rate-limit
    /// overrides between tests; null in non-matching JVMs. Resetting a key clears its
    /// overlay and fires the `RateLimitConfigReloader`, restoring the booted settings
    /// (T-0375: the sessions' throttle state is reset by the test-reset generation).
    private final @Nullable SystemConfigService systemConfigService;
    /// T-0159: the throttle's runtime keys. Null where no session layer is wired (T-0375: they
    /// exist whatever `market.rate-limit.enabled` says).
    private final @Nullable RateLimitKeys rateLimitKeys;
    /// T-0161: the runtime-adjustable market-order collar keys. Reset
    /// alongside the rate-limit keys so a shared context does not leak one
    /// test's collar reconfiguration into the next. Null in non-matching JVMs.
    private final @Nullable CollarKeys collarKeys;
    /// T-0161: the primary-side admin broadcast channel. When present (B/C
    /// primary), `resetAll()` publishes a `RESET_VENUE_STATE` record after
    /// the in-process reset so tailing processes (relay / standby) reset
    /// their local state too. Null in Topology A (no cross-process peers).
    private final @Nullable AdminBroadcastChannel venueResetBroadcast;
    /// Correlation-id source for published `RESET_VENUE_STATE` records.
    private final AtomicLong venueResetCorrelation = new AtomicLong();
    /// T-0161: the runtime-adjustable feature-catalog keys. Reset alongside
    /// the rate-limit / collar keys so a shared context does not leak one
    /// test's feature reconfiguration into the next. Null when absent.
    private final @Nullable FeatureCatalogKeys featureCatalogKeys;

    /// T-0218: the venue clock; see [#setVenueClock].
    private volatile VenueClock venueClock = VenueClock.SYSTEM;

    /// Creates the test reset service.
    ///
    /// @param orderContextStoreArg order context store
    /// @param pendingCancelAllRegistryArg pending cancel-all
    ///     registry
    /// @param matchingTransportArg matching transport
    /// @param depthCacheStoreArg depth cache store
    /// @param marketDataFIXAcceptorArg market data FIX acceptor;
    ///     may be null on topology-C primary processes where the
    ///     acceptor lives on the relay process. When null, the
    ///     MD-acceptor steps (drain pending events, clear
    ///     subscriptions) are skipped — the relay drains its own
    ///     subscriber state when its `BookChangeConsumer` receives
    ///     the empty-snapshot frame produced by the matching-side
    ///     RESET command's BookChanged emission.
    /// @param positionStoreArg position store
    /// @param dailyVolumeStoreArg daily volume store
    /// @param tradePairingCoordinatorArg drop-copy pairing
    ///     coordinator; null when drop copy is disabled
    /// @param killSwitchRegistryArg T-0048: cleared in step 12; always
    ///     present
    /// @param tradingSchedulerArg T-0048: used in step 13 to bounce every
    ///     instrument back to `CONTINUOUS / NONE`. Null when the
    ///     scheduler bean is not wired (`market.trading-schedule.enabled=false`)
    /// @param membershipServiceArg T-0048: used in step 14 to revert any
    ///     admin-command-induced firm suspensions. Always present
    /// @param dropCopyDispatcherArg drop-copy dispatcher; null when drop
    ///     copy is disabled
    /// @param artioOutboundEventPollerArg outbound event poller; null when
    ///     the poller bean is not wired
    /// @param systemConfigServiceArg runtime system-config service; null in
    ///     non-matching JVMs
    /// @param rateLimitKeysArg runtime rate-limit config keys; null where no
    ///     session layer is wired
    /// @param collarKeysArg runtime market-order collar keys; null in
    ///     non-matching JVMs
    /// @param venueResetBroadcastArg primary-side admin broadcast channel;
    ///     null in Topology A
    /// @param featureCatalogKeysArg runtime feature-catalog keys; null when absent
    public TestResetService(
            final OrderContextStore orderContextStoreArg,
            final PendingCancelAllRegistry
                    pendingCancelAllRegistryArg,
            final Transport<MatchingCommand, MatchingEvent>
                    matchingTransportArg,
            final DepthCacheStore depthCacheStoreArg,
            final @Nullable MarketDataArtioAcceptor marketDataFIXAcceptorArg,
            final PositionStore positionStoreArg,
            final DailyVolumeStore dailyVolumeStoreArg,
            final @Nullable TradePairingCoordinator
                    tradePairingCoordinatorArg,
            final @Nullable DropCopyDispatcher
                    dropCopyDispatcherArg,
            final @Nullable ArtioOutboundEventPoller
                    artioOutboundEventPollerArg,
            final KillSwitchRegistry killSwitchRegistryArg,
            final @Nullable TradingScheduler
                    tradingSchedulerArg,
            final MembershipService membershipServiceArg,
            final @Nullable SystemConfigService systemConfigServiceArg,
            final @Nullable RateLimitKeys rateLimitKeysArg,
            final @Nullable CollarKeys collarKeysArg,
            final @Nullable AdminBroadcastChannel venueResetBroadcastArg,
            final @Nullable FeatureCatalogKeys featureCatalogKeysArg) {
        this.orderContextStore = orderContextStoreArg;
        this.pendingCancelAllRegistry =
                pendingCancelAllRegistryArg;
        this.matchingTransport = matchingTransportArg;
        this.depthCacheStore = depthCacheStoreArg;
        this.marketDataFIXAcceptor = marketDataFIXAcceptorArg;
        this.positionStore = positionStoreArg;
        this.dailyVolumeStore = dailyVolumeStoreArg;
        this.tradePairingCoordinator = tradePairingCoordinatorArg;
        this.dropCopyDispatcher = dropCopyDispatcherArg;
        this.artioOutboundEventPoller = artioOutboundEventPollerArg;
        this.killSwitchRegistry = killSwitchRegistryArg;
        this.tradingScheduler = tradingSchedulerArg;
        this.membershipService = membershipServiceArg;
        this.systemConfigService = systemConfigServiceArg;
        this.rateLimitKeys = rateLimitKeysArg;
        this.collarKeys = collarKeysArg;
        this.venueResetBroadcast = venueResetBroadcastArg;
        this.featureCatalogKeys = featureCatalogKeysArg;
        if (marketDataFIXAcceptorArg == null) {
            LOG.warn("test-reset.market-data-fix-acceptor-absent — "
                    + "skipping MD-acceptor reset steps. Expected on "
                    + "topology-C primary; the relay process drains its "
                    + "own subscriber state independently.");
        }
    }

    /// T-0218: sets the venue clock this component reads the time of day from (the system clock
    /// until set). Called once by the wiring, before the component is used.
    ///
    /// @param venueClockArg the venue clock
    @Override
    public void setVenueClock(final VenueClock venueClockArg) {
        this.venueClock = venueClockArg;
    }

    /// T-0238: sets the end-of-day run that [#resetAll] starts afresh.
    ///
    /// @param endOfDayRunArg the end-of-day run, or `null` where there is none
    public void setEndOfDayRun(final @Nullable EndOfDayRun endOfDayRunArg) {
        this.endOfDayRun = endOfDayRunArg;
    }

    /// T-0246: sets what [#resetAll] runs to start settlement afresh.
    ///
    /// @param settlementResetArg forgets the settlement records held and their day ends, or `null`
    public void setSettlementReset(final @Nullable Runnable settlementResetArg) {
        this.settlementReset = settlementResetArg;
    }

    /// T-0307: adds what [#resetAll] runs to start another settlement source afresh (the RFQ trades').
    ///
    /// @param reset forgets that source's cuts and the trades held
    public void addSettlementReset(final Runnable reset) {
        moreSettlementResets.add(reset);
    }

    /// T-0260: sets what [#resetAll] runs to forget the open orders counted for the risk limits.
    ///
    /// @param openOrderResetArg clears the per-session exposure and the resting-order counts, or `null`
    public void setOpenOrderReset(final @Nullable Runnable openOrderResetArg) {
        this.openOrderReset = openOrderResetArg;
    }

    /// T-0587: sets what [#resetAll] runs to make the breach levels' decider forget its states, as the
    /// kill switches' store forgets the shards' records.
    ///
    /// @param breachDecisionResetArg forgets the decider's states, or `null` where this process does not decide
    public void setBreachDecisionReset(final @Nullable Runnable breachDecisionResetArg) {
        this.breachDecisionReset = breachDecisionResetArg;
    }

    /// T-0375: sets the throttle's venue settings, whose test-reset generation [#resetAll] bumps.
    ///
    /// @param rateLimitSettingsArg the settings, or `null` where there is no throttle
    public void setRateLimitSettings(final @Nullable RateLimitSettings rateLimitSettingsArg) {
        this.rateLimitSettings = rateLimitSettingsArg;
    }

    /// Resets all system state to initial.
    public void resetAll() {
        // T-0375 (Feature 027): first, before the order contexts and books are cleared, every session
        // resets its throttle state on its own thread at its next message or duty cycle: full bucket,
        // empty breach count, warning and OTR window cleared, and its queue discarded, so that no
        // queued message of one test reaches matching after the books are cleared. A runtime change of
        // the rate-limit keys no longer refills a bucket (Rule RL-19), so step 16 alone would not.
        requestThrottleReset();
        // T-0238: end of day starts afresh. Tests move the venue clock across business dates in
        // both directions, and a date completed by one test must not hold back the next.
        EndOfDayRun endOfDayToReset = endOfDayRun;
        if (endOfDayToReset != null) {
            endOfDayToReset.reset();
        }
        // 1. Pause the Artio outbound poller so it does not race with our
        //    state clearing. It is the live consumer of the SPSC
        //    matching-event queue; leaving it running while step 7/9 drain
        //    the same queue races two consumers on a single-consumer
        //    structure (lost / misrouted events). While paused, stale events
        //    from the matching engine accumulate in the queue — drained in
        //    step 7.
        if (artioOutboundEventPoller != null) {
            artioOutboundEventPoller.pause();
        }
        try {
            resetWhilePollerPaused();
        } finally {
            // 15. Resume the poller unconditionally — T-0157: any exception in
            //     the steps above (transport send/drain, transitionAll,
            //     resumeFirm join) must NOT leave the poller paused, or the
            //     venue accepts and matches orders but never emits
            //     ExecutionReports for the rest of the fork (a connected-but-
            //     wedged session, heartbeats still flowing).
            if (artioOutboundEventPoller != null) {
                artioOutboundEventPoller.resume();
            }
        }

        // 17. T-0161: fan the reset out to tailing processes (relay / standby)
        //     in a multi-process topology so they reset their local state too.
        //     No-op in Topology A (no broadcast channel / no peers).
        publishVenueReset();

        LOG.debug("Test reset complete");
    }

    /// Steps 2 to 16b of [#resetAll], run while the outbound poller is paused.
    private void resetWhilePollerPaused() {
        // 2. Wait for any in-flight poller iteration to finish
        pause(10);

        // 3. Clear session-layer state
        orderContextStore.reset();
        pendingCancelAllRegistry.reset();

        // 4. (Per-session counter reset removed with the QFJ session-handler
        //    map — the Artio acceptor is a single shared SessionHandler with
        //    no per-session reset surface.)

        // 5. Reset trade pairing coordinator + drop-copy subscriptions
        if (tradePairingCoordinator != null) {
            tradePairingCoordinator.reset();
        }
        if (dropCopyDispatcher != null) {
            dropCopyDispatcher.reset();
        }

        resetMatching();
        resetMarketData();

        // 11. Clear pre-trade risk state
        positionStore.resetAll();
        dailyVolumeStore.resetAll();
        Runnable openOrders = openOrderReset;
        if (openOrders != null) {
            openOrders.run();
        }

        // 12. T-0048: clear admin-command-induced kill-switch entries
        //     (session/firm/account blocks). KillSwitchSystemTest
        //     used to be the only test that touched this; the reset
        //     now lets us drop @AfterEach kill-switch unwinding.
        killSwitchRegistry.clearAll();
        Runnable breachDecision = breachDecisionReset; // T-0587
        if (breachDecision != null) {
            breachDecision.run();
        }

        // 13. T-0048: per-instrument trading state was reset in step
        //     8b above so the resulting `BookChanged` events are
        //     consumed by step 9's drain. (Step number kept for
        //     ordering clarity vs the pre-T-0048 layout.)

        resumeSuspendedFirms();
        resetRuntimeKeys();

        // 16b. T-0246: settlement starts afresh, after the events of the tests before (the
        //      poller is still paused, so none of them is counted after this).
        Runnable settlementToReset = settlementReset;
        if (settlementToReset != null) {
            settlementToReset.run();
        }
        moreSettlementResets.forEach(Runnable::run);
    }

    /// Steps 6 to 9 of [#resetAll]: the matching engine's state, and the events the reset made.
    private void resetMatching() {
        // 6. Send RESET to matching engine and wait
        MutableMatchingCommand resetCmd =
                new MutableMatchingCommand();
        resetCmd.commandType(CommandType.RESET.wireValue());
        resetCmd.instrumentId(0);
        resetCmd.sessionId(0);
        matchingTransport.send(resetCmd);

        pause(50);

        // 7. Drain stale events from the outbound queue.
        //    Safe because the poller is paused — we are the
        //    sole consumer of the SPSC event queue.
        matchingTransport.drain(event -> { }, 4096);

        // 8. Send second RESET for in-flight commands
        MutableMatchingCommand resetCmd2 =
                new MutableMatchingCommand();
        resetCmd2.commandType(CommandType.RESET.wireValue());
        matchingTransport.send(resetCmd2);

        pause(50);

        // 8b. T-0048: bounce every instrument back to CONTINUOUS / NONE
        //     BEFORE the post-RESET drain so the state-transition
        //     `BookChanged` events generated here are consumed
        //     alongside the RESET-induced ones rather than leaking
        //     into the next test's outbound stream. `transitionAll`
        //     also mirrors to the session-layer trading-state cache.
        //     When the scheduler bean is absent, skip — instruments
        //     retain whatever the matching engine RESET left them
        //     in (typically the boot-time default).
        if (tradingScheduler != null) {
            tradingScheduler.transitionAll(
                    TradingState.CONTINUOUS, AuctionSubPhase.NONE);
            pause(50);
        }

        // 9. Drain again after second RESET (and the T-0048 state
        //    transitions, when applicable).
        matchingTransport.drain(event -> { }, 4096);
        // ADR 045: the events reach the session layer through the event journal, not the
        // transport: its reader passes over those the reset made (the poller is paused).
        if (artioOutboundEventPoller != null
                && !artioOutboundEventPoller.skipJournalToTail(Duration.ofSeconds(5))) {
            LOG.warn("Test reset: the outbound-event poller did not move to the journal's tail in time");
        }
    }

    /// Step 10 of [#resetAll]: drain BookChanged events, clear subscriptions, and reset depth cache.
    private void resetMarketData() {
        // On topology-C primary the MD-acceptor lives on the relay process;
        // when null, skip ALL MD-side steps including the depth-cache reset.
        // The relay owns its own depth cache and subscriber state and
        // clears them naturally via the empty-snapshot frame that
        // `BookChangeConsumer` emits when the post-RESET book is empty.
        // Clearing the primary's local depth cache here would erase the
        // `previousBookSnapshot` baseline that the post-RESET BookChanged
        // diff is computed against, masking the next legitimate update.
        if (marketDataFIXAcceptor != null) {
            // T-0121 Wave 4: the Artio acceptor doesn't track per-session
            // subscription counts (that state lives in `MdArtioRequestAdapter`
            // and the bridge). Test isolation between system tests is
            // achieved by FixLibrary session disconnect on initiator
            // teardown; the bridge's `onSessionDisconnectArtio` clears
            // its subscription / resolver maps.
            marketDataFIXAcceptor.drainPendingEvents();
            depthCacheStore.reset();
        }
    }

    /// Step 14 of [#resetAll]: T-0048, revert any firm suspensions applied by admin commands
    /// during the test. Iterate `allFirms()` and resume the suspended ones via the public service
    /// API (works for both InMemoryMembershipService and CommandLogMembershipService). The future
    /// returned by `resumeFirm` resolves synchronously for in-memory impl; we join() rather than
    /// fire-and-forget so the reset is observable before the next test method runs.
    private void resumeSuspendedFirms() {
        for (final Firm firm : membershipService.allFirms()) {
            if (firm.suspended()) {
                membershipService.resumeFirm(
                                firm.id(), Principal.SYSTEM,
                                "test reset")
                        .join();
            }
        }
    }

    /// Step 16 of [#resetAll]: T-0159, revert runtime rate-limit overrides (the venue defaults and
    /// the per-session keys) to the booted config; and the collar and feature-catalog keys.
    private void resetRuntimeKeys() {
        // T-0375: the sessions' throttle state was reset at the start.
        if (systemConfigService != null && rateLimitKeys != null) {
            // T-0375: only the keys changed from their boot value; there is one per field of each
            // configured session, and each RESET is broadcast.
            for (final ConfigKey<?> key : rateLimitKeys.all()) {
                resetKeyIfChanged(key);
            }
        }
        // T-0375: once more, now that the booted settings are back: a session that applied the first
        // reset on its own thread meanwhile (one with messages queued, on its duty cycle) did so under
        // the previous test's settings, and would keep that bucket under the booted ones.
        requestThrottleReset();
        if (systemConfigService != null && collarKeys != null) {
            for (final ConfigKey<?> key : collarKeys.all()) {
                resetKey(key);
            }
        }
        if (systemConfigService != null && featureCatalogKeys != null) {
            for (final ConfigKey<?> key : featureCatalogKeys.all()) {
                resetKey(key);
            }
        }
    }

    /// T-0375: asks every session to reset its throttle state, where there is a throttle.
    private void requestThrottleReset() {
        RateLimitSettings rl = rateLimitSettings;
        if (rl != null) {
            rl.requestTestReset();
        }
    }

    /// Sleeps a little, keeping the thread's interrupt status.
    ///
    /// @param millis how long
    private static void pause(final long millis) {
        try {
            Thread.sleep(millis);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /// Publishes a `RESET_VENUE_STATE` record on the admin broadcast channel
    /// so tailing processes apply their local reset. No-op when no channel is
    /// wired (Topology A). The record carries a single marker entry because
    /// `AdminBroadcastFrame.encode` requires a non-empty entry list;
    /// consumers key off the command type, not the payload.
    private void publishVenueReset() {
        AdminBroadcastChannel channel = venueResetBroadcast;
        if (channel == null) {
            return;
        }
        try {
            AdminBroadcastFrame.Entry marker = new AdminBroadcastFrame.Entry(
                    "venue", AdminBroadcastFrame.TypeTag.ABSENT, new byte[0]);
            byte[] scratch = new byte[256];
            int len = AdminBroadcastFrame.encode(
                    scratch,
                    (byte) AdminCommandType.RESET_VENUE_STATE.wireValue(),
                    venueResetCorrelation.incrementAndGet(),
                    venueClock.nanos(),
                    "test-reset", List.of(), "venue reset",
                    List.of(marker));
            channel.publish(scratch, 0, len);
        } catch (final RuntimeException e) {
            LOG.warn("test-reset.venue-reset-broadcast-failed", e);
        }
    }

    /// T-0375: resets a key ([#resetKey]) only if its value is not its default (boot) value.
    ///
    /// @param key the key to reset
    /// @param <T> the key value type
    private <T> void resetKeyIfChanged(final ConfigKey<T> key) {
        SystemConfigService svc = systemConfigService;
        if (svc != null && !java.util.Objects.equals(svc.get(key), key.defaultValue())) {
            resetKey(key);
        }
    }

    /// Resets a single typed key to its default (boot) value, swallowing
    /// any failure so a single problematic key does not abort the whole
    /// reset. The generic capture lets us iterate the wildcard key list.
    ///
    /// @param key the key to reset
    /// @param <T> the key value type
    private <T> void resetKey(final ConfigKey<T> key) {
        SystemConfigService svc = systemConfigService;
        if (svc == null) {
            return;
        }
        try {
            svc.reset(key, Principal.SYSTEM, "test reset").join();
        } catch (final RuntimeException e) {
            LOG.warn("test-reset.rate-limit-key-reset-failed key={}", key.name(), e);
        }
    }
}
