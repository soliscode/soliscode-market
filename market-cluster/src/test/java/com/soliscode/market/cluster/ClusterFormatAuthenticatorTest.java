/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.aeron.security.SessionProxy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0511 — the members refuse the session of a client that does not give this release's format
/// version. `MatchingClusterIncarnationTest` shows it on a cluster.
@Tag("unit")
class ClusterFormatAuthenticatorTest {

    private final ClusterFormatAuthenticator authenticator = new ClusterFormatAuthenticator();

    @Test
    @DisplayName("a session with this release's credentials is authenticated, and one with others or none rejected")
    void aSessionWithThisReleasesCredentialsIsAuthenticated() {
        authenticator.onConnectRequest(1L, new ClusterFormatCredentials().encodedCredentials(), 1_000L);
        authenticator.onConnectRequest(2L, new byte[0], 1_000L);
        authenticator.onConnectRequest(3L, new byte[] {'M', 'K', 'T', 99}, 1_000L);
        Proxy ours = new Proxy(1L);
        Proxy none = new Proxy(2L);
        Proxy other = new Proxy(3L);

        authenticator.onConnectedSession(ours, 1_001L);
        authenticator.onConnectedSession(none, 1_001L);
        authenticator.onConnectedSession(other, 1_001L);
        authenticator.onChallengeResponse(1L, new byte[0], 1_002L);

        assertThat(ours.calls).containsExactly("authenticate");
        assertThat(none.calls).containsExactly("reject");
        assertThat(other.calls).containsExactly("reject");
        assertThat(authenticator.pending()).as("an authenticated session is no longer pending").isZero();

        Proxy challenged = new Proxy(1L);
        authenticator.onChallengedSession(challenged, 1_003L);
        assertThat(challenged.calls).as("no session is challenged").containsExactly("reject");
    }

    @Test
    @DisplayName("a session that never connects is forgotten after two periods, so the set does not grow")
    void aSessionThatNeverConnectsIsForgotten() {
        byte[] credentials = new ClusterFormatCredentials().encodedCredentials();
        authenticator.onConnectRequest(1L, credentials, 100_000L);
        assertThat(authenticator.pending()).isEqualTo(1);

        authenticator.onConnectRequest(2L, credentials, 170_000L);
        assertThat(authenticator.pending()).as("one period later it is still known").isEqualTo(2);
        Proxy late = new Proxy(1L);
        authenticator.onConnectedSession(late, 170_001L);
        assertThat(late.calls).containsExactly("authenticate");

        authenticator.onConnectRequest(3L, credentials, 240_000L);
        authenticator.onConnectRequest(4L, credentials, 310_000L);
        assertThat(authenticator.pending()).as("session 2 never connected and is gone").isEqualTo(2);
        Proxy gone = new Proxy(2L);
        authenticator.onConnectedSession(gone, 310_001L);
        assertThat(gone.calls).as("too late: its connect request is forgotten").containsExactly("reject");
    }

    @Test
    @DisplayName("the credentials are four bytes that name the format version")
    void theCredentialsNameTheFormatVersion() {
        ClusterFormatCredentials credentials = new ClusterFormatCredentials();

        assertThat(credentials.encodedCredentials()).containsExactly('M', 'K', 'T', ClusterProtocol.FORMAT_VERSION);
        assertThat(credentials.onChallenge(new byte[] {1})).isEmpty();
        assertThat(ClusterFormatCredentials.matches(credentials.encodedCredentials())).isTrue();
        assertThat(ClusterFormatCredentials.matches(new byte[0])).isFalse();
    }

    @Test
    @DisplayName("T-0543: a session with the credentials of format 4, the release before, is rejected")
    void aSessionOfTheFormatBeforeIsRejected() {
        byte[] before = {'M', 'K', 'T', 4};
        assertThat(ClusterProtocol.FORMAT_VERSION).isEqualTo(5);
        assertThat(ClusterFormatCredentials.matches(before)).isFalse();
        authenticator.onConnectRequest(7L, before, 1_000L);
        Proxy old = new Proxy(7L);

        authenticator.onConnectedSession(old, 1_001L);

        assertThat(old.calls).containsExactly("reject");
    }

    /// Records what the authenticator did with a session.
    private static final class Proxy implements SessionProxy {
        private final long sessionId;
        private final List<String> calls = new ArrayList<>();

        Proxy(final long sessionIdArg) {
            this.sessionId = sessionIdArg;
        }

        @Override
        public long sessionId() {
            return sessionId;
        }

        @Override
        public boolean challenge(final byte[] encodedChallenge) {
            calls.add("challenge");
            return true;
        }

        @Override
        public boolean authenticate(final byte[] encodedPrincipal) {
            calls.add("authenticate");
            return true;
        }

        @Override
        public void reject() {
            calls.add("reject");
        }
    }
}
