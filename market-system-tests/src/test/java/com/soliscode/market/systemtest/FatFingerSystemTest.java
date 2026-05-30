package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soliscode.market.test.CollarTopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for the market-order fat-finger collar (Feature 019, Phase 5.2).
///
/// T-0131 variant per-test migration — Artio-native order entry on top of
/// the new `CollarTopologyASystemTest` Artio lifecycle.
class FatFingerSystemTest extends CollarTopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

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
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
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
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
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
    void collarFallback_lastTradeUnavailable_usesBestOpposite() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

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
    void collarReject_whenNoReferencePriceAvailable() {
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
