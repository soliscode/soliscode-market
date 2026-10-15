package com.soliscode.market.app.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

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
    void aWorkDirTheVenueCreates_holdsItsFiles_andIsRemovedWithThem() throws IOException {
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
    void aWorkDirThatExisted_isKept_withWhatTheVenueDidNotPutThere() throws IOException {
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
    void withoutAWorkDir_theFilesGoInTheTemporaryFolder() {
        ArtioTempArtifacts artifacts = ArtioTempArtifacts.in(" ");

        assertThat(artifacts.baseDir()).isEqualTo(Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath());
    }
}
