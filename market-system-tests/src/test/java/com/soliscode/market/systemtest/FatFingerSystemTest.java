package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.CollarTopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for the market-order fat-finger collar (Feature 019, Phase 5.2 of the system
/// test coverage plan).
///
/// Uses `CollarTopologyASystemTest` to flip
/// `market.matching.market-order-price-protection` from `NONE` to `COLLAR`
/// with a 100 bps (1%) width and `LAST_TRADE` reference. The default Topology A
/// tick-size is 1.0, so a 1% band on a 100.0 last-trade price is exactly +/- 1.0.
///
/// Notes on testability:
///
///   - The [com.soliscode.market.matching.CollarReference.REJECT] branch is not
///       reachable through production config — the `MarketProperties.MarketOrderCollar`
///       enum only exposes `LAST_TRADE` and `BEST_OPPOSITE`. The "no reference"
///       case here is therefore exercised via the `LAST_TRADE` fallback chain
///       (LAST_TRADE empty → BEST_OPPOSITE empty → no fill).
///   - Both AAPL and MSFT live on shard 0 and share an order book; this test only uses
///       AAPL to keep the `lastTradePx` state unambiguous.
class FatFingerSystemTest extends CollarTopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient client2;

    @AfterEach
    void cleanup() {
        if (client2 != null) {
            client2.stop();
            client2 = null;
        }
    }

    /// Establishes a `lastTradePx` of 100.0 by crossing a CLIENT1 limit buy with a
    /// CLIENT2 limit sell.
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
        // The buy crosses the resting sell at 100 — drain both reports.
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);
        client2.awaitExecReport(sellId, TIMEOUT);
    }

    /// Market buy is collared when the only available ask is outside the 1% band.
    /// lastTradePx=100, band ceiling=101, ask at 102 → no fill, market order cancelled by
    /// the no-liquidity handler (CANCEL is the topology default).
    @Test
    void marketBuyRejectedWhenAskOutsideCollar() {
        client2 = additionalOrderEntryClient("CCLIENT2");
        primeLastTradeAt100();

        /// Place a fresh ask at 102 (outside the 100 +/- 1 band).
        String farAskId = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(farAskId).symbol("AAPL").side('2').orderType('2')
                .quantity("50").price("102").build());
        client2.awaitExecReport(farAskId, TIMEOUT);

        /// Market buy: collar prevents the fill at 102, no other liquidity → cancelled.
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
        /// FIX 4.4 uses ExecType='F' (Trade) for fills, not the deprecated '2'.
        Message report = orderEntryClient.awaitExecReportWithType(mktId, 'F', TIMEOUT);
        assertThat(report).isFill().hasFillPrice(new BigDecimal("101"));
    }

    /// When `lastTradePx` is unavailable (engine starts cold, no prior fill), the
    /// collar falls back to the BEST_OPPOSITE side. The first leg always fills (its band is
    /// computed against itself), but a second leg priced beyond the post-fill {@code
    /// lastTradePx} band is rejected.
    @Test
    void collarFallback_lastTradeUnavailable_usesBestOpposite() {
        client2 = additionalOrderEntryClient("CCLIENT2");

        /// No primer — lastTradePx == 0 at this point.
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

        /// Market buy for 60: first leg at 100 fills (BEST_OPPOSITE fallback). After the
        /// fill lastTradePx=100, band ceiling=101, second leg at 102 is collared.
        String mktId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(mktId).symbol("AAPL").side('1').orderType('1')
                .quantity("60").build());
        Message report = orderEntryClient.awaitExecReportWithType(mktId, '4', TIMEOUT);
        // Cancelled with partial fill of 30 from the first leg.
        assertThat(report).isCancelled().hasCumQty(new BigDecimal("30"));
    }

    /// With collar enabled, no prior trade, and the opposite book empty, the market order
    /// has no reference price *and* no liquidity. The order is cancelled by the no-liquidity
    /// handler (CANCEL is the topology default). This documents the boundary where the
    /// "REJECT" branch in `priceMatches` would otherwise apply, but is unreachable via
    /// production config because the runtime always has liquidity *or* no liquidity at all.
    @Test
    void collarReject_whenNoReferencePriceAvailable() {
        /// No primer, no resting opposite liquidity.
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
