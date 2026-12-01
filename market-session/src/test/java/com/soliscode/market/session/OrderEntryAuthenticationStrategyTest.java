/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("accepts when authenticator returns true")
    void acceptsWhenAuthenticatorReturnsTrue() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "secret");
        OrderEntryAuthenticationStrategy strategy = new OrderEntryAuthenticationStrategy(auth, throttler());

        assertThat(strategy.authenticate(mockLogon("CLIENT1", "secret"))).isTrue();
    }

    @Test
    @DisplayName("the credential checks alone do not tell the Logon listener; logonAccepted does")
    void theCredentialChecksAloneDoNotTellTheLogonListener() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "secret");
        OrderEntryAuthenticationStrategy strategy = new OrderEntryAuthenticationStrategy(auth, throttler());
        java.util.List<String> told = new java.util.ArrayList<>();
        strategy.setLogonListener((compId, reset) -> told.add(compId));
        AbstractLogonDecoder logon = mockLogon("CLIENT1", "secret");

        assertThat(strategy.checkCredentials(logon)).isTrue();
        assertThat(told).isEmpty();

        strategy.logonAccepted(logon);
        assertThat(told).containsExactly("CLIENT1");
    }

    @Test
    @DisplayName("rejects when password wrong")
    void rejectsWhenPasswordWrong() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "secret");
        OrderEntryAuthenticationStrategy strategy = new OrderEntryAuthenticationStrategy(auth, throttler());

        assertThat(strategy.authenticate(mockLogon("CLIENT1", "wrong-password"))).isFalse();
    }

    @Test
    @DisplayName("accepts unregistered comp id")
    void acceptsUnregisteredCompId() {
        // PasswordAuthenticator's contract: no hash registered ⇒ allow without
        // password check (existing semantics from the QFJ-side ForceLogoutIoFilter).
        PasswordAuthenticator auth = new PasswordAuthenticator();
        OrderEntryAuthenticationStrategy strategy = new OrderEntryAuthenticationStrategy(auth, throttler());

        assertThat(strategy.authenticate(mockLogon("ROGUE", null))).isTrue();
    }

    @Test
    @DisplayName("rejects when password missing but registered")
    void rejectsWhenPasswordMissingButRegistered() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "secret");
        OrderEntryAuthenticationStrategy strategy = new OrderEntryAuthenticationStrategy(auth, throttler());

        assertThat(strategy.authenticate(mockLogon("CLIENT1", null))).isFalse();
    }

    /// T-0237 (the exchange model): a Logon continues its session unless it resets the numbers or
    /// starts them at 1.
    @Test
    @DisplayName("a logon continues its session unless it resets or starts at one")
    void aLogonContinuesItsSessionUnlessItResetsOrStartsAtOne() {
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
    @DisplayName("the first logon at one after the venue reset the numbers while logged off continues")
    void theFirstLogonAtOneAfterTheVenueResetTheNumbersWhileLoggedOffContinues() {
        OrderEntryAuthenticationStrategy strategy =
                new OrderEntryAuthenticationStrategy(new PasswordAuthenticator(), throttler());
        SequenceResets resets = new SequenceResets();
        strategy.setSequenceResets(resets);
        resets.reset(LocalDate.of(2026, 1, 5), List.of(new SequenceResets.Awaited("CLIENT1", "FIX.4.4"),
                new SequenceResets.Awaited("CLIENT1", "FIXT.1.1")));

        assertThat(strategy.startsAfresh(logonAt("CLIENT1", 1, false))).as("the first logon of the day").isFalse();
        assertThat(strategy.startsAfresh(logonAt("CLIENT2", 1, false))).as("another participant").isTrue();
        assertThat(strategy.startsAfresh(logonAt("CLIENT1", 1, true))).as("a reset is a reset").isTrue();
        resets.loggedOn("CLIENT1", "FIX.4.4");
        assertThat(strategy.startsAfresh(logonAt("CLIENT1", 1, false))).as("a later logon at 1").isTrue();
        AbstractLogonDecoder fixt = logonAt("CLIENT1", 1, false);
        when(fixt.header().beginString()).thenReturn("FIXT.1.1".toCharArray());
        when(fixt.header().beginStringLength()).thenReturn(8);
        assertThat(strategy.startsAfresh(fixt)).as("T-0182: its first in the other version").isFalse();
    }

    /// T-0280: after `max-auth-failures` failed Logons a SenderCompID is refused, even with the right
    /// password, until its lockout ends; then it logs on, and its count starts again.
    @Test
    @DisplayName("repeated failures lock the sender comp id out until the lockout ends")
    void repeatedFailuresLockTheSenderCompIdOutUntilTheLockoutEnds() {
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
    @DisplayName("a successful logon clears the count")
    void aSuccessfulLogonClearsTheCount() {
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

    /// T-0439 (Feature 042 Rule SET-1): a session configured for FIXP is refused on the FIX port, even
    /// with the right password, without a failure counted, and the logon listener is not told.
    @Test
    @DisplayName("SET-1: a FIXP session's CompID is refused on the FIX port, uncounted")
    void aFixpSessionIsRefusedOnTheFixPort() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("BIN1", "secret");
        AuthFailureThrottler throttler = throttler();
        OrderEntryAuthenticationStrategy strategy = new OrderEntryAuthenticationStrategy(auth, throttler);
        java.util.List<String> logons = new java.util.ArrayList<>();
        strategy.setLogonListener((compId, reset) -> logons.add(compId));
        strategy.setOtherProtocol("BIN1"::equals);

        assertThat(strategy.authenticate(mockLogon("BIN1", "secret"))).isFalse();
        assertThat(throttler.failureCount("BIN1")).isZero();
        assertThat(strategy.authenticate(mockLogon("FIX1", null))).as("a FIX session").isTrue();
        assertThat(logons).containsExactly("FIX1");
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
        when(header.beginString()).thenReturn("FIX.4.4".toCharArray());
        when(header.beginStringLength()).thenReturn(7);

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
