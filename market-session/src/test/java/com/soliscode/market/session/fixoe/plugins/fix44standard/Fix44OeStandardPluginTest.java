/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins.fix44standard;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeCodes;
import com.soliscode.market.api.fixoe.spi.OeExecInst;
import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeMassCancelRequestType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.api.fixoe.spi.OeOrdType;
import com.soliscode.market.api.fixoe.spi.OePriceType;
import com.soliscode.market.api.fixoe.spi.OeQtyType;
import com.soliscode.market.api.fixoe.spi.OeRequestSink;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.api.fixoe.spi.OeTimeInForce;
import com.soliscode.market.session.fixoe.MutableOeCancelRejectView;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;
import com.soliscode.market.session.fixoe.MutableOeRejectView;

import static org.assertj.core.api.Assertions.assertThat;

/// The in-tree `fix.4.4.oe.standard` dialect: identity, discovery, inbound decode into the
/// dialect-agnostic views, and the outbound body contract. Byte-level equality with the
/// pre-plugin wire output is `Fix44OeWireParityTest`'s job.
@Tag("unit")
class Fix44OeStandardPluginTest {

    private final Fix44OeStandardPlugin plugin = new Fix44OeStandardPlugin();
    private final Capture sink = new Capture();

    @Test
    @DisplayName("manifest identifies the fix 44 dialect")
    void manifestIdentifiesTheFix44Dialect() {
        assertThat(plugin.manifest().formatId()).isEqualTo("fix.4.4.oe.standard");
        assertThat(plugin.manifest().beginString()).isEqualTo("FIX.4.4");
        assertThat(plugin.manifest().applVerId()).isEmpty();
        assertThat(plugin.manifest().schemaVersion()).isEqualTo(1);
    }

    @Test
    @DisplayName("capabilities list the order entry messages")
    void capabilitiesListTheOrderEntryMessages() {
        assertThat(plugin.capabilities().inboundMsgTypes()).containsExactlyInAnyOrder("D", "F", "G", "q");
        assertThat(plugin.capabilities().outboundMsgTypes()).containsExactlyInAnyOrder("8", "9", "j", "r");
        assertThat(plugin.capabilities().throttleExtension()).isFalse();
        assertThat(plugin.throttleExtension()).isNull();
    }

    @Test
    @DisplayName("service loader discovers the plugin")
    void serviceLoaderDiscoversThePlugin() {
        List<String> formatIds = new ArrayList<>();
        for (final OeFixFormatPlugin discovered : ServiceLoader.load(OeFixFormatPlugin.class)) {
            formatIds.add(discovered.manifest().formatId());
        }
        assertThat(formatIds).contains(Fix44OeStandardPlugin.FORMAT_ID);
    }

    @Test
    @DisplayName("dictionary source is the session dictionary")
    void dictionarySourceIsTheSessionDictionary() throws Exception {
        try (var stream = plugin.dictionarySource()) {
            String head = new String(stream.readNBytes(400), StandardCharsets.UTF_8);
            assertThat(head).contains("<fix");
        }
    }

    @Test
    @DisplayName("T-0482: PriceType is read as sent, at most three characters of it, and never refused here")
    void priceTypeIsReadAsSent() {
        String order = "35=D|11=PT-1|55=AAPL|54=1|40=2|21=1|44=0.5|38=10|60=20260101-00:00:00.000|";
        assertThat(decode('D', order)).isTrue();
        assertThat(sink.newOrder().hasPriceType()).isFalse();
        assertThat(sink.newOrder().priceType()).isEqualTo(OePriceType.UNKNOWN);
        String[][] cases = {{"1", "PERCENTAGE"}, {"2", "PER_UNIT"}, {"4", "DISCOUNT"}, {"5", "PREMIUM"},
            {"3", "UNKNOWN"}, {"17", "UNKNOWN"}, {"", "UNKNOWN"}, {"abc", "UNKNOWN"}};
        for (final String[] c : cases) {
            assertThat(decode('D', order + "423=" + c[0] + "|")).isTrue();
            OeNewOrderView v = sink.newOrder();
            assertThat(v.hasPriceType()).as(c[0]).isTrue();
            assertThat(v.priceType()).as(c[0]).isEqualTo(OePriceType.valueOf(c[1]));
            assertThat(v.rawPriceType().toString()).as(c[0]).isEqualTo(c[0]);
            assertThat(v.problem()).isNull();
        }
        assertThat(decode('D', order + "423=1234567|")).isTrue();
        assertThat(sink.newOrder().rawPriceType().toString()).as("cut, never to a valid value").isEqualTo("123");
    }

