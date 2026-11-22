/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.session.artiogen.builder.TradeCaptureReportEncoder;
import com.soliscode.market.session.artiogen.decoder.TradeCaptureReportDecoder;
import com.soliscode.market.session.artiogen.decoder.TradeCaptureReportDecoder.SidesGroupDecoder;

import static org.assertj.core.api.Assertions.assertThat;

/// Mirror of [TradeCaptureReportBuilderTest] — verifies the Artio
/// sibling produces a FIX 4.4 `TradeCaptureReport (35=AE)` with the
/// matching-side fields the QFJ-side test asserts on:
///
///   - `TradeReportID` (571), `TradeReportTransType` (487),
///       `LastPx` (31), `LastQty` (32), `TradeDate` (75), `NoSides`
///       (552 = 2)
///   - Per-side: `Side` (54), `OrderID` (37), `ClOrdID` (11)
///   - Monotonic `TradeReportID` across successive builds
///
/// Note: `OrdStatus` / `CumQty` / `LeavesQty` are NOT in the standard
/// FIX 4.4 `NoSides` group definition — the QFJ-side builder writes
/// them via `setField` (unknown-to-the-dictionary fields). The Artio
/// strict encoder has no setter for them, so the Artio sibling drops
/// them; tests assert on Side / OrderID / ClOrdID parity only (same as
/// the QFJ-side test).
@Tag("unit")
class ArtioTradeCaptureReportBuilderTest {

    private ArtioTradeCaptureReportBuilder builder;

    @BeforeEach
    void setUp() {
        builder = new ArtioTradeCaptureReportBuilder(new TradeReportIdGenerator(0L));
    }

    private MatchingEvent fillEvent(final long orderId, final long fillPx, final long fillQty, final long leavesQty) {
        return new MatchingEvent() {
            @Override public int eventType() { return 1; }
            @Override public long orderId() { return orderId; }
            // FILL
            @Override public int execType() { return 2; }
            @Override public long fillPrice() { return fillPx; }
            @Override public long fillQuantity() { return fillQty; }
            @Override public long leavesQuantity() { return leavesQty; }
            @Override public long cumulativeQuantity() { return fillQty; }
            @Override public long eventSeqNo() { return 1L; }
            @Override public long receiptTimestampNs() { return 0L; }
            @Override public long executionTimestampNs() { return 0L; }
            @Override public String clOrdId() { return ""; }
        };
    }

