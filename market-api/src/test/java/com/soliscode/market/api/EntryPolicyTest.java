/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class EntryPolicyTest {

    @Test
    @DisplayName("should define strict and staged")
    void shouldDefineStrictAndStaged() {
        assertThat(EntryPolicy.values()).containsExactly(EntryPolicy.STRICT, EntryPolicy.STAGED);
    }

    @Test
    @DisplayName("should have distinct constants")
    void shouldHaveDistinctConstants() {
        assertThat(EntryPolicy.STRICT).isNotEqualTo(EntryPolicy.STAGED);
    }

    @Test
    @DisplayName("should resolve by name")
    void shouldResolveByName() {
        assertThat(EntryPolicy.valueOf("STRICT")).isSameAs(EntryPolicy.STRICT);
        assertThat(EntryPolicy.valueOf("STAGED")).isSameAs(EntryPolicy.STAGED);
    }
}
