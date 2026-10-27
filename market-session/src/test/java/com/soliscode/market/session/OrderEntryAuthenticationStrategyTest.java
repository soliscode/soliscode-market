package com.soliscode.market.session;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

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
        OrderEntryAuthenticationStrategy strategy = new OrderEntryAuthenticationStrategy(auth, throttler());

        assertThat(strategy.authenticate(mockLogon("CLIENT1", "secret"))).isTrue();
    }

    @Test
    void rejects_whenPasswordWrong() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "secret");
        OrderEntryAuthenticationStrategy strategy = new OrderEntryAuthenticationStrategy(auth, throttler());

        assertThat(strategy.authenticate(mockLogon("CLIENT1", "wrong-password"))).isFalse();
    }

    @Test
    void accepts_unregisteredCompId() {
        // PasswordAuthenticator's contract: no hash registered ⇒ allow without
        // password check (existing semantics from the QFJ-side ForceLogoutIoFilter).
        PasswordAuthenticator auth = new PasswordAuthenticator();
        OrderEntryAuthenticationStrategy strategy = new OrderEntryAuthenticationStrategy(auth, throttler());

        assertThat(strategy.authenticate(mockLogon("ROGUE", null))).isTrue();
    }

    @Test
    void rejects_whenPasswordMissingButRegistered() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "secret");
        OrderEntryAuthenticationStrategy strategy = new OrderEntryAuthenticationStrategy(auth, throttler());

        assertThat(strategy.authenticate(mockLogon("CLIENT1", null))).isFalse();
    }

    /// T-0237 (the exchange model): a Logon continues its session unless it resets the numbers or
    /// starts them at 1.
    @Test
    void aLogon_continuesItsSession_unlessItResetsOrStartsAtOne() {
        OrderEntryAuthenticationStrategy strategy =
                new OrderEntryAuthenticationStrategy(new PasswordAuthenticator(), throttler());

        assertThat(strategy.startsAfresh(logonAt("CLIENT1", 12, false))).as("continues at 12").isFalse();
        assertThat(strategy.startsAfresh(logonAt("CLIENT1", 12, true))).as("ResetSeqNumFlag=Y").isTrue();
        assertThat(strategy.startsAfresh(logonAt("CLIENT1", 1, false))).as("starts again at 1").isTrue();
    }

    /// T-0237: after the venue reset a logged-off participant's numbers at the end of the day, its
    /// first Logon, at 1, continues the session (the reports made since are numbered from 1); its
    /// next Logon at 1 starts afresh again.
    @Test
    void theFirstLogonAtOne_afterTheVenueResetTheNumbersWhileLoggedOff_continues() {
        OrderEntryAuthenticationStrategy strategy =
                new OrderEntryAuthenticationStrategy(new PasswordAuthenticator(), throttler());
        SequenceResets resets = new SequenceResets();
        strategy.setSequenceResets(resets);
        resets.reset(LocalDate.of(2026, 1, 5), List.of("CLIENT1"));

        assertThat(strategy.startsAfresh(logonAt("CLIENT1", 1, false))).as("the first logon of the day").isFalse();
        assertThat(strategy.startsAfresh(logonAt("CLIENT2", 1, false))).as("another participant").isTrue();
        assertThat(strategy.startsAfresh(logonAt("CLIENT1", 1, true))).as("a reset is a reset").isTrue();
        resets.loggedOn("CLIENT1");
        assertThat(strategy.startsAfresh(logonAt("CLIENT1", 1, false))).as("a later logon at 1").isTrue();
    }

    /// T-0280: after `max-auth-failures` failed Logons a SenderCompID is refused, even with the right
    /// password, until its lockout ends; then it logs on, and its count starts again.
    @Test
    void repeatedFailures_lockTheSenderCompIdOut_untilTheLockoutEnds() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "secret");
        AtomicLong now = new AtomicLong();
        AuthFailureThrottler throttler = new AuthFailureThrottler(3, Duration.ofSeconds(60), Duration.ofSeconds(300),
                now::get);
        OrderEntryAuthenticationStrategy strategy = new OrderEntryAuthenticationStrategy(auth, throttler);

        for (int i = 0; i < 3; i++) {
            assertThat(strategy.authenticate(mockLogon("CLIENT1", "wrong"))).isFalse();
        }
        assertThat(strategy.authenticate(mockLogon("CLIENT1", "secret"))).as("locked out").isFalse();
        assertThat(strategy.authenticate(mockLogon("CLIENT2", null))).as("another SenderCompID").isTrue();

        now.addAndGet(Duration.ofSeconds(300).toNanos());
        assertThat(strategy.authenticate(mockLogon("CLIENT1", "secret"))).as("after the lockout").isTrue();
        assertThat(throttler.failureCount("CLIENT1")).isZero();
    }

    /// T-0280: a successful Logon clears the count, so failures either side of it don't add up.
    @Test
    void aSuccessfulLogon_clearsTheCount() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "secret");
        OrderEntryAuthenticationStrategy strategy = new OrderEntryAuthenticationStrategy(auth, throttler());

        for (int i = 0; i < 4; i++) {
            assertThat(strategy.authenticate(mockLogon("CLIENT1", "wrong"))).isFalse();
        }
        assertThat(strategy.authenticate(mockLogon("CLIENT1", "secret"))).isTrue();
        for (int i = 0; i < 4; i++) {
            assertThat(strategy.authenticate(mockLogon("CLIENT1", "wrong"))).isFalse();
        }
        assertThat(strategy.authenticate(mockLogon("CLIENT1", "secret"))).as("not locked out").isTrue();
    }

    /// The venue's default lockout: 5 failures within 60 s lock out for 300 s.
    private static AuthFailureThrottler throttler() {
        return new AuthFailureThrottler(5, Duration.ofSeconds(60), Duration.ofSeconds(300));
    }

    private static AbstractLogonDecoder logonAt(final String senderCompId, final int msgSeqNum, final boolean reset) {
        AbstractLogonDecoder logon = mockLogon(senderCompId, null);
        when(logon.header().msgSeqNum()).thenReturn(msgSeqNum);
        when(logon.hasResetSeqNumFlag()).thenReturn(reset);
        when(logon.resetSeqNumFlag()).thenReturn(reset);
        return logon;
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
