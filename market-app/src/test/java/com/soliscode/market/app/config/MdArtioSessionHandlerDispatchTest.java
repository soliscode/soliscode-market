/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/// T-0423 — how [MdArtioSessionHandler] dispatches a single-symbol `35=V` by its
/// `SubscriptionRequestType`, drops a malformed one, and (T-0266) records the session's
/// subscriptions and makes a restored session's requests again.
@Tag("unit")
final class MdArtioSessionHandlerDispatchTest {

    private static final char SOH = (char) 0x01;
    private static final long MSG_TYPE_V = 'V';

    private MdRequestReceiver receiver;
    private MdSessionStates states;
    private Session session;

    @BeforeEach
    void setUp() {
        receiver = mock(MdRequestReceiver.class);
        states = mock(MdSessionStates.class);
        session = mock(Session.class);
        when(session.id()).thenReturn(7L);
        final CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("MARKET");
        when(key.remoteCompId()).thenReturn("CLIENT");
        when(session.compositeKey()).thenReturn(key);
    }

    @Test
    @DisplayName("a subscribe is dispatched and recorded with the whole message")
    void aSubscribeIsDispatchedAndRecordedWithTheWholeMessage() {
        final byte[] message = request("262=REQ-1", "263=1", "265=1", "55=AAPL");

        send(recording(), message);

        verify(receiver).onSubscribe(eq(session), any(byte[].class), eq(4), any(byte[].class), eq(5),
                eq(true), eq(1), anyInt());
        verify(states).requested("CLIENT", "REQ-1", message);
    }

    @Test
    @DisplayName("a replay request is dispatched as a replay and not recorded")
    void aReplayRequestIsDispatchedAsAReplayAndNotRecorded() {
        send(recording(), request("262=REQ-2", "263=1", "55=AAPL", "1182=5", "1183=9"));

        verify(receiver).onReplayRequest(eq(session), any(byte[].class), eq(4), any(byte[].class), eq(5),
                eq(5L), eq(9L));
        verify(receiver, never()).onSubscribe(any(), any(), anyInt(), any(), anyInt(), anyBoolean(), anyInt(),
                anyInt());
        verifyNoInteractions(states);
    }

    @Test
    @DisplayName("an unsubscribe is dispatched and its recorded request cancelled")
    void anUnsubscribeIsDispatchedAndItsRecordedRequestCancelled() {
        send(recording(), request("262=REQ-3", "263=2", "55=AAPL"));

        verify(receiver).onUnsubscribe(eq(session), any(byte[].class), eq(4), any(byte[].class), eq(5));
        verify(states).cancelled("CLIENT", "REQ-3");
    }

    @Test
    @DisplayName("an unsupported subscription request type is discarded")
    void anUnsupportedSubscriptionRequestTypeIsDiscarded() {
        send(recording(), request("262=REQ-4", "263=0", "55=AAPL"));

        verifyNoInteractions(receiver);
        verifyNoInteractions(states);
    }

    @Test
    @DisplayName("a request with no MDReqID is neither dispatched nor recorded")
    void aRequestWithNoMdReqIdIsNeitherDispatchedNorRecorded() {
        send(recording(), request("263=1", "55=AAPL"));

        verifyNoInteractions(receiver);
        verifyNoInteractions(states);
    }

    @Test
    @DisplayName("a request with no symbol is discarded")
    void aRequestWithNoSymbolIsDiscarded() {
        send(new MdArtioSessionHandler(receiver), request("262=REQ-5", "263=1"));

        verifyNoInteractions(receiver);
    }

    @Test
    @DisplayName("a request naming an instrument by SecurityID with no instrument service is refused")
    void aRequestNamingAnInstrumentBySecurityIdWithNoInstrumentServiceIsRefused() {
        send(new MdArtioSessionHandler(receiver), request("262=REQ-6", "263=1", "48=037833100", "22=1"));

        verify(receiver).onInstrumentRefused(eq(session), any(byte[].class), eq(5), eq(true), anyString());
        verify(receiver, never()).onSubscribe(any(), any(), anyInt(), any(), anyInt(), anyBoolean(), anyInt(),
                anyInt());
    }

    @Test
    @DisplayName("a message whose ApplVerID the validator refuses is dropped")
    void aMessageWhoseApplVerIdTheValidatorRefusesIsDropped() {
        final MdApplVerIdValidator validator = mock(MdApplVerIdValidator.class);
        when(validator.validate(eq(session), any(byte[].class), anyInt())).thenReturn(false);

        send(new MdArtioSessionHandler(receiver, validator), request("262=REQ-7", "263=1", "1128=7", "55=AAPL"));

        verify(validator).validate(eq(session), any(byte[].class), eq(1));
        verifyNoInteractions(receiver);
    }

    @Test
    @DisplayName("a message that is not a market data request is ignored")
    void aMessageThatIsNotAMarketDataRequestIsIgnored() {
        final MdArtioSessionHandler handler = recording();
        final byte[] message = request("262=REQ-8", "263=1", "55=AAPL");

        handler.onMessage(new UnsafeBuffer(message), 0, message.length, 1, session, 0,
                'D', 0L, 0L, mock(OnMessageInfo.class));

        verifyNoInteractions(receiver);
        verifyNoInteractions(states);
    }

    @Test
    @DisplayName("a restored session's recorded requests are made again once, at its start")
    void aRestoredSessionsRecordedRequestsAreMadeAgainOnceAtItsStart() {
        final MdArtioSessionHandler handler = new MdArtioSessionHandler(receiver, null, states,
                List.of(request("262=REQ-9", "263=1", "55=AAPL"), request("262=REQ-A", "263=1", "55=MSFT")));

        handler.onSessionStart(session);
        handler.onSessionStart(session);

        verify(receiver, times(2)).onSubscribe(eq(session), any(byte[].class), eq(4), any(byte[].class), eq(5),
                eq(false), eq(1), anyInt());
        verifyNoInteractions(states);
    }

    @Test
    @DisplayName("a session started with nothing recorded makes no request")
    void aSessionStartedWithNothingRecordedMakesNoRequest() {
        recording().onSessionStart(session);

        verifyNoInteractions(receiver);
    }

    private MdArtioSessionHandler recording() {
        return new MdArtioSessionHandler(receiver, null, states, List.of());
    }

    private void send(final MdArtioSessionHandler handler, final byte[] message) {
        handler.onMessage(new UnsafeBuffer(message), 0, message.length, 1, session, 0,
                MSG_TYPE_V, 0L, 0L, mock(OnMessageInfo.class));
    }

    /// A `35=V` with the standard header and the given fields, `146=1` before the symbol.
    private static byte[] request(final String... fields) {
        final StringBuilder body = new StringBuilder()
                .append("35=V").append(SOH).append("34=2").append(SOH)
                .append("49=CLIENT").append(SOH).append("56=MARKET").append(SOH)
                .append("52=20260105-12:00:00.000").append(SOH)
                .append("146=1").append(SOH);
        for (final String field : fields) {
            body.append(field).append(SOH);
        }
        final String unchecked = "8=FIX.4.4" + SOH + "9=" + body.length() + SOH + body;
        int sum = 0;
        for (final byte b : unchecked.getBytes(StandardCharsets.US_ASCII)) {
            sum += b & 0xFF;
        }
        return (unchecked + "10=" + String.format("%03d", sum & 0xFF) + SOH).getBytes(StandardCharsets.US_ASCII);
    }
}