    @Test
    @DisplayName("T-0485: the trading-session group is read as it comes, and never refused here")
    void theTradingSessionGroupIsReadAsItComes() {
        String order = "35=D|11=TS-1|55=AAPL|54=1|40=2|21=1|44=1|38=10|60=20260101-00:00:00.000|";
        assertThat(decode('D', order)).isTrue();
        assertThat(sessions(sink.newOrder())).isEqualTo("0  0  0  true");
        assertThat(decode('D', order + "386=1|336=1|625=4|")).isTrue();
        assertThat(sessions(sink.newOrder())).isEqualTo("1 1 1 1 1 4 true");
        assertThat(decode('D', order + "386=2|336=1|625=2|336=7|625=3|")).isTrue();
        assertThat(sessions(sink.newOrder()))
                .as("each entry counted, the first kept; a 336 after a 625 is out of place")
                .isEqualTo("1 2 2 1 2 2 false");
        assertThat(decode('D', order + "386=00001|336=" + "1".repeat(40) + "|")).isTrue();
        assertThat(sessions(sink.newOrder())).as("cut, never to a supported value")
                .isEqualTo("1 0000 1 1111111111111111 0  true");
        assertThat(sink.newOrder().problem()).isNull();
        assertThat(decode('D', order + "386=1|1=ACC|625=4|")).isTrue();
        assertThat(sessions(sink.newOrder())).as("another field between").isEqualTo("1 1 0  1 4 false");
        assertThat(decode('D', order + "386=1|625=4|336=1|")).isTrue();
        assertThat(sessions(sink.newOrder())).as("a 336 after the 625").isEqualTo("1 1 1 1 1 4 false");
    }

    private static String sessions(final OeNewOrderView v) {
        return v.noTradingSessionsCount() + " " + v.rawNoTradingSessions() + " " + v.tradingSessionIdCount() + " "
                + v.rawTradingSessionId() + " " + v.tradingSessionSubIdCount() + " " + v.rawTradingSessionSubId() + " "
                + v.tradingSessionsInPlace();
    }

    @Test
    @DisplayName("T-0483: QtyType is read as sent, at most three characters of it, and never refused here")
    void qtyTypeIsReadAsSent() {
        String order = "35=D|11=QT-1|55=AAPL|54=1|40=2|21=1|44=1|38=10|60=20260101-00:00:00.000|";
        assertThat(decode('D', order)).isTrue();
        assertThat(sink.newOrder().hasQtyType()).isFalse();
        assertThat(sink.newOrder().qtyType()).isEqualTo(OeQtyType.UNKNOWN);
        String[][] cases = {{"0", "UNITS"}, {"1", "CONTRACTS"}, {"00", "UNITS"}, {"01", "CONTRACTS"},
            {"2", "UNKNOWN"}, {"12", "UNKNOWN"},
            {"", "UNKNOWN"}, {"abc", "UNKNOWN"}};
        for (final String[] c : cases) {
            assertThat(decode('D', order + "854=" + c[0] + "|")).isTrue();
            OeNewOrderView v = sink.newOrder();
            assertThat(v.hasQtyType()).as(c[0]).isTrue();
            assertThat(v.qtyType()).as(c[0]).isEqualTo(OeQtyType.valueOf(c[1]));
            assertThat(v.rawQtyType().toString()).as(c[0]).isEqualTo(c[0]);
            assertThat(v.problem()).isNull();
        }
        assertThat(decode('D', order + "854=1234567|")).isTrue();
        assertThat(sink.newOrder().rawQtyType().toString()).as("cut, never to a valid value").isEqualTo("123");
        assertThat(decode('D', order + "854=1|854=1|")).isTrue();
        assertThat(sink.newOrder().qtyType()).as("repeated").isEqualTo(OeQtyType.UNKNOWN);
        assertThat(sink.newOrder().rawQtyType().toString()).as("repeated: refused as invalid").isEmpty();
    }

