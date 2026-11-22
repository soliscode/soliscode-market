/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Clock;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.ScaledVenueClock;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.SessionTradingStateCache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Unit tests for [TradingScheduler] (Feature 035 / TD-22).
final class TradingSchedulerTest {

    private static final ZoneId NY = ZoneId.of("America/New_York");

    @SuppressWarnings("NullAway")
    private RecordingTransport transport;
    @SuppressWarnings("NullAway")
    private SessionTradingStateCache cache;
    @SuppressWarnings("NullAway")
    private TradingScheduler scheduler;

    @AfterEach
    void tearDown() {
        if (scheduler != null) {
            scheduler.stop();
        }
    }

    @Test
    @DisplayName("should schedule open at configured time")
    void shouldScheduleOpenAtConfiguredTime() {
        Clock clock = Clock.fixed(
                ZonedDateTime.of(2026, 5, 4, 8, 0, 0, 0, NY).toInstant(), NY);
        Map<Integer, InstrumentsProperties.InstrumentConfig.Schedule> schedules = Map.of(
                1, InstrumentsProperties.InstrumentConfig.Schedule.equityDefaults());
        newScheduler(schedules, clock);
        scheduler.start();
        assertTrue(scheduler.scheduledTaskCount() > 0,
                "expected boundaries to be scheduled");
    }

    @Test
    @DisplayName("should schedule opening uncross at configured time")
    void shouldScheduleOpeningUncrossAtConfiguredTime() {
        Clock clock = Clock.fixed(
                ZonedDateTime.of(2026, 5, 4, 8, 0, 0, 0, NY).toInstant(), NY);
        Map<Integer, InstrumentsProperties.InstrumentConfig.Schedule> schedules = Map.of(
                1, InstrumentsProperties.InstrumentConfig.Schedule.equityDefaults());
        newScheduler(schedules, clock);
        scheduler.start();
        // Equity defaults: open + opening-uncross + pre-close + closing-uncross + post-close = 5.
        assertTrue(scheduler.scheduledTaskCount() >= 5,
                "expected at least 5 boundaries, got " + scheduler.scheduledTaskCount());
    }

    @Test
    @DisplayName("should advance time via injected clock in tests")
    void shouldAdvanceTimeViaInjectedClockInTests() {
        Clock t0 = Clock.fixed(
                ZonedDateTime.of(2026, 5, 4, 8, 0, 0, 0, NY).toInstant(), NY);
        newScheduler(Map.of(1, InstrumentsProperties.InstrumentConfig.Schedule.equityDefaults()), t0);
        assertEquals(NY, scheduler.zoneId());
        assertEquals(t0.instant(), scheduler.clock().instant());
    }

    @Test
    @DisplayName("should emit state transition commands at scheduled boundaries")
    void shouldEmitStateTransitionCommandsAtScheduledBoundaries() {
        Clock clock = Clock.fixed(
                ZonedDateTime.of(2026, 5, 4, 8, 0, 0, 0, NY).toInstant(), NY);
        Map<Integer, InstrumentsProperties.InstrumentConfig.Schedule> schedules = Map.of(
                1, InstrumentsProperties.InstrumentConfig.Schedule.equityDefaults());
        newScheduler(schedules, clock);
        // Direct programmatic invocation (no executor needed).
        scheduler.transition(1, TradingState.OPENING_AUCTION,
                AuctionSubPhase.COLLECTING, 12345L);
        MatchingCommand cmd = transport.commands.poll();
        assertNotNull(cmd, "expected a STATE_TRANSITION command to be sent");
        assertEquals(CommandType.STATE_TRANSITION.wireValue(), cmd.commandType());
        assertEquals(1, cmd.instrumentId());
        @SuppressWarnings("EnumOrdinal")
        long expectedStateOrd = TradingState.OPENING_AUCTION.ordinal();
        assertEquals(expectedStateOrd, cmd.quantity());
        // Sentinel-encoded sub-phase: wire = ordinal + 1 (so 0 unambiguously
        // means "not set / NONE"). See InstrumentProcessor STATE_TRANSITION
        // decode for the receiver-side parse.
        @SuppressWarnings("EnumOrdinal")
        long expectedSubWire = AuctionSubPhase.COLLECTING.ordinal() + 1L;
        assertEquals(expectedSubWire, cmd.displayQuantity());
        assertEquals(12345L, cmd.price(),
                "auctionUncrossDeadlineNanos should be carried in the price field");
        // Session-side cache mirrors the state.
        assertEquals(TradingState.OPENING_AUCTION, cache.getState(1));
    }

    // ---------------------------------------------------------------------
    // T-0218: boundaries are points in venue time
    // ---------------------------------------------------------------------

