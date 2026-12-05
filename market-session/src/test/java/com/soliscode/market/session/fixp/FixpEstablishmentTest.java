/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.LogonGates;
import com.soliscode.market.session.fixp.FixpSessionState.Status;
import com.soliscode.market.session.fixp.sbe.session.generated.EstablishmentAckDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.EstablishmentRejectCode;
import com.soliscode.market.session.fixp.sbe.session.generated.EstablishmentRejectDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.FlowType;
import com.soliscode.market.session.fixp.sbe.session.generated.NegotiationRejectCode;
import com.soliscode.market.session.fixp.sbe.session.generated.NegotiationRejectDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.NegotiationResponseDecoder;

import static com.soliscode.market.session.fixp.FixpFixture.CLIENT;
import static com.soliscode.market.session.fixp.FixpFixture.HIGH;
import static com.soliscode.market.session.fixp.FixpFixture.KEEPALIVE_MILLIS;
import static com.soliscode.market.session.fixp.FixpFixture.LOW;
import static com.soliscode.market.session.fixp.FixpFixture.PASSWORD;
import static com.soliscode.market.session.fixp.FixpFixture.SECURE;
import static com.soliscode.market.session.fixp.FixpFixture.TIMESTAMP;
import static org.assertj.core.api.Assertions.assertThat;

/// Feature 042 FXS-3 to FXS-8, design §3.2: Negotiate and Establish, each refusal with its standard
/// code and text, the logon gates, and the established connection left undisturbed.
@Tag("unit")
class FixpEstablishmentTest {

    private final FixpFixture fixture = new FixpFixture();

    @AfterEach
    void close() {
        fixture.close();
    }

    private TestClient negotiateWith(final long timestamp, final FlowType flow, final String credentials) {
        TestClient client = fixture.connect();
        client.negotiate(HIGH, LOW, timestamp, flow, credentials);
        fixture.poll();
        return client;
    }

    private static void assertRejected(final NegotiationRejectDecoder reject, final NegotiationRejectCode code,
            final String reason) {
        assertThat(reject.code()).isEqualTo(code);
        assertThat(reject.requestTimestamp()).isEqualTo(TIMESTAMP);
        assertThat(reject.reason()).isEqualTo(reason);
    }

    private static void assertRejected(final EstablishmentRejectDecoder reject, final EstablishmentRejectCode code,
            final String reason) {
        assertThat(reject.code()).isEqualTo(code);
        assertThat(reject.requestTimestamp()).isEqualTo(TIMESTAMP);
        assertThat(reject.reason()).isEqualTo(reason);
    }

    private void assertClosed(final TestClient client) {
        fixture.poll();
        assertThat(client.channel().isOpen()).isFalse();
    }

    @Test
    @DisplayName("Negotiate is answered with the session id, the request's timestamp and the venue's Recoverable flow")
    void negotiated() {
        TestClient client = negotiateWith(TIMESTAMP, FlowType.Idempotent, CLIENT);

        NegotiationResponseDecoder response = client.negotiationResponse();
        assertThat(FixpSessionMessages.sessionIdHigh(response.buffer(),
                response.offset() + NegotiationResponseDecoder.sessionIdEncodingOffset())).isEqualTo(HIGH);
        assertThat(FixpSessionMessages.sessionIdLow(response.buffer(),
                response.offset() + NegotiationResponseDecoder.sessionIdEncodingOffset())).isEqualTo(LOW);
        assertThat(response.requestTimestamp()).isEqualTo(TIMESTAMP);
        assertThat(response.serverFlow()).isEqualTo(FlowType.Recoverable);
        FixpSessionState state = fixture.session(CLIENT).state();
        assertThat(state.status()).isEqualTo(Status.NEGOTIATED);
        assertThat(state.sessionIdHigh()).isEqualTo(HIGH);
        assertThat(fixture.session(CLIENT).isConnected()).isTrue();
    }

    @Test
    @DisplayName("T-0522: on a cluster, a Negotiate of a session another gateway serves is refused, naming it")
    void anotherGatewaysSession() {
        fixture.acceptor.ownGateway(2);
        TestClient client = negotiateWith(TIMESTAMP, FlowType.Idempotent, CLIENT);
        assertRejected(client.negotiationReject(), NegotiationRejectCode.Unspecified,
                "Session " + CLIENT + " is served by gateway 1, not by this gateway (2): negotiate with gateway 1");
        assertClosed(client);

        fixture.acceptor.ownGateway(1);
        assertThat(negotiateWith(TIMESTAMP, FlowType.Idempotent, CLIENT).negotiationResponse().serverFlow())
                .as("its own gateway").isEqualTo(FlowType.Recoverable);
    }

