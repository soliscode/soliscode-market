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

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 035 / TT-8 (Topology A, STRICT entry policy) — end-to-end FIX
/// system tests covering MOO/LOO/MOC/LOC acceptance, rejection, legacy
/// wire-form decoding, and clearing-price participation under the default
/// `STRICT` auction entry policy.
///
/// T-0131 wave-5 migration — Artio-native; `TimeInForce` set via
/// `timeInForce('2')` (OPG) or `timeInForce('5')` (CLO) directly on the
/// builder.
class AuctionTifsSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int AAPL = 1;

    @Autowired
    private TradingScheduler scheduler;

    @Autowired
    private SessionTradingStateCache sessionTradingStateCache;

    /// Drives AAPL through `CONTINUOUS → CLOSED → PRE_OPEN →
    /// OPENING_AUCTION/COLLECTING`. The matching engine's
    /// `InstrumentStateStore.isLegalTransition` requires this exact
    /// sequence.
    private void driveToOpeningCollecting() {
        scheduler.transition(AAPL, TradingState.CLOSED, AuctionSubPhase.NONE);
        pause(50);
        scheduler.transition(AAPL, TradingState.PRE_OPEN, AuctionSubPhase.NONE);
        pause(50);
        scheduler.triggerOpeningAuctionCollecting(AAPL);
        pause(150);
        sessionTradingStateCache.updateFromPhaseChange(AAPL,
                TradingState.OPENING_AUCTION, AuctionSubPhase.COLLECTING,
                0L, System.nanoTime());
    }

    private void driveToClosingCollecting() {
        scheduler.triggerClosingAuctionCollecting(AAPL);
        pause(150);
        sessionTradingStateCache.updateFromPhaseChange(AAPL,
                TradingState.CLOSING_AUCTION, AuctionSubPhase.COLLECTING,
                0L, System.nanoTime());
    }

    // -----------------------------------------------------------------
    // STRICT acceptance / fill scenarios
    // -----------------------------------------------------------------

    /// MOO submitted during PRE_OPEN under STRICT is accepted, the
    /// instrument transitions through OPENING_AUCTION COLLECTING then
    /// UNCROSSING; the MOO buy fills at the auction clearing price set
    /// by counter-side LIMIT sell liquidity.
    @Test
    @DisplayName("should accept moo during pre open and fill at clearing price")
    void shouldAcceptMooDuringPreOpenAndFillAtClearingPrice() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        // Drive AAPL through CONTINUOUS → CLOSED → PRE_OPEN →
        // OPENING_AUCTION/COLLECTING.
        driveToOpeningCollecting();

        String sellId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").build(), sellId);
        FixView sellAck = client2.awaitExecReport(sellId, TIMEOUT);
        assertThat(execType(sellAck))
                .as("LIMIT sell accepted during COLLECTING")
                .isEqualTo('0');

        // MOO buy via modern wire form (OrdType=1 + TIF=2 OPG).
        String buyId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('1')
                .quantity("100").timeInForce('2').build(), buyId);
        FixView buyAck = artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(execType(buyAck))
                .as("MOO accepted in OPENING_AUCTION COLLECTING under STRICT")
                .isEqualTo('0');

        // Trigger uncross — both sides fill at the clearing price 100.
        scheduler.triggerOpeningAuctionUncrossing(AAPL);
        pause(300);

        FixView buyFill = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(execType(buyFill))
                .as("MOO buy filled at uncross")
                .isEqualTo('F');
        FixView sellFill = client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(execType(sellFill))
                .as("LIMIT sell filled at uncross")
                .isEqualTo('F');
    }

    /// MOO submitted during CONTINUOUS under STRICT is rejected by
    /// `PreTradeValidator.validateAuctionPhaseAcceptance`.
    @Test
    @DisplayName("should reject moo during continuous with phase text")
    void shouldRejectMooDuringContinuousWithPhaseText() {
        String orderId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('1')
                .quantity("100").timeInForce('2').build(), orderId);

        FixView rejected = artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(execType(rejected))
                .as("MOO during CONTINUOUS rejected")
                .isEqualTo('8');
        assertThat(text(rejected))
                .as("STRICT phase rejection text")
                .isEqualTo("Auction TIF not valid in current trading phase");
    }

    /// LOO with Price submitted during PRE_OPEN under STRICT is accepted.
    @Test
    @DisplayName("should accept loo with price during pre open")
    void shouldAcceptLooWithPriceDuringPreOpen() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        driveToOpeningCollecting();

        // Counter-side liquidity at $100.
        String sellId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").build(), sellId);
        client2.awaitExecReport(sellId, TIMEOUT);

        // LOO buy at $99 — will NOT cross at clearing price $100.
        String looId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(looId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("99").timeInForce('2').build(), looId);
        FixView looAck = artioOrderEntryClient.awaitExecReport(looId, TIMEOUT);
        assertThat(execType(looAck))
                .as("LOO accepted during COLLECTING")
                .isEqualTo('0');

        scheduler.triggerOpeningAuctionUncrossing(AAPL);
        pause(300);
    }

    /// LOO submitted with no Price is rejected by FIXTranslator with
    /// `OrdRejReason=11` and `Text="LOO requires Price"`.
    @Test
    @DisplayName("should reject loo without price with ord rej reason 11")
    void shouldRejectLooWithoutPriceWithOrdRejReason11() {
        driveToOpeningCollecting();

        String orderId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").timeInForce('2').build(), orderId);

        FixView rejected = artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(execType(rejected)).isEqualTo('8');
        assertThat(rejected.getInt(FixTags.ORD_REJ_REASON))
                .as("OrdRejReason for LOO without Price")
                .isEqualTo(11);
        assertThat(text(rejected))
                .as("LOO without Price rejection text")
                .isEqualTo("LOO requires Price");
    }

    /// Legacy wire form: `OrdType=M` + `TIF=2` decodes to internal MOO.
    @Test
    @DisplayName("should decode legacy ord type m as MOO")
    void shouldDecodeLegacyOrdTypeMAsMOO() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        driveToOpeningCollecting();

        String sellId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").build(), sellId);
        client2.awaitExecReport(sellId, TIMEOUT);

        String buyId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('M')
                .quantity("100").timeInForce('2').build(), buyId);
        FixView buyAck = artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(execType(buyAck))
                .as("legacy OrdType=M + TIF=OPG accepted")
                .isEqualTo('0');

        scheduler.triggerOpeningAuctionUncrossing(AAPL);
        pause(300);

        FixView buyFill = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(execType(buyFill))
                .as("legacy MOO fills at uncross like modern MOO")
                .isEqualTo('F');
    }

    /// LOC with Price submitted during PRE_CLOSE under STRICT is accepted.
    @Test
    @DisplayName("should accept loc with price during pre close")
    void shouldAcceptLocWithPriceDuringPreClose() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        // Stage counter-side liquidity in CONTINUOUS first.
        String buyId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        driveToClosingCollecting();

        String locId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(locId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").timeInForce('5').build(), locId);
        FixView locAck = client2.awaitExecReport(locId, TIMEOUT);
        assertThat(execType(locAck))
                .as("LOC accepted during CLOSING_AUCTION COLLECTING under STRICT")
                .isEqualTo('0');

        scheduler.triggerClosingAuctionUncrossing(AAPL);
        pause(300);

        FixView locFill = client2.awaitExecReportWithType(locId, 'F', TIMEOUT);
        assertThat(execType(locFill))
                .as("LOC fills at closing uncross")
                .isEqualTo('F');
    }

    /// MOC submitted during PRE_CLOSE under STRICT fills at the closing
    /// auction clearing price.
    @Test
    @DisplayName("should accept moc during pre close and fill at clearing price")
    void shouldAcceptMocDuringPreCloseAndFillAtClearingPrice() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        // Counter-side liquidity in CONTINUOUS.
        String buyId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        driveToClosingCollecting();

        String mocId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(mocId).symbol("AAPL").side('2').orderType('1')
                .quantity("100").timeInForce('5').build(), mocId);
        FixView mocAck = client2.awaitExecReport(mocId, TIMEOUT);
        assertThat(execType(mocAck))
                .as("MOC accepted in CLOSING_AUCTION COLLECTING")
                .isEqualTo('0');

        scheduler.triggerClosingAuctionUncrossing(AAPL);
        pause(300);

        FixView mocFill = client2.awaitExecReportWithType(mocId, 'F', TIMEOUT);
        assertThat(execType(mocFill))
                .as("MOC fills at closing uncross")
                .isEqualTo('F');
    }

    /// Legacy wire form: `OrdType=C` + `TIF=5` decodes to internal MOC.
    @Test
    @DisplayName("should decode legacy ord type c as MOC")
    void shouldDecodeLegacyOrdTypeCAsMOC() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        // Counter-side liquidity in CONTINUOUS.
        String buyId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        driveToClosingCollecting();

        String mocId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(mocId).symbol("AAPL").side('2').orderType('C')
                .quantity("100").timeInForce('5').build(), mocId);
        FixView mocAck = client2.awaitExecReport(mocId, TIMEOUT);
        assertThat(execType(mocAck))
                .as("legacy OrdType=C + TIF=CLO accepted")
                .isEqualTo('0');

        scheduler.triggerClosingAuctionUncrossing(AAPL);
        pause(300);

        FixView mocFill = client2.awaitExecReportWithType(mocId, 'F', TIMEOUT);
        assertThat(execType(mocFill))
                .as("legacy MOC fills at uncross like modern MOC")
                .isEqualTo('F');
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static char execType(final FixView m) {
        return m.getChar(FixTags.EXEC_TYPE);
    }

    private static String text(final FixView m) {
        return m.isSetField(FixTags.TEXT) ? m.getString(FixTags.TEXT) : "";
    }

    private static void pause(final long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            LockSupport.parkNanos(1_000_000L);
        }
    }
}
