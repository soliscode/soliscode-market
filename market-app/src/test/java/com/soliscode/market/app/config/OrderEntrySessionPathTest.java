package com.soliscode.market.app.config;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0237 — the order-entry sessions are kept across restarts only in an explicit
/// `market.persistence.session-path` (an archive is one process's, and a directory derived from the
/// other persistence paths would be shared by every session process given them); otherwise they
/// are working files, for the process's life.
class OrderEntrySessionPathTest {

    @Test
    void theKey_isWhereTheSessionsAreKept() {
        assertThat(SessionArtioLibraryConfiguration.sessionPath("/v/sessions")).isEqualTo(Path.of("/v/sessions"));
    }

    @Test
    void withoutTheKey_theyAreWorkingFiles() {
        assertThat(SessionArtioLibraryConfiguration.sessionPath("")).isNull();
    }
}
