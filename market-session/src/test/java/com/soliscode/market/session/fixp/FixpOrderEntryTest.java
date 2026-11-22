/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.ByteOrder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.OrderEntrySessions;
import com.soliscode.market.session.OrderEntrySessions.Registration;
import com.soliscode.market.session.OrderEntrySessionsFixture;
import com.soliscode.market.session.OrderEntrySink;
import com.soliscode.market.session.RateLimitAction;
import com.soliscode.market.session.SessionRateLimitContext;
import com.soliscode.market.session.SessionRegistry.SessionInfo;
import com.soliscode.market.session.ThrottleHost;
import com.soliscode.market.session.fixp.sbe.session.generated.FinishedReceivingDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.FlowType;
import com.soliscode.market.session.fixp.sbe.session.generated.TerminateDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.TerminationCode;

import static com.soliscode.market.session.fixp.FixpFixture.CLIENT;
import static com.soliscode.market.session.fixp.FixpFixture.HIGH;
import static com.soliscode.market.session.fixp.FixpFixture.KEEPALIVE_MILLIS;
import static com.soliscode.market.session.fixp.FixpFixture.LOW;
import static com.soliscode.market.session.fixp.FixpFixture.SECURE;
import static com.soliscode.market.session.fixp.FixpFixture.VENUE;
import static com.soliscode.market.session.fixp.FixpOrderEntry.NEW_ORDER_SINGLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/// Feature 042 Rules SET-2, SET-3, THR-1, THR-2 and design §3.3's queue discard: a FIXP session's
/// per-session behaviour over a real throttle (capacity 1, no refill), through the acceptor and
/// in-memory connections (T-0443).
@Tag("unit")
class FixpOrderEntryTest {

    private final List<String> applied = new ArrayList<>();
    /// The number of the message the request handler throws on, as a failure processing it would; 0
    /// for none.
    private long failOn;
    /// The number of the message the request handler marks refused, as one whose reject the store
    /// could not take; 0 for none.
    private long refuseOn;
    private OrderEntrySessionsFixture limits = new OrderEntrySessionsFixture(RateLimitAction.QUEUE);
    private FixpFixture fixture = fixture();

    @AfterEach
    void close() {
        fixture.close();
    }

    private FixpFixture fixture() {
        return new FixpFixture(sessions -> new FixpOrderEntry(limits.sessions(), sessions, this::request,
                new TestThrottleReplies(), TestReportEncoder::new));
    }

    private void withAction(final RateLimitAction action) {
        fixture.close();
        limits = new OrderEntrySessionsFixture(action);
        fixture = fixture();
    }

    /// The request handler, as the translator runs it: step 11 of the throttle's check, then the
    /// message applied unless it stopped it.
    private void request(final FixpSession session, final long seqNo, final int templateId, final DirectBuffer buffer,
            final int offset, final int length) {
        if (seqNo == failOn) {
            throw new IllegalStateException("processing failed");
        }
        if (seqNo == refuseOn) {
            session.refused(seqNo);
            applied.add("refused " + seqNo);
            return;
        }
        long marker = buffer.getLong(offset + Sofh.MIN_FRAME_LENGTH, ByteOrder.LITTLE_ENDIAN);
        if (limits.check(String.valueOf((char) FixpOrderEntry.messageType(templateId)), ctx())) {
            applied.add("throttled " + seqNo);
        } else {
            applied.add("applied " + seqNo + " (" + marker + ")");
        }
    }

    private SessionRateLimitContext ctx() {
        return limits.contexts().values().iterator().next();
    }

    private int sessionId() {
        return limits.otherProtocolIds().iterator().next();
    }

    private FixpOrderEntry orderEntry() {
        return Objects.requireNonNull(fixture.orderEntry);
    }

