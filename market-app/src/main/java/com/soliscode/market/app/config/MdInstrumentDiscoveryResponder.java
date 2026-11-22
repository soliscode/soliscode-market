/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;
import java.util.Objects;
import java.util.function.ToLongBiFunction;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.FeatureRejectText;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.session.InstrumentDiscovery;
import com.soliscode.market.session.SessionOutboundWriter;
import com.soliscode.market.session.artiogen.builder.BusinessMessageRejectEncoder;
import com.soliscode.market.session.artiogen.decoder.SecurityDefinitionRequestDecoder;
import com.soliscode.market.session.artiogen.decoder.SecurityListRequestDecoder;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// Feature 041 RD-6 / RD-7 (T-0294): answers instrument discovery on the market-data port, as the
/// order-entry port does. A `SecurityListRequest (35=x)` is answered with a `SecurityList (35=y)`
/// and a `SecurityDefinitionRequest (35=c)` with a `SecurityDefinition (35=d)`, both built by the
/// venue's [InstrumentDiscovery]. Each is gated by its feature-catalog value
/// (`cross-and-multileg: SECURITY_LIST_REQUEST` / `SECURITY_DEFINITION_REQUEST`); a disabled one
/// is refused with `BusinessMessageReject (35=j)`, `BusinessRejectReason=3`, as on order entry.
///
/// **FIXT.1.1 sessions.** The answers are built with the venue's FIX 4.4 encoders, which carry
/// `8=FIX.4.4`, and `Session.trySend(Encoder)` keeps the encoder's `BeginString`. On a session
/// whose `BeginString` is `FIXT.1.1` (the FIX 5.0 SP2 market-data dialect) the answer's header is
/// set to `FIXT.1.1`; Artio would otherwise not deliver it as a message of that session. The
/// application version is the session's `DefaultApplVerID`: the FIX 4.4 header has no
/// `ApplVerID (1128)`.
///
/// **Threading.** Called on the market-data library's poll thread; the decoders are reused.
/// Sends go through [SessionOutboundWriter#send], serialised with the market-data writer's sends
/// on the same publication.
final class MdInstrumentDiscoveryResponder {

    /// `MsgType (35) = x` as Artio's packed `long`.
    static final long MSG_TYPE_SECURITY_LIST_REQUEST = 'x';
    /// `MsgType (35) = c` as Artio's packed `long`.
    static final long MSG_TYPE_SECURITY_DEFINITION_REQUEST = 'c';
    private static final Logger LOG = LoggerFactory.getLogger(MdInstrumentDiscoveryResponder.class);
    /// `BusinessRejectReason (380) = 3`: unsupported message type.
    private static final int BUSINESS_REJECT_UNSUPPORTED_MESSAGE_TYPE = 3;
    private static final String BEGIN_STRING_FIXT11 = "FIXT.1.1";

    private final InstrumentDiscovery discovery;
    private final @Nullable MarketFeatureSet features;
    private final ToLongBiFunction<Session, Encoder> sender;
    private final SecurityListRequestDecoder listRequest = new SecurityListRequestDecoder();
    private final SecurityDefinitionRequestDecoder definitionRequest = new SecurityDefinitionRequestDecoder();
    private final MutableAsciiBuffer ascii = new MutableAsciiBuffer();

    /// Creates the responder, sending through [SessionOutboundWriter#send].
    ///
    /// @param discoveryArg the venue's instrument discovery
    /// @param featuresArg  the venue's feature catalog, or `null` (no catalog: both are answered)
    MdInstrumentDiscoveryResponder(final InstrumentDiscovery discoveryArg,
                                   final @Nullable MarketFeatureSet featuresArg) {
        this(discoveryArg, featuresArg, SessionOutboundWriter::send);
    }

    /// Creates the responder with the given sender (tests).
    ///
    /// @param discoveryArg the venue's instrument discovery
    /// @param featuresArg  the venue's feature catalog, or `null`
    /// @param senderArg    sends an encoder on a session, returning the Aeron position
    MdInstrumentDiscoveryResponder(final InstrumentDiscovery discoveryArg,
                                   final @Nullable MarketFeatureSet featuresArg,
                                   final ToLongBiFunction<Session, Encoder> senderArg) {
        this.discovery = Objects.requireNonNull(discoveryArg, "discovery");
        this.features = featuresArg;
        this.sender = Objects.requireNonNull(senderArg, "sender");
    }

    /// Whether `messageType` is one this responder answers.
    ///
    /// @param messageType Artio's packed message type
    /// @return `true` for 35=x and 35=c
    static boolean handles(final long messageType) {
        return messageType == MSG_TYPE_SECURITY_LIST_REQUEST || messageType == MSG_TYPE_SECURITY_DEFINITION_REQUEST;
    }

    /// Answers a `SecurityListRequest` or `SecurityDefinitionRequest`, or refuses it when its
    /// catalog value is disabled.
    ///
    /// @param messageType Artio's packed message type (35=x or 35=c)
    /// @param buffer      the message
    /// @param offset      its offset
    /// @param length      its length
    /// @param session     the session it came on
    void onMessage(final long messageType, final DirectBuffer buffer, final int offset, final int length,
                   final Session session) {
        try {
            answer(messageType, buffer, offset, length, session);
        } catch (final RuntimeException e) {
            // T-0343: never thrown to the library poller, whose every session would go unserved.
            LOG.warn("MD instrument discovery request not answered: session={}", session.id(), e);
        }
    }

    private void answer(final long messageType, final DirectBuffer buffer, final int offset, final int length,
                        final Session session) {
        final boolean list = messageType == MSG_TYPE_SECURITY_LIST_REQUEST;
        final CrossMultilegFeature gate = list
                ? CrossMultilegFeature.SECURITY_LIST_REQUEST : CrossMultilegFeature.SECURITY_DEFINITION_REQUEST;
        final MarketFeatureSet catalog = features;
        final List<? extends Encoder> answer;
        if (catalog != null && !catalog.supports(gate)) {
            LOG.info("MD {} refused (feature disabled): session={}", list ? "35=x" : "35=c", session.id());
            answer = List.of(new BusinessMessageRejectEncoder()
                    .refMsgType(list ? "x" : "c")
                    .businessRejectReason(BUSINESS_REJECT_UNSUPPORTED_MESSAGE_TYPE)
                    .text(FeatureRejectText.forValue(gate)));
        } else {
            ascii.wrap(buffer);
            if (list) {
                listRequest.reset();
                listRequest.decode(ascii, offset, length);
                answer = discovery.securityList(listRequest);
            } else {
                definitionRequest.reset();
                definitionRequest.decode(ascii, offset, length);
                answer = List.of(discovery.securityDefinition(definitionRequest));
            }
        }
        final String beginString = session.beginString();
        final boolean fixt = beginString != null && beginString.startsWith("FIXT");
        // T-0343: a SecurityList may be several fragments, sent in order; one not sent ends the answer.
        for (int i = 0; i < answer.size(); i++) {
            final Encoder message = answer.get(i);
            if (fixt) {
                message.header().beginString(BEGIN_STRING_FIXT11);
            }
            final long position = sender.applyAsLong(session, message);
            if (position < 0L) {
                LOG.warn("MD instrument discovery reply not sent (position={}): session={} message={} of {}",
                        position, session.id(), i + 1, answer.size());
                return;
            }
        }
    }
}
