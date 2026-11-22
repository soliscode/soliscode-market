/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.matching.CollarKeys;
import com.soliscode.market.matching.MarketOrderPriceProtection;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for the market-order fat-finger collar (Feature 019, Phase 5.2).
///
/// T-0161 (Feature 039): migrated off the boot-time `topology-a-collar`
/// profile. Runs against the shared `topology-a` context (which boots
/// `market-order-price-protection: COLLAR` with width 0 — inert) and tightens
/// the collar band to 100 bps **at runtime** via the admin typed-config path
/// in `@BeforeEach`. `TestResetService.resetAll()` (superclass `@BeforeEach`,
/// runs first) reverts the collar width to 0 between tests.
class FatFingerSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int COLLAR_WIDTH_BPS = 100;
    private static final Principal ADMIN =
            new Principal("rest-admin", Set.of("VENUE_OPERATOR"), "test:collar");

    /// Runs AFTER the superclass `ensureClients` (resetAll). Turns the collar
    /// on (COLLAR mode) and tightens the band to 1% for this test method.
    @BeforeEach
    void tightenCollar(final @Autowired SystemConfigService systemConfigService,
                       final @Autowired CollarKeys collarKeys) throws Exception {
        systemConfigService.set(collarKeys.priceProtection(),
                MarketOrderPriceProtection.COLLAR, ADMIN, "FatFingerSystemTest")
                .get(5, TimeUnit.SECONDS);
        systemConfigService.set(collarKeys.widthBps(), COLLAR_WIDTH_BPS, ADMIN, "FatFingerSystemTest")
                .get(5, TimeUnit.SECONDS);
    }

    /// Establishes a `lastTradePx` of 100.0 by crossing a buy with the resting sell.
    private void primeLastTradeAt100(final ArtioFixTestClient client2) {
        String buyId = uniqueId();
        String sellId = uniqueId();

        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build(), sellId);
        client2.awaitExecReport(sellId, TIMEOUT);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build(), buyId);
        // The buy crosses the resting sell at 100 — drain both reports.
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        client2.awaitExecReport(sellId, TIMEOUT);
    }

    /// Market buy is collared when the only available ask is outside the 1% band.
    @Test
    void marketBuyRejectedWhenAskOutsideCollar() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        primeLastTradeAt100(client2);

        String farAskId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(farAskId).symbol("AAPL").side('2').orderType('2')
                .quantity("50").price("102").build(), farAskId);
        client2.awaitExecReport(farAskId, TIMEOUT);

        String mktId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(mktId).symbol("AAPL").side('1').orderType('1')
                .quantity("50").build(), mktId);
        FixView report = artioOrderEntryClient.awaitExecReportWithType(mktId, '4', TIMEOUT);
        assertThat(report).isCancelled().hasCumQty(BigDecimal.ZERO);
    }

    /// Market buy is allowed to fill when the available ask sits inside the 1% band.
    @Test
    void marketBuyAllowedWithinCollar() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        primeLastTradeAt100(client2);

        String nearAskId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(nearAskId).symbol("AAPL").side('2').orderType('2')
                .quantity("25").price("101").build(), nearAskId);
        client2.awaitExecReport(nearAskId, TIMEOUT);

        String mktId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(mktId).symbol("AAPL").side('1').orderType('1')
                .quantity("25").build(), mktId);
        FixView report = artioOrderEntryClient.awaitExecReportWithType(mktId, 'F', TIMEOUT);
        assertThat(report).isFill().hasFillPrice(new BigDecimal("101"));
    }

    /// When `lastTradePx` is unavailable, the collar falls back to BEST_OPPOSITE.
    @Test
    @DisplayName("collar fallback last trade unavailable uses best opposite")
    void collarFallbackLastTradeUnavailableUsesBestOpposite() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String ask1 = uniqueId();
        String ask2 = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(ask1).symbol("AAPL").side('2').orderType('2')
                .quantity("30").price("100").build(), ask1);
        client2.awaitExecReport(ask1, TIMEOUT);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(ask2).symbol("AAPL").side('2').orderType('2')
                .quantity("30").price("102").build(), ask2);
        client2.awaitExecReport(ask2, TIMEOUT);

        String mktId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(mktId).symbol("AAPL").side('1').orderType('1')
                .quantity("60").build(), mktId);
        FixView report = artioOrderEntryClient.awaitExecReportWithType(mktId, '4', TIMEOUT);
        assertThat(report).isCancelled().hasCumQty(new BigDecimal("30"));
    }

    /// No prior trade, opposite book empty — order has no reference price and no
    /// liquidity; cancelled by the no-liquidity handler.
    @Test
    @DisplayName("collar reject when no reference price available")
    void collarRejectWhenNoReferencePriceAvailable() {
        String mktId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(mktId).symbol("AAPL").side('1').orderType('1')
                .quantity("10").build(), mktId);
        FixView report = artioOrderEntryClient.awaitExecReportWithType(mktId, '4', TIMEOUT);
        assertThat(report).isCancelled().hasCumQty(BigDecimal.ZERO);
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
