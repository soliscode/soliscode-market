/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.session.artiogen.builder.BusinessMessageRejectEncoder;
import com.soliscode.market.session.artiogen.builder.ExecutionReportEncoder;
import com.soliscode.market.session.artiogen.builder.OrderCancelRejectEncoder;
import com.soliscode.market.session.fixoe.MutableOeCancelRejectView;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;
import com.soliscode.market.session.fixoe.MutableOeRejectView;
import com.soliscode.market.session.fixoe.OeArtioFixFramer;
import com.soliscode.market.session.fixoe.OeNumericCodes;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// F-040 Rule MIG-2: the `fix.4.4.oe.standard` plugin, framed by the platform, puts the **same
/// bytes** on the wire as the pre-plugin path through Artio's generated encoders, for every
/// order-entry message the venue sends: `ExecutionReport (35=8)` in all its shapes,
/// `OrderCancelReject (35=9)` and `BusinessMessageReject (35=j)`.
///
/// Both sides are fed the same execution ids, sequence number, sending time and transaction
/// time, so the comparison is byte for byte over the whole frame (begin string through
/// checksum) with nothing masked: stricter than MIG-2's "modulo `SendingTime (52)`,
/// `MsgSeqNum (34)` and the generated `ExecID (17)`".
///
/// The reference side is the retained generated-codec path of [ArtioExecutionReportBuilder]
/// for matching-event reports, and for the reject messages the encoder calls the acceptor made
/// before the plugin, reproduced here.
@Tag("unit")
class Fix44OeWireParityTest {

    private static final String SENDING_TIME = "20260101-00:00:00.000";
    private static final long SENDING_TIME_MILLIS = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();
    private static final long TRANSACT_TIME_MILLIS = Instant.parse("2026-03-09T14:07:05.042Z").toEpochMilli();
    private static final long ORDER_ID = (1L << 48) | 7L;
    private static final byte[] SENDER = "MARKET".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TARGET = "CLIENT".getBytes(StandardCharsets.US_ASCII);

    private final OeFixFormatPlugin plugin = new Fix44OeStandardPlugin();
    private final OeArtioFixFramer framer = new OeArtioFixFramer(8 * 1024);
    private final byte[] body = new byte[8 * 1024];
    private long seqNo = 1;

    // ---------------------------------------------------------------- matching-event reports

    @Test
    @DisplayName("matching event reports are byte identical for every exec type and order shape")
    void matchingEventReportsAreByteIdenticalForEveryExecTypeAndOrderShape() {
        List<Supplier<MutableOrderContext>> orders = orderShapes();
        int compared = 0;
        for (final Supplier<MutableOrderContext> order : orders) {
            for (final ExecType execType : ExecType.values()) {
                for (final long[] fill : new long[][] {{0, 0}, {1_005_000L, 40}, {1L, 100}, {1_234_567_891L, 7}}) {
                    boolean isFillType = execType == ExecType.PARTIAL_FILL || execType == ExecType.FILL
                            || execType == ExecType.BUST_CANCEL || execType == ExecType.BUST_CORRECT;
                    if (isFillType != (fill[1] > 0)) {
                        continue;
                    }
                    long leaves = execType == ExecType.PARTIAL_FILL || execType == ExecType.NEW
                            || execType == ExecType.REPLACE ? 60 : 0;
                    MatchingEvent event = event(execType.wireValue(), fill[0], fill[1], leaves, 42L);
                    String legacy = legacyReport(order.get(), event);
                    String viaPlugin = pluginReport(order.get(), event);
                    assertThat(viaPlugin).as("%s fill=%d@%d", execType, fill[1], fill[0]).isEqualTo(legacy);
                    compared++;
                }
            }
        }
        assertThat(compared).isGreaterThan(100);
    }

    @Test
    @DisplayName("replace report carries orig cl ord id identically")
    void replaceReportCarriesOrigClOrdIdIdentically() {
        Supplier<MutableOrderContext> replaced = () -> {
            MutableOrderContext ctx = limitOrder();
            ctx.updateClOrdId("ORD-002");
            return ctx;
        };
        MatchingEvent event = event(ExecType.REPLACE.wireValue(), 0, 0, 50, 0L);
        String legacy = legacyReport(replaced.get(), event);
        assertThat(pluginReport(replaced.get(), event)).isEqualTo(legacy);
        assertThat(legacy).contains("\u000141=ORD-001\u0001");
    }

