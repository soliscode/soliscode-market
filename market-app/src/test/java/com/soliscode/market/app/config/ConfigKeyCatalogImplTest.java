/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyRegistrar;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.Validator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit coverage for `ConfigKeyCatalogImpl` — Feature 031 Phase 2.
@Tag("unit")
class ConfigKeyCatalogImplTest {

    private static final ConfigKey<Long> K1 = new ConfigKey<>(
            "test.k1", Long.class, 1L,
            Mutability.LIVE, TakesEffect.IMMEDIATE,
            Validator.alwaysValid());

    private static final ConfigKey<Integer> K2 = new ConfigKey<>(
            "test.k2", Integer.class, 2,
            Mutability.LIVE, TakesEffect.IMMEDIATE,
            Validator.alwaysValid());

    @Test
    @DisplayName("aggregates registrars into flat map")
    void aggregatesRegistrarsIntoFlatMap() {
        ConfigKeyCatalogImpl catalog = new ConfigKeyCatalogImpl(List.of(
                () -> List.of(K1),
                () -> List.of(K2)));
        assertThat(catalog.size()).isEqualTo(2);
        assertThat(catalog.find("test.k1")).contains(K1);
        assertThat(catalog.find("test.k2")).contains(K2);
        assertThat(catalog.find("test.unknown")).isEmpty();
        assertThat(catalog.all()).containsExactlyInAnyOrder(K1, K2);
    }

    @Test
    @DisplayName("empty registrars list yields empty catalog")
    void emptyRegistrarsListYieldsEmptyCatalog() {
        ConfigKeyCatalogImpl catalog = new ConfigKeyCatalogImpl(List.of());
        assertThat(catalog.size()).isZero();
        assertThat(catalog.find("any")).isEmpty();
    }

    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("null registrars yields empty catalog")
    void nullRegistrarsYieldsEmptyCatalog() {
        ConfigKeyCatalogImpl catalog = new ConfigKeyCatalogImpl(null);
        assertThat(catalog.size()).isZero();
    }

    @Test
    @DisplayName("duplicate key throws")
    void duplicateKeyThrows() {
        ConfigKey<Long> dupe = new ConfigKey<>(
                "test.k1", Long.class, 99L,
                Mutability.LIVE, TakesEffect.IMMEDIATE,
                Validator.alwaysValid());
        ConfigKeyRegistrar a = () -> List.of(K1);
        ConfigKeyRegistrar b = () -> List.of(dupe);
        assertThatThrownBy(() -> new ConfigKeyCatalogImpl(List.of(a, b)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("duplicate ConfigKey name");
    }

    @Test
    @DisplayName("duplicate same instance is tolerated")
    void duplicateSameInstanceIsTolerated() {
        // The same ConfigKey listed twice (e.g. if two registrars both claim
        // a shared canonical constant) is not a misconfiguration — the map
        // put returns equal value.
        ConfigKeyRegistrar a = () -> List.of(K1);
        ConfigKeyRegistrar b = () -> List.of(K1);
        ConfigKeyCatalogImpl catalog = new ConfigKeyCatalogImpl(List.of(a, b));
        assertThat(catalog.size()).isEqualTo(1);
    }
}