    @Test
    @DisplayName("Negotiate naming no configured session, or empty credentials: Credentials, closed")
    void unknownSession() {
        TestClient client = negotiateWith(TIMESTAMP, FlowType.Idempotent, "NOBODY");
        assertRejected(client.negotiationReject(), NegotiationRejectCode.Credentials,
                FixpEstablishment.AUTHENTICATION_FAILED);
        assertClosed(client);

        TestClient empty = negotiateWith(TIMESTAMP, FlowType.Idempotent, ":x");
        assertRejected(empty.negotiationReject(), NegotiationRejectCode.Credentials,
                FixpEstablishment.AUTHENTICATION_FAILED);
    }

    @Test
    @DisplayName("T-0439: a session an operator removes has its connection ended at the next poll, and its "
            + "Negotiates refused as an unknown CompID's; another session is untouched")
    void removedSession() {
        TestClient client = fixture.established();
        assertThat(fixture.acceptor.remove("NOBODY")).isFalse();
        assertThat(fixture.acceptor.remove(CLIENT)).isTrue();
        assertThat(fixture.acceptor.poll()).isPositive();
        assertThat(client.terminateMessage().reason()).isEqualTo(FixpAcceptor.SESSION_REMOVED);
        fixture.poll();
        assertClosed(client);

        TestClient again = negotiateWith(TIMESTAMP, FlowType.Idempotent, CLIENT);
        assertRejected(again.negotiationReject(), NegotiationRejectCode.Credentials,
                FixpEstablishment.AUTHENTICATION_FAILED);
        TestClient establish = fixture.connect();
        establish.establish(HIGH, LOW, TIMESTAMP, KEEPALIVE_MILLIS, 1, CLIENT);
        fixture.poll();
        assertRejected(establish.establishmentReject(), EstablishmentRejectCode.Credentials,
                FixpEstablishment.AUTHENTICATION_FAILED);
        TestClient other = negotiateWith(TIMESTAMP, FlowType.Idempotent, SECURE + ":" + PASSWORD);
        other.negotiationResponse();
    }

    @Test
    @DisplayName("a wrong password is refused and counted; the third locks the CompID out")
    void authentication() {
        assertRejected(negotiateWith(TIMESTAMP, FlowType.Idempotent, SECURE + ":wrong").negotiationReject(),
                NegotiationRejectCode.Credentials, FixpEstablishment.AUTHENTICATION_FAILED);
        assertRejected(negotiateWith(TIMESTAMP, FlowType.Idempotent, SECURE).negotiationReject(),
                NegotiationRejectCode.Credentials, FixpEstablishment.AUTHENTICATION_FAILED);
        assertRejected(negotiateWith(TIMESTAMP, FlowType.Idempotent, SECURE + ":x").negotiationReject(),
                NegotiationRejectCode.Credentials, FixpEstablishment.AUTHENTICATION_FAILED);

        assertRejected(negotiateWith(TIMESTAMP, FlowType.Idempotent, SECURE + ":" + PASSWORD).negotiationReject(),
                NegotiationRejectCode.Credentials, FixpEstablishment.LOCKED_OUT);
    }

    @Test
    @DisplayName("the right password negotiates")
    void password() {
        negotiateWith(TIMESTAMP, FlowType.Idempotent, SECURE + ":" + PASSWORD).negotiationResponse();
        assertThat(fixture.throttler.failureCount(SECURE)).isZero();
    }

    @Test
    @DisplayName("a timestamp outside the skew either way: Unspecified, Timestamp out of window")
    void timestampWindow() {
        long skew = FixpFixture.SETTINGS.timestampSkew().toNanos();
        NegotiationRejectDecoder late = negotiateWith(TIMESTAMP - skew - 1, FlowType.Idempotent, CLIENT)
                .negotiationReject();
        assertThat(late.code()).isEqualTo(NegotiationRejectCode.Unspecified);
        assertThat(late.reason()).isEqualTo(FixpEstablishment.TIMESTAMP_OUT_OF_WINDOW);
        NegotiationRejectDecoder early = negotiateWith(TIMESTAMP + skew + 1, FlowType.Idempotent, CLIENT)
                .negotiationReject();
        assertThat(early.reason()).isEqualTo(FixpEstablishment.TIMESTAMP_OUT_OF_WINDOW);

        negotiateWith(TIMESTAMP + skew, FlowType.Idempotent, CLIENT).negotiationResponse();
    }