    @Test
    @DisplayName("SET-2: at the Establish the session takes an id, its sink is live and found by it")
    void registersAtEstablish() {
        assertThat(orderEntry().sink(CLIENT)).isNotNull();
        assertThat(Objects.requireNonNull(orderEntry().sink(CLIENT)).isLive()).isFalse();

        fixture.established();

        int id = sessionId();
        OrderEntrySink sink = orderEntry().sink(id);
        assertThat(sink).isSameAs(orderEntry().sink(CLIENT));
        assertThat(Objects.requireNonNull(sink).isLive()).isTrue();
        assertThat(sink.participantCompId()).isEqualTo(CLIENT);
        assertThat(limits.registry().getBySessionId(id)).isEqualTo(FixpFixture.info(CLIENT));
        assertThat(ctx().sessionKey()).isEqualTo("FIXP:" + VENUE + "->" + CLIENT);
        assertThat(orderEntry().sink(SECURE)).isNotSameAs(sink);
        assertThat(orderEntry().sink("NOBODY")).isNull();
        assertThat(orderEntry().sink(0)).isNull();
        assertThat(orderEntry().sink(1 << 16)).isNull();
        assertThat(orderEntry().sink(id + 1)).isNull();
    }

    @Test
    @DisplayName("THR-1, THR-2, SEQ-3: a message over the rate is queued and accepted, released in order; at the "
            + "disconnect the queue is discarded and highestAccepted falls back, so the resend is taken")
    void queueDiscardFallsBack() {
        TestClient client = fixture.established();
        client.application(NEW_ORDER_SINGLE, 11);
        client.application(NEW_ORDER_SINGLE, 12);
        client.application(NEW_ORDER_SINGLE, 13);
        fixture.poll();

        FixpSession session = fixture.session(CLIENT);
        assertThat(applied).containsExactly("applied 1 (11)", "throttled 2");
        assertThat(session.highestAccepted()).as("2 and 3 queued, so accepted").isEqualTo(3);
        assertThat(session.state().highestAccepted()).as("only what was applied or rejected").isEqualTo(1);

        client.sequence(3);
        client.application(NEW_ORDER_SINGLE, 33);
        fixture.poll();
        assertThat(applied).as("a resend of a queued number is a duplicate").hasSize(2);

        limits.refill(ctx());
        limits.dutyCycle();
        assertThat(applied).containsExactly("applied 1 (11)", "throttled 2", "applied 2 (12)");
        assertThat(session.state().highestAccepted()).isEqualTo(2);

        int id = sessionId();
        SessionRateLimitContext ctx = ctx();
        client.channel().endOfStream();
        fixture.poll();
        assertThat(session.highestAccepted()).as("3 discarded").isEqualTo(2);
        verify(limits.cancelOnDisconnect()).onDisconnect(id, VENUE, CLIENT);
        limits.refill(ctx);
        limits.dutyCycle();
        assertThat(applied).as("nothing released after the disconnect").hasSize(3);
        assertThat(orderEntry().sink(id)).isNull();
        assertThat(Objects.requireNonNull(orderEntry().sink(CLIENT)).isLive()).isFalse();

        TestClient again = fixture.reestablished(3);
        assertThat(again.establishmentAck().nextSeqNo()).isPositive();
        again.application(NEW_ORDER_SINGLE, 43);
        fixture.poll();
        assertThat(applied).as("the resend of 3 is taken").endsWith("applied 3 (43)");
        assertThat(session.state().highestAccepted()).isEqualTo(3);
    }

    @Test
    @DisplayName("SEQ-3, design §3.3: a number rejected behind the queue does not keep the discarded ones "
            + "accepted: after the disconnect the resend of the queued one is taken")
    void rejectBehindTheQueue() {
        TestClient client = fixture.established();
        client.application(NEW_ORDER_SINGLE, 1);
        client.application(NEW_ORDER_SINGLE, 2);
        fixture.poll();
        limits.venue().setAction(RateLimitAction.REJECT);
        client.application(NEW_ORDER_SINGLE, 3);
        fixture.poll();

        FixpSession session = fixture.session(CLIENT);
        assertThat(applied).containsExactly("applied 1 (1)", "throttled 2");
        assertThat(client.application().refSeqNum()).as("3 rejected behind the queue").isEqualTo(3);
        assertThat(session.highestAccepted()).isEqualTo(3);
        assertThat(session.state().highestAccepted()).as("kept below the queued 2").isEqualTo(1);

        client.channel().endOfStream();
        fixture.poll();
        assertThat(session.highestAccepted()).isEqualTo(1);
        assertThat(session.state().highestAccepted()).isEqualTo(1);

        TestClient again = fixture.reestablished(2);
        again.establishmentAck();
        again.application(NEW_ORDER_SINGLE, 22);
        fixture.poll();
        assertThat(applied).as("the resend of the discarded 2 is taken").endsWith("applied 2 (22)");
        assertThat(session.state().highestAccepted()).isEqualTo(2);
    }

