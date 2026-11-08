package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.session.artiogen.builder.TradeCaptureReportEncoder;
import com.soliscode.market.session.artiogen.decoder.TradeCaptureReportDecoder;
import com.soliscode.market.session.artiogen.decoder.TradeCaptureReportDecoder.SidesGroupDecoder;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [ArtioTradeCaptureReportBuilder#build(DropCopyTradeRecord)]
/// (T-0164) — the drop-copy consumer path. Exercises both NoSides groups
/// including the account-present, account-empty, null-clOrdID, and
/// ExecInst-flag branches of the snapshot-based `populateSideGroup`.
@Tag("unit")
class ArtioTradeCaptureReportBuilderDropCopyTest {

    private ArtioTradeCaptureReportBuilder builder;

    @BeforeEach
    void setUp() {
        builder = new ArtioTradeCaptureReportBuilder(new TradeReportIdGenerator(0L));
    }

    private static DropCopyTradeRecord.DropCopySideSnapshot side(
            final int sideVal, final long orderId, final String clOrdId,
            final String account, final int execInstFlags) {
        return new DropCopyTradeRecord.DropCopySideSnapshot(
                sideVal, orderId, clOrdId, 50L, 0L, account, execInstFlags, '2');
    }

    private static DropCopyTradeRecord record(
            final DropCopyTradeRecord.DropCopySideSnapshot aggressor,
            final DropCopyTradeRecord.DropCopySideSnapshot passive) {
        // 2023-11-14T22:13:20Z
        return new DropCopyTradeRecord(
                0, 12_345_000_000L, 50L, 1_700_000_000_000L, 1, 2, "AAPL", aggressor, passive);
    }

    private TradeCaptureReportDecoder decodeFrom(final TradeCaptureReportEncoder encoder) {
        ArtioOutboundTestSupport.EncodedFrame frame = ArtioOutboundTestSupport.encode(encoder);
        TradeCaptureReportDecoder decoder = new TradeCaptureReportDecoder();
        decoder.decode(frame.ascii(), frame.offset(), frame.length());
        return decoder;
    }

    private static String asString(final char[] buf, final int length) {
        return new String(buf, 0, length);
    }

    @Test
    @DisplayName("build from record emits msg type AE required fields and two sides")
    void buildFromRecordEmitsMsgTypeAERequiredFieldsAndTwoSides() {
        DropCopyTradeRecord rec = record(
                side(0, 1001L, "AGG-1", "ACC-A", ExecInstFlags.NONE),
                side(1, 2002L, "PAS-1", "ACC-B", ExecInstFlags.NONE));

        TradeCaptureReportDecoder decoder = decodeFrom(builder.build(rec));

        assertThat(decoder.header().msgTypeAsString()).isEqualTo("AE");
        assertThat(decoder.tradeReportTransType()).isZero();
        assertThat(decoder.lastPx().toDouble()).isEqualTo(12.345);
        assertThat(decoder.lastQty().toDouble()).isEqualTo(50.0);
        assertThat(decoder.tradeDateAsString()).isEqualTo("20231114");
        assertThat(decoder.noSidesGroupCounter()).isEqualTo(2);

        SidesGroupDecoder g1 = decoder.sidesGroup();
        assertThat(g1.side()).isEqualTo('1'); // domain 0 -> FIX Buy
        assertThat(asString(g1.orderID(), g1.orderIDLength())).isEqualTo("1001");
        assertThat(asString(g1.clOrdID(), g1.clOrdIDLength())).isEqualTo("AGG-1");
        assertThat(asString(g1.account(), g1.accountLength())).isEqualTo("ACC-A");

        SidesGroupDecoder g2 = g1.next();
        assertThat(g2.side()).isEqualTo('2'); // domain 1 -> FIX Sell
        assertThat(asString(g2.orderID(), g2.orderIDLength())).isEqualTo("2002");
    }

    @Test
    @DisplayName("build from record empty account and null cl ord id are handled")
    void buildFromRecordEmptyAccountAndNullClOrdIdAreHandled() {
        DropCopyTradeRecord rec = record(
                side(0, 1L, null, "", ExecInstFlags.NONE),
                side(1, 2L, null, "", ExecInstFlags.NONE));

        TradeCaptureReportDecoder decoder = decodeFrom(builder.build(rec));

        SidesGroupDecoder g1 = decoder.sidesGroup();
        // Null clOrdId is written as an empty string -> the strict decoder
        // treats it as an absent optional field; empty account is omitted.
        assertThat(g1.hasClOrdID()).isFalse();
        assertThat(g1.hasAccount()).isFalse();
    }

    @Test
    @DisplayName("build from record with exec inst flags emits exec inst")
    void buildFromRecordWithExecInstFlagsEmitsExecInst() {
        DropCopyTradeRecord rec = record(
                side(0, 1L, "A", "ACC", ExecInstFlags.AON),
                side(1, 2L, "B", "ACC", ExecInstFlags.NONE));

        TradeCaptureReportDecoder decoder = decodeFrom(builder.build(rec));

        SidesGroupDecoder g1 = decoder.sidesGroup();
        String execInst = asString(g1.execInst(), g1.execInstLength());
        assertThat(execInst).isEqualTo(ExecInstFlags.toFixString(ExecInstFlags.AON));
    }

    @Test
    @DisplayName("build from record assigns monotonic trade report ids")
    void buildFromRecordAssignsMonotonicTradeReportIds() {
        DropCopyTradeRecord rec = record(
                side(0, 1L, "A", "ACC", ExecInstFlags.NONE),
                side(1, 2L, "B", "ACC", ExecInstFlags.NONE));

        TradeCaptureReportDecoder d1 = decodeFrom(builder.build(rec));
        String id1 = asString(d1.tradeReportID(), d1.tradeReportIDLength());
        TradeCaptureReportDecoder d2 = decodeFrom(builder.build(rec));
        String id2 = asString(d2.tradeReportID(), d2.tradeReportIDLength());

        assertThat(Long.parseLong(id2)).isGreaterThan(Long.parseLong(id1));
    }

    /// T-0307 (ADR 049 §6): every report says its mechanism (TrdType 0, TrdSubType the venue's value)
    /// and the id both sides share (TrdMatchID); an RFQ report also carries the trade id in
    /// SecondaryExecID and its sides' text OrderIDs; TradeReportID stays the one counter.
    @Test
    @DisplayName("build marks the mechanism and the shared ids")
    void buildMarksTheMechanismAndTheSharedIds() {
        DropCopyTradeRecord.DropCopySideSnapshot requester = new DropCopyTradeRecord.DropCopySideSnapshot(
                0, 0L, "HIT-1", 50L, 0L, "ACC-A", ExecInstFlags.NONE, '2', "R4-1");
        DropCopyTradeRecord.DropCopySideSnapshot dealer = new DropCopyTradeRecord.DropCopySideSnapshot(
                1, 0L, "Q-1", 50L, 0L, null, ExecInstFlags.NONE, '2', "R4-2");
        DropCopyTradeRecord rfq = new DropCopyTradeRecord(0, 12_345_000_000L, 50L, 1_700_000_000_000L, 1, 2, "AAPL",
                requester, dealer, DropCopyTradeRecord.RFQ, 777L, 777L);
        DropCopyTradeRecord book = new DropCopyTradeRecord(0, 12_345_000_000L, 50L, 1_700_000_000_000L, 1, 2,
                "AAPL", side(0, 1001L, "A", null, ExecInstFlags.NONE), side(1, 2002L, "B", null, ExecInstFlags.NONE),
                DropCopyTradeRecord.ORDER_BOOK, 55L, 0L);

        String rfqReport = ArtioOutboundTestSupport.encode(builder.build(rfq)).toString().replace('\u0001', '|');
        String bookReport = ArtioOutboundTestSupport.encode(builder.build(book)).toString().replace('\u0001', '|');

        assertThat(rfqReport).contains("|828=0|", "|829=2|", "|880=777|", "|527=777|", "|37=R4-1|", "|37=R4-2|");
        assertThat(bookReport).contains("|828=0|", "|829=1|", "|880=55|").doesNotContain("|527=");
        long afterRfq = Long.parseLong(decodeFrom(builder.build(rfq)).tradeReportIDAsString());
        long afterBook = Long.parseLong(decodeFrom(builder.build(book)).tradeReportIDAsString());
        assertThat(afterBook).as("one increasing counter across mechanisms").isGreaterThan(afterRfq);
    }

    /// T-0307: an auction fill (fill id 0) carries no TrdMatchID; -1 leaves TrdSubType off.
    @Test
    @DisplayName("build leaves off 880 for an auction fill and 829 when set to minus 1")
    void buildLeavesOff880ForAnAuctionFillAnd829WhenSetToMinus1() {
        builder.setTrdSubTypes(-1, -1);
        DropCopyTradeRecord auction = new DropCopyTradeRecord(0, 12_345_000_000L, 50L, 1_700_000_000_000L, 1, 2,
                "AAPL", side(0, 1001L, "A", null, ExecInstFlags.NONE), side(1, 2002L, "B", null, ExecInstFlags.NONE),
                DropCopyTradeRecord.ORDER_BOOK, 0L, 0L);

        String report = ArtioOutboundTestSupport.encode(builder.build(auction)).toString().replace('\u0001', '|');

        assertThat(report).contains("|828=0|").doesNotContain("|880=", "|829=");
    }
}
