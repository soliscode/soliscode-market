/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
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

    /// T-0219: a cancel or cancel/replace for an order that has already been cancelled is
    /// answered with an OrderCancelReject, "too late to cancel", reporting the order as
    /// Canceled. Before, the request was forwarded and never answered.
    @Test
    void requestAgainstAnAlreadyCancelledOrderIsRejectedAsTooLate() {
        String origId = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);
        String secondCancelId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(origId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build(), origId);
        FixView ack = artioOrderEntryClient.awaitExecReport(origId, TIMEOUT);
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(origId).clOrdId(cancelId).symbol("AAPL").side('1').build(), cancelId);
        assertThat(artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT)).isCancelled();

        // The cancelled order is known by the ClOrdID of the request that cancelled it.
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(cancelId).clOrdId(secondCancelId).symbol("AAPL").side('1').build(), secondCancelId);
        FixView reject = artioOrderEntryClient.awaitOrderCancelReject(secondCancelId, TIMEOUT);

        org.assertj.core.api.Assertions.assertThat(reject.msgType()).isEqualTo("9");
        org.assertj.core.api.Assertions.assertThat(reject.getChar(434)).isEqualTo('1');
        org.assertj.core.api.Assertions.assertThat(reject.getInt(102)).isEqualTo(0);
        org.assertj.core.api.Assertions.assertThat(reject.getChar(39)).as("Canceled").isEqualTo('4');
        org.assertj.core.api.Assertions.assertThat(reject.getString(37)).isEqualTo(ack.getString(37));
        org.assertj.core.api.Assertions.assertThat(reject.getString(41)).isEqualTo(cancelId);
    }

    /// T-0219: a cancel that races a fill is always answered, whoever wins: with the cancel
    /// confirmation if the order was still open, or with an OrderCancelReject "too late to
    /// cancel" if the fill got there first (raised by the session if it has already seen the
    /// fill, by the matching engine if it has not). Before, the losing cancel got no reply.
    @Test
    void cancelRacingAFillIsAlwaysAnswered() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        for (int i = 0; i < 20; i++) {
            String buyId = UUID.randomUUID().toString().substring(0, 8);
            String sellId = UUID.randomUUID().toString().substring(0, 8);
            String cancelId = UUID.randomUUID().toString().substring(0, 8);
            artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                    .quantity("10").price("100").build(), buyId);
            artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

            // The crossing sell and the cancel are sent back to back, without waiting.
            client2.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                    .quantity("10").price("100").timeInForce('3').build(), sellId);
            artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                    .origClOrdId(buyId).clOrdId(cancelId).symbol("AAPL").side('1').build(), cancelId);

            FixView answer = artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT);
            if ("9".equals(answer.msgType())) {
                org.assertj.core.api.Assertions.assertThat(answer.getInt(102))
                        .as("iteration %d: too late", i).isEqualTo(0);
                org.assertj.core.api.Assertions.assertThat(answer.getChar(434)).isEqualTo('1');
                org.assertj.core.api.Assertions.assertThat(answer.getString(41)).isEqualTo(buyId);
            } else {
                // The cancel won (150=4). T-0387: a fill while the cancel is pending is reported
                // under the order's ClOrdID, never the cancel's, so the only report under the
                // cancel's id is its answer.
                org.assertj.core.api.Assertions.assertThat(answer.msgType()).isEqualTo("8");
                org.assertj.core.api.Assertions.assertThat(answer.getChar(150))
                        .as("iteration %d", i).isEqualTo('4');
                org.assertj.core.api.Assertions.assertThat(answer.getString(41)).isEqualTo(buyId);
            }
            client2.clearCaptured();
            artioOrderEntryClient.clearCaptured();
        }
    }

    /// T-0387: an order that partly fills on entry, with a cancel sent right behind it. The session
    /// layer accepts the cancel (and renames the order to it) before matching's fill comes back,
    /// but until the cancel is confirmed the order's reports carry its last accepted ClOrdID (FIX
    /// 4.4 Volume 4, Appendix D): the ack and the fill carry the order's own id, and only the
    /// cancel's confirmation carries the cancel's, with the order's in OrigClOrdID (41). Repeated,
    /// as the order and its cancel are sent back to back and the window is a matter of timing.
    @Test
    void fillWhileACancelIsPendingCarriesTheOrdersClOrdId() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        for (int i = 0; i < 20; i++) {
            String sellId = UUID.randomUUID().toString().substring(0, 8);
            String buyId = UUID.randomUUID().toString().substring(0, 8);
            String cancelId = UUID.randomUUID().toString().substring(0, 8);
            client2.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                    .quantity("40").price("100").build(), sellId);
            client2.awaitExecReport(sellId, TIMEOUT);

            // The crossing buy and its cancel are sent back to back, without waiting.
            artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                    .quantity("100").price("100").build(), buyId);
            artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                    .origClOrdId(buyId).clOrdId(cancelId).symbol("AAPL").side('1').build(), cancelId);

            FixView fill = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
            assertThat(fill).hasClOrdId(buyId).hasCumQty(new BigDecimal("40")).hasLeavesQty(new BigDecimal("60"));
            org.assertj.core.api.Assertions.assertThat(fill.isSetField(41))
                    .as("iteration %d: the fill answers no request", i).isFalse();

            FixView confirmation = artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT);
            assertThat(confirmation)
                    .isCancelled()
                    .hasClOrdId(cancelId)
                    .hasCumQty(new BigDecimal("40"))
                    .hasLeavesQty(BigDecimal.ZERO);
            org.assertj.core.api.Assertions.assertThat(confirmation.getString(41))
                    .as("iteration %d", i).isEqualTo(buyId);
            client2.clearCaptured();
            artioOrderEntryClient.clearCaptured();
        }
    }
}
