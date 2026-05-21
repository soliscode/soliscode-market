package com.soliscode.market.api;

import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit coverage for `ConfigRole` — the Feature 031 Phase 2 three-role
/// authorization model and the `FIRM_ADMIN(firmId)` parameterization.
@Tag("unit")
class ConfigRoleTest {

    @Test
    void venueOperator_satisfiesEverything() {
        Principal p = principal("VENUE_OPERATOR");
        assertThat(ConfigRole.VENUE_OPERATOR.isSatisfiedBy(p)).isTrue();
        assertThat(ConfigRole.RISK_ADMIN.isSatisfiedBy(p)).isTrue();
        assertThat(ConfigRole.FIRM_ADMIN.isSatisfiedBy(p)).isTrue();
        assertThat(ConfigRole.FIRM_ADMIN.isSatisfiedBy(p, 42)).isTrue();
    }

    @Test
    void riskAdmin_satisfiesRiskButNotVenueOperatorOrFirmAdmin() {
        Principal p = principal("RISK_ADMIN");
        assertThat(ConfigRole.RISK_ADMIN.isSatisfiedBy(p)).isTrue();
        assertThat(ConfigRole.VENUE_OPERATOR.isSatisfiedBy(p)).isFalse();
        assertThat(ConfigRole.FIRM_ADMIN.isSatisfiedBy(p)).isFalse();
    }

    @Test
    void firmAdmin_matchesParameterizedFirmId() {
        Principal p = principal("FIRM_ADMIN:42");
        assertThat(ConfigRole.FIRM_ADMIN.isSatisfiedBy(p, 42)).isTrue();
        assertThat(ConfigRole.FIRM_ADMIN.isSatisfiedBy(p, 7)).isFalse();
    }

    @Test
    void firmAdmin_withNullFirmId_matchesAnyFirm() {
        Principal p = principal("FIRM_ADMIN:42");
        assertThat(ConfigRole.FIRM_ADMIN.isSatisfiedBy(p, null)).isTrue();
    }

    @Test
    void wildcardRole_satisfiesEveryRequirement() {
        Principal p = principal("*");
        assertThat(ConfigRole.VENUE_OPERATOR.isSatisfiedBy(p)).isTrue();
        assertThat(ConfigRole.RISK_ADMIN.isSatisfiedBy(p)).isTrue();
        assertThat(ConfigRole.FIRM_ADMIN.isSatisfiedBy(p, 99)).isTrue();
    }

    @Test
    @SuppressWarnings("NullAway")
    void nullPrincipal_rejectsEveryRole() {
        assertThat(ConfigRole.VENUE_OPERATOR.isSatisfiedBy(null)).isFalse();
        assertThat(ConfigRole.RISK_ADMIN.isSatisfiedBy(null)).isFalse();
        assertThat(ConfigRole.FIRM_ADMIN.isSatisfiedBy(null, 1)).isFalse();
    }

    @Test
    @SuppressWarnings("NullAway")
    void parseFirmAdmin_parsesValidAndRejectsMalformed() {
        assertThat(ConfigRole.parseFirmAdmin("FIRM_ADMIN:42")).isEqualTo(42);
        assertThat(ConfigRole.parseFirmAdmin("FIRM_ADMIN:-7")).isEqualTo(-7);
        assertThat(ConfigRole.parseFirmAdmin("FIRM_ADMIN:")).isNull();
        assertThat(ConfigRole.parseFirmAdmin("FIRM_ADMIN:abc")).isNull();
        assertThat(ConfigRole.parseFirmAdmin("VENUE_OPERATOR")).isNull();
        assertThat(ConfigRole.parseFirmAdmin(null)).isNull();
    }

    @Test
    void systemPrincipal_hasWildcardRole() {
        assertThat(ConfigRole.VENUE_OPERATOR.isSatisfiedBy(Principal.SYSTEM)).isTrue();
        assertThat(ConfigRole.RISK_ADMIN.isSatisfiedBy(Principal.SYSTEM)).isTrue();
        assertThat(ConfigRole.FIRM_ADMIN.isSatisfiedBy(Principal.SYSTEM, 1)).isTrue();
    }

    private static Principal principal(final String role) {
        return new Principal("test-user", Set.of(role), "test");
    }
}