    @Test
    @DisplayName("T-0483: ContractMultiplier is read as sent, at most 21 characters of it, and never refused here")
    void contractMultiplierIsReadAsSent() {
        String order = "35=D|11=CM-1|55=AAPL|54=1|40=2|21=1|44=1|38=10|60=20260101-00:00:00.000|";
        assertThat(decode('D', order)).isTrue();
        assertThat(sink.newOrder().hasContractMultiplier()).isFalse();
        assertThat(sink.newOrder().rawContractMultiplier().toString()).isEmpty();
        for (final String value : List.of("50", "50.0", "", "x")) {
            assertThat(decode('D', order + "231=" + value + "|")).isTrue();
            assertThat(sink.newOrder().hasContractMultiplier()).as(value).isTrue();
            assertThat(sink.newOrder().rawContractMultiplier().toString()).as(value).isEqualTo(value);
            assertThat(sink.newOrder().problem()).isNull();
        }
        assertThat(decode('D', order + "231=1234567890123456789012345|")).isTrue();
        assertThat(sink.newOrder().rawContractMultiplier().toString()).as("cut to one too long to read")
                .hasSize(21);
        assertThat(decode('D', order + "231=50|231=50|")).isTrue();
        assertThat(sink.newOrder().rawContractMultiplier().toString()).as("repeated: refused as invalid").isEmpty();
    }

    @Test
    @DisplayName("new order decodes every mapped field")
    void newOrderDecodesEveryMappedField() {
        assertThat(decode('D', "35=D|11=ORD-1|55=AAPL|54=2|40=2|21=1|59=6|44=100.5|99=99.25|38=250|111=50|110=10|"
                + "1=ACC1|18=G 6|1094=5|211=-2|1096=101.125|432=20260331|60=20260101-00:00:00.000|")).isTrue();
        OeNewOrderView v = sink.newOrder();
        assertThat(v.clOrdId().toString()).isEqualTo("ORD-1");
        assertThat(v.hasSymbol()).isTrue();
        assertThat(v.symbol().toString()).isEqualTo("AAPL");
        assertThat(v.side()).isEqualTo(OeSide.SELL);
        assertThat(v.hasOrderType()).isTrue();
        assertThat(v.orderType()).isEqualTo(OeOrdType.LIMIT);
        assertThat(v.hasHandlInst()).isTrue();
        assertThat(v.handlInst()).isEqualTo(OeCodes.HANDL_INST_AUTOMATED_PRIVATE);
        assertThat(v.hasTimeInForce()).isTrue();
        assertThat(v.timeInForce()).isEqualTo(OeTimeInForce.GTD);
        assertThat(v.hasPrice()).isTrue();
        assertThat(v.price()).isEqualTo(PriceScale.parse("100.5"));
        assertThat(v.hasStopPx()).isTrue();
        assertThat(v.stopPx()).isEqualTo(PriceScale.parse("99.25"));
        assertThat(v.orderQty()).isEqualTo(250L);
        assertThat(v.hasDisplayQty()).isTrue();
        assertThat(v.displayQty()).isEqualTo(50L);
        assertThat(v.hasMinQty()).isTrue();
        assertThat(v.minQty()).isEqualTo(10L);
        assertThat(v.hasAccount()).isTrue();
        assertThat(v.account().toString()).isEqualTo("ACC1");
        assertThat(v.hasExecInst()).isTrue();
        assertThat(v.rawExecInst().toString()).isEqualTo("G 6");
        assertThat(java.util.Arrays.stream(OeExecInst.values()).filter(v::execInst))
                .containsExactly(OeExecInst.ALL_OR_NONE, OeExecInst.PARTICIPATE_DONT_INITIATE);
        assertThat(v.problem()).isNull();
        assertThat(v.hasThrottleInst()).isFalse();
        assertThat(v.hasPegPriceType()).isTrue();
        assertThat(v.pegPriceType()).isEqualTo(OeCodes.PEG_PRIMARY);
        assertThat(v.hasPegOffset()).isTrue();
        assertThat(v.pegOffset()).isEqualTo(-2);
        assertThat(v.hasPegLimitPrice()).isTrue();
        assertThat(v.pegLimitPrice()).isEqualTo(PriceScale.parse("101.125"));
        assertThat(v.hasExpireDate()).isTrue();
        assertThat(v.expireDate().toString()).isEqualTo("20260331");
    }

