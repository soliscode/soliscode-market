/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

/// An order-entry plugin's manifest is checked as it is built.
@Tag("unit")
class OePluginManifestTest {

    @Test
    @DisplayName("a well-formed manifest keeps its values")
    void aWellFormedManifestKeepsItsValues() {
        OePluginManifest m = new OePluginManifest("acme", 2, "FIXT.1.1", Optional.of("fix44"), Optional.of("9"), 0);
        assertThat(m.formatId()).isEqualTo("acme");
        assertThat(m.schemaVersion()).isEqualTo(2);
        assertThat(m.applVerId()).contains("9");
    }

    @Test
    @DisplayName("a blank format id, a non-positive schema version and a blank BeginString are refused")
    void blankOrNonPositiveFieldsAreRefused() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new OePluginManifest(" ", 1, "FIX.4.4", Optional.empty(), Optional.empty(), 0))
                .withMessage("formatId must not be blank");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new OePluginManifest("acme", 0, "FIX.4.4", Optional.empty(), Optional.empty(), 0))
                .withMessage("schemaVersion must be positive: 0");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new OePluginManifest("acme", 1, "", Optional.empty(), Optional.empty(), 0))
                .withMessage("beginString must not be blank");
    }

    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("a missing format id or BeginString is refused by name")
    void aMissingFieldIsRefusedByName() {
        assertThatNullPointerException()
                .isThrownBy(() -> new OePluginManifest(null, 1, "FIX.4.4", Optional.empty(), Optional.empty(), 0))
                .withMessage("formatId");
        assertThatNullPointerException()
                .isThrownBy(() -> new OePluginManifest("acme", 1, null, Optional.empty(), Optional.empty(), 0))
                .withMessage("beginString");
    }
}