    /// On a clock running 120 times real speed, a boundary one venue minute away fires after
    /// half a real second.
    @Test
    @DisplayName("a fast venue clock fires a boundary early in real time")
    void aFastVenueClockFiresABoundaryEarlyInRealTime() {
        ScaledVenueClock clock = venueClockAt(9, 29, 0, 120.0);
        newScheduler(clock);
        scheduler.start();

        awaitTransitionTo(TradingState.CONTINUOUS, 5_000);
    }

    /// A stopped clock fires nothing; moving it to just before the open arms the open for then.
    @Test
    @DisplayName("moving the venue clock rearms the boundaries")
    void movingTheVenueClockRearmsTheBoundaries() {
        ScaledVenueClock clock = venueClockAt(8, 0, 0, 0.0);
        newScheduler(clock);
        scheduler.start();
        java.util.concurrent.locks.LockSupport.parkNanos(200_000_000L);
        assertTrue(transport.commands.isEmpty(), "a stopped clock reaches no boundary");

        clock.setRate(1.0);
        clock.advance(java.time.Duration.ofMinutes(89).plusSeconds(59).plusMillis(700)); // 09:29:59.7

        awaitTransitionTo(TradingState.CONTINUOUS, 5_000);
        int armed = scheduler.scheduledTaskCount();
        assertTrue(armed >= 5 && armed <= 6, "boundaries are armed once each after the move, was " + armed);
    }

    private static ScaledVenueClock venueClockAt(final int hour, final int minute, final int second,
            final double rate) {
        java.time.Instant start = ZonedDateTime.of(2026, 5, 4, hour, minute, second, 0, NY).toInstant();
        return new ScaledVenueClock(start, java.time.Instant.ofEpochMilli(System.currentTimeMillis()), rate);
    }

    private void newScheduler(final ScaledVenueClock clock) {
        transport = new RecordingTransport();
        cache = new SessionTradingStateCache();
        scheduler = new TradingScheduler(
                transport, cache, List.of(1), new OrderContextStore(), new DailyVolumeStore(),
                Map.of(1, InstrumentsProperties.InstrumentConfig.Schedule.equityDefaults()),
                NY, clock, null);
    }

