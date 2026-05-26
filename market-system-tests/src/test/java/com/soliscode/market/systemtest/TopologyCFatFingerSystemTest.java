package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0015 phase 2 third batch tier 3: Topology-C port of `FatFingerSystemTest`.
/// Activates the `topology-c-collar` overlay profile which sets
/// `market-order-price-protection=COLLAR` with 100 bps width and
/// `LAST_TRADE` reference. The default tick-size for AAPL is 1.0, so a 1%
/// band on a 100.0 last-trade price is exactly ±1.0 tick.
@Tag("system")
class TopologyCFatFingerSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient client2;

    @Override
    protected String[] extraPrimaryProfiles() {
        return new String[]{"topology-c-collar"};
    }

    @AfterEach
    void cleanup() {
        client2 = null;
    }

    /// Establishes a lastTradePx of 100.0 by crossing a CCLIENT1 limit buy
    /// with a CCLIENT2 limit sell.
    private void primeLastTradeAt100() {
        String buyId = uniqueId();
        String sellId = uniqueId();

        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build());
        client2.awaitExecReport(sellId, TIMEOUT);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);
        client2.awaitExecReport(sellId, TIMEOUT);
    }

    /// Market buy is collared when the only available ask is outside the 1% band.
    /// lastTradePx=100, band ceiling=101, ask at 102 → no fill, market order
    /// cancelled by the no-liquidity handler (CANCEL is the topology default).
    @Test
    void marketBuyRejectedWhenAskOutsideCollar() {
        client2 = additionalOrderEntryClient("CCLIENT2");
        primeLastTradeAt100();

        String farAskId = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(farAskId).symbol("AAPL").side('2').orderType('2')
                .quantity("50").price("102").build());
        client2.awaitExecReport(farAskId, TIMEOUT);

        String mktId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(mktId).symbol("AAPL").side('1').orderType('1')
                .quantity("50").build());
        Message report = orderEntryClient.awaitExecReportWithType(mktId, '4', TIMEOUT);
        assertThat(report).isCancelled().hasCumQty(BigDecimal.ZERO);
    }

    /// Market buy is allowed to fill when the available ask sits inside the 1% band.
    /// lastTradePx=100, band ceiling=101, ask at 101 → fills.
    @Test
    void marketBuyAllowedWithinCollar() {
        client2 = additionalOrderEntryClient("CCLIENT2");
        primeLastTradeAt100();

        String nearAskId = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(nearAskId).symbol("AAPL").side('2').orderType('2')
                .quantity("25").price("101").build());
        client2.awaitExecReport(nearAskId, TIMEOUT);

        String mktId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(mktId).symbol("AAPL").side('1').orderType('1')
                .quantity("25").build());
        Message report = orderEntryClient.awaitExecReportWithType(mktId, 'F', TIMEOUT);
        assertThat(report).isFill().hasFillPrice(new BigDecimal("101"));
    }

    /// When lastTradePx is unavailable (engine starts cold), the collar falls
    /// back to BEST_OPPOSITE. The first leg fills (its band is computed against
    /// itself), but a second leg priced beyond the post-fill lastTradePx band
    /// is collared.
    @Test
    void collarFallback_lastTradeUnavailable_usesBestOpposite() {
        client2 = additionalOrderEntryClient("CCLIENT2");

        String ask1 = uniqueId();
        String ask2 = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(ask1).symbol("AAPL").side('2').orderType('2')
                .quantity("30").price("100").build());
        client2.awaitExecReport(ask1, TIMEOUT);
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(ask2).symbol("AAPL").side('2').orderType('2')
                .quantity("30").price("102").build());
        client2.awaitExecReport(ask2, TIMEOUT);

        String mktId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(mktId).symbol("AAPL").side('1').orderType('1')
                .quantity("60").build());
        Message report = orderEntryClient.awaitExecReportWithType(mktId, '4', TIMEOUT);
        assertThat(report).isCancelled().hasCumQty(new BigDecimal("30"));
    }

    /// With collar enabled, no prior trade, and the opposite book empty, the
    /// market order has no reference price and no liquidity. The order is
    /// cancelled by the no-liquidity handler.
    @Test
    void collarReject_whenNoReferencePriceAvailable() {
        String mktId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(mktId).symbol("AAPL").side('1').orderType('1')
                .quantity("10").build());
        Message report = orderEntryClient.awaitExecReportWithType(mktId, '4', TIMEOUT);
        assertThat(report).isCancelled().hasCumQty(BigDecimal.ZERO);
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
