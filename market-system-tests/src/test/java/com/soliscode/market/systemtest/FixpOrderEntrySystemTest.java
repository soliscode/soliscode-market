/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;

import org.junit.jupiter.api.AfterEach;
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
import com.soliscode.market.test.fixp.FixpOrder;
import com.soliscode.market.test.fixp.FixpReceived;
import com.soliscode.market.test.fixp.FixpReceived.Kind;
import com.soliscode.market.test.fixp.FixpTestClient;
import com.soliscode.market.test.fixp.sbe.session.generated.TerminationCode;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 042 TST-1 (design §10, T-0434): the venue driven over its binary order-entry port by the
/// standard FIXP/SBE client ([FixpTestClient]), built from its own copies of the published schemas,
/// not from the venue's codec: negotiate and establish, each order-entry request accepted and
/// rejected, a fill, a gap, a resend of an applied message, a reconnect with retransmission,
/// renegotiation carrying unsent reports over, cancel on disconnect, the throttle's reject and queue,
/// keepalive and the graceful finish. The venue restart (RTX-6) is
/// [FixpOrderEntryRestartSystemTest]'s.
///
/// Topology A, the `topology-a-fixp` profile: a configured FIXP session per scenario, so that no
/// scenario's numbers, stored reports or pending cancel-all reach another's, but for FXPCLIENT1 and
/// the counterparty FXPCPTY, whose scenarios each negotiate a new session id and await every report
/// before they close. Every client checks the venue's numbering as it counts it
/// ([FixpTestClient#errors]).
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-a", "topology-a-fixp"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Tag("system")
class FixpOrderEntrySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final String SYMBOL = "AAPL";
    private static final String OTHER_SYMBOL = "MSFT";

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

    private final List<FixpTestClient> clients = new CopyOnWriteArrayList<>();
    private int fixpPort;
    private VenueClock venueClock;

    @DynamicPropertySource
    static void configureProperties(final DynamicPropertyRegistry registry) {
        registry.add("market.order-entry.port", SharedPorts::oePort);
        registry.add("market.market-data.port", SharedPorts::mdPort);
    }

    @BeforeAll
    void openVenue(final @Autowired MarketStateManager marketStateManager, final @Autowired FixpAcceptor acceptor,
            final @Autowired VenueClock clock) {
        marketStateManager.open();
        fixpPort = acceptor.localPort();
        venueClock = clock;
    }

    @AfterEach
    void closeClients() {
        for (final FixpTestClient client : clients) {
            client.close();
        }
        clients.clear();
    }

    @Test
    @DisplayName("TST-1, FXS-4, FXS-6: Negotiate and Establish are answered as FIXP 1.1 publishes them")
    void negotiatesAndEstablishes() {
        FixpTestClient client = client("FXPCLIENT1");
        UUID id = UUID.randomUUID();
        FixpReceived negotiated = negotiate(client, id);
        assertThat(negotiated.kind()).isEqualTo(Kind.NEGOTIATION_RESPONSE);
        assertThat(negotiated.get("sessionId")).isEqualTo(id.toString());
        assertThat(negotiated.get("serverFlow")).as("the venue's flow").isEqualTo("Recoverable");

        FixpReceived established = client.establish(5_000L, 1L, TIMEOUT);
        assertThat(established.kind()).isEqualTo(Kind.ESTABLISHMENT_ACK);
        assertThat(established.get("sessionId")).isEqualTo(id.toString());
        assertThat(established.get("keepaliveInterval")).isEqualTo("5000");
        assertThat(established.getLong("nextSeqNo")).as("a new session's first number").isEqualTo(1L);

        FixpReceived again = client.establish(5_000L, 1L, TIMEOUT);
        assertThat(again.kind()).as("FXS-8: a second Establish").isEqualTo(Kind.ESTABLISHMENT_REJECT);
        assertThat(again.get("code")).isEqualTo("AlreadyEstablished");
        assertThat(client.isConnected()).as("the established connection is not disturbed").isTrue();

        FixpTestClient intruder = client("FXPCLIENT1");
        FixpReceived refused = intruder.negotiate(UUID.randomUUID(), TIMEOUT);
        assertThat(refused.kind()).isEqualTo(Kind.NEGOTIATION_REJECT);
        assertThat(refused.get("reason")).isEqualTo("Session established");

        FixpTestClient stranger = client("NOSUCHSESSION");
        FixpReceived unknown = stranger.negotiate(UUID.randomUUID(), TIMEOUT);
        assertThat(unknown.kind()).isEqualTo(Kind.NEGOTIATION_REJECT);
        assertThat(unknown.get("code")).isEqualTo("Credentials");
        assertThat(client.errors()).isEmpty();
    }

    @Test
    @DisplayName("TST-1, APP-1 to APP-3: new, replace and cancel accepted and rejected, a mass cancel accepted")
    void ordersAreAcceptedAndRejected() {
        FixpTestClient client = established("FXPCLIENT1");

        String buy = id();
        client.newOrder(FixpOrder.limit(buy, SYMBOL, '1', 10, "100"));
        FixpReceived accepted = client.awaitExecutionReport(buy, '0', TIMEOUT);
        assertThat(accepted.getChar("ordStatus")).isEqualTo('0');
        assertThat(accepted.getLong("leavesQty")).isEqualTo(10L);
        assertThat(accepted.getLong("cumQty")).isZero();
        assertThat(accepted.get("price")).isEqualTo("100");
        assertThat(accepted.get("symbol")).isEqualTo(SYMBOL);
        assertThat(accepted.getChar("side")).isEqualTo('1');
        assertThat(accepted.get("execId")).isNotBlank();

        String unknown = id();
        client.newOrder(FixpOrder.limit(unknown, "ZZZZ", '1', 10, "100"));
        FixpReceived rejected = client.awaitExecutionReport(unknown, '8', TIMEOUT);
        assertThat(rejected.getChar("ordStatus")).isEqualTo('8');
        assertThat(rejected.get("ordRejReason")).as("unknown symbol").isEqualTo("1");

        String replaced = id();
        client.replace(FixpOrder.limit(replaced, SYMBOL, '1', 20, "101").origClOrdId(buy));
        FixpReceived replace = client.awaitExecutionReport(replaced, '5', TIMEOUT);
        assertThat(replace.get("origClOrdId")).isEqualTo(buy);
        assertThat(replace.getLong("leavesQty")).isEqualTo(20L);
        assertThat(replace.get("price")).isEqualTo("101");

        String badReplace = id();
        int mark = client.mark();
        client.replace(FixpOrder.limit(badReplace, SYMBOL, '1', 20, "101").origClOrdId("NOSUCHORDER"));
        FixpReceived replaceRejected = client.awaitFrom(mark, kind(Kind.ORDER_CANCEL_REJECT), TIMEOUT);
        assertThat(replaceRejected.get("clOrdId")).isEqualTo(badReplace);
        assertThat(replaceRejected.getChar("cxlRejResponseTo")).as("to a replace").isEqualTo('2');
        assertThat(replaceRejected.get("cxlRejReason")).as("unknown order").isEqualTo("1");

        String cancel = id();
        client.cancel(cancel, replaced, SYMBOL, '1');
        FixpReceived canceled = client.awaitExecutionReport(cancel, '4', TIMEOUT);
        assertThat(canceled.get("origClOrdId")).isEqualTo(replaced);
        assertThat(canceled.getChar("ordStatus")).isEqualTo('4');
        assertThat(canceled.getLong("leavesQty")).isZero();

        String badCancel = id();
        mark = client.mark();
        client.cancel(badCancel, "NOSUCHORDER", SYMBOL, '1');
        FixpReceived cancelRejected = client.awaitFrom(mark, kind(Kind.ORDER_CANCEL_REJECT), TIMEOUT);
        assertThat(cancelRejected.get("clOrdId")).isEqualTo(badCancel);
        assertThat(cancelRejected.getChar("cxlRejResponseTo")).as("to a cancel").isEqualTo('1');

        String first = id();
        String second = id();
        client.newOrder(FixpOrder.limit(first, SYMBOL, '1', 1, "90"));
        client.newOrder(FixpOrder.limit(second, SYMBOL, '1', 1, "91"));
        client.awaitExecutionReport(first, '0', TIMEOUT);
        client.awaitExecutionReport(second, '0', TIMEOUT);
        String mass = id();
        client.massCancel(mass, '1', SYMBOL);
        FixpReceived massReport = client.await(m -> m.kind() == Kind.ORDER_MASS_CANCEL_REPORT && m.isFor(mass),
                TIMEOUT);
        assertThat(massReport.getChar("massCancelResponse")).as("canceled by security").isEqualTo('1');
        client.awaitExecutionReport(first, '4', TIMEOUT);
        client.awaitExecutionReport(second, '4', TIMEOUT);

        mark = client.mark();
        long seqNo = client.newOrder(FixpOrder.limit("", SYMBOL, '1', 1, "90"));
        FixpReceived noClOrdId = client.awaitFrom(mark, kind(Kind.BUSINESS_MESSAGE_REJECT), TIMEOUT);
        assertThat(noClOrdId.get("businessRejectReason")).as("required field missing").isEqualTo("5");
        assertThat(noClOrdId.getLong("refSeqNum")).as("the refused message's FIXP number").isEqualTo(seqNo);
        assertThat(noClOrdId.get("refMsgType")).as("NewOrderSingle's template").isEqualTo("1");

        assertThat(client.errors()).isEmpty();
    }

    @Test
    @DisplayName("T-0487: a mass cancel that is refused has one report and cancels nothing, and one of everything "
            + "that names an instrument is limited to it")
    void aMassCancelIsAlwaysAnswered() {
        FixpTestClient client = established("FXPCLIENT1");
        String order = id();
        client.newOrder(FixpOrder.limit(order, SYMBOL, '1', 1, "90"));
        client.awaitExecutionReport(order, '0', TIMEOUT);
        String other = id();
        client.newOrder(FixpOrder.limit(other, OTHER_SYMBOL, '1', 1, "90"));
        client.awaitExecutionReport(other, '0', TIMEOUT);

        refusedMassCancel(client, '1', "", "99",
                "MassCancelRequestType (530) 1 requires Symbol (55) or SecurityID (48)");
        refusedMassCancel(client, '1', "ZZZZ", "1", "Unknown symbol: ZZZZ");
        refusedMassCancel(client, '7', "ZZZZ", "1", "Unknown symbol: ZZZZ");
        refusedMassCancel(client, '5', SYMBOL, "0", "Unsupported MassCancelRequestType (530) value 5");

        String mass = id();
        client.massCancel(mass, '7', SYMBOL);
        FixpReceived report = client.await(m -> m.kind() == Kind.ORDER_MASS_CANCEL_REPORT && m.isFor(mass), TIMEOUT);
        assertThat(report.getChar("massCancelResponse")).isEqualTo('7');
        assertThat(report.get("totalAffectedOrders")).as("the refused ones cancelled nothing").isEqualTo("1");
        assertThat(report.get("symbol")).isEqualTo(SYMBOL);
        client.awaitExecutionReport(order, '4', TIMEOUT);
        String cancel = id();
        client.cancel(cancel, other, OTHER_SYMBOL, '1');
        client.awaitExecutionReport(cancel, '4', TIMEOUT); // it was still open
        assertThat(client.errors()).isEmpty();
    }

    private static void refusedMassCancel(final FixpTestClient client, final char type, final String symbol,
            final String reason, final String text) {
        int mark = client.mark();
        String mass = id();
        client.massCancel(mass, type, symbol);
        FixpReceived report = client.awaitFrom(mark, m -> m.isFor(mass), TIMEOUT);
        assertThat(report.kind()).isEqualTo(Kind.ORDER_MASS_CANCEL_REPORT);
        assertThat(report.getChar("massCancelRequestType")).isEqualTo(type);
        assertThat(report.getChar("massCancelResponse")).as("rejected").isEqualTo('0');
        assertThat(report.get("massCancelRejectReason")).isEqualTo(reason);
        assertThat(report.get("text")).isEqualTo(text);
    }

    @Test
    @DisplayName("TST-1, APP-3: a fill reaches both sides")
    void aFillReachesBothSides() {
        FixpTestClient buyer = established("FXPCLIENT1");
        FixpTestClient seller = established("FXPCPTY");
        String buy = id();
        buyer.newOrder(FixpOrder.limit(buy, SYMBOL, '1', 5, "50"));
        buyer.awaitExecutionReport(buy, '0', TIMEOUT);
        String sell = id();
        seller.newOrder(FixpOrder.limit(sell, SYMBOL, '2', 5, "50"));

        for (final FixpReceived fill : List.of(buyer.awaitExecutionReport(buy, 'F', TIMEOUT),
                seller.awaitExecutionReport(sell, 'F', TIMEOUT))) {
            assertThat(fill.get("lastQty")).isEqualTo("5");
            assertThat(fill.get("lastPx")).isEqualTo("50");
            assertThat(fill.getChar("ordStatus")).as("filled").isEqualTo('2');
            assertThat(fill.getLong("leavesQty")).isZero();
            assertThat(fill.getLong("cumQty")).isEqualTo(5L);
            assertThat(fill.get("avgPx")).isEqualTo("50");
        }
        assertThat(buyer.errors()).isEmpty();
        assertThat(seller.errors()).isEmpty();
    }

    @Test
    @DisplayName("TST-1, SEQ-2, SEQ-3: a gap gets NotApplied; a resend of an applied number is dropped")
    void aGapGetsNotAppliedAndAResendIsDropped() {
        FixpTestClient client = established("FXPSEQ");
        String one = id();
        assertThat(client.newOrder(FixpOrder.limit(one, SYMBOL, '1', 1, "10"))).isEqualTo(1L);
        client.awaitExecutionReport(one, '0', TIMEOUT);

        client.sequence(5L);
        String five = id();
        assertThat(client.newOrder(FixpOrder.limit(five, SYMBOL, '1', 1, "10"))).isEqualTo(5L);
        FixpReceived notApplied = client.await(kind(Kind.NOT_APPLIED), TIMEOUT);
        assertThat(notApplied.getLong("fromSeqNo")).isEqualTo(2L);
        assertThat(notApplied.getLong("count")).isEqualTo(3L);
        assertThat(notApplied.seqNo()).as("NotApplied takes a venue number").isPositive();
        client.awaitExecutionReport(five, '0', TIMEOUT);

        // reconnect, rewind to 5 and send other content under the applied number: dropped (SEQ-3)
        client.disconnect();
        reestablish(client, 5L);
        String resent = id();
        int mark = client.mark();
        assertThat(client.newOrder(FixpOrder.limit(resent, SYMBOL, '1', 1, "10"))).isEqualTo(5L);
        String six = id();
        client.newOrder(FixpOrder.limit(six, SYMBOL, '1', 1, "10"));
        client.awaitExecutionReport(six, '0', TIMEOUT);
        assertThat(client.matching(mark, m -> m.isFor(resent))).as("the resend of 5, not applied").isEmpty();
        assertThat(client.matching(mark, kind(Kind.NOT_APPLIED))).as("and not a gap").isEmpty();
        assertThat(client.errors()).isEmpty();
    }

    @Test
    @DisplayName("TST-1, RTX-2 to RTX-5: reports made while disconnected are recovered by retransmission, once")
    void aReconnectRecoversByRetransmission() {
        FixpTestClient client = established("FXPRECOVER");
        List<String> buys = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            String buy = id();
            buys.add(buy);
            client.newOrder(FixpOrder.limit(buy, SYMBOL, '1', 1, "60"));
            client.awaitExecutionReport(buy, '0', TIMEOUT);
        }
        long lastSeen = lastSeqNo(client);
        client.disconnect();
        assertThat(client.awaitDisconnected(TIMEOUT)).isTrue();

        FixpTestClient seller = established("FXPCPTY");
        String sell = id();
        seller.newOrder(FixpOrder.limit(sell, SYMBOL, '2', 3, "60"));
        seller.awaitExecutionReport(sell, 'F', TIMEOUT);
        awaitFills(seller, sell, 3);

        FixpReceived ack = reestablish(client, client.nextOutSeqNo());
        long next = ack.getLong("nextSeqNo");
        assertThat(next).as("three fills stored while away").isEqualTo(lastSeen + 4L);
        int mark = client.mark();
        client.retransmitRequest(lastSeen + 1L, 3L);
        // a live order at once: its report waits for the retransmission's end (RTX-2)
        String live = id();
        client.newOrder(FixpOrder.limit(live, SYMBOL, '1', 1, "1"));
        FixpReceived liveReport = client.awaitExecutionReport(live, '0', TIMEOUT);
        assertThat(liveReport.seqNo()).isEqualTo(next);
        assertThat(liveReport.possRetrans()).isFalse();
        // on the wire, in order: Retransmission, the three fills, the Sequence that ends it, the live
        // report; a keepalive Sequence (10 s idle, none during a retransmission, design §3.4) cannot
        // stand in for the one that ends it
        List<FixpReceived> wire = client.matching(mark, m -> true);
        List<Kind> kinds = wire.subList(0, 6).stream().map(FixpReceived::kind).toList();
        assertThat(kinds).containsExactly(Kind.RETRANSMISSION, Kind.EXECUTION_REPORT, Kind.EXECUTION_REPORT,
                Kind.EXECUTION_REPORT, Kind.SEQUENCE, Kind.EXECUTION_REPORT);
        FixpReceived retransmission = wire.get(0);
        assertThat(retransmission.getLong("nextSeqNo")).isEqualTo(lastSeen + 1L);
        assertThat(retransmission.getLong("count")).isEqualTo(3L);
        assertThat(wire.get(4).getLong("nextSeqNo")).as("live traffic resumes").isEqualTo(next);
        assertThat(wire.get(5).isFor(live)).isTrue();

        List<FixpReceived> fills = wire.subList(1, 4);
        assertThat(fills).extracting(FixpReceived::seqNo).containsExactly(lastSeen + 1L, lastSeen + 2L,
                lastSeen + 3L);
        assertThat(fills).allSatisfy(f -> {
            assertThat(f.getChar("execType")).isEqualTo('F');
            assertThat(f.possRetrans()).isTrue();
        });
        assertThat(fills).extracting(f -> f.get("clOrdId")).containsExactlyElementsOf(buys);

        mark = client.mark();
        client.retransmitRequest(next + 1L, 5L);
        FixpReceived reject = client.awaitFrom(mark, kind(Kind.RETRANSMIT_REJECT), TIMEOUT);
        assertThat(reject.get("code")).as("RTX-3").isEqualTo("OutOfRange");

        assertThat(client.errors()).isEmpty();
    }

    @Test
    @DisplayName("TST-1, FXS-5: a new session id carries the reports never written over, renumbered from 1")
    void renegotiationCarriesUnsentReportsOver() {
        FixpTestClient client = established("FXPRENEG");
        UUID old = java.util.Objects.requireNonNull(client.sessionId());
        String buy = id();
        client.newOrder(FixpOrder.limit(buy, SYMBOL, '1', 2, "70"));
        client.awaitExecutionReport(buy, '0', TIMEOUT);
        client.disconnect();
        assertThat(client.awaitDisconnected(TIMEOUT)).isTrue();

        FixpTestClient seller = established("FXPCPTY");
        String sell = id();
        seller.newOrder(FixpOrder.limit(sell, SYMBOL, '2', 2, "70"));
        seller.awaitExecutionReport(sell, 'F', TIMEOUT);

        client.clearReceived();
        client.connect();
        assertThat(negotiate(client, UUID.randomUUID()).kind()).isEqualTo(Kind.NEGOTIATION_RESPONSE);
        FixpReceived ack = client.establish(FixpTestClient.DEFAULT_KEEPALIVE_MILLIS, 1L, TIMEOUT);
        assertThat(ack.kind()).isEqualTo(Kind.ESTABLISHMENT_ACK);
        assertThat(ack.getLong("nextSeqNo")).as("the carried-over fill took number 1").isEqualTo(2L);
        // design §3.4: everything before the EstablishmentAck's number is recovered by retransmission
        client.retransmitRequest(1L, 1L);
        FixpReceived fill = client.awaitExecutionReport(buy, 'F', TIMEOUT);
        assertThat(fill.seqNo()).as("the new session's first message").isEqualTo(1L);
        client.await(kind(Kind.SEQUENCE), TIMEOUT);
        assertThat(client.matching(0, m -> m.isFor(buy))).as("once").hasSize(1);

        client.disconnect();
        assertThat(client.awaitDisconnected(TIMEOUT)).isTrue();
        client.connect();
        FixpReceived duplicate = negotiate(client, old);
        assertThat(duplicate.kind()).as("the old id, used today").isEqualTo(Kind.NEGOTIATION_REJECT);
        assertThat(duplicate.get("code")).isEqualTo("DuplicateId");
        assertThat(client.errors()).isEmpty();
    }

    @Test
    @DisplayName("TST-1, SET-3: a lost connection cancels the session's orders; the cancel is recovered")
    void cancelOnDisconnect() {
        FixpTestClient client = established("FXPCOD");
        String buy = id();
        client.newOrder(FixpOrder.limit(buy, SYMBOL, '1', 1, "20"));
        client.awaitExecutionReport(buy, '0', TIMEOUT);
        long lastSeen = lastSeqNo(client);
        client.disconnect();
        assertThat(client.awaitDisconnected(TIMEOUT)).isTrue();

        FixpReceived ack = reestablish(client, client.nextOutSeqNo());
        long next = ack.getLong("nextSeqNo");
        assertThat(next).as("the cancel stored while away").isGreaterThan(lastSeen + 1L);
        int mark = client.mark();
        client.retransmitRequest(lastSeen + 1L, next - lastSeen - 1L);
        FixpReceived canceled = client.awaitExecutionReport(buy, '4', TIMEOUT);
        assertThat(canceled.possRetrans()).isTrue();
        client.awaitFrom(mark, kind(Kind.SEQUENCE), TIMEOUT);
        assertThat(client.errors()).isEmpty();
    }

    @Test
    @DisplayName("TST-1, THR-1, THR-2: the throttle rejects a new order and a mass cancel as FIX does")
    void theThrottleRejects() {
        FixpTestClient client = established("FXPTHRREJ");
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            String id = id();
            ids.add(id);
            client.newOrder(FixpOrder.limit(id, SYMBOL, '1', 1, "5"));
        }
        // in the same burst, the bucket empty: refused with its FIX counterpart's report
        String mass = id();
        client.massCancel(mass, '7', "");
        int accepted = 0;
        int rejected = 0;
        for (final String id : ids) {
            FixpReceived report = client.await(m -> m.kind() == Kind.EXECUTION_REPORT && m.isFor(id), TIMEOUT);
            if (report.getChar("execType") == '0') {
                accepted++;
            } else {
                rejected++;
                assertThat(report.getChar("execType")).isEqualTo('8');
                assertThat(report.get("text")).isEqualTo("Rate limit exceeded: session message rate");
            }
        }
        assertThat(accepted).isGreaterThanOrEqualTo(2);
        assertThat(rejected).isGreaterThanOrEqualTo(1);

        FixpReceived massRejected = client.await(m -> m.isFor(mass), TIMEOUT);
        assertThat(massRejected.kind()).isEqualTo(Kind.ORDER_MASS_CANCEL_REPORT);
        assertThat(massRejected.getChar("massCancelResponse")).as("rejected").isEqualTo('0');
        assertThat(massRejected.get("massCancelRejectReason")).as("other").isEqualTo("99");
        assertThat(massRejected.get("text")).isEqualTo("Rate limit exceeded: session message rate");
        assertThat(client.errors()).isEmpty();
    }

    @Test
    @DisplayName("TST-1, THR-2: the throttle's queue applies a burst later, in order")
    void theThrottleQueues() {
        FixpTestClient client = established("FXPTHRQ");
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            String id = id();
            ids.add(id);
            client.newOrder(FixpOrder.limit(id, SYMBOL, '1', 1, "6"));
        }
        List<FixpReceived> reports = new ArrayList<>();
        for (final String id : ids) {
            reports.add(client.awaitExecutionReport(id, '0', TIMEOUT));
        }
        assertThat(reports).extracting(FixpReceived::seqNo).as("applied in the order sent").isSorted();
        // a bucket of 2 refilling 4 a second: the venue released the sixth about a second after the
        // first, as the client read them (the test thread's own pauses do not count)
        assertThat(Duration.ofNanos(reports.get(5).receivedNanos() - reports.get(0).receivedNanos()))
                .as("queued, not applied at once").isGreaterThan(Duration.ofMillis(500));
        assertThat(client.matching(0, m -> "8".equals(m.get("execType")))).as("none rejected").isEmpty();
        assertThat(client.errors()).isEmpty();
    }

    @Test
    @DisplayName("TST-1, FXS-9, FXS-10: keepalive, then the graceful finish ends the session")
    void keepaliveThenTheGracefulFinish() {
        FixpTestClient client = client("FXPFINISH");
        assertThat(negotiate(client, UUID.randomUUID()).kind()).isEqualTo(Kind.NEGOTIATION_RESPONSE);
        assertThat(client.establish(1_000L, 1L, TIMEOUT).kind()).isEqualTo(Kind.ESTABLISHMENT_ACK);
        String buy = id();
        client.newOrder(FixpOrder.limit(buy, SYMBOL, '1', 1, "30"));
        client.awaitExecutionReport(buy, '0', TIMEOUT);

        int mark = client.mark();
        assertThat(client.noneFrom(mark, kind(Kind.TERMINATE), Duration.ofSeconds(3)))
                .as("kept alive by the client's Sequences").isTrue();
        assertThat(client.matching(mark, kind(Kind.SEQUENCE))).as("the venue's keepalives").isNotEmpty();

        mark = client.mark();
        client.finishedSending();
        client.awaitFrom(mark, kind(Kind.FINISHED_RECEIVING), TIMEOUT);
        FixpReceived venueFinished = client.awaitFrom(mark, kind(Kind.FINISHED_SENDING), TIMEOUT);
        assertThat(venueFinished.getLong("lastSeqNo")).as("the venue's last message")
                .isEqualTo(lastSeqNo(client));
        client.finishedReceiving();
        FixpReceived terminated = client.awaitFrom(mark, kind(Kind.TERMINATE), TIMEOUT);
        assertThat(terminated.get("code")).isEqualTo(TerminationCode.Finished.name());
        assertThat(client.awaitDisconnected(TIMEOUT)).isTrue();

        client.connect();
        FixpReceived finalized = client.reestablish(TIMEOUT);
        assertThat(finalized.kind()).as("a finished session").isEqualTo(Kind.ESTABLISHMENT_REJECT);
        assertThat(finalized.get("code")).isEqualTo("Unnegotiated");
        assertThat(client.errors()).isEmpty();
    }

    // ---------------------------------------------------------------- helpers

    private FixpTestClient client(final String compId) {
        // the venue runs on topology-a's test clock: the timestamps must be within its skew
        FixpTestClient client = new FixpTestClient("127.0.0.1", fixpPort, compId).clock(venueClock::nanos);
        clients.add(client);
        return client.connect();
    }

    /// A client of a session negotiated and established afresh.
    private FixpTestClient established(final String compId) {
        FixpTestClient client = client(compId);
        assertThat(negotiate(client, UUID.randomUUID()).kind()).isEqualTo(Kind.NEGOTIATION_RESPONSE);
        assertThat(client.establish(FixpTestClient.DEFAULT_KEEPALIVE_MILLIS, 1L, TIMEOUT).kind())
                .isEqualTo(Kind.ESTABLISHMENT_ACK);
        return client;
    }

    /// Negotiates, again on a new connection while the venue still holds the session's last one (it
    /// learns of a lost connection on its next read).
    private static FixpReceived negotiate(final FixpTestClient client, final UUID id) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (true) {
            FixpReceived answer = client.negotiate(id, TIMEOUT);
            if (!"Session established".equals(answer.get("reason")) || System.nanoTime() > deadline) {
                return answer;
            }
            client.awaitDisconnected(TIMEOUT);
            pause();
            client.connect();
        }
    }

    /// Re-establishes the session on a new connection, the client's next number `nextSeqNo`, again
    /// while the venue still holds the last connection or its cancel on disconnect is pending.
    private static FixpReceived reestablish(final FixpTestClient client, final long nextSeqNo) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (true) {
            client.awaitDisconnected(TIMEOUT);
            client.connect();
            FixpReceived answer = client.establish(FixpTestClient.DEFAULT_KEEPALIVE_MILLIS, nextSeqNo, TIMEOUT);
            if (answer.kind() == Kind.ESTABLISHMENT_ACK || System.nanoTime() > deadline) {
                assertThat(answer.kind()).as("re-established: " + answer).isEqualTo(Kind.ESTABLISHMENT_ACK);
                return answer;
            }
            pause();
        }
    }

    private static void awaitFills(final FixpTestClient client, final String clOrdId, final int count) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (client.matching(0, m -> m.isFor(clOrdId) && "F".equals(m.get("execType"))).size() < count) {
            assertThat(System.nanoTime()).as(count + " fills of " + clOrdId).isLessThan(deadline);
            pause();
        }
    }

    private static long lastSeqNo(final FixpTestClient client) {
        return client.received().stream().filter(m -> m.kind().isApplication()).mapToLong(FixpReceived::seqNo)
                .max().orElse(0L);
    }

    private static Predicate<FixpReceived> kind(final Kind kind) {
        return m -> m.kind() == kind;
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 12);
    }

    private static void pause() {
        LockSupport.parkNanos(100_000_000L);
    }
}
