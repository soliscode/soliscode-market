/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soliscode.market.api.VenueClock;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.fixp.FixpAcceptor;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelReplaceRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderMassCancelRequestBuilder;
import com.soliscode.market.test.fixp.FixpOrder;
import com.soliscode.market.test.fixp.FixpReceived;
import com.soliscode.market.test.fixp.FixpReceived.Kind;
import com.soliscode.market.test.fixp.FixpTestClient;
import com.soliscode.market.test.fixp.sbe.oe.generated.BusinessMessageRejectDecoder;
import com.soliscode.market.test.fixp.sbe.oe.generated.ExecutionReportDecoder;
import com.soliscode.market.test.fixp.sbe.oe.generated.OrderCancelRejectDecoder;
import com.soliscode.market.test.fixp.sbe.oe.generated.OrderMassCancelReportDecoder;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 042 TST-2 at system level (design §10, T-0449): the same request sequences over FIX 4.4 and
/// over FIXP/SBE against a running venue, their outcomes compared field by field. FIX's side is the
/// Artio test client, FIXP's the standard FIXP/SBE client ([FixpTestClient]), each on a session of
/// its own configured alike with its twin (`topology-a-fixp`: FXFPARITY and FXPPARITY, FXFPARCPTY and
/// FXPPARCPTY, the throttled FXFPARTHR and FXPPARTHR).
///
/// Each report is read as FIX tags: a FIX message's by its own tags, a FIXP one's by the tag ids its
/// schema gives each field (the client's generated decoders), over every field of the venue's schema
/// (FIX's tags the schema does not carry are not compared). The ids the venue generates (OrderID,
/// ExecID, ExecRefID, TradeReportID) are compared as tokens numbered in the run's order, so that an
/// order keeps its id across its reports alike on both protocols; the times and a reject's
/// reference to the request's number for presence only; ClOrdIDs (and the texts that quote them)
/// without the protocol's prefix; quantities and prices as decimals. Reports are compared per ClOrdID in the order each
/// session received them, since a reject the session layer sends and an acknowledgement from
/// matching may arrive in either order. A message of either protocol with no counterpart (FIX's
/// session-level Reject, FIXP's NotApplied, Terminate or an unknown template) is listed, so that it
/// differs.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-a", "topology-a-fixp"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Tag("system")
class FixpParitySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    /// How long a run waits, once its last awaited report is in, for any report it did not expect.
    private static final Duration QUIET = Duration.ofMillis(500);
    private static final String SYMBOL = "AAPL";
    private static final String ACCEPTOR = "FXPMARKET";
    private static final String THROTTLED = "Rate limit exceeded: session message rate";
    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    /// Fields whose values differ from run to run and name nothing: compared for presence only.
    private static final Set<Integer> VOLATILE = Set.of(
            60,  // TransactTime
            45); // RefSeqNum: FIX's message number, FIXP's
    /// The ids the venue generates, each tag with its kind: compared as the same or a different id of
    /// that kind, so that a run's reports name an order, an execution or a trade alike on both
    /// protocols (an ExecRefID names an ExecID). OrderID only on an ExecutionReport: a cancel
    /// reject's for an unknown order and a mass cancel report's are fixed values.
    private static final Map<Integer, String> IDS = Map.of(
            37, "order",
            17, "exec",
            19, "exec",
            571, "trade");
    /// Quantities and prices, compared as decimals.
    private static final Set<Integer> DECIMAL = Set.of(6, 14, 31, 32, 38, 44, 99, 151, 211, 223, 1096);
    /// The venue's header (seqNum, sendingTimeEpochNs, possRetrans): FIXP's alone.
    private static final Set<Integer> HEADER = Set.of(1001, 1002, 1003);

    /// Each FIXP report kind's FIX MsgType.
    private static final Map<Kind, String> MSG_TYPES = Map.of(
            Kind.EXECUTION_REPORT, "8",
            Kind.ORDER_CANCEL_REJECT, "9",
            Kind.ORDER_MASS_CANCEL_REPORT, "r",
            Kind.BUSINESS_MESSAGE_REJECT, "j");
    /// For each MsgType, its schema's field names and their FIX tags (the venue's header aside).
    private static final Map<String, Map<String, Integer>> TAGS = Map.of(
            "8", schemaTags(ExecutionReportDecoder.class),
            "9", schemaTags(OrderCancelRejectDecoder.class),
            "r", schemaTags(OrderMassCancelReportDecoder.class),
            "j", schemaTags(BusinessMessageRejectDecoder.class));

    private static final class SharedPorts {
        private static volatile int oePortValue = -1;
        private static volatile int mdPortValue = -1;

        static synchronized int oePort() {
            if (oePortValue < 0) {
                oePortValue = SharedPortAllocator.allocate();
            }
            return oePortValue;
        }

        static synchronized int mdPort() {
            if (mdPortValue < 0) {
                mdPortValue = SharedPortAllocator.allocate();
            }
            return mdPortValue;
        }
    }

    /// A report as FIX tags, normalised for comparison.
    ///
    /// @param msgType its FIX MsgType
    /// @param fields its fields by tag
    private record Report(String msgType, Map<Integer, String> fields) {

        String clOrdId() {
            return fields.getOrDefault(11, "");
        }

        boolean is(final String key, final String type, final char execType) {
            return clOrdId().equals(key) && msgType.equals(type)
                    && (execType == 0 || String.valueOf(execType).equals(fields.get(150)));
        }
    }

    /// One session's side of the comparison: what it sends, and the reports it has received.
    private interface Port {

        void newOrder(String clOrdId, char side, long quantity, String price);

        void newOrder(String clOrdId, String symbol, char side, long quantity, String price);

        void replace(String clOrdId, String origClOrdId, char side, long quantity, String price);

        void cancel(String clOrdId, String origClOrdId, char side);

        void massCancel(String clOrdId);

        /// {@return how many messages it has received}
        int mark();

        /// The reports it has received since `mark`, in arrival order, as raw FIX tags.
        List<Map.Entry<String, Map<Integer, String>>> reportsSince(int mark);
    }

    /// One protocol's run of a scenario: its sessions, and the ClOrdIDs it sends.
    private static final class Run {
        private final String prefix;
        private final String runId;
        private final Port main;
        private final Port counterparty;
        private final Port throttled;
        private final Map<Port, Integer> marks = new HashMap<>();

        Run(final String prefixArg, final String runIdArg, final Port mainArg, final Port counterpartyArg,
                final Port throttledArg) {
            prefix = prefixArg;
            runId = runIdArg;
            main = mainArg;
            counterparty = counterpartyArg;
            throttled = throttledArg;
            for (final Port port : List.of(main, counterparty, throttled)) {
                marks.put(port, port.mark());
            }
        }

        /// {@return the ClOrdID this run sends for `label`}
        String id(final String label) {
            return prefix + runId + label;
        }

        /// Waits for `port`'s report about `label` of `msgType` (and, if not 0, of `execType`).
        ///
        /// @return its fields, so that a scenario can check the outcome it is about: parity alone
        ///         would pass if both protocols went wrong alike
        Map<Integer, String> await(final Port port, final String label, final String msgType,
                final char execType) {
            long deadline = System.nanoTime() + TIMEOUT.toNanos();
            while (true) {
                for (final Report report : reports(port)) {
                    if (report.is(runId + label, msgType, execType)) {
                        return report.fields();
                    }
                }
                assertThat(System.nanoTime()).as(prefix + ": " + msgType + " " + execType + " for " + label
                        + ", got " + reports(port)).isLessThan(deadline);
                LockSupport.parkNanos(20_000_000L);
            }
        }

        List<Report> reports(final Port port) {
            List<Report> out = new ArrayList<>();
            for (final Map.Entry<String, Map<Integer, String>> raw : port.reportsSince(marks.getOrDefault(port, 0))) {
                out.add(normalise(raw.getKey(), raw.getValue(), prefix, runId));
            }
            return out;
        }

        /// Each session's reports, by ClOrdID, each ClOrdID's in arrival order, the venue's ids
        /// replaced by tokens numbered in that order, per kind across the run's sessions.
        Map<String, Map<String, List<Report>>> outcome() {
            Map<String, Map<String, List<Report>>> out = new TreeMap<>();
            out.put("main", byClOrdId(reports(main)));
            out.put("counterparty", byClOrdId(reports(counterparty)));
            out.put("throttled", byClOrdId(reports(throttled)));
            Map<String, String> tokens = new HashMap<>();
            Map<String, Integer> counts = new HashMap<>();
            for (final Map<String, List<Report>> session : out.values()) {
                for (final List<Report> reports : session.values()) {
                    reports.replaceAll(r -> tokenised(r, tokens, counts));
                }
            }
            return out;
        }

        private static Report tokenised(final Report report, final Map<String, String> tokens,
                final Map<String, Integer> counts) {
            Map<Integer, String> fields = new TreeMap<>(report.fields());
            for (final Map.Entry<Integer, String> field : fields.entrySet()) {
                String kind = IDS.get(field.getKey());
                if (kind != null && (field.getKey() != 37 || "8".equals(report.msgType()))) {
                    String token = tokens.get(kind + ":" + field.getValue());
                    if (token == null) {
                        token = kind + "#" + counts.merge(kind, 1, Integer::sum);
                        tokens.put(kind + ":" + field.getValue(), token);
                    }
                    field.setValue(token);
                }
            }
            return new Report(report.msgType(), fields);
        }

        private static Map<String, List<Report>> byClOrdId(final List<Report> reports) {
            Map<String, List<Report>> out = new TreeMap<>();
            for (final Report report : reports) {
                out.computeIfAbsent(report.clOrdId(), k -> new ArrayList<>()).add(report);
            }
            return out;
        }
    }

    private final List<ArtioFixTestClient> fixClients = new ArrayList<>();
    private final List<FixpTestClient> fixpClients = new ArrayList<>();
    private Port fixMain;
    private Port fixCounterparty;
    private Port fixThrottled;
    private Port fixpMain;
    private Port fixpCounterparty;
    private Port fixpThrottled;

    @DynamicPropertySource
    static void configureProperties(final DynamicPropertyRegistry registry) {
        registry.add("market.order-entry.port", SharedPorts::oePort);
        registry.add("market.market-data.port", SharedPorts::mdPort);
    }

    @BeforeAll
    void connect(final @Autowired MarketStateManager marketStateManager, final @Autowired FixpAcceptor acceptor,
            final @Autowired VenueClock clock, final @Autowired MediaDriver mediaDriver) {
        marketStateManager.open();
        String aeronDir = mediaDriver.aeronDirectoryName();
        fixMain = fix("FXFPARITY", aeronDir);
        fixCounterparty = fix("FXFPARCPTY", aeronDir);
        fixThrottled = fix("FXFPARTHR", aeronDir);
        fixpMain = fixp("FXPPARITY", acceptor.localPort(), clock);
        fixpCounterparty = fixp("FXPPARCPTY", acceptor.localPort(), clock);
        fixpThrottled = fixp("FXPPARTHR", acceptor.localPort(), clock);
    }

    @AfterAll
    void disconnect() {
        List<String> errors = new ArrayList<>();
        for (final FixpTestClient client : fixpClients) {
            errors.addAll(client.errors());
            client.close();
        }
        for (final ArtioFixTestClient client : fixClients) {
            client.stop();
        }
        assertThat(errors).as("the venue's numbering").isEmpty();
    }

    @Test
    @DisplayName("TST-2, APP-2, APP-3: new, replace and cancel, each accepted and rejected, alike on FIX and FIXP")
    void ordersAcceptedAndRejected() {
        assertParity(run -> {
            Port p = run.main;
            p.newOrder(run.id("B"), '1', 10, "100");
            String orderId = run.await(p, "B", "8", '0').get(37);
            p.newOrder(run.id("U"), "ZZZZ", '1', 10, "100");
            assertThat(run.await(p, "U", "8", '8')).as("unknown symbol").containsEntry(103, "1");
            p.replace(run.id("R"), run.id("B"), '1', 20, "101");
            assertThat(run.await(p, "R", "8", '5')).as("replaced, the order's id kept").containsEntry(37, orderId);
            p.replace(run.id("RX"), run.id("NONE"), '1', 20, "101");
            assertThat(run.await(p, "RX", "9", (char) 0)).as("to a replace, unknown order")
                    .containsEntry(434, "2").containsEntry(102, "1");
            p.cancel(run.id("C"), run.id("R"), '1');
            assertThat(run.await(p, "C", "8", '4')).as("canceled, the order's id kept").containsEntry(37, orderId);
            p.cancel(run.id("CX"), run.id("NONE"), '1');
            assertThat(run.await(p, "CX", "9", (char) 0)).as("to a cancel, unknown order")
                    .containsEntry(434, "1").containsEntry(102, "1");
        });
    }

    @Test
    @DisplayName("TST-2, APP-2, APP-3: a mass cancel by security and the orders it cancels, alike on FIX and FIXP")
    void massCancelAccepted() {
        assertParity(run -> {
            Port p = run.main;
            p.newOrder(run.id("M1"), '1', 1, "90");
            p.newOrder(run.id("M2"), '1', 2, "91");
            run.await(p, "M1", "8", '0');
            run.await(p, "M2", "8", '0');
            p.massCancel(run.id("MC"));
            assertThat(run.await(p, "MC", "r", (char) 0)).as("canceled by security").containsEntry(531, "1");
            run.await(p, "M1", "8", '4');
            run.await(p, "M2", "8", '4');
        });
    }

    @Test
    @DisplayName("T-0451: a mass cancel after a fill, a cancel and a replace counts and cancels only the orders "
            + "still open, alike on FIX and FIXP")
    void massCancelLeavesClosedOrdersOut() {
        assertParity(run -> {
            Port p = run.main;
            // filled first, so that the counterparty's sell meets no other buy of the run
            p.newOrder(run.id("F"), '1', 3, "60");
            run.await(p, "F", "8", '0');
            run.counterparty.newOrder(run.id("FS"), '2', 3, "60");
            assertThat(run.await(p, "F", "8", 'F')).as("filled whole").containsEntry(39, "2");
            p.newOrder(run.id("A"), '1', 1, "80");
            run.await(p, "A", "8", '0');
            p.cancel(run.id("CA"), run.id("A"), '1');
            run.await(p, "CA", "8", '4');
            p.newOrder(run.id("B"), '1', 2, "81");
            run.await(p, "B", "8", '0');
            p.replace(run.id("RB"), run.id("B"), '1', 1, "81");
            run.await(p, "RB", "8", '5');
            p.newOrder(run.id("O"), '1', 1, "82");
            run.await(p, "O", "8", '0');

            p.massCancel(run.id("MC"));
            assertThat(run.await(p, "MC", "r", (char) 0)).as("the replaced order and the open one, no other")
                    .containsEntry(531, "1").containsEntry(533, "2");
            run.await(p, "RB", "8", '4');
            run.await(p, "O", "8", '4');
            LockSupport.parkNanos(QUIET.toNanos());
            assertThat(run.reports(p)).as("canceled: the cancel's order once, and the mass cancel's two")
                    .filteredOn(r -> "8".equals(r.msgType()) && "4".equals(r.fields().get(150))).hasSize(3);
        });
    }

    @Test
    @DisplayName("TST-2, THR-2: the throttle rejects a new order and a mass cancel alike on FIX and FIXP")
    void throttleRejects() {
        assertParity(run -> {
            Port p = run.throttled;
            // a bucket of 2 refilling 1 a second: the third and fourth in the same burst are refused
            p.newOrder(run.id("T1"), '1', 1, "5");
            p.newOrder(run.id("T2"), '1', 1, "6");
            p.newOrder(run.id("T3"), '1', 1, "7");
            p.massCancel(run.id("TM"));
            run.await(p, "T1", "8", '0');
            run.await(p, "T2", "8", '0');
            assertThat(run.await(p, "T3", "8", '8')).as("rejected by the throttle").containsEntry(58, THROTTLED);
            assertThat(run.await(p, "TM", "r", (char) 0)).as("rejected, other")
                    .containsEntry(531, "0").containsEntry(532, "99").containsEntry(58, THROTTLED);
        });
    }

    @Test
    @DisplayName("TST-2, APP-3: a fill, partial on one side and whole on the other, alike on FIX and FIXP")
    void aFillOnBothSides() {
        assertParity(run -> {
            run.main.newOrder(run.id("FB"), '1', 5, "50");
            String orderId = run.await(run.main, "FB", "8", '0').get(37);
            run.counterparty.newOrder(run.id("FS"), '2', 3, "50");
            assertThat(run.await(run.counterparty, "FS", "8", 'F')).as("filled")
                    .containsEntry(39, "2").containsEntry(32, "3").containsEntry(31, "50");
            assertThat(run.await(run.main, "FB", "8", 'F')).as("partially filled, the order's id kept")
                    .containsEntry(39, "1").containsEntry(32, "3").containsEntry(151, "2").containsEntry(37, orderId);
            // the rest of the buy, so that nothing of this run is left for the other protocol's
            run.main.cancel(run.id("FC"), run.id("FB"), '1');
            run.await(run.main, "FC", "8", '4');
        });
    }

    // ---------------------------------------------------------------- comparison

    /// Runs `scenario` over FIX, then over FIXP, and compares what each session received.
    private void assertParity(final Consumer<Run> scenario) {
        String runId = UUID.randomUUID().toString().substring(0, 8);
        Run fix = new Run("X", runId, fixMain, fixCounterparty, fixThrottled);
        scenario.accept(fix);
        LockSupport.parkNanos(QUIET.toNanos());
        Map<String, Map<String, List<Report>>> fixOutcome = fix.outcome();

        Run fixp = new Run("P", runId, fixpMain, fixpCounterparty, fixpThrottled);
        scenario.accept(fixp);
        LockSupport.parkNanos(QUIET.toNanos());
        Map<String, Map<String, List<Report>>> fixpOutcome = fixp.outcome();

        assertThat(fixpOutcome).as("FIXP's reports against FIX's").isEqualTo(fixOutcome);
        for (final FixpTestClient client : fixpClients) {
            assertThat(client.errors()).as(client + ": the venue's numbering").isEmpty();
        }
    }

    private static Report normalise(final String msgType, final Map<Integer, String> raw, final String prefix,
            final String runId) {
        Map<Integer, String> fields = new TreeMap<>();
        for (final Map.Entry<Integer, String> field : raw.entrySet()) {
            int tag = field.getKey();
            String value = field.getValue();
            if (VOLATILE.contains(tag)) {
                value = "(present)";
            } else if (tag == 11 || tag == 41) {
                assertThat(value).as("every ClOrdID the run sent").startsWith(prefix + runId);
                value = value.substring(prefix.length());
            } else if (tag == 58) {
                // a text that quotes a ClOrdID
                value = value.replace(prefix + runId, runId);
            } else if (DECIMAL.contains(tag)) {
                value = new BigDecimal(value).stripTrailingZeros().toPlainString();
            }
            fields.put(tag, value);
        }
        return new Report(msgType, fields);
    }

    /// The FIX tag of each field of a message of the venue's schema, read from the generated decoder
    /// (`<name>Id()`, the field's schema id, beside its accessor `<name>()`), the venue's header aside.
    private static Map<String, Integer> schemaTags(final Class<?> decoder) {
        Map<String, Integer> tags = new HashMap<>();
        for (final Method method : decoder.getMethods()) {
            String name = method.getName();
            if (!Modifier.isStatic(method.getModifiers()) || method.getReturnType() != int.class
                    || method.getParameterCount() != 0 || !name.endsWith("Id") || name.startsWith("sbe")) {
                continue;
            }
            String field = name.substring(0, name.length() - 2);
            if (!hasAccessor(decoder, field)) {
                continue;
            }
            try {
                int tag = (int) method.invoke(null);
                if (!HEADER.contains(tag)) {
                    tags.put(field, tag);
                }
            } catch (final ReflectiveOperationException e) {
                throw new IllegalStateException(decoder.getSimpleName() + "." + name, e);
            }
        }
        assertThat(tags).as(decoder.getSimpleName() + "'s fields").containsKey("text");
        return Map.copyOf(tags);
    }

    private static boolean hasAccessor(final Class<?> decoder, final String field) {
        for (final Method method : decoder.getMethods()) {
            if (method.getName().equals(field) && !Modifier.isStatic(method.getModifiers())) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- the two protocols' sessions

    private Port fix(final String compId, final String aeronDir) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", SharedPorts.oePort(), compId, ACCEPTOR,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, aeronDir);
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        fixClients.add(client);
        return new Port() {
            @Override
            public void newOrder(final String clOrdId, final char side, final long quantity, final String price) {
                newOrder(clOrdId, SYMBOL, side, quantity, price);
            }

            @Override
            public void newOrder(final String clOrdId, final String symbol, final char side, final long quantity,
                    final String price) {
                client.send(ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol(symbol).side(side)
                        .orderType('2').timeInForce('0').quantity(Long.toString(quantity)).price(price).build(),
                        clOrdId);
            }

            @Override
            public void replace(final String clOrdId, final String origClOrdId, final char side,
                    final long quantity, final String price) {
                client.send(ArtioOrderCancelReplaceRequestBuilder.create().clOrdId(clOrdId).origClOrdId(origClOrdId)
                        .symbol(SYMBOL).side(side).orderType('2').timeInForce('0')
                        .quantity(BigDecimal.valueOf(quantity)).price(new BigDecimal(price)).build(), clOrdId);
            }

            @Override
            public void cancel(final String clOrdId, final String origClOrdId, final char side) {
                client.send(ArtioOrderCancelRequestBuilder.create().clOrdId(clOrdId).origClOrdId(origClOrdId)
                        .symbol(SYMBOL).side(side).build(), clOrdId);
            }

            @Override
            public void massCancel(final String clOrdId) {
                client.send(ArtioOrderMassCancelRequestBuilder.create().clOrdId(clOrdId).massCancelRequestType('1')
                        .symbol(SYMBOL).build(), clOrdId);
            }

            @Override
            public int mark() {
                return client.capturedMessages().size();
            }

            @Override
            public List<Map.Entry<String, Map<Integer, String>>> reportsSince(final int mark) {
                List<FixView> captured = client.capturedMessages();
                List<Map.Entry<String, Map<Integer, String>>> out = new ArrayList<>();
                for (final FixView message : captured.subList(mark, captured.size())) {
                    Map<String, Integer> schema = TAGS.get(message.msgType());
                    if (schema == null) {
                        // a session-level Reject (35=3) has no FIXP counterpart: listed, so that it differs
                        if ("3".equals(message.msgType())) {
                            out.add(Map.entry("3", Map.of(58, message.isSetField(58) ? message.getString(58) : "")));
                        }
                        continue;
                    }
                    Map<Integer, String> fields = new HashMap<>();
                    for (final int tag : schema.values()) {
                        if (message.isSetField(tag)) {
                            fields.put(tag, message.getString(tag));
                        }
                    }
                    out.add(Map.entry(message.msgType(), fields));
                }
                return out;
            }
        };
    }

    private Port fixp(final String compId, final int port, final VenueClock clock) {
        // the venue runs on topology-a's test clock: the timestamps must be within its skew
        FixpTestClient client = new FixpTestClient("127.0.0.1", port, compId).clock(clock::nanos);
        fixpClients.add(client);
        client.connect();
        assertThat(client.negotiateAndEstablish(TIMEOUT).kind()).as(compId).isEqualTo(Kind.ESTABLISHMENT_ACK);
        return new Port() {
            @Override
            public void newOrder(final String clOrdId, final char side, final long quantity, final String price) {
                newOrder(clOrdId, SYMBOL, side, quantity, price);
            }

            @Override
            public void newOrder(final String clOrdId, final String symbol, final char side, final long quantity,
                    final String price) {
                client.newOrder(FixpOrder.limit(clOrdId, symbol, side, quantity, price).timeInForce('0'));
            }

            @Override
            public void replace(final String clOrdId, final String origClOrdId, final char side,
                    final long quantity, final String price) {
                client.replace(FixpOrder.limit(clOrdId, SYMBOL, side, quantity, price).timeInForce('0')
                        .origClOrdId(origClOrdId));
            }

            @Override
            public void cancel(final String clOrdId, final String origClOrdId, final char side) {
                client.cancel(clOrdId, origClOrdId, SYMBOL, side);
            }

            @Override
            public void massCancel(final String clOrdId) {
                client.massCancel(clOrdId, '1', SYMBOL);
            }

            @Override
            public int mark() {
                return client.mark();
            }

            @Override
            public List<Map.Entry<String, Map<Integer, String>>> reportsSince(final int mark) {
                List<Map.Entry<String, Map<Integer, String>>> out = new ArrayList<>();
                for (final FixpReceived message : client.matching(mark, m -> m.kind().isApplication()
                        || m.kind() == Kind.OTHER || m.kind() == Kind.TERMINATE)) {
                    String msgType = MSG_TYPES.get(message.kind());
                    if (msgType == null) {
                        // a NotApplied, a Terminate or a template the client does not know has no FIX
                        // counterpart here: listed, so that it differs
                        out.add(Map.entry(message.kind().name(), Map.of(58, message.fields().toString())));
                        continue;
                    }
                    Map<String, Integer> schema = TAGS.get(msgType);
                    Map<Integer, String> fields = new HashMap<>();
                    for (final Map.Entry<String, String> field : message.fields().entrySet()) {
                        Integer tag = schema.get(field.getKey());
                        assertThat(tag).as(msgType + "'s field " + field.getKey() + " has a tag").isNotNull();
                        fields.put(tag, field.getValue());
                    }
                    out.add(Map.entry(msgType, fields));
                }
                return out;
            }
        };
    }
}
