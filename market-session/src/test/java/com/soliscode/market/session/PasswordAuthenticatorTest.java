/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `PasswordAuthenticator` — bcrypt-hash verification and no-password-configured paths.
@Tag("unit")
class PasswordAuthenticatorTest {

    @Test
    @DisplayName("authenticate returns true when no hash registered")
    void authenticateReturnsTrueWhenNoHashRegistered() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        assertThat(auth.authenticate("CLIENT1", "anypassword")).isTrue();
    }

    @Test
    @DisplayName("authenticate returns false when hash registered and password null")
    void authenticateReturnsFalseWhenHashRegisteredAndPasswordNull() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "secret");
        assertThat(auth.authenticate("CLIENT1", null)).isFalse();
    }

    @Test
    @DisplayName("authenticate returns false when hash registered and password empty")
    void authenticateReturnsFalseWhenHashRegisteredAndPasswordEmpty() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "secret");
        assertThat(auth.authenticate("CLIENT1", "")).isFalse();
    }

    @Test
    @DisplayName("authenticate returns true when password matches hash")
    void authenticateReturnsTrueWhenPasswordMatchesHash() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "correct");
        assertThat(auth.authenticate("CLIENT1", "correct")).isTrue();
    }

    @Test
    @DisplayName("authenticate returns false when password does not match hash")
    void authenticateReturnsFalseWhenPasswordDoesNotMatchHash() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "correct");
        assertThat(auth.authenticate("CLIENT1", "wrong")).isFalse();
    }

    @Test
    @DisplayName("authenticate returns true for different comp id when that comp id has no hash")
    void authenticateReturnsTrueForDifferentCompIdWhenThatCompIdHasNoHash() {
        PasswordAuthenticator auth = new PasswordAuthenticator();
        auth.register("CLIENT1", "secret");
        assertThat(auth.authenticate("CLIENT2", "anything")).isTrue();
    }
}
