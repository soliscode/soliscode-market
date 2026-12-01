/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.api.fixoe.spi.OePluginManifest;
import com.soliscode.market.session.OrderEntryAuthenticationStrategy;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.dialect.DialectIdentity;
import com.soliscode.market.session.dialect.SessionDialectResolver;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.OeSessionSetup;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.decoder.AbstractLogonDecoder;
import uk.co.real_logic.artio.decoder.SessionHeaderDecoder;
import uk.co.real_logic.artio.fixt.decoder.LogonDecoder;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.validation.AuthenticationProxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0181 (Feature 040 Rules NEG-1, NEG-2, design §6.1): the order-entry engine's Logon
/// authentication: the credentials first and silently refused, then the dialect, refused with a
/// `Logout` in the Logon's own `BeginString`, and the listener only for a Logon that passes both.
@Tag("unit")
class OrderEntryLogonAuthenticationStrategyTest {

    private static final String STANDARD = "fix.4.4.oe.standard";

    private final OrderEntryAuthenticationStrategy credentials = mock(OrderEntryAuthenticationStrategy.class);
    private final OeSessionDialects dialects = dialects(true);
    private final SessionRegistry registry = new SessionRegistry();
    private final OrderEntryLogonAuthenticationStrategy strategy =
            new OrderEntryLogonAuthenticationStrategy(credentials, dialects,
                    SessionArtioLibraryConfiguration.dropCopySessions(registry));
    private final AuthenticationProxy proxy = mock(AuthenticationProxy.class);

    private static OeSessionDialects dialects(final boolean negotiation) {
        OePluginManifest standard = new Fix44OeStandardPlugin().manifest();
        SessionDialectResolver resolver = new SessionDialectResolver(Map.of(),
                id -> STANDARD.equals(id) ? Optional.of(DialectIdentity.of(standard)) : Optional.empty(), STANDARD);
        return new OeSessionDialects(java.util.List.of(new Fix44OeStandardPlugin()), STANDARD, resolver,
                negotiation, OeSessionSetup.oneVersion("FIX.4.4"),
                new Fix44OeStandardPlugin());
    }

    @Test
    @DisplayName("a Logon with bad credentials is refused silently, before its dialect is looked at")
    void aLogonWithBadCredentialsIsRefusedSilently() {
        AbstractLogonDecoder logon = logon("FIXT.1.1", "CLIENT1");
        when(credentials.checkCredentials(logon)).thenReturn(false);

        strategy.authenticateAsync(logon, proxy);

        verify(proxy).reject();
        verify(proxy, never()).reject(any(), anyLong());
        verify(credentials, never()).logonAccepted(any());
    }

    @Test
    @DisplayName("a Logon that passes both is accepted, its listener told, and its dialect recorded")
    void aLogonThatPassesBothIsAccepted() {
        AbstractLogonDecoder logon = logon("FIX.4.4", "CLIENT1");
        when(credentials.checkCredentials(logon)).thenReturn(true);
        when(proxy.connectionId()).thenReturn(5L);

        strategy.authenticateAsync(logon, proxy);

        verify(proxy).accept();
        verify(credentials).logonAccepted(logon);
        dialects.onAcquired(1L, "CLIENT1", 5L, "FIX.4.4");
        assertThat(dialects.forSession(1L).formatId()).isEqualTo(STANDARD);
    }

    @Test
    @DisplayName("a FIXT.1.1 Logon to a FIX 4.4 dialect gets a FIXT.1.1 Logout with the reason, and no listener")
    void aFixtLogonToAFix44DialectGetsAFixtLogoutWithTheReason() {
        AbstractLogonDecoder logon = fixtLogon("CLIENT1", "9");
        when(credentials.checkCredentials(logon)).thenReturn(true);

        strategy.authenticateAsync(logon, proxy);

        ArgumentCaptor<Encoder> logout = ArgumentCaptor.forClass(Encoder.class);
        verify(proxy).reject(logout.capture(), eq(OrderEntryLogonAuthenticationStrategy.LOGOUT_LINGER_MS));
        assertThat(logout.getValue()).isInstanceOf(uk.co.real_logic.artio.fixt.builder.LogoutEncoder.class);
        assertThat(((uk.co.real_logic.artio.fixt.builder.LogoutEncoder) logout.getValue()).textAsString())
                .isEqualTo("BEGINSTRING_MISMATCH: expected=FIX.4.4 received=FIXT.1.1");
        verify(credentials, never()).logonAccepted(any());
        verify(proxy, never()).accept();
    }

