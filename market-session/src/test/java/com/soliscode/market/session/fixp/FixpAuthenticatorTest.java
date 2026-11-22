/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.AuthFailureThrottler;
import com.soliscode.market.session.PasswordAuthenticator;
import com.soliscode.market.session.fixp.FixpAuthenticator.Credentials;
import com.soliscode.market.session.fixp.FixpAuthenticator.Outcome;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 042 FXS-4, FXS-7: credentials as `<client-comp-id>[:<password>]`, through the FIX path's
/// authenticator and lockout.
@Tag("unit")
class FixpAuthenticatorTest {

    private static Credentials parse(final String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return Credentials.parse(new UnsafeBuffer(bytes), 0, bytes.length);
    }

    @Test
    @DisplayName("credentials name the CompID, then the password after the first colon; no CompID, none")
    void parsing() {
        assertThat(parse("CLIENT1")).isEqualTo(new Credentials("CLIENT1", null));
        assertThat(parse("CLIENT1:pa:ss")).isEqualTo(new Credentials("CLIENT1", "pa:ss"));
        assertThat(parse("CLIENT1:")).isEqualTo(new Credentials("CLIENT1", ""));
        assertThat(parse("Ünï")).isEqualTo(new Credentials("Ünï", null));
        assertThat(parse(":secret")).isNull();
        assertThat(parse("")).isNull();
    }

    @Test
    @DisplayName("the password never reaches a log")
    void toStringHidesPassword() {
        assertThat(parse("CLIENT1:secret")).hasToString("Credentials[compId=CLIENT1]");
    }

    @Test
    @DisplayName("a failure counts, a success clears the count, and a locked-out CompID is refused unchecked")
    void outcomes() {
        PasswordAuthenticator passwords = new PasswordAuthenticator();
        passwords.register("CLIENT1", "secret");
        AuthFailureThrottler throttler = new AuthFailureThrottler(2, Duration.ofMinutes(1), Duration.ofMinutes(1));
        FixpAuthenticator authenticator = new FixpAuthenticator(passwords, throttler);

        assertThat(authenticator.check(parse("CLIENT1:wrong"))).isEqualTo(Outcome.FAILED);
        assertThat(throttler.failureCount("CLIENT1")).isEqualTo(1);
        assertThat(authenticator.check(parse("CLIENT1:secret"))).isEqualTo(Outcome.ACCEPTED);
        assertThat(throttler.failureCount("CLIENT1")).isZero();
        assertThat(authenticator.check(parse("CLIENT1"))).isEqualTo(Outcome.FAILED);
        assertThat(authenticator.check(parse("CLIENT1:wrong"))).isEqualTo(Outcome.FAILED);
        assertThat(authenticator.check(parse("CLIENT1:secret"))).isEqualTo(Outcome.LOCKED_OUT);
        assertThat(authenticator.check(parse("OTHER"))).isEqualTo(Outcome.ACCEPTED);
    }
}
