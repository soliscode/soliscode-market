/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.util.Map;
import java.util.UUID;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.VenueClock;
import com.soliscode.market.session.LogonGates;
import com.soliscode.market.session.fixp.FixpAuthenticator.Credentials;
import com.soliscode.market.session.fixp.FixpAuthenticator.Outcome;
import com.soliscode.market.session.fixp.FixpConnection.Phase;
import com.soliscode.market.session.fixp.FixpSessionState.Status;
import com.soliscode.market.session.fixp.sbe.session.generated.EstablishDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.EstablishmentRejectCode;
import com.soliscode.market.session.fixp.sbe.session.generated.FlowType;
import com.soliscode.market.session.fixp.sbe.session.generated.NegotiateDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.NegotiationRejectCode;

/// Negotiate and Establish (Feature 042 FXS-4 to FXS-8, design §3.1, §3.2).
///
/// **Negotiate**, on a connection that has neither negotiated nor established: the credentials
/// name a configured session and pass the authenticator (Credentials), the timestamp is within the
/// skew of the venue clock (Unspecified), the client's flow is Idempotent (FlowTypeNotSupported), no
/// connection is attached to the configured session (Unspecified, `Session established`), the id was
/// not used in the trading day (DuplicateId). Then the new FIXP session supersedes the old one
/// ([FixpSession#negotiate]) and NegotiationResponse names the venue's flow, Recoverable.
///
/// **Establish**: the credentials as for Negotiate, the timestamp, the id the configured session's
/// current FIXP session's, negotiated and not finalized (Unnegotiated), no other connection attached
/// (AlreadyEstablished), the keepalive within the bounds (KeepaliveInterval), then the logon gates
/// with the codes and texts of design §3.2.
///
/// A refusal closes the connection, apart from a Negotiate or Establish on an established one,
/// which is refused and leaves it undisturbed (FXS-8).
///
/// Thread safety: none; the acceptor's thread.
final class FixpEstablishment {

    static final String AUTHENTICATION_FAILED = "Authentication failed";
    static final String LOCKED_OUT = "Too many authentication failures";
    static final String TIMESTAMP_OUT_OF_WINDOW = "Timestamp out of window";
    static final String FLOW_NOT_SUPPORTED = "Flow type not supported";
    static final String SESSION_ESTABLISHED = "Session established";
    static final String ALREADY_NEGOTIATED = "Already negotiated";
    static final String DUPLICATE_ID = "Duplicate session id";
    static final String IDS_EXHAUSTED = "Session ids exhausted";
    static final String NEGOTIATE_FAILED = "Store write failed";
    static final String NOT_NEGOTIATED = "Session not negotiated";
    static final String KEEPALIVE_OUT_OF_BOUNDS = "Keepalive interval out of bounds";
    static final String VENUE_RECOVERING = "Venue recovering";
    static final String VENUE_NOT_ACCEPTING = "Venue not accepting sessions";
    static final String CANCEL_ON_DISCONNECT_PENDING = "Cancel on disconnect pending";
    static final String RFQ_WITHDRAWING = "RFQ quotes being withdrawn";

    private static final Logger LOG = LoggerFactory.getLogger(FixpEstablishment.class);

    private final FixpSettings settings;
    private final Map<String, FixpSession> sessions;
    private final FixpAuthenticator authenticator;
    private final LogonGates gates;
    private final VenueClock clock;
    private final NegotiateDecoder negotiate = new NegotiateDecoder();
    private final EstablishDecoder establish = new EstablishDecoder();
    /// T-0522 (ADR 057, section 5): this gateway's number on a matching cluster; 0 elsewhere.
    private volatile int ownGateway;

    FixpEstablishment(final FixpSettings settingsArg, final Map<String, FixpSession> sessionsArg,
            final FixpAuthenticator authenticatorArg, final LogonGates gatesArg, final VenueClock clockArg) {
        this.settings = settingsArg;
        this.sessions = sessionsArg;
        this.authenticator = authenticatorArg;
        this.gates = gatesArg;
        this.clock = clockArg;
    }

    /// Returns the text of an Establish refused by a logon gate (design §3.2).
    ///
    /// @param cause the gate's cause
    /// @return the text
    static String gateText(final LogonGates.Cause cause) {
        return switch (cause) {
            case RECOVERING, OVERDUE_EXPIRY -> VENUE_RECOVERING;
            case QUIESCING -> VENUE_NOT_ACCEPTING;
            case CANCEL_ALL_PENDING -> CANCEL_ON_DISCONNECT_PENDING;
            case RFQ_WITHDRAWING -> RFQ_WITHDRAWING;
        };
    }

