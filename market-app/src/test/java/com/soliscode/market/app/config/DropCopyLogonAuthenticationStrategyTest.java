/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import com.soliscode.market.session.OrderEntryAuthenticationStrategy;
import com.soliscode.market.session.SessionRegistry;

import uk.co.real_logic.artio.decoder.AbstractLogonDecoder;
import uk.co.real_logic.artio.decoder.SessionHeaderDecoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0182: only a session configured for drop copy may log on at the drop-copy port.
@Tag("unit")
class DropCopyLogonAuthenticationStrategyTest {

    private final OrderEntryAuthenticationStrategy credentials = mock(OrderEntryAuthenticationStrategy.class);
    private final SessionRegistry registry = new SessionRegistry();
    private final DropCopyLogonAuthenticationStrategy strategy = new DropCopyLogonAuthenticationStrategy(credentials,
            SessionArtioLibraryConfiguration.dropCopySessions(registry));

    @Test
    @DisplayName("a drop-copy session is accepted, and told of after its password is checked")
    void aDropCopySessionIsAccepted() {
        register("VENUE", "COPY", SessionRegistry.SessionType.DROP_COPY);
        AbstractLogonDecoder logon = logon("COPY");
        when(credentials.checkCredentials(logon)).thenReturn(true);

        assertThat(strategy.authenticate(logon)).isTrue();

        InOrder order = inOrder(credentials);
        order.verify(credentials).checkCredentials(logon);
        order.verify(credentials).logonAccepted(logon);
    }

    @Test
    @DisplayName("any other session is refused after its password, and never told of as accepted")
    void anyOtherSessionIsRefused() {
        register("VENUE", "CLIENT", SessionRegistry.SessionType.ORDER_ENTRY);
        register("OTHER", "ELSEWHERE", SessionRegistry.SessionType.DROP_COPY);
        when(credentials.checkCredentials(any())).thenReturn(true);
        for (final String client : new String[] {"CLIENT", "ELSEWHERE", "UNKNOWN"}) {
            AbstractLogonDecoder logon = logon(client);
            assertThat(strategy.authenticate(logon)).as(client).isFalse();
            verify(credentials).checkCredentials(logon);
        }
        verify(credentials, never()).logonAccepted(any());

        register("VENUE", "UNKNOWN", SessionRegistry.SessionType.DROP_COPY); // added while the venue runs
        assertThat(strategy.authenticate(logon("UNKNOWN"))).isTrue();
    }

    @Test
    @DisplayName("a wrong password is refused before the session's type is looked at")
    void aWrongPasswordIsRefusedFirst() {
        AbstractLogonDecoder logon = mock(AbstractLogonDecoder.class);

        assertThat(strategy.authenticate(logon)).isFalse();

        verify(logon, never()).header();
        verify(credentials, never()).logonAccepted(any());
    }

    private void register(final String venue, final String client, final SessionRegistry.SessionType type) {
        registry.register(new SessionRegistry.SessionInfo(venue, client, 7, type, Set.of(), false));
    }

    private static AbstractLogonDecoder logon(final String client) {
        AbstractLogonDecoder logon = mock(AbstractLogonDecoder.class);
        SessionHeaderDecoder header = mock(SessionHeaderDecoder.class);
        when(logon.header()).thenReturn(header);
        when(header.senderCompID()).thenReturn(client.toCharArray());
        when(header.senderCompIDLength()).thenReturn(client.length());
        when(header.targetCompID()).thenReturn("VENUE".toCharArray());
        when(header.targetCompIDLength()).thenReturn("VENUE".length());
        return logon;
    }
}
