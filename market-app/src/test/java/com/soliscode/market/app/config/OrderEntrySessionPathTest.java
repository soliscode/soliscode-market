/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0237 — the order-entry sessions are kept across restarts only in an explicit
/// `market.persistence.session-path` (an archive is one process's, and a directory derived from the
/// other persistence paths would be shared by every session process given them); otherwise they
/// are working files, for the process's life.
class OrderEntrySessionPathTest {

    @Test
    @DisplayName("the key is where the sessions are kept")
    void theKeyIsWhereTheSessionsAreKept() {
        assertThat(SessionArtioLibraryConfiguration.sessionPath("/v/sessions")).isEqualTo(Path.of("/v/sessions"));
    }

    @Test
    @DisplayName("without the key they are working files")
    void withoutTheKeyTheyAreWorkingFiles() {
        assertThat(SessionArtioLibraryConfiguration.sessionPath("")).isNull();
    }
}
