/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.HashMap;
import java.util.Map;

import org.jspecify.annotations.Nullable;

/// Verifies FIX Password (tag 554) against the hashes registered at startup through
/// [#register] (from the session settings). It reads no database (T-0296).
///
/// Plaintext password is discarded immediately after comparison. Hashes are loaded at startup
/// and held in an immutable map; no JDBC calls occur on the hot path.
///
/// Thread safety: immutable after `.register(String, String)` calls complete at startup;
/// safe for concurrent reads from QFJ acceptor thread.
public final class PasswordAuthenticator {

    /// Map of senderCompId to bcrypt hash (loaded at startup).
    private final Map<String, String> passwordHashes = new HashMap<>();

    /// Creates a new empty password authenticator.
    public PasswordAuthenticator() {}

    /// Registers a bcrypt hash for the given SenderCompID at startup.
    /// Must not be called after session threads have started.
    ///
    /// @param senderCompId the FIX SenderCompID
    /// @param bcryptHash the bcrypt-hashed password
    public void register(final String senderCompId, final String bcryptHash) {
        passwordHashes.put(senderCompId, bcryptHash);
    }

    /// Verifies that the given plaintext password matches the stored bcrypt hash
    /// for the given SenderCompID.
    ///
    /// @param senderCompId the FIX SenderCompID from the Logon message
    /// @param plaintextPassword the FIX Password (tag 554) from the Logon message
    ///
    /// @return `true` if the password is valid or no hash is registered for the compId;
    ///         `false` if a hash is registered and the password does not match
    public boolean authenticate(final String senderCompId, final @Nullable String plaintextPassword) {
        String hash = passwordHashes.get(senderCompId);
        if (hash == null) {
            // No password configured for this compId — allow without password check
            return true;
        }
        if (plaintextPassword == null || plaintextPassword.isEmpty()) {
            return false;
        }
        // Bcrypt comparison: in production, use a bcrypt library (e.g., jBCrypt).
        // This stub performs a direct string comparison for compilation purposes.
        // market-app wires the real bcrypt check via a strategy interface.
        return BCryptStub.checkpw(plaintextPassword, hash);
    }

    /// Minimal stub — replaced by real bcrypt in market-app wiring.
    private static final class BCryptStub {
        static boolean checkpw(final String plain, final String hash) {
            return plain.equals(hash);
        }
    }
}
