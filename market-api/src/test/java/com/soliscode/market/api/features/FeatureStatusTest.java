/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

@Tag("unit")
class FeatureStatusTest {

    @Test
    @DisplayName("implemented returns canonical singleton")
    void implementedReturnsCanonicalSingleton() {
        assertThat(FeatureStatus.implemented()).isSameAs(FeatureStatus.implemented());
        assertThat(FeatureStatus.implemented().isImplemented()).isTrue();
    }

    @Test
    @DisplayName("unimplemented carries task id")
    void unimplementedCarriesTaskId() {
        FeatureStatus s = FeatureStatus.unimplemented("T-0029");
        assertThat(s).isInstanceOf(FeatureStatus.Unimplemented.class);
        assertThat(((FeatureStatus.Unimplemented) s).taskId()).isEqualTo("T-0029");
        assertThat(s.isImplemented()).isFalse();
    }

    @Test
    @DisplayName("unimplemented rejects blank task id")
    void unimplementedRejectsBlankTaskId() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> FeatureStatus.unimplemented(""));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> FeatureStatus.unimplemented("   "));
    }

    @Test
    @DisplayName("unimplemented record direct constructor also validates")
    void unimplementedRecordDirectConstructorAlsoValidates() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new FeatureStatus.Unimplemented(""));
    }

    @Test
    @DisplayName("implemented singleton is shared")
    void implementedSingletonIsShared() {
        // Two calls return identical instance — confirms IMPLEMENTED is reused.
        assertThat(FeatureStatus.implemented()).isSameAs(FeatureStatus.implemented());
    }
}