    void negotiate(final FixpConnection connection, final DirectBuffer buffer, final int body, final int blockLength,
            final int version, final int end) {
        NegotiateDecoder request = negotiate.wrap(buffer, body, blockLength, version);
        int idAt = body + NegotiateDecoder.sessionIdEncodingOffset();
        long high = FixpSessionMessages.sessionIdHigh(buffer, idAt);
        long low = FixpSessionMessages.sessionIdLow(buffer, idAt);
        long timestamp = request.timestamp();
        int credentialsAt = request.limit() + NegotiateDecoder.credentialsHeaderLength();
        if (credentialsAt > end || credentialsAt + request.credentialsLength() > end) {
            connection.decodingError(FixpConnection.TRUNCATED);
            return;
        }
        Credentials credentials = Credentials.parse(buffer, credentialsAt, request.credentialsLength());
        if (connection.phase() != Phase.CONNECTED) {
            boolean established = connection.phase() == Phase.ESTABLISHED;
            connection.negotiationRejected(high, low, timestamp, NegotiationRejectCode.Unspecified,
                    established ? SESSION_ESTABLISHED : ALREADY_NEGOTIATED, !established);
            return;
        }
        FixpSession session = credentials == null ? null : sessions.get(credentials.compId());
        if (session == null || credentials == null || session.isRemoved()) {
            refuse(connection, high, low, timestamp, NegotiationRejectCode.Credentials, AUTHENTICATION_FAILED,
                    credentials);
            return;
        }
        Outcome outcome = authenticator.check(credentials);
        if (outcome != Outcome.ACCEPTED) {
            refuse(connection, high, low, timestamp, NegotiationRejectCode.Credentials,
                    outcome == Outcome.LOCKED_OUT ? LOCKED_OUT : AUTHENTICATION_FAILED, credentials);
            return;
        }
        if (!refuseNegotiate(connection, session, request.clientFlowRaw(), high, low, timestamp)) {
            begin(connection, session, high, low, timestamp);
        }
    }

    /// T-0522 (ADR 057, section 5): refuses the Negotiate of a session that another gateway serves.
    ///
    /// @return whether it was refused
    private boolean otherGateway(final FixpConnection connection, final FixpSession session,
            final long high, final long low, final long timestamp) {
        int assigned = session.info().gateway();
        if (ownGateway <= 0 || assigned == ownGateway) {
            return false;
        }
        String text = "Session " + session.compId() + " is served by gateway " + assigned
                + ", not by this gateway (" + ownGateway + "): negotiate with gateway " + assigned;
        LOG.warn("FIXP {}: Negotiate refused: {}", session.compId(), text);
        connection.negotiationRejected(high, low, timestamp, NegotiationRejectCode.Unspecified, text, true);
        return true;
    }

    /// T-0522 (ADR 057, section 5): sets this gateway's number on a matching cluster; a Negotiate of
    /// a session assigned to another gateway is then refused with a text that names it.
    ///
    /// @param gateway the gateway's number, its producer id
    void ownGateway(final int gateway) {
        this.ownGateway = gateway;
    }

    /// The checks after authentication; returns whether one refused.
    private boolean refuseNegotiate(final FixpConnection connection, final FixpSession session, final short flow,
            final long high, final long low, final long timestamp) {
        if (otherGateway(connection, session, high, low, timestamp)) {
            return true;
        }
        NegotiationRejectCode code;
        String reason;
        if (outOfWindow(timestamp)) {
            code = NegotiationRejectCode.Unspecified;
            reason = TIMESTAMP_OUT_OF_WINDOW;
        } else if (flow != FlowType.Idempotent.value()) {
            code = NegotiationRejectCode.FlowTypeNotSupported;
            reason = FLOW_NOT_SUPPORTED;
        } else if (session.isConnected()) {
            code = NegotiationRejectCode.Unspecified;
            reason = SESSION_ESTABLISHED;
        } else if (session.isTaken(high, low)) {
            code = NegotiationRejectCode.DuplicateId;
            reason = DUPLICATE_ID;
        } else if (session.state().usedIdsFull()) {
            code = NegotiationRejectCode.Unspecified;
            reason = IDS_EXHAUSTED;
        } else {
            return false;
        }
        LOG.warn("FIXP {}: Negotiate refused ({}): {}", session.compId(), code, reason);
        connection.negotiationRejected(high, low, timestamp, code, reason, true);
        return true;
    }

    private void begin(final FixpConnection connection, final FixpSession session, final long high,
            final long low, final long timestamp) {
        try {
            session.negotiate(high, low);
        } catch (final RuntimeException e) {
            LOG.error("FIXP {}: cannot start a FIXP session", session.compId(), e);
            connection.negotiationRejected(high, low, timestamp, NegotiationRejectCode.Unspecified, NEGOTIATE_FAILED,
                    true);
            return;
        }
        LOG.info("FIXP {}: negotiated FIXP session {}", session.compId(), new UUID(high, low));
        connection.negotiated(session, high, low, timestamp);
    }

