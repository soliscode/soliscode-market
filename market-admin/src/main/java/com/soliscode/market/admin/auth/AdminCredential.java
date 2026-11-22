/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.auth;

import java.util.List;
import java.util.Set;

import com.soliscode.market.api.Principal;

/// Feature 031 Phase 3 — one credential entry in the admin REST
/// credentials file. Parsed from
/// `market.admin.rest.credentials-path` YAML by `AdminCredentialsStore`.
///
/// @param name   principal audit name (recorded on every mutation)
/// @param apiKey the `X-Admin-Key` header value that authenticates this
///               principal (plain text; Phase 3 does not hash)
/// @param roles  role strings granted to this principal
///               (`VENUE_OPERATOR`, `RISK_ADMIN`, `FIRM_ADMIN:<firmId>`)
public record AdminCredential(String name, String apiKey, List<String> roles) {

    /// Compact constructor — enforces non-blank name + apiKey and a
    /// non-null roles list. Empty roles list is permitted (no-op actor).
    public AdminCredential {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("AdminCredential.name must be non-blank");
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("AdminCredential.apiKey must be non-blank (name=" + name + ")");
        }
        roles = roles != null ? List.copyOf(roles) : List.of();
    }

    /// Builds a `Principal` from this credential with the given origin.
    ///
    /// @param origin free-form origin descriptor (e.g. `"rest:10.0.0.4"`)
    /// @return the principal
    public Principal toPrincipal(final String origin) {
        return new Principal(name, Set.copyOf(roles), origin);
    }
}