    @Test
    @DisplayName("new order reports absent optional fields as absent")
    void newOrderReportsAbsentOptionalFieldsAsAbsent() {
        assertThat(decode('D', "35=D|11=ORD-2|54=1|40=1|38=100|")).isTrue();
        OeNewOrderView v = sink.newOrder();
        assertThat(v.hasSymbol()).isFalse();
        assertThat(v.hasHandlInst()).isFalse();
        assertThat(v.hasTimeInForce()).isFalse();
        assertThat(v.hasPrice()).isFalse();
        assertThat(v.hasStopPx()).isFalse();
        assertThat(v.hasDisplayQty()).isFalse();
        assertThat(v.hasMinQty()).isFalse();
        assertThat(v.hasAccount()).isFalse();
        assertThat(v.hasExecInst()).isFalse();
        assertThat(v.hasPegPriceType()).isFalse();
        assertThat(v.hasPegOffset()).isFalse();
        assertThat(v.hasPegLimitPrice()).isFalse();
        assertThat(v.hasExpireDate()).isFalse();
        assertThat(v.orderType()).isEqualTo(OeOrdType.MARKET);
    }

    @Test
    @DisplayName("new order passes letter order types and unknown values through")
    void newOrderPassesLetterOrderTypesAndUnknownValuesThrough() {
        decode('D', "35=D|11=A|55=AAPL|54=1|40=M|59=2|38=1|");
        assertThat(sink.newOrder().orderType()).isEqualTo(OeOrdType.MARKET_ON_OPEN);
        decode('D', "35=D|11=B|55=AAPL|54=1|40=C|59=5|38=1|");
        assertThat(sink.newOrder().orderType()).isEqualTo(OeOrdType.MARKET_ON_CLOSE);
        decode('D', "35=D|11=C|55=AAPL|54=1|40=P|38=1|");
        assertThat(sink.newOrder().orderType()).isEqualTo(OeOrdType.PEGGED);
        // An unmapped side or order type reaches the platform unchanged, to be rejected there.
        decode('D', "35=D|11=D|55=AAPL|54=9|40=Z|38=1|");
        assertThat(sink.newOrder().side()).isEqualTo(OeSide.UNKNOWN);
        assertThat(sink.newOrder().rawSide()).isEqualTo(9);
        assertThat(sink.newOrder().orderType()).isEqualTo(OeOrdType.UNKNOWN);
        assertThat(sink.newOrder().rawOrderType()).isEqualTo('Z');
    }

    @Test
    @DisplayName("decode does not leak fields from the previous message")
    void decodeDoesNotLeakFieldsFromThePreviousMessage() {
        decode('D', "35=D|11=ORD-1|55=AAPL|54=2|40=2|59=1|44=100|38=10|1=ACC1|18=G|");
        decode('D', "35=D|11=ORD-2|55=MSFT|54=1|40=1|38=5|");
        OeNewOrderView v = sink.newOrder();
        assertThat(v.clOrdId().toString()).isEqualTo("ORD-2");
        assertThat(v.hasPrice()).isFalse();
        assertThat(v.price()).isZero();
        assertThat(v.hasAccount()).isFalse();
        assertThat(v.account().length()).isZero();
        assertThat(v.hasExecInst()).isFalse();
        assertThat(v.hasTimeInForce()).isFalse();
    }

    @Test
    @DisplayName("cancel replace decodes the order fields and the original id")
    void cancelReplaceDecodesTheOrderFieldsAndTheOriginalId() {
        assertThat(decode('G', "35=G|11=ORD-2|41=ORD-1|55=AAPL|54=1|38=80|44=99.75|")).isTrue();
        OeCancelReplaceView v = sink.cancelReplace();
        assertThat(v.clOrdId().toString()).isEqualTo("ORD-2");
        assertThat(v.origClOrdId().toString()).isEqualTo("ORD-1");
        assertThat(v.symbol().toString()).isEqualTo("AAPL");
        assertThat(v.orderQty()).isEqualTo(80L);
        assertThat(v.price()).isEqualTo(PriceScale.parse("99.75"));
        assertThat(v.hasOrderType()).isFalse();
        assertThat(v.hasTimeInForce()).isFalse();
    }

    @Test
    @DisplayName("cancel decodes ids and symbol")
    void cancelDecodesIdsAndSymbol() {
        assertThat(decode('F', "35=F|11=CXL-1|41=ORD-1|55=AAPL|54=1|")).isTrue();
        OeCancelView v = sink.cancel();
        assertThat(v.clOrdId().toString()).isEqualTo("CXL-1");
        assertThat(v.origClOrdId().toString()).isEqualTo("ORD-1");
        assertThat(v.symbol().toString()).isEqualTo("AAPL");
    }

