/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.app.config.InstrumentsProperties;
import com.soliscode.market.app.config.MatchingProperties;
import com.soliscode.market.app.config.SessionsProperties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Unit tests for the F-035 [MatchingProperties.Auction] block
/// (TD-5) and the per-instrument [InstrumentsProperties.InstrumentConfig.Schedule]
/// block (TD-24).
final class MarketPropertiesAuctionTest {

    @Test
    @DisplayName("should use strict default when entry policy missing")
    void shouldUseStrictDefaultWhenEntryPolicyMissing() {
        var auction = new MatchingProperties.Auction(null, 0L, 0L, 0);
        assertEquals(EntryPolicy.STRICT, auction.resolvedEntryPolicy());
    }

    @Test
    @DisplayName("should bind entry policy from yaml")
    void shouldBindEntryPolicyFromYaml() {
        var auction = new MatchingProperties.Auction(EntryPolicy.STAGED, 0L, 0L, 4096);
        assertEquals(EntryPolicy.STAGED, auction.resolvedEntryPolicy());
    }

    @Test
    @DisplayName("should bind freeze millis from yaml")
    void shouldBindFreezeMillisFromYaml() {
        var auction = new MatchingProperties.Auction(
                EntryPolicy.STRICT, 250L, 100L, 4096);
        assertEquals(250L, auction.newOrderFreezeMillis());
        assertEquals(100L, auction.cancelFreezeMillis());
    }

    @Test
    @DisplayName("should use zero default when freeze millis missing")
    void shouldUseZeroDefaultWhenFreezeMillisMissing() {
        var auction = new MatchingProperties.Auction();
        assertEquals(0L, auction.newOrderFreezeMillis());
        assertEquals(0L, auction.cancelFreezeMillis());
    }

    @Test
    @DisplayName("should use default 4096 when pending queue capacity missing")
    void shouldUseDefault4096WhenPendingQueueCapacityMissing() {
        var auction = new MatchingProperties.Auction(EntryPolicy.STRICT, 0L, 0L, 0);
        assertEquals(4096, auction.pendingQueueCapacity());
    }

    @Test
    @DisplayName("should reject negative new order freeze millis")
    void shouldRejectNegativeNewOrderFreezeMillis() {
        assertThrows(IllegalArgumentException.class,
                () -> new MatchingProperties.Auction(
                        EntryPolicy.STRICT, -1L, 0L, 4096));
    }

    @Test
    @DisplayName("should reject negative cancel freeze millis")
    void shouldRejectNegativeCancelFreezeMillis() {
        assertThrows(IllegalArgumentException.class,
                () -> new MatchingProperties.Auction(
                        EntryPolicy.STRICT, 0L, -1L, 4096));
    }

    @Test
    @DisplayName("should use equity defaults when schedule missing")
    void shouldUseEquityDefaultsWhenScheduleMissing() {
        var schedule = InstrumentsProperties.InstrumentConfig.Schedule.equityDefaults();
        assertEquals(java.time.LocalTime.of(9, 30), schedule.openTime());
        assertEquals(java.time.LocalTime.of(9, 30, 30), schedule.openingUncrossTime());
        assertEquals(java.time.LocalTime.of(15, 55), schedule.preCloseTime());
        assertEquals(java.time.LocalTime.of(16, 0), schedule.closingUncrossTime());
        assertEquals(java.time.LocalTime.of(16, 30), schedule.postCloseEndTime());
        assertTrue(schedule.intradayAuctionTimesOrEmpty().isEmpty());
    }

    @Test
    @DisplayName("should resolve schedule or default when instrument schedule absent")
    void shouldResolveScheduleOrDefaultWhenInstrumentScheduleAbsent() {
        var instr = new InstrumentsProperties.InstrumentConfig(
                1, "AAPL", 100, null, null, null, null, null,
                null, null, 0, null, null, null);
        var schedule = instr.scheduleOrDefault();
        assertEquals(java.time.LocalTime.of(9, 30), schedule.openTime());
    }

    @Test
    @DisplayName("should use true default when gtc carry over missing")
    void shouldUseTrueDefaultWhenGtcCarryOverMissing() {
        var sessions = new SessionsProperties(
                SessionsProperties.HeartbeatPolicy.SERVER_WINS,
                SessionsProperties.SeqNumResetPolicy.CONTINUE,
                SessionsProperties.DoubleLogonPolicy.REJECT_NEW,
                30, 5, 60, 300, "MARKET",
                java.util.List.of());
        assertTrue(sessions.gtcCarryOverOrDefault(),
                "ADR-019 default for gtc-carry-over is true");
    }

    @Test
    @DisplayName("should honour explicit gtc carry over false")
    void shouldHonourExplicitGtcCarryOverFalse() {
        var sessions = new SessionsProperties(
                SessionsProperties.HeartbeatPolicy.SERVER_WINS,
                SessionsProperties.SeqNumResetPolicy.CONTINUE,
                SessionsProperties.DoubleLogonPolicy.REJECT_NEW,
                30, 5, 60, 300, "MARKET",
                java.util.List.of(),
                Boolean.FALSE);
        assertEquals(false, sessions.gtcCarryOverOrDefault());
    }
}
