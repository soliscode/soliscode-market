package com.soliscode.market.api;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class ConfigKeyTest {

    private static final Validator<Long> OK = Validator.alwaysValid();

    @Test
    void compactCtor_rejectsBlankName() {
        assertThatThrownBy(() -> new ConfigKey<>(
                " ", Long.class, 1L, Mutability.IMMUTABLE, TakesEffect.IMMEDIATE,
                ConfigRole.VENUE_OPERATOR, OK))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-blank");
    }

    @Test
    void compactCtor_rejectsNullType() {
        assertThatThrownBy(() -> new ConfigKey<>(
                "k", null, 1L, Mutability.IMMUTABLE, TakesEffect.IMMEDIATE,
                ConfigRole.VENUE_OPERATOR, OK))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("type");
    }

    @Test
    void compactCtor_rejectsNullMutability() {
        assertThatThrownBy(() -> new ConfigKey<>(
                "k", Long.class, 1L, null, TakesEffect.IMMEDIATE,
                ConfigRole.VENUE_OPERATOR, OK))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("mutability");
    }

    @Test
    void compactCtor_rejectsNullTakesEffect() {
        assertThatThrownBy(() -> new ConfigKey<>(
                "k", Long.class, 1L, Mutability.IMMUTABLE, null,
                ConfigRole.VENUE_OPERATOR, OK))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("takesEffect");
    }

    @Test
    void compactCtor_rejectsNullRequiredRole() {
        assertThatThrownBy(() -> new ConfigKey<>(
                "k", Long.class, 1L, Mutability.IMMUTABLE, TakesEffect.IMMEDIATE,
                null, OK))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requiredRole");
    }

    @Test
    void compactCtor_rejectsNullValidator() {
        assertThatThrownBy(() -> new ConfigKey<>(
                "k", Long.class, 1L, Mutability.IMMUTABLE, TakesEffect.IMMEDIATE,
                ConfigRole.VENUE_OPERATOR, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("validator");
    }

    @Test
    void sixArgCtor_defaultsRequiredRoleToVenueOperator() {
        ConfigKey<Long> key = new ConfigKey<>(
                "k", Long.class, 1L, Mutability.IMMUTABLE, TakesEffect.IMMEDIATE, OK);
        assertThat(key.requiredRole()).isEqualTo(ConfigRole.VENUE_OPERATOR);
        assertThat(key.name()).isEqualTo("k");
        assertThat(key.defaultValue()).isEqualTo(1L);
    }
}