    @Test
    @DisplayName("SEQ-3: a queued message rejected as expired counts as accepted, persisted at once")
    void expiryPersists() {
        limits.venue().setQueueMaxWaitMillis(1);
        TestClient client = fixture.established();
        client.application(NEW_ORDER_SINGLE, 1);
        client.application(NEW_ORDER_SINGLE, 2);
        fixture.poll();
        assertThat(fixture.session(CLIENT).state().highestAccepted()).isEqualTo(1);

        spin(5);
        limits.dutyCycle();

        assertThat(fixture.session(CLIENT).state().highestAccepted()).as("2 rejected, though still the head while "
                + "it was").isEqualTo(2);
        fixture.poll();
        assertThat(client.application().refSeqNum()).isEqualTo(2);
    }

    @Test
    @DisplayName("FXS-9: the venue's FinishedSending waits until the throttle has applied what it queued")
    void finishWaitsForTheQueue() {
        TestClient client = fixture.established();
        client.application(NEW_ORDER_SINGLE, 1);
        client.application(NEW_ORDER_SINGLE, 2);
        client.finishedSending(HIGH, LOW, 2);
        fixture.poll();
        fixture.poll();
        assertThat(client.drain()).as("2 still queued: no FinishedReceiving yet").isEmpty();

        limits.refill(ctx());
        limits.dutyCycle();
        fixture.poll();

        assertThat(applied).endsWith("applied 2 (2)");
        client.expect(FinishedReceivingDecoder.TEMPLATE_ID);
        assertThat(client.finishedSendingMessage().lastSeqNo()).isZero();
    }

    private static void spin(final long millis) {
        long until = System.nanoTime() + millis * 1_000_000L;
        while (System.nanoTime() < until) {
            Thread.onSpinWait();
        }
    }

    @Test
    @DisplayName("THR-2, SEQ-3: a message refused as the throttle ends the session is not counted as accepted")
    void refusedNotAccepted() {
        TestClient client = fixture.established();
        ctx().markDisconnecting();
        client.application(99, 0);
        client.application(NEW_ORDER_SINGLE, 1);
        fixture.poll();

        assertThat(applied).as("neither the uncounted nor the order").isEmpty();
        assertThat(client.drain()).as("no reject for the uncounted one").isEmpty();
        assertThat(fixture.session(CLIENT).highestAccepted()).isZero();
        assertThat(fixture.session(CLIENT).state().highestAccepted()).isZero();
    }

    @Test
    @DisplayName("design §3.3: a queued message released while the connection is ending is discarded, and its "
            + "resend taken on the next one, past a number rejected above it")
    void releaseWhileEnding() {
        TestClient client = fixture.established();
        client.application(NEW_ORDER_SINGLE, 1);
        client.application(NEW_ORDER_SINGLE, 2);
        fixture.poll();
        limits.venue().setAction(RateLimitAction.REJECT);
        client.application(NEW_ORDER_SINGLE, 3);
        limits.venue().setAction(RateLimitAction.QUEUE);
        client.application(NEW_ORDER_SINGLE, 4);
        fixture.poll();
        client.drain();
        assertThat(applied).containsExactly("applied 1 (1)", "throttled 2");

        client.channel().writeBudget(0);
        client.terminate(HIGH, LOW);
        fixture.poll();
        SessionRateLimitContext ctx = ctx();
        limits.refill(ctx);
        limits.dutyCycle();
        assertThat(applied).as("not applied while the Terminate waits to be written").hasSize(2);

        client.channel().writeBudget(Long.MAX_VALUE);
        fixture.poll();
        fixture.poll();
        FixpSession session = fixture.session(CLIENT);
        assertThat(session.highestAccepted()).as("below the dropped 2, though 3 was rejected").isEqualTo(1);
        assertThat(session.state().highestAccepted()).isEqualTo(1);
        TestClient again = fixture.reestablished(2);
        again.establishmentAck();
        again.application(NEW_ORDER_SINGLE, 22);
        fixture.poll();
        assertThat(applied).endsWith("applied 2 (22)");
    }

