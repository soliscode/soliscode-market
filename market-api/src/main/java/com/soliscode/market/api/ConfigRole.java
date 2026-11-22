/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Set;

import org.jspecify.annotations.Nullable;

/// Three-role authorization model for `SystemConfigService`,
/// `MembershipService`, and `InstrumentService` mutations. See
/// [ADR 015](../../../../../../../../docs/system-design/system/decisions/015-config-service.md)
/// §Authorization.
///
/// - `VENUE_OPERATOR` — full access to every key, every entity, every
///   instrument. Venue-wide operational role.
/// - `RISK_ADMIN` — risk limits (system-wide and per-firm/account),
///   firm suspension / resume.
/// - `FIRM_ADMIN` — parameterized per firm. Grants a firm's sessions,
///   firm-level non-risk fields, the firm's accounts' non-risk fields.
///   Encoded in `Principal.roles` as the string `"FIRM_ADMIN:<firmId>"`
///   since `market-api` does not model per-firm identity at this layer.
public enum ConfigRole {

    /// Full venue-operator access. Implicitly grants everything.
    VENUE_OPERATOR,

    /// Risk-admin access — risk limits, firm suspension / resume.
    RISK_ADMIN,

    /// Firm-scoped admin access. Parameterized by firmId at authorization
    /// time (stored in `Principal.roles` as `"FIRM_ADMIN:<firmId>"`).
    FIRM_ADMIN;

    /// String prefix used to encode `FIRM_ADMIN(firmId)` inside
    /// `Principal.roles`. Full encoding is `"FIRM_ADMIN:" + firmId`.
    public static final String FIRM_ADMIN_PREFIX = "FIRM_ADMIN:";

    /// Returns true if the given principal is granted this role, with the
    /// optional `firmId` constraint applied when this role is `FIRM_ADMIN`.
    ///
    /// Matching rules:
    /// - `VENUE_OPERATOR` always satisfies any other role.
    /// - `VENUE_OPERATOR` matches only when the principal has role
    ///   `"VENUE_OPERATOR"` or the wildcard `"*"`.
    /// - `RISK_ADMIN` matches when the principal has role `"RISK_ADMIN"`
    ///   or `"VENUE_OPERATOR"` (VENUE_OPERATOR subsumes RISK_ADMIN).
    /// - `FIRM_ADMIN` with `firmId=null` matches any `FIRM_ADMIN:*` role
    ///   or `VENUE_OPERATOR`.
    /// - `FIRM_ADMIN` with `firmId != null` matches only when the
    ///   principal has exactly `"FIRM_ADMIN:<firmId>"` or `VENUE_OPERATOR`.
    ///
    /// @param principal the authenticated actor
    /// @param firmId    the firm constraint when this role is `FIRM_ADMIN`,
    ///                  or null for system-scoped keys
    /// @return true if the principal satisfies the requirement
    public boolean isSatisfiedBy(final Principal principal, final @Nullable Integer firmId) {
        if (principal == null) {
            return false;
        }
        Set<String> roles = principal.roles();
        if (roles.contains("*") || roles.contains(VENUE_OPERATOR.name())) {
            return true;
        }
        return switch (this) {
            case VENUE_OPERATOR -> false;
            case RISK_ADMIN -> roles.contains(RISK_ADMIN.name());
            case FIRM_ADMIN -> {
                if (firmId == null) {
                    for (final String r : roles) {
                        if (r.startsWith(FIRM_ADMIN_PREFIX)) {
                            yield true;
                        }
                    }
                    yield false;
                }
                yield roles.contains(FIRM_ADMIN_PREFIX + firmId);
            }
        };
    }

    /// Convenience overload — equivalent to
    /// `isSatisfiedBy(principal, null)`. Use for system-scope keys.
    ///
    /// @param principal the authenticated actor
    /// @return true if the principal satisfies this role
    public boolean isSatisfiedBy(final Principal principal) {
        return isSatisfiedBy(principal, null);
    }

    /// Parses a `FIRM_ADMIN:<firmId>` encoded role string and returns the
    /// firmId. Returns null for malformed input or non-`FIRM_ADMIN` roles.
    ///
    /// @param encoded the role string, e.g. `"FIRM_ADMIN:42"`
    /// @return the parsed firmId, or null
    public static @Nullable Integer parseFirmAdmin(final String encoded) {
        if (encoded == null || !encoded.startsWith(FIRM_ADMIN_PREFIX)) {
            return null;
        }
        try {
            return Integer.parseInt(encoded.substring(FIRM_ADMIN_PREFIX.length()));
        } catch (final NumberFormatException e) {
            return null;
        }
    }
}
