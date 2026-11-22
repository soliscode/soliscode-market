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
class FieldOverrideTest {

    @Test
    @DisplayName("keep is keep only and null value")
    void keepIsKeepOnlyAndNullValue() {
        FieldOverride<String> o = FieldOverride.keep();
        assertThat(o.state()).isEqualTo(FieldOverride.State.KEEP);
        assertThat(o.value()).isNull();
        assertThat(o.isKeep()).isTrue();
        assertThat(o.isClear()).isFalse();
        assertThat(o.isSet()).isFalse();
    }

    @Test
    @DisplayName("clear is clear only and null value")
    void clearIsClearOnlyAndNullValue() {
        FieldOverride<String> o = FieldOverride.clear();
        assertThat(o.state()).isEqualTo(FieldOverride.State.CLEAR);
        assertThat(o.value()).isNull();
        assertThat(o.isKeep()).isFalse();
        assertThat(o.isClear()).isTrue();
        assertThat(o.isSet()).isFalse();
    }

    @Test
    @DisplayName("set is set only and carries value")
    void setIsSetOnlyAndCarriesValue() {
        FieldOverride<String> o = FieldOverride.set("v");
        assertThat(o.state()).isEqualTo(FieldOverride.State.SET);
        assertThat(o.value()).isEqualTo("v");
        assertThat(o.isKeep()).isFalse();
        assertThat(o.isClear()).isFalse();
        assertThat(o.isSet()).isTrue();
    }

    @Test
    @DisplayName("set null throws")
    void setNullThrows() {
        assertThatThrownBy(() -> FieldOverride.set(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-null");
    }
}
