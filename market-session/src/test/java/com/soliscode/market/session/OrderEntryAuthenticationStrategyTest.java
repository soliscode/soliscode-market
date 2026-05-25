package com.soliscode.market.session;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.decoder.AbstractLogonDecoder;
import uk.co.real_logic.artio.decoder.SessionHeaderDecoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// Verifies [OrderEntryAuthenticationStrategy] accept/reject behavior
/// against the [PasswordAuthenticator] backend. Mocks
/// [AbstractLogonDecoder] so the test doesn't depend on a specific
/// Logon-wire-byte layout or generated decoder ctor.
@Tag("unit")
class OrderEntryAuthenticationStrategyTest {

    @Test
    void accepts_whenAuthenticatorReturnsTrue() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "secret");
        OrderEntryAuthenticationStrategy strategy = new OrderEntryAuthenticationStrategy(auth);

        assertThat(strategy.authenticate(mockLogon("CLIENT1", "secret"))).isTrue();
    }

    @Test
    void rejects_whenPasswordWrong() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "secret");
        OrderEntryAuthenticationStrategy strategy = new OrderEntryAuthenticationStrategy(auth);

        assertThat(strategy.authenticate(mockLogon("CLIENT1", "wrong-password"))).isFalse();
    }

    @Test
    void accepts_unregisteredCompId() {
        // PasswordAuthenticator's contract: no hash registered ⇒ allow without
        // password check (existing semantics from the QFJ-side ForceLogoutIoFilter).
        PasswordAuthenticator auth = new PasswordAuthenticator();
        OrderEntryAuthenticationStrategy strategy = new OrderEntryAuthenticationStrategy(auth);

        assertThat(strategy.authenticate(mockLogon("ROGUE", null))).isTrue();
    }

    @Test
    void rejects_whenPasswordMissingButRegistered() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "secret");
        OrderEntryAuthenticationStrategy strategy = new OrderEntryAuthenticationStrategy(auth);

        assertThat(strategy.authenticate(mockLogon("CLIENT1", null))).isFalse();
    }

    /// Builds a mock `AbstractLogonDecoder` with the given SenderCompID
    /// and Password. `password == null` configures
    /// `decoder.hasPassword()` to return `false`.
    private static AbstractLogonDecoder mockLogon(final String senderCompId, final String password) {
        SessionHeaderDecoder header = mock(SessionHeaderDecoder.class);
        when(header.senderCompID()).thenReturn(senderCompId.toCharArray());
        when(header.senderCompIDLength()).thenReturn(senderCompId.length());

        AbstractLogonDecoder logon = mock(AbstractLogonDecoder.class);
        when(logon.header()).thenReturn(header);
        if (password == null) {
            when(logon.hasPassword()).thenReturn(false);
        } else {
            when(logon.hasPassword()).thenReturn(true);
            when(logon.password()).thenReturn(password.toCharArray());
            when(logon.passwordLength()).thenReturn(password.length());
        }
        return logon;
    }
}