    @Test
    @DisplayName("A session that cannot be registered at its Establish is ended, and nothing it sends is applied")
    void registrationFails() {
        fixture.close();
        OrderEntrySessions unregistrable = new OrderEntrySessions() {
            @Override
            public Registration register(final SessionInfo info, final String sessionKey, final ThrottleHost host) {
                throw new IllegalStateException("disk full");
            }

            @Override
            public void disconnected(final Registration registration) {
                throw new AssertionError("nothing registered");
            }

            @Override
            public @Nullable String catalogRefusal(final long messageType) {
                return null;
            }
        };
        fixture = new FixpFixture(sessions -> new FixpOrderEntry(unregistrable, sessions, this::request,
                new TestThrottleReplies(), TestReportEncoder::new));
        TestClient client = fixture.connect();
        client.negotiate(HIGH, LOW, FixpFixture.TIMESTAMP, FlowType.Idempotent, CLIENT);
        client.establish(HIGH, LOW, FixpFixture.TIMESTAMP, KEEPALIVE_MILLIS, 1, CLIENT);
        client.application(NEW_ORDER_SINGLE, 1);
        fixture.poll();
        fixture.poll();

        client.negotiationResponse();
        client.establishmentAck();
        TerminateDecoder terminate = client.terminateMessage();
        assertThat(terminate.reason()).isEqualTo(FixpOrderEntry.REGISTRATION_FAILED);
        assertThat(applied).isEmpty();
        assertThat(fixture.session(CLIENT).state().highestAccepted()).isZero();
        assertThat(Objects.requireNonNull(orderEntry().sink(CLIENT)).isLive()).isFalse();
    }

    @Test
    @DisplayName("SEQ-3: a queued head expiring counts a number rejected above it, the queue then empty")
    void expiryCountsARejectAbove() {
        limits.venue().setQueueMaxWaitMillis(1);
        TestClient client = fixture.established();
        client.application(NEW_ORDER_SINGLE, 1);
        client.application(NEW_ORDER_SINGLE, 2);
        fixture.poll();
        limits.venue().setAction(RateLimitAction.REJECT);
        client.application(NEW_ORDER_SINGLE, 3);
        fixture.poll();
        assertThat(fixture.session(CLIENT).state().highestAccepted()).isEqualTo(1);

        spin(5);
        limits.dutyCycle();

        assertThat(fixture.session(CLIENT).state().highestAccepted()).as("2 expired, 3 rejected, nothing queued")
                .isEqualTo(3);
    }

    @Test
    @DisplayName("design §3.3: a released message that fails ends the connection and is not accepted, so its "
            + "resend is taken")
    void releasedMessageFails() {
        TestClient client = fixture.established();
        client.application(NEW_ORDER_SINGLE, 1);
        client.application(NEW_ORDER_SINGLE, 2);
        fixture.poll();
        client.drain();

        failOn = 2;
        limits.refill(ctx());
        limits.dutyCycle();
        failOn = 0;
        fixture.poll();

        TerminateDecoder terminate = client.terminateMessage();
        assertThat(terminate.reason()).isEqualTo(FixpOrderEntry.PROCESSING_FAILED);
        fixture.poll();
        FixpSession session = fixture.session(CLIENT);
        assertThat(session.state().highestAccepted()).isEqualTo(1);
        TestClient again = fixture.reestablished(2);
        again.establishmentAck();
        again.application(NEW_ORDER_SINGLE, 22);
        fixture.poll();
        assertThat(applied).endsWith("applied 2 (22)");
    }

    @Test
    @DisplayName("design §3.3: a release that fails ahead of an arriving message ends the connection; the arriving "
            + "one is not taken, and the failed one's resend is")
    void releaseFailsAheadOfAnArrival() {
        TestClient client = fixture.established();
        client.application(NEW_ORDER_SINGLE, 1);
        client.application(NEW_ORDER_SINGLE, 2);
        fixture.poll();
        client.drain();

        failOn = 2;
        limits.refill(ctx());
        client.application(NEW_ORDER_SINGLE, 3);
        fixture.poll();
        failOn = 0;

        assertThat(applied).containsExactly("applied 1 (1)", "throttled 2");
        assertThat(client.terminateMessage().reason()).isEqualTo(FixpOrderEntry.PROCESSING_FAILED);
        fixture.poll();
        FixpSession session = fixture.session(CLIENT);
        assertThat(session.state().highestAccepted()).isEqualTo(1);
        TestClient again = fixture.reestablished(2);
        again.establishmentAck();
        again.application(NEW_ORDER_SINGLE, 22);
        fixture.poll();
        assertThat(applied).endsWith("applied 2 (22)");
    }

