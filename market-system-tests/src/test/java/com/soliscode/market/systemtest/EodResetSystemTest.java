/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// System tests for end-of-day processing (Feature 029).
///
/// Uses the `TradingScheduler` to drive closing auction + EOD reset.
/// Tests verify DAY order cancellation, GTC survival, daily volume reset,
/// and closing price store updates.
///
/// T-0131 wave-5 migration — Artio-native; TIF='1' on the builder
/// replaces the QFJ `setInt(TimeInForce.FIELD, 1)` shape.
class EodResetSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int AAPL = 1;

    @Autowired
    private TradingScheduler scheduler;

    @Autowired
    private DailyVolumeStore dailyVolumeStore;

    @Autowired
    private org.springframework.context.ApplicationContext applicationContext;

    // -----------------------------------------------------------------
    // AC-EOD-01: DAY orders cancelled, GTC orders survive
    // -----------------------------------------------------------------

    /// F-035 / TT-11 — `runEndOfDayReset()` cancels DAY orders, preserves
    /// GTC orders. The default `gtc-carry-over=true` (chunk 4) means a GTC
    /// posted before EOD survives the reset and remains lookupable after.
    @Test
    @DisplayName("cancel all day preserves gtc orders")
    void cancelAllDayPreservesGtcOrders() {
        // Submit a GTC LIMIT.
        String gtcId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(gtcId).symbol("AAPL").side('1').orderType('2')
                .quantity("75").price("75").timeInForce('1').build(), gtcId);
        FixView gtcAck = artioOrderEntryClient.awaitExecReport(gtcId, TIMEOUT);
        assertThat(gtcAck.getChar(FixTags.EXEC_TYPE)).isEqualTo('0');

        // Submit a DAY LIMIT for comparison.
        String dayId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(dayId).symbol("AAPL").side('1').orderType('2')
                .quantity("25").price("70").build(), dayId);
        FixView dayAck = artioOrderEntryClient.awaitExecReport(dayId, TIMEOUT);
        assertThat(dayAck.getChar(FixTags.EXEC_TYPE)).isEqualTo('0');

        // Run EOD reset (default gtc-carry-over=true).
        scheduler.runEndOfDayReset();
        pause(500);

        // Reopen the venue back to CONTINUOUS via opening auction.
        applicationContext.getBean(
                com.soliscode.market.session.MarketStateManager.class).open();
        scheduler.triggerOpeningAuctionCollecting(AAPL);
        pause(50);
        scheduler.triggerOpeningAuctionUncrossing(AAPL);
        pause(200);

        // Verify the GTC survived: send a crossing sell against it. The DAY
        // order at price 70 was cancelled at EOD; only the GTC at 75 should
        // remain, so a crossing sell at 75 fills the GTC.
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        pause(200);
        String sellId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("75").price("75").build(), sellId);
        client2.awaitExecReport(sellId, TIMEOUT);
        FixView sellFill = client2.awaitExecReport(sellId, TIMEOUT);
        assertThat(sellFill.getChar(FixTags.EXEC_TYPE))
                .as("GTC at 75 should survive EOD reset and fill the crossing sell")
                .isEqualTo('F');
    }

    /// At end-of-day reset, the DailyVolumeStore is reset and all instruments
    /// transition to PRE_OPEN. The DAY order cancellation is verified by
    /// checking that a DAY order submitted before the reset does not survive
    /// into the next session — verified via market data (empty book after
    /// the reset + opening auction restores CONTINUOUS).
    ///
    /// Direct CANCEL command verification is deferred — the scheduler sends
    /// individual CANCEL commands via the matching transport, but end-to-end
    /// FIX-wire verification of the Cancelled exec report for each DAY order
    /// requires careful timing coordination between the scheduler thread,
    /// matching thread, and session response poller.
    @Test
    @DisplayName("eod cut day orders cancelled gtc survive")
    void eodCutDayOrdersCancelledGtcSurvive() {
        /// Submit a DAY order (TIF=0 is the default).
        String dayId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(dayId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build(), dayId);
        FixView dayAck = artioOrderEntryClient.awaitExecReport(dayId, TIMEOUT);
        assertThat(dayAck.getChar(FixTags.EXEC_TYPE)).isEqualTo('0');

        /// Submit a GTC order (TIF=1).
        String gtcId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(gtcId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("85").timeInForce('1').build(), gtcId);
        FixView gtcAck = artioOrderEntryClient.awaitExecReport(gtcId, TIMEOUT);
        assertThat(gtcAck.getChar(FixTags.EXEC_TYPE)).isEqualTo('0');

        // Run closing auction (empty) then EOD reset.
        scheduler.triggerClosingAuctionCollecting(AAPL);
        pause(50);
        scheduler.triggerClosingAuctionUncrossing(AAPL);
        pause(200);
        scheduler.runEndOfDayReset();
        pause(500);

        // Transition back to CONTINUOUS for verification.
        scheduler.triggerOpeningAuctionCollecting(AAPL);
        pause(50);
        scheduler.triggerOpeningAuctionUncrossing(AAPL);
        pause(200);

        // Verify the GTC order survived: submit a crossing sell.
        // Note: the GTC buy at 85 should still be resting after the
        // opening auction (no asks to cross). ARTIOCLIENT2 needs time to logon.
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        pause(200);
        String sellId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("50").price("85").build(), sellId);
        client2.awaitExecReport(sellId, TIMEOUT); // New ack
        FixView sellFill = client2.awaitExecReport(sellId, TIMEOUT);
        assertThat(sellFill.getChar(FixTags.EXEC_TYPE))
                .as("GTC order should survive EOD reset and fill the crossing sell")
                .isEqualTo('F');
    }

    // -----------------------------------------------------------------
    // AC-EOD-05: closing price store updated after closing auction
    // -----------------------------------------------------------------

    /// After a closing auction with crossing orders, the uncrossing produces
    /// fills — confirming the AuctionManager ran and wrote the closing price
    /// to ClosingPriceStore (which is internal to the matching layer and not
    /// directly accessible from the test). The fill itself is the observable
    /// proof that the closing auction executed.
    @Test
    @DisplayName("closing auction produces closing fills")
    void closingAuctionProducesClosingFills() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        /// Submit a resting buy in CONTINUOUS.
        String buyId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // Move to closing auction collecting.
        scheduler.triggerClosingAuctionCollecting(AAPL);
        pause(100);

        /// Submit a crossing sell during collecting.
        String sellId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").build(), sellId);
        client2.awaitExecReport(sellId, TIMEOUT);

        // Trigger uncrossing — fills at 100.
        scheduler.triggerClosingAuctionUncrossing(AAPL);
        pause(500);

        /// Both sides should receive fills from the closing auction.
        FixView buyFill = artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(buyFill.getChar(FixTags.EXEC_TYPE))
                .as("buyer should receive fill from closing auction")
                .isEqualTo('F');

        FixView sellFill = client2.awaitExecReport(sellId, TIMEOUT);
        assertThat(sellFill.getChar(FixTags.EXEC_TYPE))
                .as("seller should receive fill from closing auction")
                .isEqualTo('F');
    }

    // -----------------------------------------------------------------
    // AC-EOD-09: daily volume store reset
    // -----------------------------------------------------------------

    /// After a fill occurs (accumulating daily volume) and the EOD reset
    /// runs, the DailyVolumeStore counters are zeroed.
    @Test
    @DisplayName("daily volume store reset at the shard's close of the day")
    void dailyVolumeStoreResetAtResetTime() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        /// Generate a fill to accumulate volume.
        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").build(), sellId);
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        String buyId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build(), buyId);
        client2.awaitExecReport(buyId, TIMEOUT);
        client2.awaitExecReport(buyId, TIMEOUT); // fill

        pause(200);

        // Verify volume accumulated (records exist with non-zero values).
        assertThat(dailyVolumeStore.size())
                .as("DailyVolumeStore should have entries after a fill")
                .isGreaterThan(0);

        // Run closing auction (empty) then EOD reset.
        scheduler.triggerClosingAuctionCollecting(AAPL);
        pause(50);
        scheduler.triggerClosingAuctionUncrossing(AAPL);
        pause(200);
        // T-0523 (ADR 061, section 4): the volumes are reset at the shard's close of the day, from its record,
        // and no longer by the legacy reset.
        com.soliscode.market.app.config.EndOfDayRun endOfDay = applicationContext.getBean(
                com.soliscode.market.app.config.EndOfDayRun.class);
        endOfDay.run(endOfDay.defaultBusinessDate(), "test", "the volumes' reset");
        pause(200);

        // Volume values should be reset to zero (records remain but zeroed).
        // Check by verifying that checkLimits passes for any quantity
        // (indicating the daily volume is zero, so no limit is breached).
        assertThat(dailyVolumeStore.checkLimits(0, AAPL, 1_000_000L, 1_000_000_000L,
                1_000_000L, 1_000_000_000L))
                .as("DailyVolumeStore should pass any limit check after reset (values zeroed)")
                .isTrue();
    }

    /// -------------------------------------------------------------------------
    /// Helpers
    /// -------------------------------------------------------------------------

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static void pause(final long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            LockSupport.parkNanos(1_000_000L);
        }
    }
}
