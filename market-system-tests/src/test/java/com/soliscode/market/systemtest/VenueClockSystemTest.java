/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.ScaledVenueClock;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.TradingStateRestore;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.time.VenueTestClock;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0218 — the venue runs on the fixed test clock, and a test moves it.
///
///   - The venue's clock is the custom test clock, not the system clock, whatever the time of
///     day the suite runs at.
///   - Order flow carries on across a schedule boundary (the #213 scenario): the clock is moved
///     to just before pre-close, the scheduler opens the closing auction call by itself, orders
///     that cross are collected, and moving the clock to the closing uncross trades them.
///   - Business timestamps (`TransactTime`) carry venue time.
class VenueClockSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int AAPL = 1;
    private static final int MSFT = 2;
    private static final int TRANSACT_TIME = 60;

    @Autowired
    private ConfigurableApplicationContext venue;

    @Autowired
    private VenueClock venueClock;

    @Autowired
    private TradingScheduler scheduler;

    @Autowired
    private MatchingInstruments matching;

    @Autowired
    private SessionTradingStateCache tradingStates;

    @AfterEach
    void putTheClockAndTheMarketBack() {
        VenueTestClock.reset(venue);
        for (final int instrument : new int[] {AAPL, MSFT}) {
            TradingStateRestore.toContinuous(scheduler, matching, instrument);
        }
    }

    @Test
    @DisplayName("the venue runs on the fixed test clock not the system clock")
    void theVenueRunsOnTheFixedTestClockNotTheSystemClock() {
        assertThat(venueClock).isInstanceOf(ScaledVenueClock.class);
        Instant now = venueClock.instant();

        assertThat(now).isAfterOrEqualTo(VenueTestClock.START);
        assertThat(Duration.between(VenueTestClock.START, now)).as("the suite's own running time")
                .isLessThan(Duration.ofHours(3));
    }

    @Test
    @DisplayName("order flow carries on across a schedule boundary when the clock reaches it")
    void orderFlowCarriesOnAcrossAScheduleBoundaryWhenTheClockReachesIt() {
        String resting = id();
        artioOrderEntryClient.send(limit(resting, '1', "10", "90"), resting);
        assertThat(artioOrderEntryClient.awaitExecReport(resting, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .isEqualTo('0');

        // Pre-close is at 15:55 in the venue's (UTC) schedule. Nothing here sends a transition:
        // the scheduler fires it when the venue clock gets there.
        VenueTestClock.setTime(todayAt(LocalTime.of(15, 54, 59, 700_000_000)), venue);
        awaitState(AAPL, TradingState.CLOSING_AUCTION);

        String bid = id();
        String ask = id();
        artioOrderEntryClient.send(limit(bid, '1', "10", "105"), bid);
        FixView bidAck = artioOrderEntryClient.awaitExecReport(bid, TIMEOUT);
        assertThat(bidAck.getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        artioOrderEntryClient.send(limit(ask, '2', "10", "100"), ask);
        assertThat(artioOrderEntryClient.awaitExecReport(ask, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .as("the closing call collects an order that crosses").isEqualTo('0');
        assertThat(bidAck.getString(TRANSACT_TIME)).as("TransactTime is venue time")
                .startsWith(LocalDate.ofInstant(VenueTestClock.START, ZoneOffset.UTC).toString().replace("-", "")
                        + "-15:5");

        // The closing uncross is at 16:00.
        VenueTestClock.setTime(todayAt(LocalTime.of(15, 59, 59, 700_000_000)), venue);

        artioOrderEntryClient.awaitExecReportWithType(bid, 'F', TIMEOUT);
        artioOrderEntryClient.awaitExecReportWithType(ask, 'F', TIMEOUT);
    }

    private static Instant todayAt(final LocalTime time) {
        return LocalDate.ofInstant(VenueTestClock.START, ZoneOffset.UTC).atTime(time).toInstant(ZoneOffset.UTC);
    }

    private void awaitState(final int instrument, final TradingState state) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (tradingStates.getState(instrument) != state) {
            assertThat(System.nanoTime()).as("instrument %d reaches %s (now %s)", instrument, state,
                    tradingStates.getState(instrument)).isLessThan(deadline);
            LockSupport.parkNanos(10_000_000L);
        }
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static Encoder limit(final String clOrdId, final char side, final String qty, final String price) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side(side).orderType('2')
                .quantity(qty).price(price).build();
    }
}
