/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0262 — the venue's working files go under `market.work-dir`, and are removed on close: the
/// directory too when the venue created it, its other contents never.
@Tag("unit")
class ArtioTempArtifactsWorkDirTest {

    @TempDir
    @SuppressWarnings("NullAway.Init")
    Path tmp;

    @Test
    @DisplayName("a work dir the venue creates holds its files and is removed with them")
    void aWorkDirTheVenueCreatesHoldsItsFilesAndIsRemovedWithThem() throws IOException {
        Path workDir = tmp.resolve("venue-work");
        ArtioTempArtifacts artifacts = ArtioTempArtifacts.in(workDir.toString());

        Path engine = artifacts.newPath("artio-engine");
        Files.createDirectories(engine.resolve("nested"));
        Path monitoring = Path.of(artifacts.newMonitoringFile("artio-library-oe"));
        Files.writeString(monitoring, "x");

        assertThat(engine.getParent()).isEqualTo(workDir.toAbsolutePath());
        assertThat(monitoring.getParent().getParent()).isEqualTo(workDir.toAbsolutePath());
        artifacts.deleteAll();

        assertThat(workDir).doesNotExist();
    }

    @Test
    @DisplayName("a work dir that existed is kept with what the venue did not put there")
    void aWorkDirThatExistedIsKeptWithWhatTheVenueDidNotPutThere() throws IOException {
        Path workDir = Files.createDirectories(tmp.resolve("existing"));
        Path other = Files.writeString(workDir.resolve("operator-notes.txt"), "keep");
        ArtioTempArtifacts artifacts = ArtioTempArtifacts.in(workDir.toString());
        Files.createDirectories(artifacts.newPath("aeron-market"));

        artifacts.deleteAll();

        assertThat(workDir).exists();
        try (var list = Files.list(workDir)) {
            assertThat(list.toList()).containsExactly(other);
        }
    }

    @Test
    @DisplayName("without a work dir the files go in the temporary folder")
    void withoutAWorkDirTheFilesGoInTheTemporaryFolder() {
        ArtioTempArtifacts artifacts = ArtioTempArtifacts.in(" ");

        assertThat(artifacts.baseDir()).isEqualTo(Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath());
    }
}
