/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.fix;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.admin.AdminProperties;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminCompIdValidatorTest {

    @Test
    @DisplayName("should authorize configured pair")
    void shouldAuthorizeConfiguredPair() {
        AdminCompIdValidator validator = new AdminCompIdValidator(List.of(
            new AdminProperties.AuthorizedCompId("ADMIN", "MARKET")
        ));
        assertThat(validator.isAuthorized("ADMIN", "MARKET")).isTrue();
    }

    @Test
    @DisplayName("should reject unauthorized pair")
    void shouldRejectUnauthorizedPair() {
        AdminCompIdValidator validator = new AdminCompIdValidator(List.of(
            new AdminProperties.AuthorizedCompId("ADMIN", "MARKET")
        ));
        assertThat(validator.isAuthorized("UNKNOWN", "MARKET")).isFalse();
    }

    @Test
    @DisplayName("should reject reversed pair")
    void shouldRejectReversedPair() {
        AdminCompIdValidator validator = new AdminCompIdValidator(List.of(
            new AdminProperties.AuthorizedCompId("ADMIN", "MARKET")
        ));
        assertThat(validator.isAuthorized("MARKET", "ADMIN")).isFalse();
    }

    @Test
    @DisplayName("should support multiple authorized pairs")
    void shouldSupportMultipleAuthorizedPairs() {
        AdminCompIdValidator validator = new AdminCompIdValidator(List.of(
            new AdminProperties.AuthorizedCompId("ADMIN1", "MARKET"),
            new AdminProperties.AuthorizedCompId("ADMIN2", "MARKET")
        ));
        assertThat(validator.isAuthorized("ADMIN1", "MARKET")).isTrue();
        assertThat(validator.isAuthorized("ADMIN2", "MARKET")).isTrue();
        assertThat(validator.isAuthorized("ADMIN3", "MARKET")).isFalse();
    }

    @Test
    @DisplayName("should handle empty authorized list")
    void shouldHandleEmptyAuthorizedList() {
        AdminCompIdValidator validator = new AdminCompIdValidator(List.of());
        assertThat(validator.isAuthorized("ADMIN", "MARKET")).isFalse();
    }
}