    private void awaitTransitionTo(final TradingState state, final long timeoutMillis) {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            for (final MatchingCommand command : transport.commands) {
                if (command.commandType() == CommandType.STATE_TRANSITION.wireValue()
                        && command.quantity() == state.wireValue()) {
                    return;
                }
            }
            java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L);
        }
        org.junit.jupiter.api.Assertions.fail("no transition to " + state + " within " + timeoutMillis + " ms");
    }

    private void newScheduler(
            final Map<Integer, InstrumentsProperties.InstrumentConfig.Schedule> schedules,
            final Clock clock) {
        transport = new RecordingTransport();
        cache = new SessionTradingStateCache();
        scheduler = new TradingScheduler(
                transport,
                cache,
                List.copyOf(schedules.keySet()),
                new OrderContextStore(),
                new DailyVolumeStore(),
                schedules,
                NY,
                clock);
    }

    // ---------------------------------------------------------------------
    // T-0091 Phase C-3: market-state admin broadcast publish
    // ---------------------------------------------------------------------

    /// T-0195: a single-JVM venue (no broadcast consumer applies MARKET_STATE_*) opens its own session
    /// layer's market when the scheduler bootstraps the open — before, only in-process tests could.
    @Test
    @DisplayName("bootstrap open also opens the local market state when no broadcast is wired")
    void bootstrapOpenAlsoOpensTheLocalMarketStateWhenNoBroadcastIsWired() {
        newScheduler(Map.of(1, InstrumentsProperties.InstrumentConfig.Schedule.equityDefaults()),
                Clock.systemUTC());
        MarketStateManager market = new MarketStateManager();
        scheduler.setLocalMarketState(market);
        scheduler.setPublishMarketOpenOnStart(true);

        scheduler.start();
        try {
            assertTrue(market.isOpen(), "the local market state is opened");
            scheduler.publishMarketStateClose("operator", "close");
            assertFalse(market.isOpen(), "and closed");
        } finally {
            scheduler.stop();
        }
    }

    @Test
    @DisplayName("publish market state open without channel is no op returning minus one")
    void publishMarketStateOpenWithoutChannelIsNoOpReturningMinusOne(
            final @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        Clock clock = Clock.fixed(
                ZonedDateTime.of(2026, 5, 4, 8, 0, 0, 0, NY).toInstant(), NY);
        newScheduler(Map.of(1, InstrumentsProperties.InstrumentConfig.Schedule.equityDefaults()), clock);
        // Single-arg constructor (used here) wires no admin channel.

        long idx = scheduler.publishMarketStateOpen("scheduler", "test");

        assertEquals(-1L, idx);
    }

    @Test
    @DisplayName("publish market state open with channel writes frame with market state open command")
    void publishMarketStateOpenWithChannelWritesFrameWithMarketStateOpenCommand(
            final @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        Clock clock = Clock.fixed(
                ZonedDateTime.of(2026, 5, 4, 8, 0, 0, 0, NY).toInstant(), NY);
        try (var writer = new com.soliscode.market.transport.admin
                .AdminBroadcastChannel(dir.toString(), false);
             var reader = new com.soliscode.market.transport.admin
                .AdminBroadcastChannel(dir.toString(), true)) {

            transport = new RecordingTransport();
            cache = new SessionTradingStateCache();
            scheduler = new TradingScheduler(
                    transport, cache, List.of(1),
                    new OrderContextStore(), new DailyVolumeStore(),
                    Map.of(1, InstrumentsProperties.InstrumentConfig.Schedule.equityDefaults()),
                    NY, clock, writer);

            long idx = scheduler.publishMarketStateOpen("scheduler", "scheduled open");
            assertTrue(idx >= 0L, "expected non-negative Chronicle index, got " + idx);

            // Poll until a record arrives (publishes are usually instant but
            // Chronicle Queue can require one tick to flush).
            java.util.concurrent.atomic.AtomicReference<com.soliscode.market.transport.admin
                    .AdminBroadcastFrame.Decoded> got = new java.util.concurrent.atomic.AtomicReference<>();
            for (int i = 0; i < 200 && got.get() == null; i++) {
                reader.poll(got::set);
                if (got.get() == null) {
                    java.util.concurrent.locks.LockSupport.parkNanos(5_000_000L);
                }
            }
            assertNotNull(got.get(), "expected one record on the broadcast channel");
            var decoded = got.get();
            assertEquals(
                (byte) com.soliscode.market.api.AdminCommandType.MARKET_STATE_OPEN.wireValue(),
                decoded.commandType());
            assertEquals("scheduler", decoded.principalName());
            assertEquals("scheduled open", decoded.reason());
            assertTrue(decoded.entries().get(0).asBoolean(),
                "MARKET_STATE_OPEN payload should encode true");
        }
    }

    @Test
    @DisplayName("publish market state close with channel writes frame with market state close command")
    void publishMarketStateCloseWithChannelWritesFrameWithMarketStateCloseCommand(
            final @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        Clock clock = Clock.fixed(
                ZonedDateTime.of(2026, 5, 4, 17, 0, 0, 0, NY).toInstant(), NY);
        try (var writer = new com.soliscode.market.transport.admin
                .AdminBroadcastChannel(dir.toString(), false);
             var reader = new com.soliscode.market.transport.admin
                .AdminBroadcastChannel(dir.toString(), true)) {

            transport = new RecordingTransport();
            cache = new SessionTradingStateCache();
            scheduler = new TradingScheduler(
                    transport, cache, List.of(1),
                    new OrderContextStore(), new DailyVolumeStore(),
                    Map.of(1, InstrumentsProperties.InstrumentConfig.Schedule.equityDefaults()),
                    NY, clock, writer);

            scheduler.publishMarketStateClose("scheduler", "scheduled close");

            java.util.concurrent.atomic.AtomicReference<com.soliscode.market.transport.admin
                    .AdminBroadcastFrame.Decoded> got = new java.util.concurrent.atomic.AtomicReference<>();
            for (int i = 0; i < 200 && got.get() == null; i++) {
                reader.poll(got::set);
                if (got.get() == null) {
                    java.util.concurrent.locks.LockSupport.parkNanos(5_000_000L);
                }
            }
            assertNotNull(got.get());
            assertEquals(
                (byte) com.soliscode.market.api.AdminCommandType.MARKET_STATE_CLOSE.wireValue(),
                got.get().commandType());
            org.junit.jupiter.api.Assertions.assertFalse(
                got.get().entries().get(0).asBoolean(),
                "MARKET_STATE_CLOSE payload should encode false");
        }
    }

    /// Simple test transport that captures every send.
    private static final class RecordingTransport
            implements Transport<MatchingCommand, MatchingEvent> {
        final ConcurrentLinkedQueue<MatchingCommand> commands = new ConcurrentLinkedQueue<>();

        @Override public boolean send(final MatchingCommand cmd) {
            commands.add(cmd);
            return true;
        }
        @Override
        @org.jspecify.annotations.Nullable
        public MatchingEvent poll() {
            return null;
        }
        @Override public int drain(final Consumer<MatchingEvent> handler, final int maxCommands) { return 0; }
        @Override public void close() { /* no-op */ }
    }
}