    @Test
    @DisplayName("cancel report carries the cancel text identically")
    void cancelReportCarriesTheCancelTextIdentically() {
        Supplier<MutableOrderContext> withText = () -> {
            MutableOrderContext ctx = limitOrder();
            ctx.setCancelText("CINB: no longer at best");
            return ctx;
        };
        MatchingEvent event = event(ExecType.CANCELLED.wireValue(), 0, 0, 0, 0L);
        String legacy = legacyReport(withText.get(), event);
        assertThat(pluginReport(withText.get(), event)).isEqualTo(legacy);
        assertThat(legacy).contains("\u000158=CINB: no longer at best\u0001");
    }

    @Test
    @DisplayName("confirmation of a requested cancel carries orig cl ord id identically")
    void confirmationOfARequestedCancelCarriesOrigClOrdIdIdentically() {
        // T-0214: an intentional wire change, made on both paths. Before, the report was
        // ...|37=<id>|11=CXL-1|17=...; now it is ...|37=<id>|11=CXL-1|41=ORD-001|17=...
        Supplier<MutableOrderContext> cancelRequested = () -> {
            MutableOrderContext ctx = limitOrder();
            ctx.updateClOrdId("CXL-1");
            ctx.setCancelRequested(true);
            return ctx;
        };
        MatchingEvent event = event(ExecType.CANCELLED.wireValue(), 0, 0, 0, 0L);
        String legacy = legacyReport(cancelRequested.get(), event);
        assertThat(pluginReport(cancelRequested.get(), event)).isEqualTo(legacy);
        assertThat(legacy).contains("\u000111=CXL-1\u000141=ORD-001\u0001");
    }

    @Test
    @DisplayName("unsolicited cancel of a renamed order carries no orig cl ord id identically")
    void unsolicitedCancelOfARenamedOrderCarriesNoOrigClOrdIdIdentically() {
        Supplier<MutableOrderContext> replacedEarlier = () -> {
            MutableOrderContext ctx = limitOrder();
            ctx.updateClOrdId("ORD-002");
            return ctx;
        };
        MatchingEvent event = event(ExecType.CANCELLED.wireValue(), 0, 0, 0, 0L);
        String legacy = legacyReport(replacedEarlier.get(), event);
        assertThat(pluginReport(replacedEarlier.get(), event)).isEqualTo(legacy);
        assertThat(legacy).doesNotContain("\u000141=");
    }

    @Test
    @DisplayName("fill after earlier fills reports the same average price")
    void fillAfterEarlierFillsReportsTheSameAveragePrice() {
        Supplier<MutableOrderContext> partlyFilled = () -> {
            MutableOrderContext ctx = limitOrder();
            ctx.addFill(30, 1_000_100L);
            return ctx;
        };
        MatchingEvent event = event(ExecType.FILL.wireValue(), 1_000_000L, 70, 0, 99L);
        assertThat(pluginReport(partlyFilled.get(), event)).isEqualTo(legacyReport(partlyFilled.get(), event));
    }

    // ---------------------------------------------------------------- status and suspend reports

    @Test
    @DisplayName("order status reports are byte identical")
    void orderStatusReportsAreByteIdentical() {
        for (final Supplier<MutableOrderContext> order : orderShapes()) {
            ArtioExecutionReportBuilder legacy = builder();
            ArtioExecutionReportBuilder viaPlugin = builder();
            MutableOeExecReportView view = new MutableOeExecReportView();
            viaPlugin.fillOrderStatus(order.get(), "MSR-1", view);
            assertThat(framed(plugin.encodeExecutionReportBody(view, body, 0)))
                    .isEqualTo(encode(legacy.buildOrderStatus(order.get(), "MSR-1")));
        }
    }

    @Test
    @DisplayName("order status report of a suspended partly filled order is byte identical")
    void orderStatusReportOfASuspendedPartlyFilledOrderIsByteIdentical() {
        Supplier<MutableOrderContext> order = () -> {
            MutableOrderContext ctx = limitOrder();
            ctx.addFill(25, 999_900L);
            ctx.markSuspended();
            return ctx;
        };
        MutableOeExecReportView view = new MutableOeExecReportView();
        builder().fillOrderStatus(order.get(), "MSR-2", view);
        assertThat(framed(plugin.encodeExecutionReportBody(view, body, 0)))
                .isEqualTo(encode(builder().buildOrderStatus(order.get(), "MSR-2")));
    }

    @Test
    @DisplayName("suspended reports are byte identical")
    void suspendedReportsAreByteIdentical() {
        for (final Supplier<MutableOrderContext> order : orderShapes()) {
            MutableOeExecReportView view = new MutableOeExecReportView();
            builder().fillSuspended(order.get(), view);
            assertThat(framed(plugin.encodeExecutionReportBody(view, body, 0)))
                    .isEqualTo(encode(builder().buildSuspended(order.get())));
            builder().fillSuspendedCancel(order.get(), view);
            assertThat(framed(plugin.encodeExecutionReportBody(view, body, 0)))
                    .isEqualTo(encode(builder().buildSuspendedCancel(order.get())));
        }
    }

