/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0015 phase 2 third batch tier 3: Topology-C port of `FatFingerSystemTest`.
/// Activates the `topology-c-collar` overlay profile which sets
/// `market-order-price-protection=COLLAR` with 100 bps width and
/// `LAST_TRADE` reference. The default tick for AAPL is 1.0, so a 1%
/// band on a 100.0 last-trade price is exactly ±1.0 tick.
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class TopologyCFatFingerSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Override
    protected String[] extraPrimaryProfiles() {
        return new String[]{"topology-c-collar"};
    }

    /// Establishes a lastTradePx of 100.0 by crossing a CCLIENT1 limit buy
    /// with a CCLIENT2 limit sell.
    private void primeLastTradeAt100(final ArtioFixTestClient client2) {
        String buyId = uniqueId();
        String sellId = uniqueId();

        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build());
        client2.awaitExecReport(sellId, TIMEOUT);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build());
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        client2.awaitExecReport(sellId, TIMEOUT);
    }

    /// Market buy is collared when the only available ask is outside the 1% band.
    /// lastTradePx=100, band ceiling=101, ask at 102 → no fill, market order
    /// cancelled by the no-liquidity handler (CANCEL is the topology default).
    @Test
    void marketBuyRejectedWhenAskOutsideCollar() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        primeLastTradeAt100(client2);

        String farAskId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(farAskId).symbol("AAPL").side('2').orderType('2')
                .quantity("50").price("102").build());
        client2.awaitExecReport(farAskId, TIMEOUT);

        String mktId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(mktId).symbol("AAPL").side('1').orderType('1')
                .quantity("50").build());
        FixView report = artioOrderEntryClient.awaitExecReportWithType(mktId, '4', TIMEOUT);
        assertThat(report).isCancelled().hasCumQty(BigDecimal.ZERO);
    }

    /// Market buy is allowed to fill when the available ask sits inside the 1% band.
    /// lastTradePx=100, band ceiling=101, ask at 101 → fills.
    @Test
    void marketBuyAllowedWithinCollar() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        primeLastTradeAt100(client2);

        String nearAskId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(nearAskId).symbol("AAPL").side('2').orderType('2')
                .quantity("25").price("101").build());
        client2.awaitExecReport(nearAskId, TIMEOUT);

        String mktId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(mktId).symbol("AAPL").side('1').orderType('1')
                .quantity("25").build());
        FixView report = artioOrderEntryClient.awaitExecReportWithType(mktId, 'F', TIMEOUT);
        assertThat(report).isFill().hasFillPrice(new BigDecimal("101"));
    }

    /// When lastTradePx is unavailable (engine starts cold), the collar falls
    /// back to BEST_OPPOSITE. The first leg fills (its band is computed against
    /// itself), but a second leg priced beyond the post-fill lastTradePx band
    /// is collared.
    @Test
    @DisplayName("collar fallback last trade unavailable uses best opposite")
    void collarFallbackLastTradeUnavailableUsesBestOpposite() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String ask1 = uniqueId();
        String ask2 = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(ask1).symbol("AAPL").side('2').orderType('2')
                .quantity("30").price("100").build());
        client2.awaitExecReport(ask1, TIMEOUT);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(ask2).symbol("AAPL").side('2').orderType('2')
                .quantity("30").price("102").build());
        client2.awaitExecReport(ask2, TIMEOUT);

        String mktId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(mktId).symbol("AAPL").side('1').orderType('1')
                .quantity("60").build());
        FixView report = artioOrderEntryClient.awaitExecReportWithType(mktId, '4', TIMEOUT);
        assertThat(report).isCancelled().hasCumQty(new BigDecimal("30"));
    }

    /// With collar enabled, no prior trade, and the opposite book empty, the
    /// market order has no reference price and no liquidity. The order is
    /// cancelled by the no-liquidity handler.
    @Test
    @DisplayName("collar reject when no reference price available")
    void collarRejectWhenNoReferencePriceAvailable() {
        String mktId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(mktId).symbol("AAPL").side('1').orderType('1')
                .quantity("10").build());
        FixView report = artioOrderEntryClient.awaitExecReportWithType(mktId, '4', TIMEOUT);
        assertThat(report).isCancelled().hasCumQty(BigDecimal.ZERO);
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
