/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

/// Validates that the client certificate CN matches the FIX SenderCompID when mTLS is enabled
/// (Rule S-08).
///
/// This is a stateless utility class; all state is in the QFJ session settings or the TLS
/// context injected by `market-app`.
///
/// Thread safety: stateless — safe for concurrent use from QFJ acceptor thread.
public final class CertificateCompIdValidator {

    private final boolean mtlsEnabled;

    /// Creates a validator with the given mTLS configuration.
    ///
    /// @param mtlsEnabledArg `true` if mutual TLS is enforced and CN must match SenderCompID
    public CertificateCompIdValidator(final boolean mtlsEnabledArg) {
        this.mtlsEnabled = mtlsEnabledArg;
    }

    /// Validates the certificate CN against the SenderCompID.
    ///
    /// @param senderCompId the FIX SenderCompID from the Logon message
    /// @param certificateCn the CN extracted from the client TLS certificate; may be `null`
    ///                      when mTLS is not enabled
    ///
    /// @return `true` if validation passes; `false` if mTLS is enabled and the CN
    ///         does not match the SenderCompID
    public boolean validate(final String senderCompId, final @Nullable String certificateCn) {
        if (!mtlsEnabled) {
            return true;
        }
        if (certificateCn == null || certificateCn.isEmpty()) {
            return false;
        }
        return senderCompId.equals(certificateCn);
    }
}
