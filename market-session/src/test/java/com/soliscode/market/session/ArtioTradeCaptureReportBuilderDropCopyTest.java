package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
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
    void build_fromRecord_emitsMsgTypeAE_requiredFields_andTwoSides() {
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
    void build_fromRecord_emptyAccount_andNullClOrdId_areHandled() {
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
    void build_fromRecord_withExecInstFlags_emitsExecInst() {
        DropCopyTradeRecord rec = record(
                side(0, 1L, "A", "ACC", ExecInstFlags.AON),
                side(1, 2L, "B", "ACC", ExecInstFlags.NONE));

        TradeCaptureReportDecoder decoder = decodeFrom(builder.build(rec));

        SidesGroupDecoder g1 = decoder.sidesGroup();
        String execInst = asString(g1.execInst(), g1.execInstLength());
        assertThat(execInst).isEqualTo(ExecInstFlags.toFixString(ExecInstFlags.AON));
    }

    @Test
    void build_fromRecord_assignsMonotonicTradeReportIds() {
        DropCopyTradeRecord rec = record(
                side(0, 1L, "A", "ACC", ExecInstFlags.NONE),
                side(1, 2L, "B", "ACC", ExecInstFlags.NONE));

        TradeCaptureReportDecoder d1 = decodeFrom(builder.build(rec));
        String id1 = asString(d1.tradeReportID(), d1.tradeReportIDLength());
        TradeCaptureReportDecoder d2 = decodeFrom(builder.build(rec));
        String id2 = asString(d2.tradeReportID(), d2.tradeReportIDLength());

        assertThat(Long.parseLong(id2)).isGreaterThan(Long.parseLong(id1));
    }
}