    @Test
    @DisplayName("mass cancel decodes type and optional symbol")
    void massCancelDecodesTypeAndOptionalSymbol() {
        assertThat(decode('q', "35=q|11=MC-1|530=1|55=AAPL|")).isTrue();
        OeMassCancelView bySymbol = sink.massCancel();
        assertThat(bySymbol.clOrdId().toString()).isEqualTo("MC-1");
        assertThat(bySymbol.massCancelRequestType()).isEqualTo(OeMassCancelRequestType.of("1"));
        assertThat(bySymbol.problem()).isNull();
        assertThat(bySymbol.hasSymbol()).isTrue();
        assertThat(bySymbol.symbol().toString()).isEqualTo("AAPL");

        assertThat(decode('q', "35=q|11=MC-2|530=7|")).isTrue();
        assertThat(sink.massCancel().massCancelRequestType()).isEqualTo(OeMassCancelRequestType.of("7"));
        assertThat(sink.massCancel().hasSymbol()).isFalse();

        // T-0487: a longer value is never taken for its first character
        decode('q', "35=q|11=MC-3|530=17|");
        assertThat(sink.massCancel().massCancelRequestType()).isEqualTo(OeMassCancelRequestType.of("17"));
        decode('q', "35=q|11=MC-4|530=|");
        assertThat(sink.massCancel().massCancelRequestType()).isEqualTo(OeMassCancelRequestType.MISSING);
    }

    @Test
    @DisplayName("decode reads the message at an offset in the array")
    void decodeReadsTheMessageAtAnOffsetInTheArray() {
        byte[] message = fix("35=F|11=CXL-9|41=ORD-9|55=AAPL|");
        byte[] padded = new byte[message.length + 20];
        System.arraycopy(message, 0, padded, 13, message.length);
        assertThat(plugin.decodeApplicationMessage('F', padded, 13, message.length, sink)).isTrue();
        assertThat(sink.cancel().origClOrdId().toString()).isEqualTo("ORD-9");
    }

    @Test
    @DisplayName("decode returns false for a message type the dialect does not handle")
    void decodeReturnsFalseForAMessageTypeTheDialectDoesNotHandle() {
        byte[] message = fix("35=R|131=QR-1|");
        assertThat(plugin.decodeApplicationMessage('R', message, 0, message.length, sink)).isFalse();
        assertThat(sink.calls).isZero();
    }

    @Test
    @DisplayName("encoded bodies start with their message type")
    void encodedBodiesStartWithTheirMessageType() {
        byte[] out = new byte[2048];

        MutableOeExecReportView report = new MutableOeExecReportView();
        report.orderId(42L);
        report.execId("7");
        report.execType(OeExecType.NEW);
        report.ordStatus(OeOrdStatus.NEW);
        report.clOrdId("ORD-1");
        report.symbol("AAPL");
        report.side(OeSide.BUY, 1);
        int n = plugin.encodeExecutionReportBody(report, out, 5);
        assertThat(text(out, 5, n)).startsWith("35=8|37=42|11=ORD-1|17=7|150=0|39=0|55=AAPL|54=1|").endsWith("|");

        MutableOeCancelRejectView cancelReject = new MutableOeCancelRejectView();
        cancelReject.set("NONE", "CXL-1", "ORD-1", OeOrdStatus.REJECTED, false, 1, "Unknown order");
        n = plugin.encodeOrderCancelRejectBody(cancelReject, out, 0);
        assertThat(text(out, 0, n)).isEqualTo("35=9|37=NONE|11=CXL-1|41=ORD-1|39=8|434=2|102=1|58=Unknown order|");

        MutableOeRejectView reject = new MutableOeRejectView();
        reject.set("D", 3, "Unsupported");
        n = plugin.encodeBusinessRejectBody(reject, out, 0);
        assertThat(text(out, 0, n)).isEqualTo("35=j|372=D|380=3|58=Unsupported|");
    }