    @Test
    @DisplayName("design §3.3, §9: a throttle reject the store cannot take leaves the message unaccepted")
    void throttleRejectNotStored() {
        withAction(RateLimitAction.REJECT);
        TestClient client = fixture.established();
        client.application(NEW_ORDER_SINGLE, 1);
        fixture.poll();
        fixture.store(CLIENT).close();
        client.application(NEW_ORDER_SINGLE, 2);
        fixture.poll();

        assertThat(applied).containsExactly("applied 1 (1)", "throttled 2");
        FixpSession session = fixture.session(CLIENT);
        assertThat(session.highestAccepted()).isEqualTo(1);
        assertThat(session.state().highestAccepted()).isEqualTo(1);
    }

    @Test
    @DisplayName("design §9: from a store failure on, the session is not live, so nothing more is applied or counted")
    void notLiveOnceTheStoreFails() {
        fixture.established();
        FixpSession session = fixture.session(CLIENT);
        assertThat(session.isLive()).isTrue();

        fixture.store(CLIENT).close();
        fixture.report(CLIENT, 1L);

        assertThat(session.isLive()).isFalse();
    }

    @Test
    @DisplayName("design §9: an unsupported-message reject the store cannot take leaves the message unaccepted")
    void unsupportedRejectNotStored() {
        fixture.close();
        fixture = new FixpFixture();
        TestClient client = fixture.established();
        fixture.store(CLIENT).close();
        client.application(99, 1);
        fixture.poll();

        assertThat(fixture.session(CLIENT).highestAccepted()).isZero();
        assertThat(fixture.session(CLIENT).state().highestAccepted()).isZero();
    }

    @Test
    @DisplayName("design §3.3, §9: a released message whose reject the handler could not store is not accepted")
    void releasedRejectNotStored() {
        TestClient client = fixture.established();
        client.application(NEW_ORDER_SINGLE, 1);
        client.application(NEW_ORDER_SINGLE, 2);
        fixture.poll();

        refuseOn = 2;
        limits.refill(ctx());
        limits.dutyCycle();
        refuseOn = 0;

        assertThat(applied).containsExactly("applied 1 (1)", "throttled 2", "refused 2");
        FixpSession session = fixture.session(CLIENT);
        assertThat(session.state().highestAccepted()).isEqualTo(1);
        client.channel().endOfStream();
        fixture.poll();
        TestClient again = fixture.reestablished(2);
        again.establishmentAck();
        again.application(NEW_ORDER_SINGLE, 22);
        fixture.poll();
        assertThat(applied).endsWith("applied 2 (22)");
    }

    @Test
    @DisplayName("THR-2: a message the throttle rejects is answered referring to its FIXP number, and counts as "
            + "accepted")
    void rejectReferstoTheNumber() {
        withAction(RateLimitAction.REJECT);
        TestClient client = fixture.established();
        client.application(NEW_ORDER_SINGLE, 1);
        client.application(NEW_ORDER_SINGLE, 2);
        fixture.poll();

        assertThat(applied).containsExactly("applied 1 (1)", "throttled 2");
        TestClient.Frame reject = client.application();
        assertThat(reject.templateId()).isEqualTo(UnsupportedMessageReject.TEMPLATE_ID);
        assertThat(reject.refSeqNum()).isEqualTo(2);
        assertThat(reject.refMsgType()).isEqualTo(NEW_ORDER_SINGLE);
        assertThat(reject.buffer().getByte(reject.offset() + UnsupportedMessageReject.REASON_OFFSET))
                .isEqualTo((byte) TestThrottleReplies.APPLICATION_NOT_AVAILABLE);
        assertThat(reject.buffer().getStringWithoutLengthAscii(reject.offset() + UnsupportedMessageReject.TEXT_OFFSET
                + Short.BYTES, reject.buffer().getShort(reject.offset() + UnsupportedMessageReject.TEXT_OFFSET,
                ByteOrder.LITTLE_ENDIAN))).startsWith("Rate limit exceeded");
        assertThat(fixture.session(CLIENT).state().highestAccepted()).isEqualTo(2);
    }

