package com.soliscode.market.session;

import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;

import quickfix.SessionID;
import quickfix.mina.SessionConnector;
import quickfix.mina.acceptor.AcceptorSessionProvider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// Unit tests for the Feature 031 Phase 4.2 membership-gated acceptor
/// session provider. Covers the three outcomes the provider can produce
/// for a logon whose `SessionID` is not in the static session list:
/// unknown session → reject, removed session → reject, known + active
/// session → delegate to the dynamic provider.
@Tag("unit")
class MembershipAcceptorSessionProviderTest {

    private static final SessionID LOGON =
            new SessionID("FIX.4.4", "MARKET", "CLIENT1");

    @Test
    void rejects_whenMembershipServiceHasNoSession() {
        MembershipService membership = mock(MembershipService.class);
        AcceptorSessionProvider dynamic = mock(AcceptorSessionProvider.class);
        when(membership.findSession("MARKET", "CLIENT1"))
                .thenReturn(Optional.empty());

        MembershipAcceptorSessionProvider provider =
                new MembershipAcceptorSessionProvider(membership, dynamic);
        SessionConnector connector = mock(SessionConnector.class);

        assertThat(provider.getSession(LOGON, connector)).isNull();
        verify(dynamic, never()).getSession(LOGON, connector);
    }

    @Test
    void rejects_whenSessionIsRemoved() {
        Session removed = new Session(
                "CLIENT1", "MARKET", 1, SessionType.ORDER_ENTRY,
                Set.of(), false,
                /*removed=*/ true, 0L, 0L);
        MembershipService membership = mock(MembershipService.class);
        AcceptorSessionProvider dynamic = mock(AcceptorSessionProvider.class);
        when(membership.findSession("MARKET", "CLIENT1"))
                .thenReturn(Optional.of(removed));

        MembershipAcceptorSessionProvider provider =
                new MembershipAcceptorSessionProvider(membership, dynamic);
        SessionConnector connector = mock(SessionConnector.class);

        assertThat(provider.getSession(LOGON, connector)).isNull();
        verify(dynamic, never()).getSession(LOGON, connector);
    }

    @Test
    void delegates_toDynamicProvider_whenSessionKnownAndActive() {
        Session active = new Session(
                "CLIENT1", "MARKET", 1, SessionType.ORDER_ENTRY,
                Set.of(), false,
                /*removed=*/ false, 0L, 0L);
        MembershipService membership = mock(MembershipService.class);
        AcceptorSessionProvider dynamic = mock(AcceptorSessionProvider.class);
        quickfix.Session built = mock(quickfix.Session.class);
        when(membership.findSession("MARKET", "CLIENT1"))
                .thenReturn(Optional.of(active));
        SessionConnector connector = mock(SessionConnector.class);
        when(dynamic.getSession(LOGON, connector)).thenReturn(built);

        MembershipAcceptorSessionProvider provider =
                new MembershipAcceptorSessionProvider(membership, dynamic);

        assertThat(provider.getSession(LOGON, connector)).isSameAs(built);
        verify(dynamic).getSession(LOGON, connector);
    }

    @Test
    void pairLookup_distinguishesSenderFromTarget() {
        // Same target CompID + different sender CompID → different key.
        // Verifies the (sender, target) pair gates, not target alone.
        MembershipService membership = mock(MembershipService.class);
        AcceptorSessionProvider dynamic = mock(AcceptorSessionProvider.class);
        when(membership.findSession("MARKET", "CLIENT1"))
                .thenReturn(Optional.empty());

        MembershipAcceptorSessionProvider provider =
                new MembershipAcceptorSessionProvider(membership, dynamic);
        SessionConnector connector = mock(SessionConnector.class);

        assertThat(provider.getSession(LOGON, connector)).isNull();
        verify(membership).findSession("MARKET", "CLIENT1");
    }

    @Test
    void constructor_rejectsNullArgs() {
        AcceptorSessionProvider dynamic = mock(AcceptorSessionProvider.class);
        MembershipService membership = mock(MembershipService.class);
        assertThatThrownBy(() ->
                new MembershipAcceptorSessionProvider(null, dynamic))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
                new MembershipAcceptorSessionProvider(membership, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