    /// Feature 041 RD-5: an instrument's reference data follows Symbol on the ExecutionReport.
    @Test
    @DisplayName("an execution report carries the instruments reference fields after symbol")
    void anExecutionReportCarriesTheInstrumentsReferenceFieldsAfterSymbol() {
        byte[] out = new byte[2048];
        MutableOeExecReportView report = new MutableOeExecReportView();
        report.orderId(42L);
        report.execId("7");
        report.execType(OeExecType.NEW);
        report.ordStatus(OeOrdStatus.NEW);
        report.clOrdId("ORD-1");
        report.symbol("UST10Y");
        report.instrumentReference(new InstrumentReference("TNOTE", "91282CJL6", SecurityIdSource.CUSIP,
                new BigDecimal("4.125"), LocalDate.of(2033, 11, 15), LocalDate.of(2023, 11, 15), "USD"));
        report.side(OeSide.BUY, 1);
        int n = plugin.encodeExecutionReportBody(report, out, 0);
        assertThat(text(out, 0, n)).contains(
                "|55=UST10Y|48=91282CJL6|22=1|167=TNOTE|541=20331115|225=20231115|223=4.125|54=1|");

        report.instrumentReference(InstrumentReference.NONE);
        n = plugin.encodeExecutionReportBody(report, out, 0);
        assertThat(text(out, 0, n)).as("none without reference data").contains("|55=UST10Y|54=1|");
    }

    @Test
    @DisplayName("encode returns minus one when the buffer is too small")
    void encodeReturnsMinusOneWhenTheBufferIsTooSmall() {
        MutableOeExecReportView report = new MutableOeExecReportView();
        report.execId("7");
        byte[] tooSmall = new byte[64];
        assertThat(plugin.encodeExecutionReportBody(report, tooSmall, 0)).isEqualTo(-1);

        MutableOeCancelRejectView cancelReject = new MutableOeCancelRejectView();
        cancelReject.set("NONE", "A", "B", OeOrdStatus.REJECTED, true, 99, null);
        assertThat(plugin.encodeOrderCancelRejectBody(cancelReject, tooSmall, 0)).isEqualTo(-1);

        MutableOeRejectView reject = new MutableOeRejectView();
        reject.set("D", 3, "x");
        assertThat(plugin.encodeBusinessRejectBody(reject, tooSmall, 0)).isEqualTo(-1);
        assertThat(plugin.encodeBusinessRejectBody(reject, new byte[2048], 2000)).isEqualTo(-1);
    }

    private boolean decode(final char msgType, final String pipeDelimitedBody) {
        byte[] message = fix(pipeDelimitedBody);
        return plugin.decodeApplicationMessage(msgType, message, 0, message.length, sink);
    }

    /// A whole FIX message around the given body, with `|` for the field separator.
    private static byte[] fix(final String pipeDelimitedBody) {
        String body = pipeDelimitedBody.replace('|', '\u0001');
        String message = "8=FIX.4.4\u00019=" + body.length() + "\u0001" + body + "10=000\u0001";
        return message.getBytes(StandardCharsets.US_ASCII);
    }

    private static String text(final byte[] bytes, final int offset, final int length) {
        assertThat(length).isPositive();
        return new String(bytes, offset, length, StandardCharsets.US_ASCII).replace('\u0001', '|');
    }

    /// Records the view the plugin hands over.
    private static final class Capture implements OeRequestSink {
        private @Nullable OeNewOrderView newOrder;
        private @Nullable OeCancelView cancel;
        private @Nullable OeCancelReplaceView cancelReplace;
        private @Nullable OeMassCancelView massCancel;
        private int calls;

        @Override
        public void onNewOrder(final OeNewOrderView view) {
            newOrder = view;
            calls++;
        }

        @Override
        public void onCancel(final OeCancelView view) {
            cancel = view;
            calls++;
        }

        @Override
        public void onCancelReplace(final OeCancelReplaceView view) {
            cancelReplace = view;
            calls++;
        }

        @Override
        public void onMassCancel(final OeMassCancelView view) {
            massCancel = view;
            calls++;
        }

        OeNewOrderView newOrder() {
            assertThat(newOrder).isNotNull();
            return java.util.Objects.requireNonNull(newOrder);
        }

        OeCancelView cancel() {
            return java.util.Objects.requireNonNull(cancel);
        }

        OeCancelReplaceView cancelReplace() {
            return java.util.Objects.requireNonNull(cancelReplace);
        }

        OeMassCancelView massCancel() {
            return java.util.Objects.requireNonNull(massCancel);
        }
    }
}