    @Test
    @DisplayName("each refusal has an encoder of its own: Artio's framer encodes it later")
    void eachRefusalHasAnEncoderOfItsOwn() {
        AbstractLogonDecoder first = logon("FIX.4.2", "CLIENT1");
        AbstractLogonDecoder second = logon("FIX.4.2", "CLIENT2");
        when(credentials.checkCredentials(any())).thenReturn(true);

        strategy.authenticateAsync(first, proxy);
        strategy.authenticateAsync(second, proxy);

        ArgumentCaptor<Encoder> logouts = ArgumentCaptor.forClass(Encoder.class);
        verify(proxy, org.mockito.Mockito.times(2)).reject(logouts.capture(), anyLong());
        assertThat(logouts.getAllValues().get(0)).isNotSameAs(logouts.getAllValues().get(1));
    }

    @Test
    @DisplayName("a FIX.4.2 Logon gets its Logout under its own BeginString")
    void aFix42LogonGetsItsLogoutUnderItsOwnBeginString() {
        AbstractLogonDecoder logon = logon("FIX.4.2", "CLIENT1");
        when(credentials.checkCredentials(logon)).thenReturn(true);

        strategy.authenticateAsync(logon, proxy);

        ArgumentCaptor<Encoder> logout = ArgumentCaptor.forClass(Encoder.class);
        verify(proxy).reject(logout.capture(), anyLong());
        uk.co.real_logic.artio.builder.LogoutEncoder fix = (uk.co.real_logic.artio.builder.LogoutEncoder)
                logout.getValue();
        assertThat(fix.header().beginStringAsString()).isEqualTo("FIX.4.2");
        assertThat(fix.textAsString()).isEqualTo("BEGINSTRING_MISMATCH: expected=FIX.4.4 received=FIX.4.2");
    }

    @Test
    @DisplayName("with negotiation off, a Logon of another BeginString is refused silently")
    void withNegotiationOffAnotherBeginStringIsRefusedSilently() {
        OrderEntryLogonAuthenticationStrategy off = new OrderEntryLogonAuthenticationStrategy(credentials,
                dialects(false), (venue, client) -> false);
        AbstractLogonDecoder logon = logon("FIXT.1.1", "CLIENT1");
        when(credentials.checkCredentials(logon)).thenReturn(true);

        off.authenticateAsync(logon, proxy);

        verify(proxy).reject();
        verify(credentials, never()).logonAccepted(any());
    }

    @Test
    @DisplayName("T-0182: a drop-copy session is refused on this port, whatever its version, with no Logout, after "
            + "its password")
    void aDropCopySessionIsRefusedWhateverItsVersion() {
        register("VENUE", "DC1", SessionRegistry.SessionType.DROP_COPY);
        for (final String version : new String[] {"FIX.4.4", "FIXT.1.1", "FIX.4.2"}) {
            AuthenticationProxy refused = mock(AuthenticationProxy.class);
            AbstractLogonDecoder logon = logon(version, "DC1");
            when(credentials.checkCredentials(logon)).thenReturn(true);

            strategy.authenticateAsync(logon, refused);

            verify(credentials).checkCredentials(logon);
            verify(refused).reject();
            verify(refused, never()).reject(any(), anyLong());
            verify(refused, never()).accept();
        }
        verify(credentials, never()).logonAccepted(any());
    }

