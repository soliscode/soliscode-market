/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.file.Path;
import java.util.UUID;
import java.util.regex.Pattern;

/// Where the FIXP session layer keeps its files in Topologies B and C (Feature 042 tech design,
/// decisions 10 and 11), under the session persistence path (`market.persistence.session-path`):
///
/// - `fixp/<client-comp-id>/state.dat`, the configured session's [FixpSessionState];
/// - `fixp/<client-comp-id>/<session-id>.dat`, a FIXP session's [MappedFixpMessageStore], named by
///   its UUID.
///
/// Thread safety: stateless.
public final class FixpFiles {

    private static final Pattern COMP_ID = Pattern.compile("[A-Za-z0-9._-]+");

    private FixpFiles() {
    }

    /// Returns a configured session's directory.
    ///
    /// @param sessionPath the session persistence path
    /// @param clientCompId the configured session's client CompID
    /// @return the directory
    /// @throws IllegalArgumentException if the CompID cannot name a directory: empty, `.` or `..`, or
    ///     with a character other than a letter, digit, `.`, `_` or `-`
    public static Path sessionDirectory(final Path sessionPath, final String clientCompId) {
        if (!COMP_ID.matcher(clientCompId).matches() || ".".equals(clientCompId) || "..".equals(clientCompId)) {
            throw new IllegalArgumentException("FIXP session CompID '" + clientCompId
                    + "' cannot name a directory: letters, digits, '.', '_' and '-' only");
        }
        return sessionPath.resolve("fixp").resolve(clientCompId);
    }

    /// Returns a configured session's state file.
    ///
    /// @param sessionPath the session persistence path
    /// @param clientCompId the configured session's client CompID
    /// @return the file
    public static Path state(final Path sessionPath, final String clientCompId) {
        return sessionDirectory(sessionPath, clientCompId).resolve("state.dat");
    }

    /// Returns a FIXP session's store file.
    ///
    /// @param sessionPath the session persistence path
    /// @param clientCompId the configured session's client CompID
    /// @param sessionIdHigh the FIXP session id's high 64 bits
    /// @param sessionIdLow the FIXP session id's low 64 bits
    /// @return the file
    public static Path store(final Path sessionPath, final String clientCompId, final long sessionIdHigh,
            final long sessionIdLow) {
        return sessionDirectory(sessionPath, clientCompId).resolve(new UUID(sessionIdHigh, sessionIdLow) + ".dat");
    }
}