    @Test
    @DisplayName("THR-2: the throttle's disconnect ends the connection with Terminate, Rate limit exceeded; the "
            + "reject is stored, and cancel on disconnect follows")
    void throttleDisconnect() {
        withAction(RateLimitAction.REJECT);
        limits.venue().setDisconnectEnabled(true);
        limits.venue().setDisconnectMaxThrottled(0);
        TestClient client = fixture.established();
        int id = sessionId();
        client.application(NEW_ORDER_SINGLE, 1);
        client.application(NEW_ORDER_SINGLE, 2);
        fixture.poll();
        fixture.poll();

        TerminateDecoder terminate = client.terminateMessage();
        assertThat(terminate.code()).isEqualTo(TerminationCode.UnspecifiedError);
        assertThat(terminate.reason()).isEqualTo(FixpOrderEntry.RATE_LIMIT_EXCEEDED);
        assertThat(client.channel().isOpen()).isFalse();
        verify(limits.cancelOnDisconnect()).onDisconnect(id, VENUE, CLIENT);
        FixpMessageStore store = fixture.store(CLIENT);
        assertThat(store.nextSeqNo()).as("the reject is stored, for the next connection to recover").isEqualTo(2);
        assertThat(store.highestWritten()).isZero();
    }

    @Test
    @DisplayName("SET-3: a Terminate from the client ends the registration with cancel on disconnect")
    void codOnTerminate() {
        TestClient client = fixture.established();
        int id = sessionId();
        client.terminate(HIGH, LOW);
        fixture.poll();
        fixture.poll();

        verify(limits.cancelOnDisconnect()).onDisconnect(id, VENUE, CLIENT);
        assertThat(limits.otherProtocolIds()).isEmpty();
    }

    @Test
    @DisplayName("SET-3: a lapsed keepalive ends the registration with cancel on disconnect")
    void codOnKeepaliveLapse() {
        fixture.established();
        int id = sessionId();
        fixture.advance(Duration.ofMillis(2 * KEEPALIVE_MILLIS));
        fixture.poll();
        fixture.poll();

        verify(limits.cancelOnDisconnect()).onDisconnect(id, VENUE, CLIENT);
        assertThat(Objects.requireNonNull(orderEntry().sink(CLIENT)).isLive()).isFalse();
    }

    @Test
    @DisplayName("A connection that never established has nothing to cancel")
    void noCodBeforeEstablish() {
        TestClient client = fixture.connect();
        client.channel().endOfStream();
        fixture.poll();

        verifyNoInteractions(limits.cancelOnDisconnect());
        assertThat(limits.otherProtocolIds()).isEmpty();
    }

    @Test
    @DisplayName("A second Establish without a disconnect in between ends the first registration")
    void establishedTwice() {
        fixture.established();
        int first = sessionId();
        FixpSession session = fixture.session(CLIENT);

        orderEntry().onEstablished(session);

        verify(limits.cancelOnDisconnect()).onDisconnect(first, VENUE, CLIENT);
        assertThat(limits.otherProtocolIds()).hasSize(1).doesNotContain(first);
    }

    @Test
    @DisplayName("A session the order entry was not made with is refused")
    void unknownSession() {
        FixpSession other = FixpSession.open(FixpFixture.info("OTHER"),
                FixpStores.inMemory(FixpFixture.GEOMETRY, FixpEvictionListener.warning()), fixture.clock);
        try {
            assertThatIllegalArgumentException().isThrownBy(() -> orderEntry().onEstablished(other));
        } finally {
            other.close();
        }
    }

    @Test
    @DisplayName("A message with no FIX counterpart the throttle counts is not weighed")
    void uncountedTemplate() {
        assertThat(FixpOrderEntry.messageType(FixpOrderEntry.ORDER_CANCEL_REQUEST)).isEqualTo('F');
        assertThat(FixpOrderEntry.messageType(FixpOrderEntry.ORDER_CANCEL_REPLACE_REQUEST)).isEqualTo('G');
        assertThat(FixpOrderEntry.messageType(FixpOrderEntry.ORDER_MASS_CANCEL_REQUEST)).isEqualTo('q');
        assertThat(FixpOrderEntry.messageType(99)).isZero();
    }
}