    @Test
    @DisplayName("T-0182: the same client CompID at another venue CompID, another type and an unknown one are not "
            + "refused, and one added later is")
    void onlyADropCopySessionIsRefused() {
        register("OTHER", "CLIENT1", SessionRegistry.SessionType.DROP_COPY);
        register("VENUE", "CLIENT2", SessionRegistry.SessionType.ORDER_ENTRY);
        when(credentials.checkCredentials(any())).thenReturn(true);
        for (final String client : new String[] {"CLIENT1", "CLIENT2", "UNKNOWN"}) {
            strategy.authenticateAsync(logon("FIX.4.4", client), proxy);
        }
        verify(proxy, org.mockito.Mockito.times(3)).accept();

        register("VENUE", "UNKNOWN", SessionRegistry.SessionType.DROP_COPY);
        strategy.authenticateAsync(logon("FIX.4.4", "UNKNOWN"), proxy);
        verify(proxy).reject();
    }

    private void register(final String venue, final String client, final SessionRegistry.SessionType type) {
        registry.register(new SessionRegistry.SessionInfo(venue, client, 7, type, Set.of(), false));
    }

    @Test
    @DisplayName("a closed connection's record is dropped")
    void aClosedConnectionsRecordIsDropped() {
        AbstractLogonDecoder logon = logon("FIX.4.4", "CLIENT1");
        when(credentials.checkCredentials(logon)).thenReturn(true);
        when(proxy.connectionId()).thenReturn(6L);
        strategy.authenticateAsync(logon, proxy);

        strategy.onDisconnect(1L, 6L, DisconnectReason.REMOTE_DISCONNECT);

        dialects.onLogonWithoutAcquisition(2L, "CLIENT1", 6L, "FIX.4.4");
        assertThat(dialects.forSession(2L)).as("no record bound").isSameAs(dialects.defaultDialect());
    }

    @Test
    @DisplayName("the synchronous authenticate is never used")
    void theSynchronousAuthenticateIsNeverUsed() {
        assertThatThrownBy(() -> strategy.authenticate(logon("FIX.4.4", "CLIENT1")))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("an empty DefaultApplVerID on a FIXT.1.1 Logon is absent")
    void anEmptyDefaultApplVerIdIsAbsent() {
        AbstractLogonDecoder logon = fixtLogon("CLIENT1", "");
        when(credentials.checkCredentials(logon)).thenReturn(true);

        strategy.authenticateAsync(logon, proxy);

        verify(proxy).reject(any(), anyLong());
    }

    private static AbstractLogonDecoder logon(final String beginString, final String senderCompId) {
        AbstractLogonDecoder logon = mock(AbstractLogonDecoder.class);
        SessionHeaderDecoder header = mock(SessionHeaderDecoder.class);
        when(logon.header()).thenReturn(header);
        when(header.beginString()).thenReturn(beginString.toCharArray());
        when(header.beginStringLength()).thenReturn(beginString.length());
        when(header.senderCompID()).thenReturn(senderCompId.toCharArray());
        when(header.senderCompIDLength()).thenReturn(senderCompId.length());
        when(header.targetCompID()).thenReturn("VENUE".toCharArray());
        when(header.targetCompIDLength()).thenReturn("VENUE".length());
        return logon;
    }

    private static AbstractLogonDecoder fixtLogon(final String senderCompId, final String defaultApplVerId) {
        LogonDecoder logon = mock(LogonDecoder.class);
        uk.co.real_logic.artio.fixt.decoder.HeaderDecoder header =
                mock(uk.co.real_logic.artio.fixt.decoder.HeaderDecoder.class);
        when(logon.header()).thenReturn(header);
        when(header.beginString()).thenReturn("FIXT.1.1".toCharArray());
        when(header.beginStringLength()).thenReturn("FIXT.1.1".length());
        when(header.senderCompID()).thenReturn(senderCompId.toCharArray());
        when(header.senderCompIDLength()).thenReturn(senderCompId.length());
        when(header.targetCompID()).thenReturn("VENUE".toCharArray());
        when(header.targetCompIDLength()).thenReturn("VENUE".length());
        when(logon.defaultApplVerID()).thenReturn(defaultApplVerId.toCharArray());
        when(logon.defaultApplVerIDLength()).thenReturn(defaultApplVerId.length());
        return logon;
    }
}
