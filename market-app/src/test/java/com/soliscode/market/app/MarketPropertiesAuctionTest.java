package com.soliscode.market.app;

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
    void should_useStrictDefault_when_entryPolicyMissing() {
        var auction = new MatchingProperties.Auction(null, 0L, 0L, 0);
        assertEquals(EntryPolicy.STRICT, auction.resolvedEntryPolicy());
    }

    @Test
    void should_bindEntryPolicyFromYaml() {
        var auction = new MatchingProperties.Auction(EntryPolicy.STAGED, 0L, 0L, 4096);
        assertEquals(EntryPolicy.STAGED, auction.resolvedEntryPolicy());
    }

    @Test
    void should_bindFreezeMillisFromYaml() {
        var auction = new MatchingProperties.Auction(
                EntryPolicy.STRICT, 250L, 100L, 4096);
        assertEquals(250L, auction.newOrderFreezeMillis());
        assertEquals(100L, auction.cancelFreezeMillis());
    }

    @Test
    void should_useZeroDefault_when_freezeMillisMissing() {
        var auction = new MatchingProperties.Auction();
        assertEquals(0L, auction.newOrderFreezeMillis());
        assertEquals(0L, auction.cancelFreezeMillis());
    }

    @Test
    void should_useDefault4096_when_pendingQueueCapacityMissing() {
        var auction = new MatchingProperties.Auction(EntryPolicy.STRICT, 0L, 0L, 0);
        assertEquals(4096, auction.pendingQueueCapacity());
    }

    @Test
    void should_rejectNegativeNewOrderFreezeMillis() {
        assertThrows(IllegalArgumentException.class,
                () -> new MatchingProperties.Auction(
                        EntryPolicy.STRICT, -1L, 0L, 4096));
    }

    @Test
    void should_rejectNegativeCancelFreezeMillis() {
        assertThrows(IllegalArgumentException.class,
                () -> new MatchingProperties.Auction(
                        EntryPolicy.STRICT, 0L, -1L, 4096));
    }

    @Test
    void should_useEquityDefaults_when_scheduleMissing() {
        var schedule = InstrumentsProperties.InstrumentConfig.Schedule.equityDefaults();
        assertEquals(java.time.LocalTime.of(9, 30), schedule.openTime());
        assertEquals(java.time.LocalTime.of(9, 30, 30), schedule.openingUncrossTime());
        assertEquals(java.time.LocalTime.of(15, 55), schedule.preCloseTime());
        assertEquals(java.time.LocalTime.of(16, 0), schedule.closingUncrossTime());
        assertEquals(java.time.LocalTime.of(16, 30), schedule.postCloseEndTime());
        assertTrue(schedule.intradayAuctionTimesOrEmpty().isEmpty());
    }

    @Test
    void should_resolveScheduleOrDefault_when_instrumentScheduleAbsent() {
        var instr = new InstrumentsProperties.InstrumentConfig(
                1, "AAPL", 100, null, null, null, null, null,
                null, null, 0, null, null, null);
        var schedule = instr.scheduleOrDefault();
        assertEquals(java.time.LocalTime.of(9, 30), schedule.openTime());
    }

    @Test
    void should_useTrueDefault_when_gtcCarryOverMissing() {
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
    void should_honourExplicitGtcCarryOverFalse() {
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
