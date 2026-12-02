/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.agrona.collections.ArrayUtil;
import org.agrona.collections.LongHashSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.aeron.security.Authenticator;
import io.aeron.security.SessionProxy;

/// T-0511 — refuses the cluster session of a client that does not speak this release's formats
/// ([ClusterFormatCredentials]), before anything of it reaches the log.
///
/// A client of a release before T-0511 gives no credentials. It does not read this release's
/// acknowledgements, so it would never learn that its requests are refused, and would send its
/// window of them again and again, each an entry in every member's log. Refused here, it fails to
/// connect, with an authentication error, and writes nothing.
///
/// Thread safety: the consensus module's thread only.
final class ClusterFormatAuthenticator implements Authenticator {

    private static final Logger LOG = LoggerFactory.getLogger(ClusterFormatAuthenticator.class);

    /// How long a session may take from its connect request to its connection.
    private static final long PENDING_MILLIS = 60_000L;

    /// The sessions whose credentials were accepted and that are not connected yet, in two
    /// generations: a session that never connects (it timed out, or the leader changed) leaves both
    /// within two periods, so the sets do not grow without bound.
    private LongHashSet accepted = new LongHashSet();
    private LongHashSet acceptedBefore = new LongHashSet();
    private long rotatedAtMs;
    private long refused;

    @Override
    public void onConnectRequest(final long sessionId, final byte[] encodedCredentials, final long nowMs) {
        if (nowMs - rotatedAtMs > PENDING_MILLIS) {
            LongHashSet oldest = acceptedBefore;
            oldest.clear();
            acceptedBefore = accepted;
            accepted = oldest;
            rotatedAtMs = nowMs;
        }
        if (ClusterFormatCredentials.matches(encodedCredentials)) {
            accepted.add(sessionId);
        } else if (refused++ == 0L) {
            LOG.error("A client that does not speak format version {} tried to connect and was refused: it is of "
                    + "another release. Stop it.", ClusterProtocol.FORMAT_VERSION);
        }
    }

    /// How many accepted sessions are waiting to connect.
    ///
    /// @return the count
    int pending() {
        return accepted.size() + acceptedBefore.size();
    }

    @Override
    public void onChallengeResponse(final long sessionId, final byte[] encodedCredentials, final long nowMs) {
        // No session is challenged.
    }

    @Override
    public void onConnectedSession(final SessionProxy sessionProxy, final long nowMs) {
        long sessionId = sessionProxy.sessionId();
        if (accepted.remove(sessionId) || acceptedBefore.remove(sessionId)) {
            sessionProxy.authenticate(ArrayUtil.EMPTY_BYTE_ARRAY);
        } else {
            sessionProxy.reject();
        }
    }

    @Override
    public void onChallengedSession(final SessionProxy sessionProxy, final long nowMs) {
        sessionProxy.reject();
    }
}
