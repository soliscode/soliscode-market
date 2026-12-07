/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.artiogen.decoder.TradeCaptureReportRequestDecoder;

import io.aeron.Publication;
import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0606 (ADR 064, section 2): the drop-copy role takes only drop-copy sessions of its partition's firms, and only
/// once it has caught up; a TradeCaptureReportRequest goes to drop copy, any other message is refused.
@Tag("unit")
class DropCopySessionHandlerTest {

    private final SessionRegistry registry = new SessionRegistry();
    private final DropCopyService service = mock(DropCopyService.class);
    private final AtomicBoolean ready = new AtomicBoolean(true);
    private DropCopySessionHandler handler;

    @BeforeEach
    void setUp() {
        registry.register(new SessionRegistry.SessionInfo("VENUE", "DC5", 5, SessionRegistry.SessionType.DROP_COPY,
                Set.of(), false));
        registry.register(new SessionRegistry.SessionInfo("VENUE", "DC6", 6, SessionRegistry.SessionType.DROP_COPY,
                Set.of(), false));
        registry.register(new SessionRegistry.SessionInfo("VENUE", "DC0", 0, SessionRegistry.SessionType.DROP_COPY,
                Set.of(), false));
        registry.register(new SessionRegistry.SessionInfo("VENUE", "OE5", 5,
                SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), false));
        handler = new DropCopySessionHandler(registry, Set.of(5), service, ready::get);
    }

    private static Session session(final String client) {
        Session session = mock(Session.class);
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("VENUE");
        when(key.remoteCompId()).thenReturn(client);
        when(session.compositeKey()).thenReturn(key);
        when(session.trySend(any(Encoder.class))).thenReturn(1L);
        return session;
    }

    @Test
    @DisplayName("a drop-copy session of the partition's firm logs on to drop copy")
    void aSessionOfThePartitionsFirmLogsOn() {
        Session session = session("DC5");
        handler.onSessionAcquired(session, null);
        verify(service).logon("VENUE->DC5", session, 5);
    }

    @Test
    @DisplayName("another firm's, firm 0's, an order-entry and an unknown session are logged out")
    void otherSessionsAreLoggedOut() {
        for (final String client : new String[] {"DC6", "DC0", "OE5", "NOBODY"}) {
            Session session = session(client);
            handler.onSessionAcquired(session, null);
            verify(session).logoutAndDisconnect(any(byte[].class));
        }
        verify(service, never()).logon(any(), any(), anyInt());
    }

    @Test
    @DisplayName("until drop copy has caught up, a Logon is logged out")
    void aLogonBeforeTheCatchUpIsLoggedOut() {
        ready.set(false);
        Session session = session("DC5");
        handler.onSessionAcquired(session, null);
        verify(session).logoutAndDisconnect(any(byte[].class));
        verify(service, never()).logon(any(), any(), anyInt());
    }

    @Test
    @DisplayName("a request goes to drop copy, any other message is refused, and a disconnect logs off")
    void messagesAndTheDisconnect() {
        Session session = session("DC5");
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[16]);
        handler.onMessage(buffer, 0, 16, 1, session, 0, TradeCaptureReportRequestDecoder.MESSAGE_TYPE, 0L, 0L, null);
        verify(service).onRequest(eq("VENUE->DC5"), any(), eq(0), eq(16));

        assertThat(handler.onMessage(buffer, 0, 16, 1, session, 0, 'D', 0L, 0L, null)).isEqualTo(Action.CONTINUE);
        verify(session).trySend(any(Encoder.class));
        // Codex's review: a reject refused for back-pressure has the message given again.
        when(session.trySend(any(Encoder.class))).thenReturn(Publication.BACK_PRESSURED);
        assertThat(handler.onMessage(buffer, 0, 16, 1, session, 0, 'D', 0L, 0L, null)).isEqualTo(Action.ABORT);

        handler.onDisconnect(1, session, DisconnectReason.REMOTE_DISCONNECT);
        verify(service).logoff("VENUE->DC5", session);
        handler.onTimeout(1, session);
        handler.onSlowStatus(1, session, true);
        handler.onSessionStart(session);
    }
}
