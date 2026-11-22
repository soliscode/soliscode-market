/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fixp;

import java.io.UncheckedIOException;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.fixp.FakeFixpVenue.Frame;
import com.soliscode.market.test.fixp.FixpReceived.Kind;
import com.soliscode.market.test.fixp.sbe.oe.generated.NewOrderSingleDecoder;
import com.soliscode.market.test.fixp.sbe.oe.generated.OrderCancelReplaceRequestDecoder;
import com.soliscode.market.test.fixp.sbe.oe.generated.OrderCancelRequestDecoder;
import com.soliscode.market.test.fixp.sbe.oe.generated.OrderMassCancelRequestDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.EstablishDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.FinishedReceivingDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.FinishedSendingDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.FlowType;
import com.soliscode.market.test.fixp.sbe.session.generated.NegotiateDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.RetransmitRequestDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.SequenceDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.TerminateDecoder;
import com.soliscode.market.test.fixp.sbe.session.generated.TerminationCode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [FixpTestClient] against a [FakeFixpVenue]: what it writes, read with its own generated decoders,
/// and how it decodes and numbers what the venue writes (T-0434).
@Tag("unit")
class FixpTestClientTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final Duration SHORT = Duration.ofMillis(200);
    private static final UUID ID = new UUID(0x0102030405060708L, 0x090A0B0C0D0E0F10L);

    private final FakeFixpVenue venue = new FakeFixpVenue();
    private final FixpTestClient client = new FixpTestClient("127.0.0.1", venue.port(), "C1:secret")
            .clock(() -> 123L);

    @AfterEach
    void close() {
        client.close();
        venue.close();
    }

    @Test
    void negotiatesAndEstablishesWritingThePublishedLayout() throws Exception {
        connect();
        AtomicReference<Frame> establishFrame = new AtomicReference<>();
        Thread answerer = new Thread(() -> {
            venueAnswersNegotiate();
            establishFrame.set(venue.read());
            venue.establishmentAck(ID, 1000L, 1L);
        });
        answerer.start();
        FixpReceived negotiated = client.negotiate(ID, TIMEOUT);
        assertThat(negotiated.kind()).isEqualTo(Kind.NEGOTIATION_RESPONSE);
        assertThat(negotiated.get("sessionId")).isEqualTo(ID.toString());
        assertThat(negotiated.get("serverFlow")).isEqualTo("Recoverable");
        assertThat(client.sessionId()).isEqualTo(ID);

        FixpReceived established = client.establish(1000L, 3L, TIMEOUT);
        answerer.join();
        assertThat(established.getLong("nextSeqNo")).isEqualTo(1L);
        Frame establish = establishFrame.get();
        EstablishDecoder e = new EstablishDecoder().wrap(establish.buffer(), establish.body(),
                EstablishDecoder.BLOCK_LENGTH, 0);
        assertThat(FixpFrameDecoder.uuid(establish.buffer(), establish.body())).isEqualTo(ID.toString());
        assertThat(e.timestamp()).isEqualTo(123L);
        assertThat(e.keepaliveInterval()).isEqualTo(1000L);
        assertThat(e.nextSeqNo()).isEqualTo(3L);
        byte[] credentials = new byte[e.credentialsLength()];
        e.getCredentials(credentials, 0, credentials.length);
        assertThat(new String(credentials, StandardCharsets.UTF_8)).isEqualTo("C1:secret");
        assertThat(client.nextOutSeqNo()).isEqualTo(3L);
        assertThat(client.toString()).contains("C1@127.0.0.1");
    }

    @Test
    void writesEachRequestAndNumbersItImplicitly() {
        establish(60_000L);
        FixpOrder order = FixpOrder.limit("N1", "AAPL", '1', 10, "100.5").account("ACC").timeInForce('0')
                .securityId("US0378331005", '4').stopPx("99").maxFloor(5).minQty(2).execInst("6")
                .expireDate("20261231").expireTime("20261231-10:00:00").handlInst('1');
        assertThat(client.newOrder(order)).isEqualTo(1L);
        Frame nos = venue.readSkippingSequences();
        assertThat(nos.templateId()).isEqualTo(NewOrderSingleDecoder.TEMPLATE_ID);
        NewOrderSingleDecoder n = new NewOrderSingleDecoder().wrap(nos.buffer(), nos.body(),
                NewOrderSingleDecoder.BLOCK_LENGTH, 1);
        assertThat(n.clOrdId()).isEqualTo("N1");
        assertThat(n.account()).isEqualTo("ACC");
        assertThat(n.securityId()).isEqualTo("US0378331005");
        assertThat((char) n.securityIdSource()).isEqualTo('4');
        assertThat((char) n.side()).isEqualTo('1');
        assertThat(n.price().mantissa()).isEqualTo(100_500_000_000L);
        assertThat(n.stopPx().mantissa()).isEqualTo(99_000_000_000L);
        assertThat(n.orderQty()).isEqualTo(10L);
        assertThat(n.maxFloor()).isEqualTo(5L);
        assertThat(n.minQty()).isEqualTo(2L);
        assertThat(n.execInst()).isEqualTo("6");
        assertThat(n.pegOffsetValue()).isEqualTo(NewOrderSingleDecoder.pegOffsetValueNullValue());
        assertThat(n.pegLimitPrice().mantissa()).as("null").isEqualTo(Long.MIN_VALUE);
        assertThat(n.expireTime()).isEqualTo("20261231-10:00:00");
        assertThat((char) n.handlInst()).isEqualTo('1');

        assertThat(client.replace(FixpOrder.create().clOrdId("R1").origClOrdId("N1").symbol("AAPL").side('1')
                .ordType('2').orderQty(20).price("101").expireDate("20261231"))).isEqualTo(2L);
        Frame replace = venue.readSkippingSequences();
        OrderCancelReplaceRequestDecoder r = new OrderCancelReplaceRequestDecoder().wrap(replace.buffer(),
                replace.body(), OrderCancelReplaceRequestDecoder.BLOCK_LENGTH, 1);
        assertThat(r.origClOrdId()).isEqualTo("N1");
        assertThat(r.orderId()).as("not sent").isEqualTo(OrderCancelReplaceRequestDecoder.orderIdNullValue());
        assertThat(r.stopPx().mantissa()).as("not set").isEqualTo(Long.MIN_VALUE);
        assertThat(r.minQty()).as("not set").isEqualTo(Long.MIN_VALUE);

        assertThat(client.cancel("C1", "R1", "AAPL", '1')).isEqualTo(3L);
        Frame cancel = venue.readSkippingSequences();
        OrderCancelRequestDecoder c = new OrderCancelRequestDecoder().wrap(cancel.buffer(), cancel.body(),
                OrderCancelRequestDecoder.BLOCK_LENGTH, 1);
        assertThat(c.clOrdId()).isEqualTo("C1");
        assertThat(c.origClOrdId()).isEqualTo("R1");

    }

    @Test
    void sendsASequenceGapAndAMassCancelUnderTheNewNumber() {
        establish(60_000L);
        client.sequence(10L);
        Frame sequence = venue.read();
        assertThat(sequence.templateId()).isEqualTo(SequenceDecoder.TEMPLATE_ID);
        assertThat(new SequenceDecoder().wrap(sequence.buffer(), sequence.body(), SequenceDecoder.BLOCK_LENGTH, 0)
                .nextSeqNo()).isEqualTo(10L);
        assertThat(client.massCancel("M1", '7', "")).isEqualTo(10L);
        Frame mass = venue.read();
        OrderMassCancelRequestDecoder m = new OrderMassCancelRequestDecoder().wrap(mass.buffer(), mass.body(),
                OrderMassCancelRequestDecoder.BLOCK_LENGTH, 1);
        assertThat((char) m.massCancelRequestType()).isEqualTo('7');
        assertThat(m.symbol()).isEmpty();
        assertThat(client.nextOutSeqNo()).isEqualTo(11L);
    }

    @Test
    void writesTheRecoveryAndEndingMessages() {
        establish(60_000L);
        client.newOrder(FixpOrder.limit("N1", "AAPL", '2', 1, "1"));
        venue.read();
        client.retransmitRequest(4L, 2L);
        Frame request = venue.read();
        RetransmitRequestDecoder rr = new RetransmitRequestDecoder().wrap(request.buffer(), request.body(),
                RetransmitRequestDecoder.BLOCK_LENGTH, 0);
        assertThat(rr.fromSeqNo()).isEqualTo(4L);
        assertThat(rr.count()).isEqualTo(2L);
        assertThat(rr.timestamp()).isEqualTo(123L);

        client.finishedSending();
        Frame finished = venue.read();
        assertThat(new FinishedSendingDecoder().wrap(finished.buffer(), finished.body(),
                FinishedSendingDecoder.BLOCK_LENGTH, 0).lastSeqNo()).as("the last number sent").isEqualTo(1L);
        client.finishedReceiving();
        assertThat(venue.read().templateId()).isEqualTo(FinishedReceivingDecoder.TEMPLATE_ID);
        client.terminate(TerminationCode.Finished, "bye");
        Frame terminate = venue.read();
        TerminateDecoder t = new TerminateDecoder().wrap(terminate.buffer(), terminate.body(),
                TerminateDecoder.BLOCK_LENGTH, 0);
        assertThat(t.code()).isEqualTo(TerminationCode.Finished);
        assertThat(t.reason()).isEqualTo("bye");
    }

    @Test
    void keepsTheConnectionAliveWithSequences() {
        establish(50L);
        Frame keepalive = venue.read();
        assertThat(keepalive.templateId()).isEqualTo(SequenceDecoder.TEMPLATE_ID);
        assertThat(new SequenceDecoder().wrap(keepalive.buffer(), keepalive.body(), SequenceDecoder.BLOCK_LENGTH, 0)
                .nextSeqNo()).as("the client's next number").isEqualTo(1L);
    }

    @Test
    void decodesAndNumbersTheVenuesMessages() {
        establish(60_000L);
        venue.executionReport(1L, false, "N1");
        venue.cancelReject(2L, "C1");
        venue.massCancelReport(3L, "M1");
        venue.businessReject(4L, 9L);
        venue.notApplied(2L, 3L);
        venue.retransmission(ID, 1L, 1L);
        venue.executionReport(1L, true, "N1");
        venue.sequence(6L);
        venue.executionReport(6L, false, "N2");

        FixpReceived fill = client.awaitExecutionReport("N1", 'F', TIMEOUT);
        assertThat(fill.seqNo()).isEqualTo(1L);
        assertThat(fill.possRetrans()).isFalse();
        assertThat(fill.fields()).containsEntry("price", "100.5").containsEntry("lastPx", "100.5")
                .containsEntry("lastQty", "5").containsEntry("orderId", "42").containsEntry("execId", "E1")
                .doesNotContainKeys("stopPx", "orderQty", "ordRejReason", "text", "transactTime", "timeInForce");
        assertThat(fill.getChar("ordStatus")).isEqualTo('2');
        assertThat(fill.getLong("cumQty")).isEqualTo(5L);
        assertThat(fill.isFor("N1")).isTrue();

        FixpReceived reject = client.await(m -> m.kind() == Kind.ORDER_CANCEL_REJECT, TIMEOUT);
        assertThat(reject.fields()).containsEntry("cxlRejReason", "1").containsEntry("text", "Unknown order")
                .containsEntry("orderId", "NONE");
        FixpReceived mass = client.await(m -> m.kind() == Kind.ORDER_MASS_CANCEL_REPORT, TIMEOUT);
        assertThat(mass.fields()).containsEntry("totalAffectedOrders", "2").doesNotContainKey(
                "massCancelRejectReason");
        FixpReceived business = client.await(m -> m.kind() == Kind.BUSINESS_MESSAGE_REJECT, TIMEOUT);
        assertThat(business.fields()).containsEntry("refSeqNum", "9").containsEntry("businessRejectReason", "5");
        FixpReceived notApplied = client.await(m -> m.kind() == Kind.NOT_APPLIED, TIMEOUT);
        assertThat(notApplied.seqNo()).as("an application message, numbered").isEqualTo(5L);
        assertThat(notApplied.getLong("count")).isEqualTo(3L);

        FixpReceived resent = client.await(m -> m.isFor("N1") && m.possRetrans(), TIMEOUT);
        assertThat(resent.seqNo()).isEqualTo(1L);
        assertThat(client.awaitExecutionReport("N2", 'F', TIMEOUT).seqNo()).isEqualTo(6L);
        assertThat(client.errors()).isEmpty();
        assertThat(client.received()).hasSize(11);
    }

    @Test
    void listsEachNumberingError() {
        establish(60_000L);
        venue.executionReport(2L, false, "N1");
        venue.executionReport(2L, true, "N2");
        client.awaitExecutionReport("N2", 'F', TIMEOUT);
        assertThat(client.errors()).containsExactly("EXECUTION_REPORT numbered 2, counted 1",
                "EXECUTION_REPORT 2 possRetrans true outside a retransmission");
        FixpTestClient.Cleared cleared = client.clearReceived();
        assertThat(cleared.errors()).as("the errors forgotten").hasSize(2);
        assertThat(cleared.received()).as("the messages forgotten, in order").extracting(FixpReceived::kind)
                .containsExactly(Kind.NEGOTIATION_RESPONSE, Kind.ESTABLISHMENT_ACK, Kind.EXECUTION_REPORT,
                        Kind.EXECUTION_REPORT);
        assertThat(client.errors()).isEmpty();
        assertThat(client.received()).isEmpty();
    }

    @Test
    void listsAReportWithoutANumber() {
        establish(60_000L);
        venue.executionReport(0L, false, "N1");
        client.awaitExecutionReport("N1", 'F', TIMEOUT);
        assertThat(client.errors()).containsExactly("EXECUTION_REPORT numbered 0, counted 1");
    }

    @Test
    void listsAFrameItCannotDecodeAndEndsTheConnection() {
        establish(60_000L);
        venue.terminateWithCode(ID, (byte) 9);
        assertThat(client.awaitDisconnected(TIMEOUT)).isTrue();
        assertThat(client.errors()).singleElement().asString().startsWith("frame not read: ");
    }

    @Test
    void endsTheConnectionOnAnotherEncodingType() {
        establish(60_000L);
        venue.otherEncoding();
        assertThat(client.awaitDisconnected(TIMEOUT)).isTrue();
        assertThat(client.errors()).singleElement().asString().contains("encoding type 0x5be0");
        assertThat(client.matching(0, m -> m.kind() == Kind.SEQUENCE)).as("not decoded").isEmpty();
    }

    @Test
    void endsTheConnectionOnAMessageOverrunningItsFrame() {
        establish(60_000L);
        venue.truncatedExecutionReport("N1");
        venue.executionReport(2L, false, "N2");
        assertThat(client.awaitDisconnected(TIMEOUT)).isTrue();
        assertThat(client.errors()).singleElement().asString().startsWith("frame not read: ");
        assertThat(client.matching(0, m -> m.kind() == Kind.EXECUTION_REPORT)).as("neither read").isEmpty();
    }

    @Test
    void aRefusedEstablishLeavesTheSessionAndNumberingAsTheyWere() {
        establish(60_000L);
        client.newOrder(FixpOrder.limit("N1", "AAPL", '1', 1, "1"));
        venue.read();
        Thread refuser = new Thread(() -> {
            venue.readSkippingSequences();
            venue.establishmentReject(ID, "Session established");
        });
        refuser.start();
        UUID other = UUID.randomUUID();
        assertThat(client.establish(other, 1000L, 7L, TIMEOUT).kind()).isEqualTo(Kind.ESTABLISHMENT_REJECT);
        assertThat(client.nextOutSeqNo()).as("the established connection's").isEqualTo(2L);
        assertThat(client.sessionId()).as("the established session's").isEqualTo(ID);
        assertThat(client.newOrder(FixpOrder.limit("N2", "AAPL", '1', 1, "1"))).isEqualTo(2L);
        venue.readSkippingSequences();
        client.finishedReceiving();
        Frame finished = venue.readSkippingSequences();
        assertThat(FixpFrameDecoder.uuid(finished.buffer(), finished.body())).isEqualTo(ID.toString());
    }

    @Test
    void decodesTheRefusalsAndTheEnding() {
        establish(60_000L);
        venue.negotiationReject(ID, "Session established");
        venue.establishmentReject(ID, "Session established");
        venue.retransmitReject(ID, "Not retained");
        venue.finishedReceiving(ID);
        venue.finishedSending(ID, 7L);
        venue.bare(FixpFrameDecoder.SESSION_SCHEMA_ID, 19);
        venue.bare(FixpFrameDecoder.APPLICATION_SCHEMA_ID, 99);
        venue.bare(7, 1);
        venue.terminate(ID, "Finished");

        assertThat(client.await(m -> m.kind() == Kind.NEGOTIATION_REJECT, TIMEOUT).fields())
                .containsEntry("code", "Credentials").containsEntry("reason", "Session established");
        assertThat(client.await(m -> m.kind() == Kind.ESTABLISHMENT_REJECT, TIMEOUT).get("code"))
                .isEqualTo("AlreadyEstablished");
        assertThat(client.await(m -> m.kind() == Kind.RETRANSMIT_REJECT, TIMEOUT).get("code"))
                .isEqualTo("OutOfRange");
        assertThat(client.await(m -> m.kind() == Kind.FINISHED_RECEIVING, TIMEOUT).get("sessionId"))
                .isEqualTo(ID.toString());
        assertThat(client.await(m -> m.kind() == Kind.FINISHED_SENDING, TIMEOUT).getLong("lastSeqNo"))
                .isEqualTo(7L);
        assertThat(client.matching(0, m -> m.kind() == Kind.OTHER)).extracting(m -> m.get("schemaId"))
                .containsExactly("2748", "300", "7");
        assertThat(client.await(m -> m.kind() == Kind.TERMINATE, TIMEOUT).get("reason")).isEqualTo("Finished");
        assertThat(client.awaitDisconnected(SHORT)).as("the client leaves the closing to the venue").isFalse();
        venue.closeConnection();
        assertThat(client.awaitDisconnected(TIMEOUT)).as("the venue's close ends it").isTrue();
        assertThat(client.isConnected()).isFalse();
    }

    @Test
    void endsTheConnectionOnAFrameOfABadLength() {
        establish(60_000L);
        venue.badLength();
        assertThat(client.awaitDisconnected(TIMEOUT)).isTrue();
    }

    @Test
    void waitsAndWatches() {
        establish(60_000L);
        int mark = client.mark();
        assertThat(client.noneFrom(mark, m -> true, SHORT)).isTrue();
        assertThatThrownBy(() -> client.awaitFrom(mark, m -> true, SHORT)).isInstanceOf(AssertionError.class)
                .hasMessageContaining("nothing matching");
        venue.sequence(1L);
        assertThat(client.noneFrom(mark, m -> m.kind() == Kind.SEQUENCE, TIMEOUT)).isFalse();
        assertThat(client.matching(mark + 5, m -> true)).isEmpty();
        assertThat(client.awaitDisconnected(SHORT)).as("still connected").isFalse();
    }

    @Test
    void aReceivedMessageRefusesAFieldItLacks() {
        FixpReceived m = new FixpReceived(Kind.SEQUENCE, 0L, false, Map.of("nextSeqNo", "3"), 0L);
        assertThat(m.getLong("nextSeqNo")).isEqualTo(3L);
        assertThat(m.get("clOrdId")).isNull();
        assertThat(m.isFor("X")).isFalse();
        assertThatThrownBy(() -> m.require("clOrdId")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("has no clOrdId");
        assertThat(Kind.SEQUENCE.isApplication()).isFalse();
        assertThat(Kind.NOT_APPLIED.isApplication()).isTrue();
    }

    @Test
    void anOrderPriceIsAnExactMantissa() {
        assertThat(FixpOrder.mantissa("0.000000001")).isEqualTo(1L);
        assertThat(FixpOrder.mantissa("-2.5")).isEqualTo(-2_500_000_000L);
        assertThatThrownBy(() -> FixpOrder.mantissa("0.0000000001")).isInstanceOf(ArithmeticException.class);
        assertThat(FixpOrder.create().clOrdId("A").clOrdId()).isEqualTo("A");
        assertThat(FixpFrameDecoder.price(-2_500_000_000L)).isEqualTo("-2.5");
    }

    @Test
    void refusesWhatItCannotDo() {
        assertThatThrownBy(() -> client.sequence(1L)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not connected");
        connect();
        assertThatThrownBy(client::connect).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already connected");
        assertThatThrownBy(() -> client.retransmitRequest(1L, 1L)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no session negotiated");
        client.disconnect();
        assertThat(client.awaitDisconnected(TIMEOUT)).isTrue();
        venue.close();
        assertThatThrownBy(client::connect).isInstanceOf(UncheckedIOException.class);
    }

    @Test
    void negotiateAndEstablishThrowsOnARefusal() {
        connect();
        Thread refuser = new Thread(() -> {
            venue.read();
            venue.negotiationReject(ID, "Authentication failed");
        });
        refuser.start();
        assertThatThrownBy(() -> client.negotiateAndEstablish(TIMEOUT)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Negotiate refused");
        assertThat(client.sessionId()).as("a refused Negotiate takes no id").isNull();
    }

    @Test
    void negotiateAndEstablishThrowsOnAnEstablishRefusal() {
        connect();
        Thread refuser = new Thread(() -> {
            Frame negotiate = venue.read();
            UUID id = UUID.fromString(FixpFrameDecoder.uuid(negotiate.buffer(), negotiate.body()));
            venue.negotiationResponse(id);
            venue.read();
            venue.establishmentReject(id, "Session established");
        });
        refuser.start();
        assertThatThrownBy(() -> client.negotiateAndEstablish(TIMEOUT)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Establish refused");
    }

    @Test
    void negotiateAndEstablishNumbersFromOne() {
        connect();
        Thread answerer = new Thread(() -> {
            Frame negotiate = venue.read();
            UUID id = UUID.fromString(FixpFrameDecoder.uuid(negotiate.buffer(), negotiate.body()));
            venue.negotiationResponse(id);
            venue.read();
            venue.establishmentAck(id, FixpTestClient.DEFAULT_KEEPALIVE_MILLIS, 1L);
        });
        answerer.start();
        assertThat(client.negotiateAndEstablish(TIMEOUT).kind()).isEqualTo(Kind.ESTABLISHMENT_ACK);
        assertThat(client.nextOutSeqNo()).isEqualTo(1L);
        assertThatThrownBy(() -> client.establish(ID, 1000L, 4L, SHORT))
                .as("a re-Establish answered by nothing").isInstanceOf(AssertionError.class);
        assertThat(client.nextOutSeqNo()).as("unanswered, the numbering as it was").isEqualTo(1L);
    }

    // ---------------------------------------------------------------- helpers

    private void connect() {
        client.connect();
        venue.accept();
    }

    private void establish(final long keepalive) {
        connect();
        Thread answerer = new Thread(() -> {
            venueAnswersNegotiate();
            venue.read();
            venue.establishmentAck(ID, keepalive, 1L);
        });
        answerer.start();
        client.negotiate(ID, TIMEOUT);
        assertThat(client.establish(keepalive, 1L, TIMEOUT).kind()).isEqualTo(Kind.ESTABLISHMENT_ACK);
        try {
            answerer.join();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void venueAnswersNegotiate() {
        Frame negotiate = venue.read();
        NegotiateDecoder n = new NegotiateDecoder().wrap(negotiate.buffer(), negotiate.body(),
                NegotiateDecoder.BLOCK_LENGTH, 0);
        assertThat(n.clientFlow()).isEqualTo(FlowType.Idempotent);
        assertThat(n.timestamp()).isEqualTo(123L);
        byte[] credentials = new byte[n.credentialsLength()];
        n.getCredentials(credentials, 0, credentials.length);
        assertThat(new String(credentials, StandardCharsets.UTF_8)).isEqualTo("C1:secret");
        assertThat(negotiate.buffer().getLong(negotiate.body(), ByteOrder.BIG_ENDIAN))
                .isEqualTo(ID.getMostSignificantBits());
        venue.negotiationResponse(ID);
    }
}
