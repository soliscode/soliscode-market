/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit coverage for `ConfigRole` — the Feature 031 Phase 2 three-role
/// authorization model and the `FIRM_ADMIN(firmId)` parameterization.
@Tag("unit")
class ConfigRoleTest {

    @Test
    @DisplayName("venue operator satisfies everything")
    void venueOperatorSatisfiesEverything() {
        Principal p = principal("VENUE_OPERATOR");
        assertThat(ConfigRole.VENUE_OPERATOR.isSatisfiedBy(p)).isTrue();
        assertThat(ConfigRole.RISK_ADMIN.isSatisfiedBy(p)).isTrue();
        assertThat(ConfigRole.FIRM_ADMIN.isSatisfiedBy(p)).isTrue();
        assertThat(ConfigRole.FIRM_ADMIN.isSatisfiedBy(p, 42)).isTrue();
    }

    @Test
    @DisplayName("risk admin satisfies risk but not venue operator or firm admin")
    void riskAdminSatisfiesRiskButNotVenueOperatorOrFirmAdmin() {
        Principal p = principal("RISK_ADMIN");
        assertThat(ConfigRole.RISK_ADMIN.isSatisfiedBy(p)).isTrue();
        assertThat(ConfigRole.VENUE_OPERATOR.isSatisfiedBy(p)).isFalse();
        assertThat(ConfigRole.FIRM_ADMIN.isSatisfiedBy(p)).isFalse();
    }

    @Test
    @DisplayName("firm admin matches parameterized firm id")
    void firmAdminMatchesParameterizedFirmId() {
        Principal p = principal("FIRM_ADMIN:42");
        assertThat(ConfigRole.FIRM_ADMIN.isSatisfiedBy(p, 42)).isTrue();
        assertThat(ConfigRole.FIRM_ADMIN.isSatisfiedBy(p, 7)).isFalse();
    }

    @Test
    @DisplayName("firm admin with null firm id matches any firm")
    void firmAdminWithNullFirmIdMatchesAnyFirm() {
        Principal p = principal("FIRM_ADMIN:42");
        assertThat(ConfigRole.FIRM_ADMIN.isSatisfiedBy(p, null)).isTrue();
    }

    @Test
    @DisplayName("wildcard role satisfies every requirement")
    void wildcardRoleSatisfiesEveryRequirement() {
        Principal p = principal("*");
        assertThat(ConfigRole.VENUE_OPERATOR.isSatisfiedBy(p)).isTrue();
        assertThat(ConfigRole.RISK_ADMIN.isSatisfiedBy(p)).isTrue();
        assertThat(ConfigRole.FIRM_ADMIN.isSatisfiedBy(p, 99)).isTrue();
    }

    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("null principal rejects every role")
    void nullPrincipalRejectsEveryRole() {
        assertThat(ConfigRole.VENUE_OPERATOR.isSatisfiedBy(null)).isFalse();
        assertThat(ConfigRole.RISK_ADMIN.isSatisfiedBy(null)).isFalse();
        assertThat(ConfigRole.FIRM_ADMIN.isSatisfiedBy(null, 1)).isFalse();
    }

    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("parse firm admin parses valid and rejects malformed")
    void parseFirmAdminParsesValidAndRejectsMalformed() {
        assertThat(ConfigRole.parseFirmAdmin("FIRM_ADMIN:42")).isEqualTo(42);
        assertThat(ConfigRole.parseFirmAdmin("FIRM_ADMIN:-7")).isEqualTo(-7);
        assertThat(ConfigRole.parseFirmAdmin("FIRM_ADMIN:")).isNull();
        assertThat(ConfigRole.parseFirmAdmin("FIRM_ADMIN:abc")).isNull();
        assertThat(ConfigRole.parseFirmAdmin("VENUE_OPERATOR")).isNull();
        assertThat(ConfigRole.parseFirmAdmin(null)).isNull();
    }

    @Test
    @DisplayName("system principal has wildcard role")
    void systemPrincipalHasWildcardRole() {
        assertThat(ConfigRole.VENUE_OPERATOR.isSatisfiedBy(Principal.SYSTEM)).isTrue();
        assertThat(ConfigRole.RISK_ADMIN.isSatisfiedBy(Principal.SYSTEM)).isTrue();
        assertThat(ConfigRole.FIRM_ADMIN.isSatisfiedBy(Principal.SYSTEM, 1)).isTrue();
    }

    private static Principal principal(final String role) {
        return new Principal("test-user", Set.of(role), "test");
    }
}