    // ---------------------------------------------------------------- rejects

    @Test
    @DisplayName("order reject reports are byte identical")
    void orderRejectReportsAreByteIdentical() {
        List<String[]> requests = new ArrayList<>(List.of(
            new String[] {"ORD-9", null, "1", "Symbol required"},
            new String[] {null, null, null, "Internal error"},
            new String[] {"ORD-9", "MSFT", "5", ""}));
        for (char side = '1'; side <= '9'; side++) { // T-0182: each side, short sales among them
            requests.add(new String[] {"ORD-9", "AAPL", String.valueOf(side), "Unknown symbol: AAPL"});
        }
        for (final String[] request : requests) {
            for (final int ordRejReason : new int[] {0, 1, 5, 99}) {
                String clOrdId = request[0];
                String symbol = request[1];
                char side = request[2] != null ? request[2].charAt(0) : 0;
                String reason = request[3];
                ExecutionReportEncoder er = generatedOrderReject(clOrdId, symbol, side, reason, ordRejReason);
                MutableOeExecReportView view = pluginOrderReject(clOrdId, symbol, side, reason, ordRejReason);

                assertThat(framed(plugin.encodeExecutionReportBody(view, body, 0))).isEqualTo(encode(er));
            }
        }
    }

    /// The pre-plugin ArtioMarketAcceptor.sendOrderReject, call for call.
    private static ExecutionReportEncoder generatedOrderReject(final @Nullable String clOrdId,
            final @Nullable String symbol, final char side, final String reason, final int ordRejReason) {
        ExecutionReportEncoder er = new ExecutionReportEncoder();
        er.orderID(Long.toString(ORDER_ID));
        er.execID("0");
        er.execType('8');
        er.ordStatus('8');
        if (clOrdId != null) {
            er.clOrdID(clOrdId);
        }
        if (symbol != null) {
            er.instrument().symbol(symbol);
        }
        er.side(side != 0 ? side : '1');
        er.leavesQty(0L, 0);
        er.cumQty(0L, 0);
        er.avgPx(0L, 0);
        if (!reason.isEmpty()) {
            er.text(reason);
        }
        er.ordRejReason(ordRejReason);
        return er;
    }

    /// The same reject as the dialect plugin's view.
    private static MutableOeExecReportView pluginOrderReject(final @Nullable String clOrdId,
            final @Nullable String symbol, final char side, final String reason, final int ordRejReason) {
        MutableOeExecReportView view = new MutableOeExecReportView();
        view.orderId(ORDER_ID);
        view.execId("0");
        view.execType(OeExecType.REJECTED);
        view.ordStatus(OeOrdStatus.REJECTED);
        if (clOrdId != null) {
            view.clOrdId(clOrdId);
        }
        if (symbol != null) {
            view.symbol(symbol);
        }
        int rawSide = side != 0 ? side - '0' : 0; // the dialect writes Buy for a missing side
        view.side(OeNumericCodes.side(rawSide), rawSide);
        if (!reason.isEmpty()) {
            view.text(reason);
        }
        view.ordRejReason(ordRejReason);
        return view;
    }

