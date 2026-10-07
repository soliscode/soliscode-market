package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for order cancellation via FIX wire.
///
/// Covers ST-004 through ST-007: cancel resting order, cancel partially filled
/// order, cancel fully filled order (rejected), cancel unknown order (rejected).
///
/// T-0131 wave-2 migration — uses the cancel-request encoder from
/// [ArtioOrderCancelRequestBuilder] (landed in `c64d60c`).
class OrderCancelSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void resetState() {
        artioOrderEntryClient.clearCaptured();
    }

    /// ST-004: Submit a buy limit order, await New ack, then cancel it.
    /// Expect ExecType=Cancelled, LeavesQty=0.
    @Test
    void cancelRestingOrderAcknowledged() {
        String origId = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(origId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build(), origId);
        artioOrderEntryClient.awaitExecReport(origId, TIMEOUT);

        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(origId)
                .clOrdId(cancelId)
                .symbol("AAPL")
                .side('1')
                .build(), cancelId);
        FixView report = artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT);

        assertThat(report)
                .isCancelled()
                .hasClOrdId(cancelId)
                .hasLeavesQty(BigDecimal.ZERO);
        // T-0214: the confirmation answers the cancel request, so it names the order's
        // previous ClOrdID in OrigClOrdID (41).
        org.assertj.core.api.Assertions.assertThat(report.getString(41)).isEqualTo(origId);
    }

    /// ST-005: ARTIOCLIENT1 rests buy 200@100, ARTIOCLIENT2 sells 100@100
    /// (partial fill), then ARTIOCLIENT1 cancels the remainder. Expect
    /// ExecType=Cancelled, CumQty=100.
    @Test
    void cancelPartiallyFilledOrder() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        // ARTIOCLIENT1 rests buy 200@100
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("200")
                .price("100")
                .build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // ARTIOCLIENT2 sells 100@100 -> partial fill on the buy
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build(), sellId);

        // Await the trade report on ARTIOCLIENT1's buy (partial fill)
        artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        // Now cancel the remaining 100
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(buyId)
                .clOrdId(cancelId)
                .symbol("AAPL")
                .side('1')
                .build(), cancelId);
        FixView report = artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT);

        assertThat(report)
                .isCancelled()
                .hasClOrdId(cancelId)
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-006: After a full fill, attempting to cancel produces an OrderCancelReject.
    @Test
    void cancelFullyFilledOrderRejected() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        // ARTIOCLIENT1 rests buy 100@100
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // ARTIOCLIENT2 sells 100@100 -> full fill
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build(), sellId);

        // Await trade on ARTIOCLIENT1
        artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        // Now try to cancel the fully filled order
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(buyId)
                .clOrdId(cancelId)
                .symbol("AAPL")
                .side('1')
                .build(), cancelId);
        FixView reject = artioOrderEntryClient.awaitOrderCancelReject(cancelId, TIMEOUT);

        // OrderCancelReject (35=9) received
        org.assertj.core.api.Assertions.assertThat(reject).isNotNull();
        // T-0214: a response to a cancel request (434=1) for a known, filled order: its real
        // OrderID and status, and "too late to cancel".
        org.assertj.core.api.Assertions.assertThat(reject.getChar(434)).isEqualTo('1');
        org.assertj.core.api.Assertions.assertThat(reject.getInt(102)).isEqualTo(0);
        org.assertj.core.api.Assertions.assertThat(reject.getChar(39)).isEqualTo('2');
        org.assertj.core.api.Assertions.assertThat(reject.getString(37)).isNotEqualTo("NONE");
        org.assertj.core.api.Assertions.assertThat(reject.getString(41)).isEqualTo(buyId);
    }

    /// ST-007: Cancel a non-existent order produces an OrderCancelReject.
    @Test
    void cancelUnknownOrderProducesReject() {
        String unknownOrigId = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(unknownOrigId)
                .clOrdId(cancelId)
                .symbol("AAPL")
                .side('1')
                .build(), cancelId);
        FixView reject = artioOrderEntryClient.awaitOrderCancelReject(cancelId, TIMEOUT);

        org.assertj.core.api.Assertions.assertThat(reject).isNotNull();
        // T-0214: unknown order — OrderID NONE, status Rejected, reason "unknown order".
        org.assertj.core.api.Assertions.assertThat(reject.getString(37)).isEqualTo("NONE");
        org.assertj.core.api.Assertions.assertThat(reject.getChar(39)).isEqualTo('8');
        org.assertj.core.api.Assertions.assertThat(reject.getChar(434)).isEqualTo('1');
        org.assertj.core.api.Assertions.assertThat(reject.getInt(102)).isEqualTo(1);
        org.assertj.core.api.Assertions.assertThat(reject.getString(41)).isEqualTo(unknownOrigId);
    }

    /// T-0214: a cancel the participant did not request (here the unfilled remainder of an
    /// IOC order) answers no cancel request, so its report carries no OrigClOrdID (41).
    @Test
    void unsolicitedCancelCarriesNoOrigClOrdId() {
        String iocId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(iocId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("50")
                .timeInForce('3')
                .build(), iocId);
        FixView cancelled = artioOrderEntryClient.awaitExecReportWithType(iocId, '4', TIMEOUT);

        assertThat(cancelled).isCancelled().hasClOrdId(iocId);
        org.assertj.core.api.Assertions.assertThat(cancelled.isSetField(41)).isFalse();
    }
}
