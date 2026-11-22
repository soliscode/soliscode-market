/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.time.Duration;
import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.fixp.FixpSessionState.Status;
import com.soliscode.market.session.fixp.TestClient.Frame;
import com.soliscode.market.session.fixp.sbe.session.generated.FinishedReceivingDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.FlowType;
import com.soliscode.market.session.fixp.sbe.session.generated.MessageHeaderDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.NotAppliedDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.RestransmitRejectDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.RetransmissionDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.RetransmitRejectCode;
import com.soliscode.market.session.fixp.sbe.session.generated.SequenceDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.TerminateDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.TerminationCode;
import com.soliscode.market.session.fixp.sbe.session.generated.TopicDecoder;

import static com.soliscode.market.session.fixp.FixpFixture.CLIENT;
import static com.soliscode.market.session.fixp.FixpFixture.HIGH;
import static com.soliscode.market.session.fixp.FixpFixture.KEEPALIVE_MILLIS;
import static com.soliscode.market.session.fixp.FixpFixture.LOW;
import static com.soliscode.market.session.fixp.FixpFixture.TIMESTAMP;
import static com.soliscode.market.session.fixp.FixpFixture.marker;
import static org.assertj.core.api.Assertions.assertThat;

/// Feature 042 design §3.1 to §3.6, §9: a connection's state machine after the handshake. Framing
/// and its refusals, the inbound sequencing table (SEQ), the outbound cursor and retransmission
/// (RTX), keepalive and the timeouts on a fake clock, supersession, the graceful finish, recovery
/// after a reconnect.
@Tag("unit")
class FixpConnectionTest {

    private FixpFixture fixture = new FixpFixture();

    @AfterEach
    void close() {
        fixture.close();
    }

    private static void assertTerminated(final TestClient client, final TerminationCode code, final String reason) {
        TerminateDecoder terminate = client.terminateMessage();
        assertThat(terminate.code()).isEqualTo(code);
        assertThat(terminate.reason()).isEqualTo(reason);
    }

    private void assertClosed(final TestClient client) {
        fixture.poll();
        assertThat(client.channel().isOpen()).isFalse();
    }

    private FixpSessionState state() {
        return fixture.session(CLIENT).state();
    }

    // --- framing (FXS-2, FXS-3, APP-5, design §9) ---

    @Test
    @DisplayName("FXS-2: another encoding type or a frame too long closes the connection without a reply")
    void invalidFrame() {
        TestClient client = fixture.connect();
        client.bytes(new byte[] {0, 0, 0, 20, (byte) 0x5B, (byte) 0xE0});
        fixture.poll();
        assertThat(client.channel().isOpen()).isFalse();
        assertThat(client.channel().writtenLength()).isZero();

        TestClient longFrame = fixture.connect();
        longFrame.bytes(new byte[] {0, 0, 0x7F, 0, (byte) 0xEB, 0x50});
        fixture.poll();
        assertThat(longFrame.channel().isOpen()).isFalse();
    }

