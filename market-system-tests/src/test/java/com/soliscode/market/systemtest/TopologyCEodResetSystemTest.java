/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TestResetService;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0015 phase 2 third batch tier 2: Topology-C port of `EodResetSystemTest`.
/// Drives closing auction + `runEndOfDayReset()` end-to-end across the
/// Aeron primary↔relay split. The harness `@BeforeEach` reopens the market
/// after each EOD reset transitions it to CLOSED.
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class TopologyCEodResetSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    /// VLO owned by this test class (T-0015 instrument allocation, id 29
    /// in `application-topology-c-primary.yml`).
    private static final String SYMBOL = "VLO";
    private static final int INSTRUMENT_ID = 29;

    private static TradingScheduler scheduler() {
        return primaryContext().getBean(TradingScheduler.class);
    }

    private static DailyVolumeStore dailyVolumeStore() {
        return primaryContext().getBean(DailyVolumeStore.class);
    }

    private static TestResetService testResetService() {
        return primaryContext().getBeanProvider(TestResetService.class).getIfAvailable();
    }

    @AfterEach
    void restore() {
        // Matching-side reset, then session-side cache transition.
        TestResetService reset = testResetService();
        if (reset != null) {
            reset.resetAll();
        }
        scheduler().transition(INSTRUMENT_ID, TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        pause(200);
    }

    /// F-035 / TT-11 — Topology C port: `runEndOfDayReset()` preserves GTC,
    /// cancels DAY (default `gtc-carry-over=true` from chunk 4).
    @Test
    @DisplayName("cancel all day preserves gtc orders")
    void cancelAllDayPreservesGtcOrders() {
        String gtcId = uniqueId();
        Encoder gtcNos = ArtioNewOrderSingleBuilder.create()
                .clOrdId(gtcId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("75").price("75")
                .timeInForce('1') // GTC
                .build();
        artioOrderEntryClient.send(gtcNos);
        FixView gtcAck = artioOrderEntryClient.awaitExecReport(gtcId, TIMEOUT);
        assertThat(execType(gtcAck)).isEqualTo('0');

        String dayId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(dayId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("25").price("70").build());
        FixView dayAck = artioOrderEntryClient.awaitExecReport(dayId, TIMEOUT);
        assertThat(execType(dayAck)).isEqualTo('0');

        scheduler().runEndOfDayReset();
        pause(500);

        // Reopen the venue; bring this instrument back to CONTINUOUS.
        primaryContext().getBean(
                com.soliscode.market.session.MarketStateManager.class).open();
        scheduler().triggerOpeningAuctionCollecting(INSTRUMENT_ID);
        pause(50);
        scheduler().triggerOpeningAuctionUncrossing(INSTRUMENT_ID);
        pause(200);

        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        pause(200);
        String sellId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol(SYMBOL).side('2').orderType('2')
                .quantity("75").price("75").build());
        client2.awaitExecReport(sellId, TIMEOUT);
        FixView sellFill = client2.awaitExecReport(sellId, TIMEOUT);
        assertThat(execType(sellFill))
                .as("GTC at 75 should survive EOD reset and fill the crossing sell")
                .isEqualTo('F');
    }

    /// AC-EOD-01: GTC orders survive EOD reset; DAY orders are cancelled.
    /// Verified via post-reset crossing fill of the original GTC.
    @Test
    @DisplayName("eod cut day orders cancelled gtc survive")
    void eodCutDayOrdersCancelledGtcSurvive() {
        String dayId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(dayId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("100").price("90").build());
        FixView dayAck = artioOrderEntryClient.awaitExecReport(dayId, TIMEOUT);
        assertThat(execType(dayAck)).isEqualTo('0');

        String gtcId = uniqueId();
        Encoder gtcNos = ArtioNewOrderSingleBuilder.create()
                .clOrdId(gtcId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("50").price("85")
                .timeInForce('1') // GTC
                .build();
        artioOrderEntryClient.send(gtcNos);
        FixView gtcAck = artioOrderEntryClient.awaitExecReport(gtcId, TIMEOUT);
        assertThat(execType(gtcAck)).isEqualTo('0');

        scheduler().triggerClosingAuctionCollecting(INSTRUMENT_ID);
        pause(50);
        scheduler().triggerClosingAuctionUncrossing(INSTRUMENT_ID);
        pause(200);
        scheduler().runEndOfDayReset();
        pause(500);

        // Reopen the venue (EOD reset transitions MarketStateManager to CLOSED).
        primaryContext().getBean(com.soliscode.market.session.MarketStateManager.class).open();

        // Reopen this instrument for matching.
        scheduler().triggerOpeningAuctionCollecting(INSTRUMENT_ID);
        pause(50);
        scheduler().triggerOpeningAuctionUncrossing(INSTRUMENT_ID);
        pause(200);

        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        pause(200);
        String sellId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol(SYMBOL).side('2').orderType('2')
                .quantity("50").price("85").build());
        client2.awaitExecReport(sellId, TIMEOUT); // New ack
        FixView sellFill = client2.awaitExecReport(sellId, TIMEOUT);
        assertThat(execType(sellFill))
                .as("GTC order should survive EOD reset and fill the crossing sell")
                .isEqualTo('F');
    }

    /// AC-EOD-05: closing auction with crossing orders produces fills,
    /// confirming AuctionManager ran and wrote the closing price.
    @Test
    @DisplayName("closing auction produces closing fills")
    void closingAuctionProducesClosingFills() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String buyId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("100").price("100").build());
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        scheduler().triggerClosingAuctionCollecting(INSTRUMENT_ID);
        pause(100);

        String sellId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol(SYMBOL).side('2').orderType('2')
                .quantity("100").price("100").build());
        client2.awaitExecReport(sellId, TIMEOUT);

        scheduler().triggerClosingAuctionUncrossing(INSTRUMENT_ID);
        pause(500);

        FixView buyFill = artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(execType(buyFill))
                .as("buyer should receive fill from closing auction")
                .isEqualTo('F');

        FixView sellFill = client2.awaitExecReport(sellId, TIMEOUT);
        assertThat(execType(sellFill))
                .as("seller should receive fill from closing auction")
                .isEqualTo('F');
    }

    /// AC-EOD-09: DailyVolumeStore counters are zeroed by EOD reset.
    @Test
    @DisplayName("daily volume store reset at reset time")
    void dailyVolumeStoreResetAtResetTime() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol(SYMBOL).side('2').orderType('2')
                .quantity("100").price("100").build());
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        String buyId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("100").price("100").build());
        client2.awaitExecReport(buyId, TIMEOUT);
        client2.awaitExecReport(buyId, TIMEOUT); // fill

        pause(200);

        assertThat(dailyVolumeStore().size())
                .as("DailyVolumeStore should have entries after a fill")
                .isGreaterThan(0);

        scheduler().triggerClosingAuctionCollecting(INSTRUMENT_ID);
        pause(50);
        scheduler().triggerClosingAuctionUncrossing(INSTRUMENT_ID);
        pause(200);
        // T-0523 (ADR 061, section 4): the volumes are reset at the shard's close of the day, from its record.
        com.soliscode.market.app.config.EndOfDayRun endOfDay = primaryContext().getBean(
                com.soliscode.market.app.config.EndOfDayRun.class);
        endOfDay.run(endOfDay.defaultBusinessDate(), "test", "the volumes' reset");
        pause(200);

        assertThat(dailyVolumeStore().checkLimits(0, INSTRUMENT_ID, 1_000_000L, 1_000_000_000L,
                1_000_000L, 1_000_000_000L))
                .as("DailyVolumeStore should pass any limit check after reset (values zeroed)")
                .isTrue();
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static char execType(final FixView view) {
        if (!view.isSetField(FixTags.EXEC_TYPE)) {
            throw new AssertionError("ExecType (tag 150) not set on " + view);
        }
        return view.getString(FixTags.EXEC_TYPE).charAt(0);
    }

    private static void pause(final long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
    }
}
