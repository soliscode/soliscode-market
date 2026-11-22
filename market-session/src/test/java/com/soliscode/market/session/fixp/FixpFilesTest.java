/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Feature 042 tech design, decisions 10 and 11: the FIXP files' places under the session
/// persistence path, and the CompIDs that cannot name a directory.
@Tag("unit")
class FixpFilesTest {

    private static final Path ROOT = Path.of("/var/market/session");

    @Test
    @DisplayName("the state and each FIXP session's store live in the configured session's directory")
    void paths() {
        assertThat(FixpFiles.state(ROOT, "CLIENT_1")).isEqualTo(ROOT.resolve("fixp/CLIENT_1/state.dat"));
        assertThat(FixpFiles.store(ROOT, "CLIENT_1", 0x0123456789abcdefL, 0x0fedcba987654321L))
                .isEqualTo(ROOT.resolve("fixp/CLIENT_1/01234567-89ab-cdef-0fed-cba987654321.dat"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ".", "..", "A/B", "A\\B", "A B", "É"})
    @DisplayName("a CompID that cannot name a directory is refused")
    void refusedCompIds(final String compId) {
        assertThatThrownBy(() -> FixpFiles.sessionDirectory(ROOT, compId)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot name a directory");
    }
}