    @Test
    @DisplayName("a frame is taken however the bytes arrive: half now, half on the next poll")
    void partialFrame() {
        TestClient encoder = new TestClient(new FakeChannel());
        encoder.negotiate(HIGH, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
        UnsafeBuffer bytes = new UnsafeBuffer(encoder.channel().takeDelivered());
        TestClient client = fixture.connect();
        client.channel().deliver(bytes, 0, 20);
        fixture.poll();
        assertThat(client.channel().writtenLength()).isZero();
        client.channel().deliver(bytes, 20, bytes.capacity() - 20);
        fixture.poll();
        client.negotiationResponse();
    }

    @Test
    @DisplayName("FXS-3: a first message other than Negotiate or Establish: Terminate, Not negotiated")
    void notNegotiated() {
        TestClient client = fixture.connect();
        client.sequence(1);
        fixture.poll();
        assertTerminated(client, TerminationCode.UnspecifiedError, FixpConnection.NOT_NEGOTIATED);
        assertClosed(client);

        TestClient application = fixture.connect();
        application.application(1);
        fixture.poll();
        assertTerminated(application, TerminationCode.UnspecifiedError, FixpConnection.NOT_NEGOTIATED);
    }

    @Test
    @DisplayName("APP-6: an application message after Negotiate but before Establish: Terminate, Not established")
    void notEstablished() {
        TestClient client = fixture.connect();
        client.negotiate(HIGH, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
        client.application(1);
        client.retransmitRequest(HIGH, LOW, TIMESTAMP, 1, 1);
        fixture.poll();
        client.negotiationResponse();
        assertTerminated(client, TerminationCode.UnspecifiedError, FixpConnection.NOT_ESTABLISHED);
        assertThat(client.next()).isNull();
    }

    @Test
    @DisplayName("each session message before Establish ends the connection: Not established")
    void sessionMessagesBeforeEstablish() {
        for (int i = 0; i < 3; i++) {
            TestClient client = fixture.connect();
            client.negotiate(HIGH + i, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
            switch (i) {
                case 0 -> client.finishedSending(HIGH, LOW, 0);
                case 1 -> client.finishedReceiving(HIGH, LOW);
                default -> client.retransmitRequest(HIGH, LOW, TIMESTAMP, 1, 1);
            }
            fixture.poll();
            client.negotiationResponse();
            assertTerminated(client, TerminationCode.UnspecifiedError, FixpConnection.NOT_ESTABLISHED);
            assertClosed(client);
        }
    }

    @Test
    @DisplayName("design §9: unknown schema, bad block length, truncated message, unexpected template: Decoding error")
    void decodingErrors() {
        assertDecodingError(c -> c.raw(77, 1, 8, 8), FixpConnection.UNKNOWN_SCHEMA);
        assertDecodingError(c -> c.raw(MessageHeaderDecoder.SCHEMA_ID, SequenceDecoder.TEMPLATE_ID, 4, 4),
                FixpConnection.BAD_BLOCK_LENGTH);
        assertDecodingError(c -> c.raw(MessageHeaderDecoder.SCHEMA_ID, SequenceDecoder.TEMPLATE_ID, 16, 8),
                FixpConnection.TRUNCATED);
        assertDecodingError(c -> c.raw(MessageHeaderDecoder.SCHEMA_ID, TopicDecoder.TEMPLATE_ID, 24, 24),
                FixpConnection.UNKNOWN_TEMPLATE);
        assertDecodingError(c -> c.raw(MessageHeaderDecoder.SCHEMA_ID,
                com.soliscode.market.session.fixp.sbe.session.generated.NegotiateDecoder.TEMPLATE_ID,
                com.soliscode.market.session.fixp.sbe.session.generated.NegotiateDecoder.BLOCK_LENGTH,
                com.soliscode.market.session.fixp.sbe.session.generated.NegotiateDecoder.BLOCK_LENGTH),
                FixpConnection.TRUNCATED);
        assertDecodingError(c -> c.raw(MessageHeaderDecoder.SCHEMA_ID,
                com.soliscode.market.session.fixp.sbe.session.generated.EstablishDecoder.TEMPLATE_ID,
                com.soliscode.market.session.fixp.sbe.session.generated.EstablishDecoder.BLOCK_LENGTH,
                com.soliscode.market.session.fixp.sbe.session.generated.EstablishDecoder.BLOCK_LENGTH),
                FixpConnection.TRUNCATED);
    }

    private void assertDecodingError(final java.util.function.Consumer<TestClient> send, final String reason) {
        TestClient client = fixture.connect();
        send.accept(client);
        fixture.poll();
        assertTerminated(client, TerminationCode.UnspecifiedError, reason);
        assertClosed(client);
    }

    @Test
    @DisplayName("a bad NextSeqNo on a Sequence (0) ends the connection")
    void badSequence() {
        TestClient client = fixture.established();
        client.sequence(0);
        fixture.poll();
        assertTerminated(client, TerminationCode.UnspecifiedError, FixpConnection.BAD_SEQ_NO);
    }

    @Test
    @DisplayName("a client's UnsequencedHeartbeat counts as heard and gets no answer")
    void unsequencedHeartbeat() {
        TestClient client = fixture.established();
        fixture.advance(Duration.ofMillis(KEEPALIVE_MILLIS * 3 / 2));
        client.raw(MessageHeaderDecoder.SCHEMA_ID,
                com.soliscode.market.session.fixp.sbe.session.generated.UnsequencedHeartbeatDecoder.TEMPLATE_ID, 0,
                0);
        fixture.poll();
        fixture.advance(Duration.ofMillis(KEEPALIVE_MILLIS));
        fixture.poll();
        assertThat(client.channel().isOpen()).isTrue();
    }

    // --- inbound sequencing (SEQ, design §3.3) ---

    @Test
    @DisplayName("SEQ-1: application messages take 1, 2, 3; each answered (until T-0433) with a BusinessMessageReject")
    void numbered() {
        TestClient client = fixture.established();
        client.application(1);
        client.application(2);
        client.application(4);
        fixture.poll();

        for (int seqNo = 1; seqNo <= 3; seqNo++) {
            Frame reject = client.application();
            assertThat(reject.templateId()).isEqualTo(UnsupportedMessageReject.TEMPLATE_ID);
            assertThat(reject.seqNum()).isEqualTo(seqNo);
            assertThat(reject.refSeqNum()).isEqualTo(seqNo);
            assertThat(reject.possRetrans()).isFalse();
        }
        assertThat(state().highestAccepted()).isEqualTo(3);
        assertThat(state().nextExpected()).isEqualTo(4);
    }

    @Test
    @DisplayName("SEQ-2: a Sequence above the next number is a gap: NotApplied(from, count), then numbering from it")
    void gapBySequence() {
        TestClient client = fixture.established();
        client.application(1);
        client.sequence(5);
        client.application(1);
        fixture.poll();

        assertThat(client.application().refSeqNum()).isEqualTo(1);
        NotAppliedDecoder notApplied = client.notApplied();
        assertThat(notApplied.fromSeqNo()).isEqualTo(2);
        assertThat(notApplied.count()).isEqualTo(3);
        Frame next = client.application();
        assertThat(next.refSeqNum()).isEqualTo(5);
        assertThat(next.seqNum()).as("NotApplied took number 2").isEqualTo(3);
        assertThat(state().highestAccepted()).isEqualTo(5);
    }

    @Test
    @DisplayName("SEQ-2: NotApplied takes an outbound number; retransmitted, it is the stored bytes, unmarked")
    void notAppliedNumbered() {
        TestClient client = fixture.established();
        fixture.report(CLIENT, 1);
        client.sequence(4);
        fixture.poll();
        assertThat(client.application().seqNum()).isEqualTo(1);
        Frame live = client.expect(NotAppliedDecoder.TEMPLATE_ID);
        byte[] stored = new byte[live.length()];
        live.buffer().getBytes(live.offset(), stored);

        client.retransmitRequest(HIGH, LOW, TIMESTAMP, 1, 2);
        fixture.poll();
        client.retransmission();
        assertThat(client.application().possRetrans()).isTrue();
        Frame again = client.expect(NotAppliedDecoder.TEMPLATE_ID);
        byte[] resent = new byte[again.length()];
        again.buffer().getBytes(again.offset(), resent);
        assertThat(resent).isEqualTo(stored);
        assertThat(client.sequenceMessage().nextSeqNo()).isEqualTo(3);
    }

    @Test
    @DisplayName("design §3.1: retransmitted messages count as written: a later supersession does not carry them")
    void retransmittedNotCarried() {
        TestClient client = fixture.established();
        fixture.report(CLIENT, 1);
        fixture.poll();
        client.drain();
        client.channel().endOfStream();
        fixture.poll();
        fixture.report(CLIENT, 2);
        fixture.report(CLIENT, 3);

        TestClient back = fixture.reestablished(1);
        back.retransmitRequest(HIGH, LOW, TIMESTAMP, 2, 2);
        fixture.poll();
        back.channel().endOfStream();
        fixture.poll();
        assertThat(fixture.store(CLIENT).highestWritten()).isEqualTo(3);

        TestClient renewed = fixture.connect();
        renewed.negotiate(HIGH + 1, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
        renewed.establish(HIGH + 1, LOW, TIMESTAMP, KEEPALIVE_MILLIS, 1, CLIENT);
        fixture.poll();
        renewed.negotiationResponse();
        assertThat(renewed.establishmentAck().nextSeqNo()).isEqualTo(1);
    }

    @Test
    @DisplayName("a Terminate code byte the schema does not have is a Terminate; nothing throws")
    void unknownTerminateCode() {
        TestClient client = fixture.established();
        client.terminateCode((short) 9);
        fixture.poll();
        assertTerminated(client, TerminationCode.Finished, FixpConnection.FINISHED);
        assertThat(client.channel().isOpen()).isFalse();
    }

    @Test
    @DisplayName("FXS-3: an UnsequencedHeartbeat as the first message: Terminate, Not negotiated")
    void heartbeatFirst() {
        TestClient client = fixture.connect();
        client.raw(MessageHeaderDecoder.SCHEMA_ID,
                com.soliscode.market.session.fixp.sbe.session.generated.UnsequencedHeartbeatDecoder.TEMPLATE_ID, 0,
                0);
        fixture.poll();
        assertTerminated(client, TerminationCode.UnspecifiedError, FixpConnection.NOT_NEGOTIATED);
    }

    @Test
    @DisplayName("design §3.1: an unwritten NotApplied answers the old session's numbers and is not carried over")
    void notAppliedNotCarried() {
        TestClient client = fixture.established();
        client.channel().writeBudget(0);
        fixture.report(CLIENT, 1);
        client.sequence(4);
        fixture.report(CLIENT, 2);
        fixture.poll();
        client.channel().failing();
        fixture.poll();

        TestClient renewed = fixture.connect();
        renewed.negotiate(HIGH + 1, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
        renewed.establish(HIGH + 1, LOW, TIMESTAMP, KEEPALIVE_MILLIS, 1, CLIENT);
        fixture.poll();
        renewed.negotiationResponse();
        assertThat(renewed.establishmentAck().nextSeqNo()).isEqualTo(3);
        renewed.retransmitRequest(HIGH + 1, LOW, TIMESTAMP, 1, 2);
        fixture.poll();
        renewed.retransmission();
        assertThat(marker(renewed.application())).isEqualTo(1);
        assertThat(marker(renewed.application())).isEqualTo(2);
    }

    @Test
    @DisplayName("SEQ-3: a client rewinding resends; what it sends at or below the highest accepted is dropped")
    void duplicatesDropped() {
        TestClient client = fixture.established();
        client.application(1);
        client.application(1);
        client.application(1);
        fixture.poll();
        client.drain();

        client.sequence(2);
        client.application(1);
        client.application(1);
        client.application(1);
        fixture.poll();

        assertThat(client.application().refSeqNum()).isEqualTo(4);
        assertThat(client.next()).isNull();
        assertThat(state().highestAccepted()).isEqualTo(4);
    }

    @Test
    @DisplayName("a Sequence rewinding below the highest accepted, then above it, is a gap only above it")
    void gapAfterRewind() {
        TestClient client = fixture.established();
        for (int i = 0; i < 4; i++) {
            client.application(1);
        }
        fixture.poll();
        client.drain();

        client.sequence(2);
        client.sequence(7);
        fixture.poll();
        NotAppliedDecoder notApplied = client.notApplied();
        assertThat(notApplied.fromSeqNo()).isEqualTo(5);
        assertThat(notApplied.count()).isEqualTo(2);
    }

    @Test
    @DisplayName("SEQ-2, SEQ-3: Establish's NextSeqNo above the next is a gap; at or below it a rewind")
    void establishNextSeqNo() {
        TestClient client = fixture.established();
        client.application(1);
        client.application(1);
        fixture.poll();
        client.terminate(HIGH, LOW);
        fixture.poll();

        TestClient gap = fixture.reestablished(6);
        gap.establishmentAck();
        NotAppliedDecoder notApplied = gap.notApplied();
        assertThat(notApplied.fromSeqNo()).isEqualTo(3);
        assertThat(notApplied.count()).isEqualTo(3);
        assertThat(state().nextExpected()).isEqualTo(6);
        gap.terminate(HIGH, LOW);
        fixture.poll();

        TestClient rewind = fixture.reestablished(1);
        rewind.establishmentAck();
        assertThat(rewind.next()).isNull();
        rewind.application(1);
        rewind.application(1);
        fixture.poll();
        assertThat(rewind.next()).isNull();
        assertThat(state().nextExpected()).isEqualTo(3);
    }

    @Test
    @DisplayName("an Establish with no NextSeqNo continues from the highest accepted")
    void establishWithoutNextSeqNo() {
        TestClient client = fixture.established();
        client.application(1);
        fixture.poll();
        client.terminate(HIGH, LOW);
        fixture.poll();

        TestClient again = fixture.reestablished(SequenceDecoder.nextSeqNoNullValue());
        again.establishmentAck();
        assertThat(again.next()).isNull();
        assertThat(state().nextExpected()).isEqualTo(2);
    }

    // --- the outbound cursor (RTX-1, RTX-4, design §3.4) ---

    @Test
    @DisplayName("RTX-1: reports stored while established are written in number order, each once")
    void liveInOrder() {
        TestClient client = fixture.established();
        fixture.report(CLIENT, 101);
        fixture.report(CLIENT, 102);
        fixture.poll();
        fixture.report(CLIENT, 103);
        fixture.poll();

        for (int seqNo = 1; seqNo <= 3; seqNo++) {
            Frame report = client.application();
            assertThat(report.seqNum()).isEqualTo(seqNo);
            assertThat(marker(report)).isEqualTo(100 + seqNo);
        }
        assertThat(client.next()).isNull();
        assertThat(fixture.store(CLIENT).highestWritten()).isEqualTo(3);
    }

    @Test
    @DisplayName("a socket that takes part of a message leaves the cursor behind: nothing skipped, nothing twice")
    void partialWrites() {
        TestClient client = fixture.established();
        client.channel().writeBudget(FixpFixture.REPORT_LENGTH + 5);
        for (int i = 1; i <= 4; i++) {
            fixture.report(CLIENT, i);
        }
        fixture.poll();
        assertThat(client.application().seqNum()).isEqualTo(1);
        assertThat(client.next()).isNull();
        assertThat(fixture.store(CLIENT).highestWritten()).as("marked once its last byte went").isEqualTo(1);

        client.channel().writeBudget(Long.MAX_VALUE);
        fixture.poll();
        for (int seqNo = 2; seqNo <= 4; seqNo++) {
            assertThat(client.application().seqNum()).isEqualTo(seqNo);
        }
        assertThat(client.next()).isNull();
    }

    @Test
    @DisplayName("RTX-4: reports stored offline are kept; EstablishmentAck gives the next number, not resending them")
    void offline() {
        assertThat(fixture.report(CLIENT, 1)).isEqualTo(FixpSession.NOT_APPENDED);
        TestClient client = fixture.established();
        fixture.report(CLIENT, 1);
        fixture.poll();
        client.application();
        client.terminate(HIGH, LOW);
        fixture.poll();

        fixture.report(CLIENT, 2);
        fixture.report(CLIENT, 3);
        TestClient again = fixture.reestablished(1);
        assertThat(again.establishmentAck().nextSeqNo()).isEqualTo(4);
        fixture.poll();
        assertThat(again.next()).isNull();
    }

    @Test
    @DisplayName("design §3.4: a backlog over the slow-consumer bytes for the slow-consumer time ends the connection")
    void slowConsumer() {
        TestClient client = fixture.established();
        client.channel().writeBudget(0);
        for (int i = 0; i < 3; i++) {
            fixture.bigReport(CLIENT, i);
        }
        fixture.poll();
        fixture.advance(Duration.ofMillis(500));
        client.sequence(1);
        fixture.poll();
        assertThat(client.channel().isOpen()).isTrue();

        fixture.advance(Duration.ofMillis(600));
        client.sequence(1);
        fixture.poll();
        assertThat(client.channel().isOpen()).as("Terminate queued, waiting for the socket").isTrue();
        client.channel().writeBudget(Long.MAX_VALUE);
        fixture.poll();
        assertThat(client.channel().isOpen()).isFalse();
        List<Frame> frames = client.drain();
        Frame last = frames.get(frames.size() - 1);
        assertThat(new TerminateDecoder().wrap(last.buffer(), last.body(), last.blockLength(), last.version())
                .reason()).isEqualTo(FixpConnection.SLOW_CONSUMER);
        assertThat(fixture.events).containsExactly("established " + CLIENT, "disconnected " + CLIENT);
    }

    @Test
    @DisplayName("Codex P1: a retransmission of 3 alone leaves 2, never sent, to be carried over")
    void gapLeftUnwritten() {
        TestClient client = fixture.established();
        fixture.report(CLIENT, 1);
        fixture.poll();
        client.drain();
        client.channel().endOfStream();
        fixture.poll();
        fixture.report(CLIENT, 2);
        fixture.report(CLIENT, 3);

        TestClient back = fixture.reestablished(1);
        assertThat(back.establishmentAck().nextSeqNo()).isEqualTo(4);
        back.retransmitRequest(HIGH, LOW, TIMESTAMP, 3, 1);
        fixture.report(CLIENT, 4);
        fixture.poll();
        fixture.poll();
        back.channel().endOfStream();
        fixture.poll();
        assertThat(fixture.store(CLIENT).highestWritten()).isEqualTo(1);
        assertThat(fixture.store(CLIENT).isWritten(2)).isFalse();

        TestClient renewed = fixture.connect();
        renewed.negotiate(HIGH + 1, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
        renewed.establish(HIGH + 1, LOW, TIMESTAMP, KEEPALIVE_MILLIS, 1, CLIENT);
        fixture.poll();
        renewed.negotiationResponse();
        assertThat(renewed.establishmentAck().nextSeqNo()).as("only 2 carried").isEqualTo(2);
        renewed.retransmitRequest(HIGH + 1, LOW, TIMESTAMP, 1, 1);
        fixture.poll();
        renewed.retransmission();
        assertThat(marker(renewed.application())).isEqualTo(2);
    }

    @Test
    @DisplayName("Codex P2: a live message copied but not yet written cannot be asked for: OutOfRange")
    void retransmitUnsentLive() {
        TestClient client = fixture.established();
        client.channel().writeBudget(FixpFixture.REPORT_LENGTH);
        fixture.report(CLIENT, 1);
        fixture.report(CLIENT, 2);
        fixture.poll();
        client.retransmitRequest(HIGH, LOW, TIMESTAMP, 2, 1);
        client.channel().writeBudget(0);
        fixture.poll();
        client.channel().writeBudget(Long.MAX_VALUE);
        fixture.poll();
        client.application();
        client.application();
        RestransmitRejectDecoder reject = client.retransmitReject();
        assertThat(reject.code()).isEqualTo(RetransmitRejectCode.OutOfRange);

        client.retransmitRequest(HIGH, LOW, TIMESTAMP, 2, 1);
        fixture.poll();
        assertThat(client.retransmission().nextSeqNo()).isEqualTo(2);
    }

    @Test
    @DisplayName("a backlog that falls back under the limit starts the slow-consumer time again")
    void slowConsumerRecovers() {
        TestClient client = fixture.established();
        client.channel().writeBudget(0);
        for (int i = 0; i < 3; i++) {
            fixture.bigReport(CLIENT, i);
        }
        fixture.poll();
        fixture.advance(Duration.ofMillis(900));
        client.channel().writeBudget(Long.MAX_VALUE);
        client.sequence(1);
        fixture.poll();
        fixture.poll();
        fixture.poll();
        client.channel().writeBudget(0);
        for (int i = 0; i < 3; i++) {
            fixture.bigReport(CLIENT, i);
        }
        fixture.advance(Duration.ofMillis(200));
        client.sequence(1);
        fixture.poll();
        fixture.advance(Duration.ofMillis(200));
        client.sequence(1);
        fixture.poll();
        assertThat(client.channel().isOpen()).isTrue();
    }

    @Test
    @DisplayName("design §9: a store write that fails ends the connection: Terminate, Store write failed")
    void storeFailure() {
        TestClient client = fixture.established();
        org.agrona.concurrent.UnsafeBuffer tooLong = new org.agrona.concurrent.UnsafeBuffer(
                new byte[(int) RingFixpMessageStore.MIN_DATA_CAPACITY + 64]);
        assertThat(fixture.session(CLIENT).append(tooLong, 0, tooLong.capacity(), -1, -1))
                .isEqualTo(FixpSession.NOT_APPENDED);
        assertThat(fixture.session(CLIENT).storeFailed()).isTrue();
        fixture.poll();
        assertTerminated(client, TerminationCode.UnspecifiedError, FixpConnection.STORE_WRITE_FAILED);
    }

    @Test
    @DisplayName("design §9: after a store failure ends a connection, the next Establish is taken")
    void storeFailureCleared() {
        TestClient client = fixture.established();
        UnsafeBuffer tooLong = new UnsafeBuffer(new byte[FixpSettings.MAX_FRAME_BYTES + 1]);
        fixture.session(CLIENT).append(tooLong, 0, tooLong.capacity(), -1, -1);
        fixture.poll();
        assertTerminated(client, TerminationCode.UnspecifiedError, FixpConnection.STORE_WRITE_FAILED);
        fixture.poll();

        TestClient again = fixture.reestablished(1);
        again.establishmentAck();
        fixture.poll();
        assertThat(again.next()).isNull();
        assertThat(again.channel().isOpen()).isTrue();
    }

    @Test
    @DisplayName("a report evicted before the live cursor wrote it ends the connection as a slow consumer")
    void liveEvicted() {
        TestClient client = fixture.established();
        for (int i = 0; i < 9; i++) {
            fixture.report(CLIENT, i);
        }
        fixture.poll();
        assertTerminated(client, TerminationCode.UnspecifiedError, FixpConnection.SLOW_CONSUMER);
    }

    @Test
    @DisplayName("a closing connection whose Terminate the socket will not take is closed after the linger")
    void linger() {
        TestClient client = fixture.established();
        client.channel().writeBudget(0);
        client.terminate(HIGH, LOW);
        fixture.poll();
        fixture.advance(Duration.ofNanos(FixpConnection.CLOSE_LINGER_NANOS - 1));
        fixture.poll();
        assertThat(client.channel().isOpen()).isTrue();
        fixture.advance(Duration.ofNanos(1));
        fixture.poll();
        assertThat(client.channel().isOpen()).isFalse();
    }

    private void largeFixture() {
        fixture.close();
        fixture = new FixpFixture(new FixpSettings(4096, Duration.ofMillis(100), Duration.ofSeconds(60),
                Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(30), 10, 10_000_000,
                Duration.ofSeconds(30), 16), FixpStores.inMemory(
                        RingFixpMessageStore.Geometry.of(64, 1 << 18, 2), FixpEvictionListener.warning()));
    }

    private TestClient heldClient() {
        largeFixture();
        TestClient client = fixture.established();
        client.channel().writeBudget(0);
        for (int i = 0; i < 23; i++) {
            fixture.bigReport(CLIENT, i);
        }
        fixture.poll();
        fixture.poll();
        return client;
    }

    @Test
    @DisplayName("design §3.7: frames waiting on a full send buffer: no keepalive lapse, and the hold is bounded")
    void heldReads() {
        TestClient client = heldClient();
        fixture.advance(Duration.ofSeconds(4));
        fixture.poll();
        assertThat(client.channel().isOpen()).as("not lapsed while held").isTrue();

        fixture.advance(Duration.ofSeconds(26));
        fixture.poll();
        client.channel().writeBudget(Long.MAX_VALUE);
        for (int i = 0; i < 4; i++) {
            fixture.poll();
        }
        assertThat(client.channel().isOpen()).isFalse();
        List<Frame> frames = client.drain();
        Frame last = frames.get(frames.size() - 1);
        assertThat(new TerminateDecoder().wrap(last.buffer(), last.body(), last.blockLength(), last.version())
                .reason()).as("the Terminate kept until there was room").isEqualTo(FixpConnection.SLOW_CONSUMER);
    }

    @Test
    @DisplayName("a Terminate that does not fit the send buffer is written once it drains")
    void pendingTerminate() {
        TestClient client = heldClient();
        UnsafeBuffer tooLong = new UnsafeBuffer(new byte[FixpSettings.MAX_FRAME_BYTES + 1]);
        fixture.session(CLIENT).append(tooLong, 0, tooLong.capacity(), -1, -1);
        fixture.poll();
        client.channel().writeBudget(Long.MAX_VALUE);
        for (int i = 0; i < 4; i++) {
            fixture.poll();
        }
        List<Frame> frames = client.drain();
        Frame last = frames.get(frames.size() - 1);
        assertThat(new TerminateDecoder().wrap(last.buffer(), last.body(), last.blockLength(), last.version())
                .reason()).isEqualTo(FixpConnection.STORE_WRITE_FAILED);
        assertThat(client.channel().isOpen()).isFalse();
    }

    @Test
    @DisplayName("FinishedSending or FinishedReceiving naming another session ends the connection")
    void finishOtherSession() {
        TestClient client = fixture.established();
        client.finishedSending(HIGH + 1, LOW, 0);
        fixture.poll();
        assertTerminated(client, TerminationCode.UnspecifiedError, FixpConnection.UNKNOWN_SESSION);

        TestClient again = fixture.reestablished(1);
        again.establishmentAck();
        again.finishedSending(HIGH, LOW, 0);
        fixture.poll();
        again.expect(FinishedReceivingDecoder.TEMPLATE_ID);
        again.finishedSendingMessage();
        again.finishedReceiving(HIGH, LOW + 1);
        fixture.poll();
        assertTerminated(again, TerminationCode.UnspecifiedError, FixpConnection.UNKNOWN_SESSION);
        assertThat(state().status()).isEqualTo(Status.NEGOTIATED);
    }

    @Test
    @DisplayName("Codex: an Establish whose gap NotApplied cannot count is refused before any EstablishmentAck")
    void establishHugeGap() {
        fixture.established().terminate(HIGH, LOW);
        fixture.poll();
        TestClient client = fixture.reestablished(2L + 0xFFFF_FFFFL);
        assertTerminated(client, TerminationCode.UnspecifiedError, FixpConnection.BAD_SEQ_NO);
        assertThat(fixture.events).containsExactly("established " + CLIENT, "disconnected " + CLIENT);
    }

    @Test
    @DisplayName("Codex: a Terminate whose Reason overruns the frame is a decoding error")
    void truncatedTerminate() {
        TestClient client = fixture.established();
        client.raw(MessageHeaderDecoder.SCHEMA_ID, TerminateDecoder.TEMPLATE_ID, TerminateDecoder.BLOCK_LENGTH,
                TerminateDecoder.BLOCK_LENGTH + 1);
        fixture.poll();
        assertTerminated(client, TerminationCode.UnspecifiedError, FixpConnection.TRUNCATED);
    }

    @Test
    @DisplayName("an application frame whose block is longer than its body ends the session; no number taken")
    void truncatedApplication() {
        TestClient client = fixture.established();
        client.raw(FixpOutboundHeader.APPLICATION_SCHEMA_ID, 1, 16, 8);
        fixture.poll();
        assertTerminated(client, TerminationCode.UnspecifiedError, FixpConnection.TRUNCATED);
        assertThat(state().highestAccepted()).isZero();
        assertThat(state().nextExpected()).isEqualTo(1);
    }

    @Test
    @DisplayName("FXS-9: the venue's FinishedSending covers reports stored while its backlog drained")
    void finishCutoffLate() {
        largeFixture();
        TestClient client = fixture.established();
        client.channel().writeBudget(0);
        for (int i = 1; i <= 5; i++) {
            fixture.sizedReport(CLIENT, i, 20_000);
        }
        fixture.poll();
        client.finishedSending(HIGH, LOW, 0);
        fixture.poll();
        fixture.report(CLIENT, 99);
        client.channel().writeBudget(Long.MAX_VALUE);
        for (int i = 0; i < 4; i++) {
            fixture.poll();
        }
        for (int i = 1; i <= 5; i++) {
            assertThat(marker(client.application())).isEqualTo(i);
        }
        assertThat(marker(client.application())).isEqualTo(99);
        client.expect(FinishedReceivingDecoder.TEMPLATE_ID);
        assertThat(client.finishedSendingMessage().lastSeqNo()).isEqualTo(6);
    }

    @Test
    @DisplayName("FXS-9: a FinishedReceiving before the venue's FinishedSending has gone to the socket is ignored")
    void finalizedOnlyOnceWritten() {
        TestClient client = fixture.established();
        client.channel().writeBudget(0);
        client.finishedSending(HIGH, LOW, 0);
        fixture.poll();
        client.finishedReceiving(HIGH, LOW);
        fixture.poll();
        assertThat(state().status()).isEqualTo(Status.NEGOTIATED);
        assertThat(client.channel().isOpen()).isTrue();

        client.channel().writeBudget(Long.MAX_VALUE);
        fixture.poll();
        client.finishedReceiving(HIGH, LOW);
        fixture.poll();
        assertThat(state().status()).isEqualTo(Status.FINALIZED);
    }

    @Test
    @DisplayName("a gap too large for NotApplied's 32-bit count ends the connection, the numbers unchanged")
    void hugeGap() {
        TestClient client = fixture.established();
        client.sequence(2L + 0xFFFF_FFFFL);
        fixture.poll();
        assertTerminated(client, TerminationCode.UnspecifiedError, FixpConnection.BAD_SEQ_NO);
        assertThat(state().nextExpected()).isEqualTo(1);
    }

    // --- retransmission (RTX-2, RTX-3) ---

    private TestClient withReports(final int count) {
        TestClient client = fixture.established();
        for (int i = 1; i <= count; i++) {
            fixture.report(CLIENT, i);
            fixture.poll();
        }
        client.drain();
        return client;
    }

    /// Reports too large for the send buffer to hold more than three, so that a retransmission of
    /// them takes several polls.
    private TestClient withBigReports(final int count) {
        TestClient client = fixture.established();
        for (int i = 1; i <= count; i++) {
            fixture.sizedReport(CLIENT, i, 20_000);
            fixture.poll();
        }
        client.drain();
        return client;
    }

    @Test
    @DisplayName("RTX-2: Retransmission, the messages marked possRetrans, then a Sequence with the live number")
    void retransmission() {
        TestClient client = withReports(4);
        client.retransmitRequest(HIGH, LOW, TIMESTAMP, 2, 2);
        fixture.poll();

        RetransmissionDecoder retransmission = client.retransmission();
        assertThat(retransmission.nextSeqNo()).isEqualTo(2);
        assertThat(retransmission.count()).isEqualTo(2);
        assertThat(retransmission.requestTimestamp()).isEqualTo(TIMESTAMP);
        for (int seqNo = 2; seqNo <= 3; seqNo++) {
            Frame frame = client.application();
            assertThat(frame.seqNum()).isEqualTo(seqNo);
            assertThat(frame.possRetrans()).isTrue();
            assertThat(marker(frame)).isEqualTo(seqNo);
        }
        assertThat(client.sequenceMessage().nextSeqNo()).isEqualTo(5);
        assertThat(client.next()).isNull();
    }

    @Test
    @DisplayName("RTX-2: live reports produced during a retransmission wait for it, then follow the Sequence")
    void notInterleaved() {
        TestClient client = withBigReports(4);
        client.channel().writeBudget(0);
        client.retransmitRequest(HIGH, LOW, TIMESTAMP, 1, 4);
        fixture.poll();
        assertThat(fixture.acceptor.connectionCount()).isEqualTo(1);
        fixture.report(CLIENT, 5);
        client.channel().writeBudget(Long.MAX_VALUE);
        for (int i = 0; i < 4; i++) {
            fixture.poll();
        }

        client.retransmission();
        for (int seqNo = 1; seqNo <= 4; seqNo++) {
            assertThat(client.application().possRetrans()).isTrue();
        }
        assertThat(client.sequenceMessage().nextSeqNo()).isEqualTo(5);
        Frame live = client.application();
        assertThat(live.seqNum()).isEqualTo(5);
        assertThat(live.possRetrans()).isFalse();
    }

    @Test
    @DisplayName("design §3.4: no keepalive Sequence is written while a retransmission is in progress")
    void noKeepaliveDuringRetransmission() {
        fixture.close();
        fixture = new FixpFixture(new FixpSettings(4096, Duration.ofMillis(100), Duration.ofSeconds(60),
                Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(30), 10, 1_000_000,
                Duration.ofSeconds(1), 16), FixpStores.inMemory(FixpFixture.GEOMETRY, FixpEvictionListener.warning()));
        TestClient client = withBigReports(4);
        client.channel().writeBudget(0);
        client.retransmitRequest(HIGH, LOW, TIMESTAMP, 1, 4);
        fixture.poll();
        fixture.advance(Duration.ofMillis(KEEPALIVE_MILLIS));
        client.sequence(1);
        fixture.poll();
        client.channel().writeBudget(Long.MAX_VALUE);
        for (int i = 0; i < 4; i++) {
            fixture.poll();
        }

        client.retransmission();
        for (int seqNo = 1; seqNo <= 4; seqNo++) {
            client.application();
        }
        client.sequenceMessage();
        assertThat(client.next()).isNull();
    }

    @Test
    @DisplayName("RTX-3: a retransmission is in progress until its closing Sequence is written")
    void inProgressUntilWritten() {
        TestClient client = withReports(2);
        client.channel().writeBudget(0);
        client.retransmitRequest(HIGH, LOW, TIMESTAMP, 1, 2);
        fixture.poll();
        client.retransmitRequest(HIGH, LOW, TIMESTAMP, 1, 1);
        fixture.poll();
        client.channel().writeBudget(Long.MAX_VALUE);
        fixture.poll();
        client.retransmission();
        client.application();
        client.application();
        client.sequenceMessage();
        assertThat(client.retransmitReject().reason()).isEqualTo("Request in progress");

        client.retransmitRequest(HIGH, LOW, TIMESTAMP, 1, 1);
        fixture.poll();
        client.retransmission();
    }

    @Test
    @DisplayName("RTX-3: a second request while one is in progress: RequestLimitExceeded, Request in progress")
    void inProgress() {
        TestClient client = withReports(4);
        client.channel().writeBudget(0);
        client.retransmitRequest(HIGH, LOW, TIMESTAMP, 1, 4);
        client.retransmitRequest(HIGH, LOW, TIMESTAMP, 1, 1);
        fixture.poll();
        client.channel().writeBudget(Long.MAX_VALUE);
        fixture.poll();

        client.retransmission();
        List<Frame> rest = client.drain();
        assertThat(rest.stream().filter(f -> f.schemaId() == FixpOutboundHeader.APPLICATION_SCHEMA_ID))
                .extracting(Frame::seqNum).containsExactly(1L, 2L, 3L, 4L);
        Frame reject = rest.stream().filter(f -> f.templateId() == RestransmitRejectDecoder.TEMPLATE_ID).findFirst()
                .orElseThrow();
        RestransmitRejectDecoder decoder = new RestransmitRejectDecoder().wrap(reject.buffer(), reject.body(),
                reject.blockLength(), reject.version());
        assertThat(decoder.code()).isEqualTo(RetransmitRejectCode.RequestLimitExceeded);
        assertThat(decoder.reason()).isEqualTo("Request in progress");
    }

    @Test
    @DisplayName("RTX-3: over the count limit, beyond the last sent, empty, unknown session id: refused, nothing else")
    void refusals() {
        TestClient client = withReports(4);
        assertRefused(client, HIGH, 1, FixpFixture.SETTINGS.retransmitMaxCount() + 1,
                RetransmitRejectCode.RequestLimitExceeded, "Count over the limit");
        assertRefused(client, HIGH, 3, 3, RetransmitRejectCode.OutOfRange, "Beyond the last number sent");
        assertRefused(client, HIGH, 5, 1, RetransmitRejectCode.OutOfRange, "Beyond the last number sent");
        assertRefused(client, HIGH, 0, 1, RetransmitRejectCode.OutOfRange, "Beyond the last number sent");
        assertRefused(client, HIGH, 1, 0, RetransmitRejectCode.OutOfRange, "Beyond the last number sent");
        assertRefused(client, HIGH + 1, 1, 1, RetransmitRejectCode.InvalidSession, "Unknown session id");
    }

    @Test
    @DisplayName("RTX-3: a request for messages no longer retained: OutOfRange, Not retained")
    void notRetained() {
        TestClient client = withReports(10);
        assertRefused(client, HIGH, 1, 3, RetransmitRejectCode.OutOfRange, FixpConnection.NOT_RETAINED);
        client.retransmitRequest(HIGH, LOW, TIMESTAMP, 3, 8);
        fixture.poll();
        client.retransmission();
    }

    @Test
    @DisplayName("a message evicted during its retransmission ends the connection: ReRequestOutOfBounds")
    void evictedDuringRetransmission() {
        TestClient client = withBigReports(8);
        client.channel().writeBudget(0);
        client.retransmitRequest(HIGH, LOW, TIMESTAMP, 1, 8);
        fixture.poll();
        for (int i = 0; i < 8; i++) {
            fixture.report(CLIENT, 100 + i);
        }
        client.channel().writeBudget(Long.MAX_VALUE);
        for (int i = 0; i < 4; i++) {
            fixture.poll();
        }

        List<Frame> frames = client.drain();
        Frame last = frames.get(frames.size() - 1);
        TerminateDecoder terminate = new TerminateDecoder().wrap(last.buffer(), last.body(), last.blockLength(),
                last.version());
        assertThat(terminate.code()).isEqualTo(TerminationCode.ReRequestOutOfBounds);
        assertThat(client.channel().isOpen()).isFalse();
    }

    private void assertRefused(final TestClient client, final long high, final long from, final long count,
            final RetransmitRejectCode code, final String reason) {
        client.retransmitRequest(high, LOW, TIMESTAMP, from, count);
        fixture.poll();
        RestransmitRejectDecoder reject = client.retransmitReject();
        assertThat(reject.code()).isEqualTo(code);
        assertThat(reject.reason()).isEqualTo(reason);
        assertThat(client.next()).isNull();
    }

    // --- keepalive and timeouts (FXS-10, design §3.5) ---

    @Test
    @DisplayName("FXS-10: after one interval with nothing sent the venue sends a Sequence with its next number")
    void keepaliveSequence() {
        TestClient client = fixture.established();
        fixture.report(CLIENT, 1);
        fixture.poll();
        client.application();
        fixture.advance(Duration.ofMillis(KEEPALIVE_MILLIS - 1));
        client.sequence(1);
        fixture.poll();
        assertThat(client.next()).isNull();

        fixture.advance(Duration.ofMillis(1));
        client.sequence(1);
        fixture.poll();
        assertThat(client.sequenceMessage().nextSeqNo()).isEqualTo(2);
    }

    @Test
    @DisplayName("FXS-10: two of the client's intervals with nothing heard: Terminate, Keepalive lapsed")
    void keepaliveLapsed() {
        TestClient client = fixture.established();
        fixture.advance(Duration.ofMillis(2 * KEEPALIVE_MILLIS - 1));
        fixture.poll();
        assertThat(client.channel().isOpen()).isTrue();

        fixture.advance(Duration.ofMillis(1));
        fixture.poll();
        client.sequenceMessage();
        assertTerminated(client, TerminationCode.UnspecifiedError, FixpConnection.KEEPALIVE_LAPSED);
        assertClosed(client);
        assertThat(fixture.events).containsExactly("established " + CLIENT, "disconnected " + CLIENT);
        assertThat(state().status()).isEqualTo(Status.NEGOTIATED);
    }

    @Test
    @DisplayName("no Negotiate or Establish within the negotiate timeout: closed without a reply")
    void negotiateTimeout() {
        TestClient client = fixture.connect();
        fixture.advance(FixpFixture.SETTINGS.negotiateTimeout().minusMillis(1));
        fixture.poll();
        assertThat(client.channel().isOpen()).isTrue();
        fixture.advance(Duration.ofMillis(1));
        fixture.poll();
        assertThat(client.channel().isOpen()).isFalse();
        assertThat(client.channel().writtenLength()).isZero();
        assertThat(fixture.acceptor.connectionCount()).isZero();
    }

    @Test
    @DisplayName("negotiated without an Establish within the establish timeout: closed; the FIXP session stays")
    void establishTimeout() {
        TestClient client = fixture.connect();
        client.negotiate(HIGH, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
        fixture.poll();
        fixture.advance(FixpFixture.SETTINGS.establishTimeout());
        fixture.poll();
        assertThat(client.channel().isOpen()).isFalse();
        assertThat(fixture.session(CLIENT).isConnected()).isFalse();
        assertThat(fixture.events).isEmpty();

        fixture.reestablished(1).establishmentAck();
    }

    // --- termination (FXS-9) ---

    @Test
    @DisplayName("FXS-9: a client's Terminate is answered and the connection closed; its end is told")
    void clientTerminate() {
        TestClient client = fixture.established();
        client.terminate(HIGH, LOW);
        fixture.poll();
        assertTerminated(client, TerminationCode.Finished, FixpConnection.FINISHED);
        assertThat(client.channel().isOpen()).isFalse();
        assertThat(fixture.session(CLIENT).isConnected()).isFalse();
        assertThat(fixture.events).containsExactly("established " + CLIENT, "disconnected " + CLIENT);
    }

    @Test
    @DisplayName("a Terminate before Establish is answered and closed; a lost connection is a disconnect")
    void lostConnections() {
        TestClient early = fixture.connect();
        early.terminate(HIGH, LOW);
        fixture.poll();
        assertTerminated(early, TerminationCode.Finished, FixpConnection.FINISHED);
        assertThat(early.channel().isOpen()).isFalse();

        TestClient client = fixture.established();
        client.channel().endOfStream();
        fixture.poll();
        assertThat(client.channel().isOpen()).isFalse();

        TestClient reset = fixture.reestablished(1);
        reset.establishmentAck();
        reset.channel().failing();
        fixture.poll();
        assertThat(reset.channel().isOpen()).isFalse();
        assertThat(fixture.events).containsExactly("established " + CLIENT, "disconnected " + CLIENT,
                "established " + CLIENT, "disconnected " + CLIENT);
    }

    @Test
    @DisplayName("FXS-9: FinishedSending with a gap: NotApplied, FinishedReceiving, every report, FinishedSending")
    void gracefulFinish() {
        TestClient client = fixture.established();
        client.application(1);
        fixture.report(CLIENT, 1);
        client.channel().writeBudget(0);
        fixture.poll();
        fixture.report(CLIENT, 2);
        client.finishedSending(HIGH, LOW, 3);
        fixture.poll();
        fixture.report(CLIENT, 3);
        client.channel().writeBudget(Long.MAX_VALUE);
        fixture.poll();

        assertThat(marker(client.application())).isEqualTo(1);
        assertThat(client.application().templateId()).isEqualTo(UnsupportedMessageReject.TEMPLATE_ID);
        assertThat(marker(client.application())).isEqualTo(2);
        NotAppliedDecoder notApplied = client.notApplied();
        assertThat(notApplied.fromSeqNo()).isEqualTo(2);
        assertThat(notApplied.count()).isEqualTo(2);
        client.expect(FinishedReceivingDecoder.TEMPLATE_ID);
        assertThat(client.finishedSendingMessage().lastSeqNo()).isEqualTo(4);
        assertThat(client.next()).isNull();

        client.finishedReceiving(HIGH, LOW);
        fixture.poll();
        assertTerminated(client, TerminationCode.Finished, FixpConnection.FINISHED);
        assertThat(client.channel().isOpen()).isFalse();
        assertThat(state().status()).isEqualTo(Status.FINALIZED);
        assertThat(fixture.events).containsExactly("established " + CLIENT, "disconnected " + CLIENT);

        assertThat(fixture.store(CLIENT).nextSeqNo()).isEqualTo(6);
    }

    @Test
    @DisplayName("APP-6: an application message after the venue's FinishedReceiving ends the session")
    void applicationAfterFinish() {
        TestClient client = fixture.established();
        client.finishedSending(HIGH, LOW, 0);
        client.finishedSending(HIGH, LOW, 0);
        fixture.poll();
        client.expect(FinishedReceivingDecoder.TEMPLATE_ID);
        assertThat(client.finishedSendingMessage().lastSeqNo()).isZero();
        assertThat(client.next()).isNull();

        client.application(1);
        fixture.poll();
        assertTerminated(client, TerminationCode.UnspecifiedError, FixpConnection.NOT_ESTABLISHED);
    }

    @Test
    @DisplayName("a FinishedReceiving before the venue's FinishedSending is ignored")
    void earlyFinishedReceiving() {
        TestClient client = fixture.established();
        client.finishedReceiving(HIGH, LOW);
        client.application(1);
        fixture.poll();
        client.application();
        assertThat(client.channel().isOpen()).isTrue();
    }

    // --- supersession and recovery (FXS-5, RTX-5, design §3.1, §3.6) ---

    @Test
    @DisplayName("FXS-5: a new FIXP session takes the old one's unwritten reports as its first, renumbered from 1")
    void supersession() {
        TestClient client = fixture.established();
        fixture.report(CLIENT, 1);
        fixture.report(CLIENT, 2);
        fixture.poll();
        client.drain();
        client.terminate(HIGH, LOW);
        fixture.poll();
        fixture.report(CLIENT, 3);
        fixture.report(CLIENT, 4);

        TestClient renewed = fixture.connect();
        renewed.negotiate(HIGH + 1, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
        renewed.establish(HIGH + 1, LOW, TIMESTAMP, KEEPALIVE_MILLIS, 1, CLIENT);
        fixture.poll();
        renewed.negotiationResponse();
        assertThat(renewed.establishmentAck().nextSeqNo()).isEqualTo(3);
        renewed.retransmitRequest(HIGH + 1, LOW, TIMESTAMP, 1, 2);
        fixture.poll();
        renewed.retransmission();
        for (int seqNo = 1; seqNo <= 2; seqNo++) {
            Frame frame = renewed.application();
            assertThat(frame.seqNum()).isEqualTo(seqNo);
            assertThat(marker(frame)).isEqualTo(seqNo + 2);
        }
        assertThat(state().highestAccepted()).isZero();
        assertThat(state().isUsed(HIGH, LOW)).isTrue();
    }

    @Test
    @DisplayName("RTX-5: after a reconnect every report produced while away is delivered once; no request twice")
    void recoveryAfterReconnect() {
        TestClient client = fixture.established();
        client.application(1);
        client.application(1);
        fixture.report(CLIENT, 1);
        fixture.poll();
        assertThat(client.drain()).hasSize(3);
        client.channel().endOfStream();
        fixture.poll();

        fixture.report(CLIENT, 2);
        fixture.report(CLIENT, 3);
        TestClient back = fixture.reestablished(2);
        assertThat(back.establishmentAck().nextSeqNo()).isEqualTo(6);
        back.retransmitRequest(HIGH, LOW, TIMESTAMP, 4, 2);
        back.application(1);
        back.application(1);
        fixture.poll();
        fixture.poll();

        back.retransmission();
        assertThat(marker(back.application())).isEqualTo(2);
        assertThat(marker(back.application())).isEqualTo(3);
        assertThat(back.sequenceMessage().nextSeqNo()).isEqualTo(6);
        Frame answer = back.application();
        assertThat(answer.seqNum()).isEqualTo(6);
        assertThat(answer.refSeqNum()).isEqualTo(3);
        assertThat(back.next()).isNull();
    }
}
