package com.soliscode.market.session;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `PasswordAuthenticator` — bcrypt-hash verification and no-password-configured paths.
@Tag("unit")
class PasswordAuthenticatorTest {

    @Test
    void authenticate_returnsTrue_whenNoHashRegistered() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        assertThat(auth.authenticate("CLIENT1", "anypassword")).isTrue();
    }

    @Test
    void authenticate_returnsFalse_whenHashRegistered_andPasswordNull() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "secret");
        assertThat(auth.authenticate("CLIENT1", null)).isFalse();
    }

    @Test
    void authenticate_returnsFalse_whenHashRegistered_andPasswordEmpty() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "secret");
        assertThat(auth.authenticate("CLIENT1", "")).isFalse();
    }

    @Test
    void authenticate_returnsTrue_whenPasswordMatchesHash() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "correct");
        assertThat(auth.authenticate("CLIENT1", "correct")).isTrue();
    }

    @Test
    void authenticate_returnsFalse_whenPasswordDoesNotMatchHash() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "correct");
        assertThat(auth.authenticate("CLIENT1", "wrong")).isFalse();
    }

    @Test
    void authenticate_returnsTrue_forDifferentCompId_whenThatCompIdHasNoHash() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "secret");
        assertThat(auth.authenticate("CLIENT2", "anything")).isTrue();
    }
}
