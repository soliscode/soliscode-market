/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.agrona.collections.ArrayUtil;

import io.aeron.security.CredentialsSupplier;

/// T-0511 — what a client of the matching cluster gives when it opens its session: the version of
/// the formats it speaks ([ClusterProtocol#FORMAT_VERSION]). A member refuses a session that gives
/// another, or none ([ClusterFormatAuthenticator]), so a client of another release never writes an
/// entry to the log.
///
/// The credentials are four bytes: `M`, `K`, `T`, then the version.
///
/// Thread safety: immutable.
final class ClusterFormatCredentials implements CredentialsSupplier {

    private static final byte[] CREDENTIALS = {'M', 'K', 'T', (byte) ClusterProtocol.FORMAT_VERSION};

    /// Whether credentials are those of a client of this release.
    ///
    /// @param encodedCredentials what the client gave when it connected
    /// @return whether they name this release's format version
    static boolean matches(final byte[] encodedCredentials) {
        return java.util.Arrays.equals(CREDENTIALS, encodedCredentials);
    }

    @Override
    public byte[] encodedCredentials() {
        return CREDENTIALS.clone();
    }

    @Override
    public byte[] onChallenge(final byte[] encodedChallenge) {
        return ArrayUtil.EMPTY_BYTE_ARRAY;
    }
}