    private MutableOrderContext ctx(final long orderId, final String clOrdId, final int side, final int firmId) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, /* instrumentId */ 1, /* sessionId */ 1,
                side, /* orderType */ 0, /* tif */ 0,
                10000L, 100L, 0L, 0L, /* accountId */ 0, firmId, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "AAPL", "ACC1");
    }

    @Test
    @DisplayName("should build trade capture report with msg type AE and required fields")
    void shouldBuildTradeCaptureReportWithMsgTypeAEAndRequiredFields() {
        MutableOrderContext aggressor = ctx(1001L, "AGG-1", /* BUY  */ 0, /* firm */ 1);
        MutableOrderContext resting   = ctx(2002L, "PAS-1", /* SELL */ 1, /* firm */ 2);
        aggressor.addFill(50L, 12_345_000_000L);
        resting.addFill(50L, 12_345_000_000L);

        MatchingEvent aggEvt = fillEvent(1001L, 12_345_000_000L, 50L, 0L);
        MatchingEvent resEvt = fillEvent(2002L, 12_345_000_000L, 50L, 0L);

        // 2023-11-14T22:13:20Z
        long ts = 1_700_000_000_000L;
        TradeCaptureReportEncoder encoder = builder.build(aggEvt, aggressor, resEvt, resting, ts, 0);
        TradeCaptureReportDecoder decoder = decodeFrom(encoder);

        assertThat(decoder.header().msgTypeAsString()).isEqualTo("AE");
        assertThat(asString(decoder.tradeReportID(), decoder.tradeReportIDLength())).isNotBlank();
        assertThat(decoder.tradeReportTransType()).isEqualTo(0);
        assertThat(decoder.lastPx().toDouble()).isEqualTo(12.345);
        assertThat(decoder.lastQty().toDouble()).isEqualTo(50.0);
        assertThat(decoder.tradeDateAsString()).isEqualTo("20231114");
        assertThat(decoder.noSidesGroupCounter()).isEqualTo(2);
    }

    @Test
    @DisplayName("should build two no sides groups one for aggressor and one for resting")
    void shouldBuildTwoNoSidesGroupsOneForAggressorAndOneForResting() {
        MutableOrderContext aggressor = ctx(1001L, "AGG-1", /* BUY  */ 0, /* firm */ 1);
        MutableOrderContext resting   = ctx(2002L, "PAS-1", /* SELL */ 1, /* firm */ 2);
        aggressor.addFill(50L, 10_0000L);
        resting.addFill(50L, 10_0000L);

        TradeCaptureReportEncoder encoder = builder.build(
                fillEvent(1001L, 10_0000L, 50L, 0L), aggressor,
                fillEvent(2002L, 10_0000L, 50L, 0L), resting,
                System.currentTimeMillis(), 0);
        TradeCaptureReportDecoder decoder = decodeFrom(encoder);

        // Aggressor first, resting second.
        SidesGroupDecoder g1 = decoder.sidesGroup();
        assertThat(g1.side()).isEqualTo('1');
        assertThat(asString(g1.orderID(), g1.orderIDLength())).isEqualTo("1001");
        SidesGroupDecoder g2 = g1.next();
        assertThat(g2.side()).isEqualTo('2');
        assertThat(asString(g2.orderID(), g2.orderIDLength())).isEqualTo("2002");
    }

    @Test
    @DisplayName("should assign monotonic trade report ids across successive builds")
    void shouldAssignMonotonicTradeReportIdsAcrossSuccessiveBuilds() {
        MutableOrderContext aggressor = ctx(1001L, "AGG-1", 0, 1);
        MutableOrderContext resting   = ctx(2002L, "PAS-1", 1, 2);
        aggressor.addFill(10L, 10_0000L);
        resting.addFill(10L, 10_0000L);

        TradeCaptureReportEncoder e1 = builder.build(
                fillEvent(1001L, 10_0000L, 10L, 0L), aggressor,
                fillEvent(2002L, 10_0000L, 10L, 0L), resting, 1_700_000_000_000L, 0);
        // Decode the first encoder while it is still fresh.
        long id1 = Long.parseLong(asString(decodeFrom(e1).tradeReportID(), decodeFrom(e1).tradeReportIDLength()));

        TradeCaptureReportEncoder e2 = builder.build(
                fillEvent(1001L, 10_0000L, 10L, 0L), aggressor,
                fillEvent(2002L, 10_0000L, 10L, 0L), resting, 1_700_000_000_000L, 0);
        long id2 = Long.parseLong(asString(decodeFrom(e2).tradeReportID(), decodeFrom(e2).tradeReportIDLength()));

        assertThat(id2).isGreaterThan(id1);
    }

    // T-0134: per-side group emits FIX 4.4 Side wire value
    // ('1'=Buy, '2'=Sell) from 0-based domain side.
    @Test
    @DisplayName("should emit fix 54 buy and sell in sides groups per domain side")
    void shouldEmitFix54BuyAndSellInSidesGroupsPerDomainSide() {
        MutableOrderContext aggressor = ctx(1001L, "AGG-1", /* BUY  */ 0, /* firm */ 1);
        MutableOrderContext resting   = ctx(2002L, "PAS-1", /* SELL */ 1, /* firm */ 2);
        aggressor.addFill(10L, 10_0000L);
        resting.addFill(10L, 10_0000L);

        TradeCaptureReportEncoder encoder = builder.build(
                fillEvent(1001L, 10_0000L, 10L, 0L), aggressor,
                fillEvent(2002L, 10_0000L, 10L, 0L), resting,
                1_700_000_000_000L, 0);
        TradeCaptureReportDecoder decoder = decodeFrom(encoder);

        SidesGroupDecoder g1 = decoder.sidesGroup();
        assertThat(g1.side()).isEqualTo('1');
        SidesGroupDecoder g2 = g1.next();
        assertThat(g2.side()).isEqualTo('2');
    }

    @Test
    @DisplayName("a side with a cancel or replace pending carries its order's last accepted ClOrdID (T-0387)")
    void sideWithARequestPendingCarriesTheLastAcceptedClOrdId() {
        MutableOrderContext aggressor = ctx(1001L, "AGG-1", 0, 1);
        MutableOrderContext resting   = ctx(2002L, "PAS-1", 1, 2);
        resting.beginRequest(false, "PAS-CXL");
        resting.updateClOrdId("PAS-CXL");
        aggressor.addFill(10L, 10_0000L);
        resting.addFill(10L, 10_0000L);

        TradeCaptureReportDecoder decoder = decodeFrom(builder.build(
                fillEvent(1001L, 10_0000L, 10L, 0L), aggressor,
                fillEvent(2002L, 10_0000L, 10L, 90L), resting,
                1_700_000_000_000L, 0));

        SidesGroupDecoder g1 = decoder.sidesGroup();
        assertThat(asString(g1.clOrdID(), g1.clOrdIDLength())).isEqualTo("AGG-1");
        SidesGroupDecoder g2 = g1.next();
        assertThat(asString(g2.clOrdID(), g2.clOrdIDLength())).isEqualTo("PAS-1");
    }

    @Test
    @DisplayName("a side carries its Account and its ExecInst when it has them, and neither when it has not")
    void aSideCarriesItsAccountAndExecInstWhenItHasThem() {
        MutableOrderContext aggressor = new MutableOrderContext(new OrderContext(
                1001L, "AGG-1", 1, 1, 0, 0, 0, 10000L, 100L, 0L, 0L, 0, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L,
                ExecInstFlags.AON), "AAPL", "ACC1");
        MutableOrderContext resting = new MutableOrderContext(new OrderContext(
                2002L, "PAS-1", 1, 1, 1, 0, 0, 10000L, 100L, 0L, 0L, 0, 2, 0L, 0L, null, 0L, (byte) 0, 0, 0L,
                ExecInstFlags.NONE), "AAPL", "");
        aggressor.addFill(10L, 10_0000L);
        resting.addFill(10L, 10_0000L);

        String frame = ArtioOutboundTestSupport.encode(builder.build(
                fillEvent(1001L, 10_0000L, 10L, 0L), aggressor,
                fillEvent(2002L, 10_0000L, 10L, 0L), resting, 1_700_000_000_000L, 0)).toString();

        int resting37 = frame.indexOf("\u000137=2002\u0001");
        assertThat(resting37).isPositive();
        String aggressorSide = frame.substring(0, resting37);
        String restingSide = frame.substring(resting37);
        assertThat(aggressorSide).contains("\u00011=ACC1\u0001").contains("\u000118=G\u0001");
        assertThat(restingSide).doesNotContain("\u00011=").doesNotContain("\u000118=");
    }

    @Test
    @DisplayName("a side event with negative leaves is refused")
    void aSideEventWithNegativeLeavesIsRefused() {
        MutableOrderContext aggressor = ctx(1001L, "AGG-1", 0, 1);
        MutableOrderContext resting = ctx(2002L, "PAS-1", 1, 2);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> builder.build(
                fillEvent(1001L, 10_0000L, 10L, -1L), aggressor,
                fillEvent(2002L, 10_0000L, 10L, 0L), resting, 1_700_000_000_000L, 0))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("leavesQuantity cannot be negative");
    }

    private static TradeCaptureReportDecoder decodeFrom(final TradeCaptureReportEncoder encoder) {
        ArtioOutboundTestSupport.EncodedFrame frame = ArtioOutboundTestSupport.encode(encoder);
        TradeCaptureReportDecoder decoder = new TradeCaptureReportDecoder();
        decoder.decode(frame.ascii(), frame.offset(), frame.length());
        return decoder;
    }

    private static String asString(final char[] buf, final int length) {
        return new String(buf, 0, length);
    }
}
