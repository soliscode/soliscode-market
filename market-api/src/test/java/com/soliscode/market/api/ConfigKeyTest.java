/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class ConfigKeyTest {

    private static final Validator<Long> OK = Validator.alwaysValid();

    @Test
    @DisplayName("compact ctor rejects blank name")
    void compactCtorRejectsBlankName() {
        assertThatThrownBy(() -> new ConfigKey<>(
                " ", Long.class, 1L, Mutability.IMMUTABLE, TakesEffect.IMMEDIATE,
                ConfigRole.VENUE_OPERATOR, OK))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-blank");
    }

    @Test
    @DisplayName("compact ctor rejects null type")
    void compactCtorRejectsNullType() {
        assertThatThrownBy(() -> new ConfigKey<>(
                "k", null, 1L, Mutability.IMMUTABLE, TakesEffect.IMMEDIATE,
                ConfigRole.VENUE_OPERATOR, OK))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("type");
    }

    @Test
    @DisplayName("compact ctor rejects null mutability")
    void compactCtorRejectsNullMutability() {
        assertThatThrownBy(() -> new ConfigKey<>(
                "k", Long.class, 1L, null, TakesEffect.IMMEDIATE,
                ConfigRole.VENUE_OPERATOR, OK))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("mutability");
    }

    @Test
    @DisplayName("compact ctor rejects null takes effect")
    void compactCtorRejectsNullTakesEffect() {
        assertThatThrownBy(() -> new ConfigKey<>(
                "k", Long.class, 1L, Mutability.IMMUTABLE, null,
                ConfigRole.VENUE_OPERATOR, OK))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("takesEffect");
    }

    @Test
    @DisplayName("compact ctor rejects null required role")
    void compactCtorRejectsNullRequiredRole() {
        assertThatThrownBy(() -> new ConfigKey<>(
                "k", Long.class, 1L, Mutability.IMMUTABLE, TakesEffect.IMMEDIATE,
                null, OK))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requiredRole");
    }

    @Test
    @DisplayName("compact ctor rejects null validator")
    void compactCtorRejectsNullValidator() {
        assertThatThrownBy(() -> new ConfigKey<>(
                "k", Long.class, 1L, Mutability.IMMUTABLE, TakesEffect.IMMEDIATE,
                ConfigRole.VENUE_OPERATOR, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("validator");
    }

    @Test
    @DisplayName("six arg ctor defaults required role to venue operator")
    void sixArgCtorDefaultsRequiredRoleToVenueOperator() {
        ConfigKey<Long> key = new ConfigKey<>(
                "k", Long.class, 1L, Mutability.IMMUTABLE, TakesEffect.IMMEDIATE, OK);
        assertThat(key.requiredRole()).isEqualTo(ConfigRole.VENUE_OPERATOR);
        assertThat(key.name()).isEqualTo("k");
        assertThat(key.defaultValue()).isEqualTo(1L);
    }
}