    private void refuse(final FixpConnection connection, final long high, final long low, final long timestamp,
            final NegotiationRejectCode code, final String reason, final @Nullable Credentials credentials) {
        LOG.warn("FIXP {}: Negotiate refused ({}): {}", credentials, code, reason);
        connection.negotiationRejected(high, low, timestamp, code, reason, true);
    }

    @SuppressWarnings("ReferenceEquality")
    void establish(final FixpConnection connection, final DirectBuffer buffer, final int body, final int blockLength,
            final int version, final int end) {
        EstablishDecoder request = establish.wrap(buffer, body, blockLength, version);
        int idAt = body + EstablishDecoder.sessionIdEncodingOffset();
        long high = FixpSessionMessages.sessionIdHigh(buffer, idAt);
        long low = FixpSessionMessages.sessionIdLow(buffer, idAt);
        long timestamp = request.timestamp();
        int credentialsAt = request.limit() + EstablishDecoder.credentialsHeaderLength();
        if (credentialsAt > end || credentialsAt + request.credentialsLength() > end) {
            connection.decodingError(FixpConnection.TRUNCATED);
            return;
        }
        Credentials credentials = Credentials.parse(buffer, credentialsAt, request.credentialsLength());
        if (connection.phase() == Phase.ESTABLISHED) {
            connection.establishmentRejected(high, low, timestamp, EstablishmentRejectCode.AlreadyEstablished,
                    SESSION_ESTABLISHED, false);
            return;
        }
        FixpSession session = credentials == null ? null : sessions.get(credentials.compId());
        FixpSession negotiated = connection.session();
        if (session == null || credentials == null || session.isRemoved()
                || (negotiated != null && negotiated != session)) {
            refuse(connection, high, low, timestamp, EstablishmentRejectCode.Credentials, AUTHENTICATION_FAILED,
                    credentials);
            return;
        }
        Outcome outcome = authenticator.check(credentials);
        if (outcome != Outcome.ACCEPTED) {
            refuse(connection, high, low, timestamp, EstablishmentRejectCode.Credentials,
                    outcome == Outcome.LOCKED_OUT ? LOCKED_OUT : AUTHENTICATION_FAILED, credentials);
            return;
        }
        long keepalive = request.keepaliveInterval();
        if (!refuseEstablish(connection, session, high, low, timestamp, keepalive)) {
            connection.established(session, high, low, timestamp, keepalive, request.nextSeqNo());
        }
    }

    /// The checks after authentication; returns whether one refused.
    @SuppressWarnings("ReferenceEquality")
    private boolean refuseEstablish(final FixpConnection connection, final FixpSession session, final long high,
            final long low, final long timestamp, final long keepaliveMillis) {
        FixpSessionState state = session.state();
        FixpConnection attached = session.connection();
        LogonGates.Cause cause = null;
        EstablishmentRejectCode code = EstablishmentRejectCode.Unspecified;
        String reason;
        if (outOfWindow(timestamp)) {
            reason = TIMESTAMP_OUT_OF_WINDOW;
        } else if (state.status() != Status.NEGOTIATED || state.sessionIdHigh() != high
                || state.sessionIdLow() != low) {
            code = EstablishmentRejectCode.Unnegotiated;
            reason = NOT_NEGOTIATED;
        } else if (attached != null && attached != connection) {
            code = EstablishmentRejectCode.AlreadyEstablished;
            reason = SESSION_ESTABLISHED;
        } else if (keepaliveMillis < settings.keepaliveMin().toMillis()
                || keepaliveMillis > settings.keepaliveMax().toMillis()) {
            code = EstablishmentRejectCode.KeepaliveInterval;
            reason = KEEPALIVE_OUT_OF_BOUNDS;
        } else {
            cause = gates.check(session.info().senderCompId(), session.info().targetCompId());
            if (cause == null) {
                return false;
            }
            reason = gateText(cause);
        }
        LOG.warn("FIXP {}: Establish refused ({}): {}{}", session.compId(), code, reason,
                cause == null ? "" : " (" + cause.logText() + ")");
        connection.establishmentRejected(high, low, timestamp, code, reason, true);
        return true;
    }

    private void refuse(final FixpConnection connection, final long high, final long low, final long timestamp,
            final EstablishmentRejectCode code, final String reason, final @Nullable Credentials credentials) {
        LOG.warn("FIXP {}: Establish refused ({}): {}", credentials, code, reason);
        connection.establishmentRejected(high, low, timestamp, code, reason, true);
    }

    private boolean outOfWindow(final long timestamp) {
        long now = clock.nanos();
        long skew = settings.timestampSkew().toNanos();
        return timestamp < now - skew || timestamp > now + skew;
    }
}
