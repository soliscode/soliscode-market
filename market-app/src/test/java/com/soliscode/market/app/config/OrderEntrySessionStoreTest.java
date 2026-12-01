/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import uk.co.real_logic.artio.engine.EngineConfiguration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0237 — where the order-entry engine keeps its sessions ([OrderEntrySessionStore]): under
/// `market.persistence.session-path` across restarts, else in working files; with the session
/// replication, only the engine's log directory. Each store launches its archive on a real media
/// driver.
@Tag("integration")
class OrderEntrySessionStoreTest {

    private static MediaDriver driver;

    @TempDir
    Path dir;

    @BeforeAll
    static void launchDriver() {
        driver = MediaDriver.launchEmbedded(new MediaDriver.Context()
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true));
    }

    @AfterAll
    static void closeDriver() {
        driver.close();
    }

    @Test
    @DisplayName("a session path keeps the engine's log and the archive under it, and the daily resets beside them")
    void aSessionPathKeepsEverythingUnderIt() {
        Path kept = dir.resolve("sessions");
        try (OrderEntrySessionStore store = new OrderEntrySessionStore(kept, driver.aeronDirectoryName(),
                ArtioTempArtifacts.in(dir.toString()))) {
            assertThat(kept.resolve("engine")).isDirectory();
            assertThat(kept.resolve("archive")).isDirectory();
            assertThat(store.sequenceResetsFile()).isEqualTo(kept.resolve(OrderEntrySessionStore.SEQUENCE_RESETS_FILE));

            EngineConfiguration cfg = new EngineConfiguration();
            store.configure(cfg);
            assertThat(cfg.logFileDir()).isEqualTo(kept.resolve("engine").toString());
            assertThat(cfg.deleteLogFileDirOnStart()).isFalse();
            assertThat(cfg.aeronArchiveContext().controlRequestStreamId())
                    .isEqualTo(OrderEntrySessionStore.LOCAL_CONTROL_STREAM_ID);
            assertThat(cfg.aeronArchiveContext().aeronDirectoryName()).isEqualTo(driver.aeronDirectoryName());
        }
    }

    @Test
    @DisplayName("T-0182: a store of another key format is refused before its directories or archive are made")
    void aStoreOfAnotherKeyFormatIsRefusedBeforeAnythingIsMade() throws IOException {
        Path kept = Files.createDirectories(dir.resolve("sessions"));
        Files.writeString(kept.resolve(OrderEntrySessionStore.SEQUENCE_RESETS_FILE), "CLIENT");
        assertThatThrownBy(() -> new OrderEntrySessionStore(kept, driver.aeronDirectoryName(),
                ArtioTempArtifacts.in(dir.toString())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("Start-up refused. The order-entry session store at " + kept);
        assertThat(kept).isDirectoryNotContaining(p -> !p.endsWith(OrderEntrySessionStore.SEQUENCE_RESETS_FILE));

        Files.delete(kept.resolve(OrderEntrySessionStore.SEQUENCE_RESETS_FILE));
        for (int start = 1; start <= 2; start++) { // the second finds the archive's own files
            new OrderEntrySessionStore(kept, driver.aeronDirectoryName(), ArtioTempArtifacts.in(dir.toString()))
                    .close();
            assertThat(kept.resolve(SessionStoreMarker.FILE_NAME)).hasContent("2");
        }
    }

    @Test
    @DisplayName("without a session path the store is working files, and keeps no daily resets")
    void withoutASessionPathTheStoreIsWorkingFiles() {
        try (OrderEntrySessionStore store = new OrderEntrySessionStore(null, driver.aeronDirectoryName(),
                ArtioTempArtifacts.in(dir.toString()))) {
            assertThat(store.sequenceResetsFile()).isNull();
            EngineConfiguration cfg = new EngineConfiguration();
            store.configure(cfg);
            assertThat(Path.of(cfg.logFileDir())).isDirectory().hasParentRaw(dir);
            assertThat(cfg.aeronArchiveContext().controlRequestStreamId())
                    .isEqualTo(OrderEntrySessionStore.LOCAL_CONTROL_STREAM_ID);
        }
    }

    @Test
    @DisplayName("with the session replication only the engine's log directory is the store's")
    void withTheReplicationOnlyTheEngineLogIsTheStores() {
        try (OrderEntrySessionStore store = OrderEntrySessionStore.replicated(driver.aeronDirectoryName(),
                ArtioTempArtifacts.in(dir.toString()))) {
            assertThat(store.sequenceResetsFile()).isNull();
            EngineConfiguration cfg = new EngineConfiguration();
            int defaultStream = cfg.aeronArchiveContext().controlRequestStreamId();
            store.configure(cfg);
            assertThat(Path.of(cfg.logFileDir())).isDirectory();
            assertThat(cfg.aeronArchiveContext().controlRequestStreamId())
                    .as("the replication's archive configures the engine's archive client").isEqualTo(defaultStream);
        }
    }

    @Test
    @DisplayName("a session path that cannot be made a directory stops the start")
    void aPathThatCannotBeADirectoryStopsTheStart() throws IOException {
        Path file = Files.createFile(dir.resolve("a-file"));
        assertThatThrownBy(() -> new OrderEntrySessionStore(file, driver.aeronDirectoryName(),
                ArtioTempArtifacts.in(dir.toString())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("cannot create the order-entry session store");

        Path kept = Files.createDirectories(dir.resolve("kept"));
        Files.createFile(kept.resolve("archive"));
        assertThatThrownBy(() -> new OrderEntrySessionStore(kept, driver.aeronDirectoryName(),
                ArtioTempArtifacts.in(dir.toString())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("cannot create the order-entry session archive");

        // T-0182: the exact text of each is the one it had before the store was marked first.
        for (final String name : new String[] {"engine", "archive"}) {
            Path linked = Files.createDirectories(dir.resolve("linked-" + name));
            Path link = Files.createSymbolicLink(linked.resolve(name), dir.resolve("unmounted"));
            assertThatThrownBy(() -> new OrderEntrySessionStore(linked, driver.aeronDirectoryName(),
                    ArtioTempArtifacts.in(dir.toString()))).isInstanceOf(IllegalStateException.class)
                    .hasMessage("cannot create the order-entry session "
                            + (name.equals("engine") ? "store " : "archive ") + link + ": " + link);
            assertThat(linked.resolve("session-format")).doesNotExist();
        }
    }
}