    @Test
    @DisplayName("a client flow other than Idempotent: FlowTypeNotSupported")
    void flow() {
        assertRejected(negotiateWith(TIMESTAMP, FlowType.Recoverable, CLIENT).negotiationReject(),
                NegotiationRejectCode.FlowTypeNotSupported, FixpEstablishment.FLOW_NOT_SUPPORTED);
        assertRejected(negotiateWith(TIMESTAMP, FlowType.Unsequenced, CLIENT).negotiationReject(),
                NegotiationRejectCode.FlowTypeNotSupported, FixpEstablishment.FLOW_NOT_SUPPORTED);
    }

    @Test
    @DisplayName("a client flow byte the schema does not have: FlowTypeNotSupported, and nothing throws")
    void unknownFlow() {
        TestClient client = fixture.connect();
        client.negotiateFlow((short) 7);
        fixture.poll();
        assertRejected(client.negotiationReject(), NegotiationRejectCode.FlowTypeNotSupported,
                FixpEstablishment.FLOW_NOT_SUPPORTED);
    }

    @Test
    @DisplayName("a store that cannot be created refuses the Negotiate: Unspecified, Store write failed")
    void negotiateStoreFailure() {
        FixpStores inMemory = FixpStores.inMemory(FixpFixture.GEOMETRY, FixpEvictionListener.warning());
        FixpStores failing = new FixpStores() {
            @Override
            public FixpSessionState state(final String compId) {
                return inMemory.state(compId);
            }

            @Override
            public boolean exists(final String compId, final long high, final long low) {
                return false;
            }

            @Override
            public java.util.@org.jspecify.annotations.Nullable UUID find(final String compId) {
                return null;
            }

            @Override
            public FixpMessageStore open(final String compId, final long high, final long low) {
                return inMemory.open(compId, high, low);
            }

            @Override
            public FixpMessageStore create(final String compId, final long high, final long low) {
                throw new java.io.UncheckedIOException(new java.io.IOException("disk full"));
            }

            @Override
            public void prune(final String compId, final boolean keep, final long high, final long low) {
            }

            @Override
            public void delete(final String compId, final long high, final long low) {
            }
        };
        try (FixpFixture broken = new FixpFixture(FixpFixture.SETTINGS, failing)) {
            TestClient client = broken.connect();
            client.negotiate(HIGH, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
            broken.poll();
            assertRejected(client.negotiationReject(), NegotiationRejectCode.Unspecified,
                    FixpEstablishment.NEGOTIATE_FAILED);
            assertThat(broken.session(CLIENT).state().status()).isEqualTo(Status.NONE);
        }
    }

    @Test
    @DisplayName("FXS-8: a Negotiate while a connection is established is refused and that connection is undisturbed")
    void negotiateWhileEstablished() {
        TestClient established = fixture.established();

        TestClient second = fixture.connect();
        second.negotiate(HIGH + 1, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
        fixture.poll();
        assertRejected(second.negotiationReject(), NegotiationRejectCode.Unspecified,
                FixpEstablishment.SESSION_ESTABLISHED);
        assertClosed(second);

        established.negotiate(HIGH + 2, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
        fixture.poll();
        assertRejected(established.negotiationReject(), NegotiationRejectCode.Unspecified,
                FixpEstablishment.SESSION_ESTABLISHED);
        fixture.poll();
        assertThat(established.channel().isOpen()).isTrue();
        assertThat(fixture.session(CLIENT).state().sessionIdHigh()).isEqualTo(HIGH);
    }

    @Test
    @DisplayName("a second Negotiate on a negotiated connection: Unspecified, Already negotiated")
    void negotiateTwice() {
        TestClient client = negotiateWith(TIMESTAMP, FlowType.Idempotent, CLIENT);
        client.negotiationResponse();
        client.negotiate(HIGH + 1, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
        fixture.poll();
        assertRejected(client.negotiationReject(), NegotiationRejectCode.Unspecified,
                FixpEstablishment.ALREADY_NEGOTIATED);
    }

    @Test
    @DisplayName("FXS-5: an id used before in the trading day, the current one included, is a duplicate")
    void duplicateId() {
        fixture.established().terminate(HIGH, LOW);
        fixture.poll();
        fixture.poll();

        assertRejected(negotiateWith(TIMESTAMP, FlowType.Idempotent, CLIENT).negotiationReject(),
                NegotiationRejectCode.DuplicateId, FixpEstablishment.DUPLICATE_ID);

        TestClient next = fixture.connect();
        next.negotiate(HIGH + 1, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
        fixture.poll();
        next.negotiationResponse();
        assertThat(fixture.session(CLIENT).state().isUsed(HIGH, LOW)).isTrue();
    }

    @Test
    @DisplayName("with the trading day's ids used up: Unspecified, Session ids exhausted")
    void idsExhausted() {
        FixpSessionState state = fixture.session(CLIENT).state();
        for (int i = 0; i <= FixpSessionState.MAX_USED_IDS; i++) {
            state.begin(-1, i);
        }
        assertRejected(negotiateWith(TIMESTAMP, FlowType.Idempotent, CLIENT).negotiationReject(),
                NegotiationRejectCode.Unspecified, FixpEstablishment.IDS_EXHAUSTED);
    }

    @Test
    @DisplayName("FIXP's end-of-day cut clears the used ids: one used yesterday negotiates again")
    void endOfDay() {
        fixture.established().terminate(HIGH, LOW);
        fixture.poll();
        fixture.poll();
        TestClient next = fixture.connect();
        next.negotiate(HIGH + 1, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
        fixture.poll();
        next.negotiationResponse();
        next.terminate(HIGH + 1, LOW);
        fixture.poll();
        fixture.poll();

        fixture.acceptor.endOfDay();

        negotiateWith(TIMESTAMP, FlowType.Idempotent, CLIENT).negotiationResponse();
    }

    @Test
    @DisplayName("T-0439: an end-of-day cut asked for on another thread is made at the acceptor's next poll")
    void requestedEndOfDay() {
        fixture.established().terminate(HIGH, LOW);
        fixture.poll();
        fixture.poll();
        TestClient next = fixture.connect();
        next.negotiate(HIGH + 1, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
        fixture.poll();
        next.negotiationResponse();
        next.terminate(HIGH + 1, LOW);
        fixture.poll();
        fixture.poll();
        FixpSessionState state = fixture.session(CLIENT).state();
        assertThat(state.isUsed(HIGH, LOW)).isTrue();

        fixture.acceptor.requestEndOfDay();
        assertThat(state.isUsed(HIGH, LOW)).as("not before the poll").isTrue();
        assertThat(fixture.acceptor.poll()).as("the cut is work").isPositive();

        assertThat(state.isUsed(HIGH, LOW)).isFalse();
        assertThat(fixture.acceptor.poll()).as("made once").isZero();
    }

    @Test
    @DisplayName("Establish is answered with the venue's next number and the keepalive accepted")
    void established() {
        TestClient client = fixture.connect();
        client.negotiate(HIGH, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
        client.establish(HIGH, LOW, TIMESTAMP, KEEPALIVE_MILLIS, 1, CLIENT);
        fixture.poll();

        client.negotiationResponse();
        EstablishmentAckDecoder ack = client.establishmentAck();
        assertThat(ack.requestTimestamp()).isEqualTo(TIMESTAMP);
        assertThat(ack.keepaliveInterval()).isEqualTo(KEEPALIVE_MILLIS);
        assertThat(ack.nextSeqNo()).isEqualTo(1);
        assertThat(fixture.session(CLIENT).state().keepaliveMillis()).isEqualTo(KEEPALIVE_MILLIS);
        assertThat(fixture.events).containsExactly("established " + CLIENT);
    }

    @Test
    @DisplayName("Establish without a negotiated FIXP session, or with another id: Unnegotiated")
    void unnegotiated() {
        TestClient client = fixture.reestablished(1);
        assertRejected(client.establishmentReject(), EstablishmentRejectCode.Unnegotiated,
                FixpEstablishment.NOT_NEGOTIATED);
        assertClosed(client);

        fixture.established().terminate(HIGH, LOW);
        fixture.poll();
        fixture.poll();
        TestClient other = fixture.connect();
        other.establish(HIGH, LOW + 1, TIMESTAMP, KEEPALIVE_MILLIS, 1, CLIENT);
        fixture.poll();
        assertRejected(other.establishmentReject(), EstablishmentRejectCode.Unnegotiated,
                FixpEstablishment.NOT_NEGOTIATED);
    }

    @Test
    @DisplayName("FXS-8: Establish while established, on the same or another connection: AlreadyEstablished")
    void alreadyEstablished() {
        TestClient established = fixture.established();

        established.establish(HIGH, LOW, TIMESTAMP, KEEPALIVE_MILLIS, 1, CLIENT);
        fixture.poll();
        assertRejected(established.establishmentReject(), EstablishmentRejectCode.AlreadyEstablished,
                FixpEstablishment.SESSION_ESTABLISHED);

        TestClient second = fixture.reestablished(1);
        assertRejected(second.establishmentReject(), EstablishmentRejectCode.AlreadyEstablished,
                FixpEstablishment.SESSION_ESTABLISHED);
        assertClosed(second);
        assertThat(established.channel().isOpen()).isTrue();
    }

    @Test
    @DisplayName("FXS-6: a keepalive outside the bounds is refused, not clamped")
    void keepalive() {
        fixture.established().terminate(HIGH, LOW);
        fixture.poll();
        fixture.poll();
        long min = FixpFixture.SETTINGS.keepaliveMin().toMillis();
        long max = FixpFixture.SETTINGS.keepaliveMax().toMillis();

        for (final long keepalive : new long[] {min - 1, max + 1}) {
            TestClient client = fixture.connect();
            client.establish(HIGH, LOW, TIMESTAMP, keepalive, 1, CLIENT);
            fixture.poll();
            assertRejected(client.establishmentReject(), EstablishmentRejectCode.KeepaliveInterval,
                    FixpEstablishment.KEEPALIVE_OUT_OF_BOUNDS);
            assertClosed(client);
        }
        TestClient client = fixture.connect();
        client.establish(HIGH, LOW, TIMESTAMP, max, 1, CLIENT);
        fixture.poll();
        assertThat(client.establishmentAck().keepaliveInterval()).isEqualTo(max);
    }

    @Test
    @DisplayName("Establish's credentials: unknown, wrong, locked out, another session's on a negotiated connection")
    void establishCredentials() {
        TestClient negotiated = negotiateWith(TIMESTAMP, FlowType.Idempotent, CLIENT);
        negotiated.negotiationResponse();
        negotiated.establish(HIGH, LOW, TIMESTAMP, KEEPALIVE_MILLIS, 1, SECURE + ":" + PASSWORD);
        fixture.poll();
        assertRejected(negotiated.establishmentReject(), EstablishmentRejectCode.Credentials,
                FixpEstablishment.AUTHENTICATION_FAILED);
        assertClosed(negotiated);

        TestClient unknown = fixture.connect();
        unknown.establish(HIGH, LOW, TIMESTAMP, KEEPALIVE_MILLIS, 1, "NOBODY");
        fixture.poll();
        assertRejected(unknown.establishmentReject(), EstablishmentRejectCode.Credentials,
                FixpEstablishment.AUTHENTICATION_FAILED);

        for (int i = 0; i < 3; i++) {
            TestClient wrong = fixture.connect();
            wrong.establish(HIGH, LOW, TIMESTAMP, KEEPALIVE_MILLIS, 1, SECURE + ":wrong");
            fixture.poll();
            assertRejected(wrong.establishmentReject(), EstablishmentRejectCode.Credentials,
                    FixpEstablishment.AUTHENTICATION_FAILED);
        }
        TestClient locked = fixture.connect();
        locked.establish(HIGH, LOW, TIMESTAMP, KEEPALIVE_MILLIS, 1, SECURE + ":" + PASSWORD);
        fixture.poll();
        assertRejected(locked.establishmentReject(), EstablishmentRejectCode.Credentials,
                FixpEstablishment.LOCKED_OUT);
    }

    @Test
    @DisplayName("Establish's timestamp outside the skew: Unspecified, Timestamp out of window")
    void establishTimestamp() {
        TestClient client = negotiateWith(TIMESTAMP, FlowType.Idempotent, CLIENT);
        client.negotiationResponse();
        client.establish(HIGH, LOW, TIMESTAMP + FixpFixture.SETTINGS.timestampSkew().toNanos() + 1,
                KEEPALIVE_MILLIS, 1, CLIENT);
        fixture.poll();
        EstablishmentRejectDecoder reject = client.establishmentReject();
        assertThat(reject.code()).isEqualTo(EstablishmentRejectCode.Unspecified);
        assertThat(reject.reason()).isEqualTo(FixpEstablishment.TIMESTAMP_OUT_OF_WINDOW);
    }

    @Test
    @DisplayName("FXS-7: each logon gate refuses Establish with design §3.2's code and text")
    void logonGates() {
        negotiateWith(TIMESTAMP, FlowType.Idempotent, CLIENT).negotiationResponse();
        fixture.poll();
        fixture.advance(Duration.ofSeconds(6));
        fixture.poll();

        fixture.gates.setOverdueExpiryHold(() -> true);
        assertGate(FixpEstablishment.VENUE_RECOVERING);
        fixture.gates.setOverdueExpiryHold(() -> false);

        fixture.gates.setQuiescenceWaiting(true);
        assertGate(FixpEstablishment.VENUE_NOT_ACCEPTING);
        fixture.gates.setQuiescenceWaiting(false);

        fixture.pendingCancelAll.register(1, FixpFixture.VENUE, CLIENT, 1);
        assertGate(FixpEstablishment.CANCEL_ON_DISCONNECT_PENDING);
        fixture.pendingCancelAll.decrementAndClearIfZero(FixpFixture.VENUE, CLIENT);

        TestClient admitted = fixture.reestablished(1);
        admitted.establishmentAck();
    }

    @Test
    @DisplayName("FXS-7: while the venue recovers, Establish is refused: Unspecified, Venue recovering")
    void recovering() {
        try (FixpFixture recovering = new FixpFixture(FixpFixture.SETTINGS,
                FixpStores.inMemory(FixpFixture.GEOMETRY, FixpEvictionListener.warning()),
                new UnsupportedMessageReject(), false)) {
            TestClient client = recovering.connect();
            client.negotiate(HIGH, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
            client.establish(HIGH, LOW, TIMESTAMP, KEEPALIVE_MILLIS, 1, CLIENT);
            recovering.poll();
            client.negotiationResponse();
            assertRejected(client.establishmentReject(), EstablishmentRejectCode.Unspecified,
                    FixpEstablishment.VENUE_RECOVERING);
        }
    }

    private void assertGate(final String reason) {
        TestClient client = fixture.reestablished(1);
        assertRejected(client.establishmentReject(), EstablishmentRejectCode.Unspecified, reason);
        assertClosed(client);
        assertThat(fixture.session(CLIENT).state().status()).isEqualTo(Status.NEGOTIATED);
    }

    @Test
    @DisplayName("each gate's text: recovery and overdue expiry alike, quiescence, cancel-all, RFQ withdrawal")
    void gateTexts() {
        assertThat(FixpEstablishment.gateText(LogonGates.Cause.RECOVERING))
                .isEqualTo(FixpEstablishment.VENUE_RECOVERING);
        assertThat(FixpEstablishment.gateText(LogonGates.Cause.OVERDUE_EXPIRY))
                .isEqualTo(FixpEstablishment.VENUE_RECOVERING);
        assertThat(FixpEstablishment.gateText(LogonGates.Cause.QUIESCING))
                .isEqualTo(FixpEstablishment.VENUE_NOT_ACCEPTING);
        assertThat(FixpEstablishment.gateText(LogonGates.Cause.CANCEL_ALL_PENDING))
                .isEqualTo(FixpEstablishment.CANCEL_ON_DISCONNECT_PENDING);
        assertThat(FixpEstablishment.gateText(LogonGates.Cause.RFQ_WITHDRAWING))
                .isEqualTo(FixpEstablishment.RFQ_WITHDRAWING);
    }

    @Test
    @DisplayName("a finalized FIXP session cannot be established again: Unnegotiated")
    void finalized() {
        fixture.established().terminate(HIGH, LOW);
        fixture.poll();
        fixture.poll();
        fixture.session(CLIENT).state().status(Status.FINALIZED);

        assertRejected(fixture.reestablished(1).establishmentReject(), EstablishmentRejectCode.Unnegotiated,
                FixpEstablishment.NOT_NEGOTIATED);
    }
}