    @Test
    @DisplayName("order cancel rejects are byte identical")
    void orderCancelRejectsAreByteIdentical() {
        // T-0214 changed what the venue puts in a cancel reject (the request type, a reason
        // code, the real order id and status); the encoding of each field is unchanged, so the
        // plugin still matches the generated encoder for every combination.
        //   before: 35=9|37=NONE|11=CXL-2|41=ORD-1|39=8|434=1|102=99|58=Order already terminal|
        //   after:  35=9|37=281474976710663|11=CXL-2|41=ORD-1|39=2|434=1|102=0|58=Order already terminal|
        // {orderId, clOrdId, origClOrdId, ordStatus char, responseTo char, reason, text}
        String[][] rejects = {
            {"NONE", "CXL-1", "NOPE", "8", "1", "1", "Unknown OrigClOrdID: NOPE"},
            {Long.toString(ORDER_ID), "CXL-2", "ORD-1", "2", "1", "0", "Order already terminal"},
            {Long.toString(ORDER_ID), "ORD-2", "ORD-1", "1", "2", "3", "Order is pending replace"},
            {Long.toString(ORDER_ID), "ORD-1", "ORD-1", "0", "2", "6", "Duplicate ClOrdID: ORD-1"},
            {Long.toString(ORDER_ID), "CXL-3", "ORD-7", "9", "1", "99", ""},
        };
        for (final String[] reject : rejects) {
            OrderCancelRejectEncoder ocr = new OrderCancelRejectEncoder();
            ocr.orderID(reject[0]);
            ocr.ordStatus(reject[3].charAt(0));
            ocr.cxlRejResponseTo(reject[4].charAt(0));
            ocr.cxlRejReason(Integer.parseInt(reject[5]));
            ocr.clOrdID(reject[1]);
            ocr.origClOrdID(reject[2]);
            if (!reject[6].isEmpty()) {
                ocr.text(reject[6]);
            }

            OeOrdStatus status = switch (reject[3]) {
                case "0" -> OeOrdStatus.NEW;
                case "1" -> OeOrdStatus.PARTIALLY_FILLED;
                case "2" -> OeOrdStatus.FILLED;
                case "9" -> OeOrdStatus.SUSPENDED;
                default -> OeOrdStatus.REJECTED;
            };
            MutableOeCancelRejectView view = new MutableOeCancelRejectView();
            view.set(reject[0], reject[1], reject[2], status, "1".equals(reject[4]),
                    Integer.parseInt(reject[5]), reject[6]);

            assertThat(framed(plugin.encodeOrderCancelRejectBody(view, body, 0))).isEqualTo(encode(ocr));
        }
    }

    @Test
    @DisplayName("business message rejects are byte identical")
    void businessMessageRejectsAreByteIdentical() {
        for (final String refMsgType : new String[] {"D", "AF", "R"}) {
            // The pre-plugin ArtioMarketAcceptor.sendBusinessMessageReject, call for call.
            BusinessMessageRejectEncoder enc = new BusinessMessageRejectEncoder();
            enc.refMsgType(refMsgType);
            enc.businessRejectReason(3);
            enc.text("Feature not supported: order-type MARKET");

            MutableOeRejectView view = new MutableOeRejectView();
            view.set(refMsgType, 3, "Feature not supported: order-type MARKET");

            assertThat(framed(plugin.encodeBusinessRejectBody(view, body, 0))).isEqualTo(encode(enc));
        }
    }

    // ---------------------------------------------------------------- fixtures

    private String legacyReport(final MutableOrderContext ctx, final MatchingEvent event) {
        ExecutionReportEncoder encoder = builder().build(event, ctx, 0);
        assertThat(encoder).isNotNull();
        return encode(encoder);
    }

    private String pluginReport(final MutableOrderContext ctx, final MatchingEvent event) {
        MutableOeExecReportView view = new MutableOeExecReportView();
        assertThat(builder().fill(event, ctx, 0, view)).isTrue();
        return framed(plugin.encodeExecutionReportBody(view, body, 0));
    }

    /// The reference frame: Artio's generated encoder with the session header filled the way
    /// the session does (begin string, comp ids, sequence number 1, a fixed sending time).
    private static String encode(final Encoder encoder) {
        return ArtioOutboundTestSupport.encode(encoder).toString();
    }

    private String framed(final int bodyLength) {
        assertThat(bodyLength).as("plugin encoded the body").isPositive();
        framer.frame(body, 0, bodyLength, SENDER, 0, SENDER.length, TARGET, 0, TARGET.length,
                1, SENDING_TIME_MILLIS);
        byte[] copy = new byte[framer.frameLength()];
        framer.buffer().getBytes(framer.frameOffset(), copy);
        String frame = new String(copy, StandardCharsets.US_ASCII);
        assertThat(frame).contains("\u000152=" + SENDING_TIME + "\u0001");
        return frame;
    }

