/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Set;

import org.jspecify.annotations.Nullable;

/// The authenticated actor responsible for a configuration or entity
/// change. Carried on every mutation command for audit and authorization.
///
/// Roles are stringly typed at this layer to keep `market-api`
/// dependency-free; role parsing and matching (including parameterized
/// roles like `FIRM_ADMIN(firmId=3)`) are handled by the admin layer
/// and the service implementations.
///
/// @param name human-readable identifier (admin username, admin CompId, etc.)
/// @param roles role strings granted to this principal
/// @param origin free-form origin descriptor (e.g. "rest:192.0.2.5",
///               "fix:ADMINCLIENT1", "jmx:local") — recorded for audit
public record Principal(
        String name,
        Set<String> roles,
        @Nullable String origin
) {

    /// System principal used for startup baseline loading and replayed
    /// commands. Has every role by convention; its authorization bypass
    /// is safe because baseline/replay only applies already-accepted
    /// values.
    public static final Principal SYSTEM =
            new Principal("system", Set.of("*"), "system");

    /// Returns true if this principal has either the named role or the
    /// wildcard `*` role.
    ///
    /// @param role role name to test
    /// @return true if the role is granted
    public boolean hasRole(final String role) {
        return roles.contains("*") || roles.contains(role);
    }
}