    /// A builder whose execution ids start at the same value and whose clock is fixed, so the
    /// two paths under comparison produce the same `ExecID (17)` and `TransactTime (60)`.
    private ArtioExecutionReportBuilder builder() {
        InMemoryInstrumentService instruments = new InMemoryInstrumentService();
        instruments.applyInstrumentCreated(
                new Instrument(1, "AAPL", 100, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
        ArtioExecutionReportBuilder builder = new ArtioExecutionReportBuilder(
                new ExecIdGenerator(1000), new DuplicateEventFilter(2), instruments, new LastTradePriceCache(16));
        builder.setClock(() -> TRANSACT_TIME_MILLIS);
        return builder;
    }

    private MatchingEvent event(final int execType, final long fillPx, final long fillQty,
                                final long leavesQty, final long fillId) {
        final long seq = seqNo++;
        return new MatchingEvent() {
            @Override public int eventType() { return 1; }
            @Override public long orderId() { return ORDER_ID; }
            @Override public int execType() { return execType; }
            @Override public long fillPrice() { return fillPx; }
            @Override public long fillQuantity() { return fillQty; }
            @Override public long leavesQuantity() { return leavesQty; }
            @Override public long cumulativeQuantity() { return 0L; }
            @Override public long eventSeqNo() { return seq; }
            @Override public long receiptTimestampNs() { return 0L; }
            @Override public long executionTimestampNs() { return 0L; }
            @Override public String clOrdId() { return "ORD-001"; }
            @Override public long fillId() { return fillId; }
        };
    }

    private static MutableOrderContext limitOrder() {
        return order(0, 0, 0, 1_000_000L, 0L, null, PegType.NONE, 0, 0L, ExecInstFlags.NONE, "ACC1");
    }

    private static MutableOrderContext order(final int side, final int orderType, final int tif,
            final long price, final long stopPx, final String expireDate, final PegType pegType,
            final int pegOffset, final long pegLimit, final int execInst, final String account) {
        OrderContext immutable = new OrderContext(
                ORDER_ID, "ORD-001", 1, 1, side, orderType, tif,
                price, 100L, 0L, 0L, 0, 0, 0L, 0L, expireDate, stopPx,
                pegType.wireValue(), pegOffset, pegLimit, execInst);
        return new MutableOrderContext(immutable, "AAPL", account);
    }

    /// Order shapes that exercise every optional field and every value mapping of the report.
    private static List<Supplier<MutableOrderContext>> orderShapes() {
        List<Supplier<MutableOrderContext>> shapes = new ArrayList<>();
        shapes.add(Fix44OeWireParityTest::limitOrder);
        // sell, no account, fractional price
        shapes.add(() -> order(1, 0, 1, 1_005_000L, 0L, null, PegType.NONE, 0, 0L, ExecInstFlags.NONE, null));
        // market order (no price), IOC
        shapes.add(() -> order(0, 1, 3, 0L, 0L, null, PegType.NONE, 0, 0L, ExecInstFlags.NONE, "ACC1"));
        // IOC / FOK limit domain types
        shapes.add(() -> order(0, 2, 3, 999_999L, 0L, null, PegType.NONE, 0, 0L, ExecInstFlags.NONE, ""));
        shapes.add(() -> order(1, 3, 4, 1L, 0L, null, PegType.NONE, 0, 0L, ExecInstFlags.NONE, "ACC1"));
        // stop and stop-limit
        shapes.add(() -> order(1, 4, 0, 0L, 950_000L, null, PegType.NONE, 0, 0L, ExecInstFlags.NONE, "ACC1"));
        shapes.add(() -> order(0, 5, 1, 1_010_000L, 1_005_500L, null, PegType.NONE, 0, 0L,
                ExecInstFlags.NONE, "ACC1"));
        // good-till-date with an expiry date
        shapes.add(() -> order(0, 0, 6, 1_000_000L, 0L, "20260331", PegType.NONE, 0, 0L,
                ExecInstFlags.NONE, "ACC1"));
        // execution instructions
        shapes.add(() -> order(0, 0, 0, 1_000_000L, 0L, null, PegType.NONE, 0, 0L,
                ExecInstFlags.AON | ExecInstFlags.DNI, "ACC1"));
        shapes.add(() -> order(1, 0, 0, 1_000_000L, 0L, null, PegType.NONE, 0, 0L, ExecInstFlags.CINB, "ACC1"));
        // pegs: each type, both sides, with and without offset and limit
        for (final PegType peg : new PegType[] {PegType.BID_PEG, PegType.ASK_PEG, PegType.MID_PEG,
            PegType.MARKET_PEG, PegType.LAST_PEG}) {
            shapes.add(() -> order(0, 0, 0, 0L, 0L, null, peg, 0, 0L, ExecInstFlags.NONE, "ACC1"));
            shapes.add(() -> order(1, 0, 0, 1_000_000L, 0L, null, peg, -2, 1_002_500L, ExecInstFlags.NONE, "ACC1"));
            shapes.add(() -> order(0, 0, 0, 1_000_000L, 0L, null, peg, 3, 0L, ExecInstFlags.NONE, "ACC1"));
        }
        // auction domain types report as limit
        shapes.add(() -> order(0, 6, 2, 0L, 0L, null, PegType.NONE, 0, 0L, ExecInstFlags.NONE, "ACC1"));
        shapes.add(() -> order(0, 9, 5, 1_000_000L, 0L, null, PegType.NONE, 0, 0L, ExecInstFlags.NONE, "ACC1"));
        return shapes;
    }
}
