/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0182 (Feature 040 §6.2): a session store of another key format is refused, unchanged, before
/// anything in it is created or opened, and what the refusal says to do always works.
@Tag("unit")
class SessionStoreMarkerTest {

    @TempDir
    Path dir;
    private Path store = Path.of("");

    @BeforeEach
    void setUp() {
        store = dir.resolve("sessions");
    }

    @ParameterizedTest
    @ValueSource(strings = {"engine/session_id_buffer", "engine/a/b/c", "archive/0-0.rec", "archive/archive.catalog",
        "sequence-resets"})
    @DisplayName("each item alone, with data and no marker, is refused in exactly these words and not changed")
    void eachItemAloneWithDataAndNoMarkerIsRefused(final String file) throws IOException {
        write(file, "old");
        assertRefused("has data but no session-format marker");
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {"'1\n';has format 1, not 2", "'3\n';has format 3, not 2",
        "'';has a session-format marker that cannot be read", "'2';has a session-format marker that cannot be read",
        "'02\n';has a session-format marker that cannot be read",
        "'2\n\n';has a session-format marker that cannot be read",
        "'two\n';has a session-format marker that cannot be read",
        "'99999999999\n';has a session-format marker that cannot be read"})
    @DisplayName("data with another format's marker, or one that cannot be read, is refused and not changed")
    void dataWithAnotherMarkerIsRefused(final String marker, final String problem) throws IOException {
        write("engine/x", "old");
        write("session-format", marker);
        assertRefused(problem);

        Files.delete(store.resolve("engine/x"));
        SessionStoreMarker.require(store);
        assertThat(store.resolve("session-format")).as("with no data it is replaced").hasContent("2");
    }

    @Test
    @DisplayName("a marker that is a directory cannot be read")
    void aMarkerThatIsADirectoryCannotBeRead() throws IOException {
        write("engine/x", "old");
        Files.createDirectory(store.resolve("session-format"));
        assertRefused("has a session-format marker that cannot be read");
    }

    @Test
    @DisplayName("a marked store starts again, with data, as often as it is asked to")
    void aMarkedStoreStartsAgain() throws IOException {
        SessionStoreMarker.require(store);
        assertThat(Files.readString(store.resolve("session-format"))).isEqualTo("2\n");
        SessionStoreMarker.require(store);
        write("engine/x", "new");
        write("archive/y", "new");
        write("sequence-resets", "reset-date=2026-11-30");
        Map<String, String> before = contents();
        SessionStoreMarker.require(store);
        assertThat(contents()).isEqualTo(before);
    }

    @Test
    @DisplayName("what the refusal says to do works, whatever the old marker, and FIXP's sessions stay")
    void whatTheRefusalSaysToDoWorks() throws IOException {
        for (final String marker : new String[] {"1\n", "junk"}) {
            write("engine/x", "old");
            write("archive/y", "old");
            write("sequence-resets", "old");
            write("fixp/session/state", "kept");
            write("session-format", marker);
            assertThatThrownBy(() -> SessionStoreMarker.require(store)).isInstanceOf(IllegalStateException.class);
            Path aside = Files.createTempDirectory(dir, "aside");
            for (final String item : new String[] {"engine", "archive", "sequence-resets"}) {
                Files.move(store.resolve(item), aside.resolve(item));
            }
            SessionStoreMarker.require(store);
            assertThat(contents()).containsExactlyInAnyOrderEntriesOf(
                    Map.of("fixp/session/state", "kept", "session-format", "2\n"));
        }
    }

    @Test
    @DisplayName("a start stopped after any step is not refused: a new path, a temporary marker, empty directories")
    void aStartStoppedAfterAnyStepIsNotRefused() throws IOException {
        Path deep = dir.resolve("a/b/c/sessions");
        SessionStoreMarker.require(deep);
        assertThat(deep.resolve("session-format")).hasContent("2");
        assertThat(deep.resolve("session-format.tmp")).doesNotExist();

        Files.createDirectories(store);                          // the path alone
        SessionStoreMarker.require(store);
        Files.delete(store.resolve("session-format"));
        write("session-format.tmp", "");                         // a temporary marker cut short
        SessionStoreMarker.require(store);
        assertThat(contents()).containsExactlyEntriesOf(Map.of("session-format", "2\n"));
        Files.createDirectories(store.resolve("engine/empty"));  // marked, and the directories made
        Files.createDirectories(store.resolve("archive"));
        SessionStoreMarker.require(store);
        Files.delete(store.resolve("session-format"));
        assertThatCode(() -> SessionStoreMarker.require(store)).as("empty directories are not data")
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("data behind a symbolic link is data, and a loop is an error and never taken as empty")
    void dataBehindASymbolicLinkIsData() throws IOException {
        Path other = Files.createDirectories(dir.resolve("other-disk/engine"));
        Files.createDirectories(store);
        Files.createSymbolicLink(store.resolve("engine"), other);
        SessionStoreMarker.require(store);
        Files.delete(store.resolve("session-format"));
        Files.writeString(other.resolve("x"), "old");
        assertThatThrownBy(() -> SessionStoreMarker.require(store)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("has data but no session-format marker");
        assertThat(store.resolve("session-format")).doesNotExist();

        Files.delete(other.resolve("x"));
        Files.createSymbolicLink(other.resolve("loop"), other);
        assertThatThrownBy(() -> SessionStoreMarker.require(store)).isInstanceOf(IOException.class);
        assertThat(store.resolve("session-format")).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(strings = {"engine", "archive"})
    @DisplayName("a link to a disk that is not there is never taken as empty, so its data is not marked unseen")
    void aLinkToAMissingDiskIsNeverTakenAsEmpty(final String link) throws IOException {
        Path disk = dir.resolve("unmounted");
        Files.createDirectories(store.resolve(link).getParent());
        Files.createSymbolicLink(store.resolve(link), disk);
        assertThatThrownBy(() -> SessionStoreMarker.require(store)).isInstanceOf(IOException.class)
                .hasMessageContaining(store.resolve(link).toString());
        assertThat(store.resolve("session-format")).doesNotExist();

        Files.writeString(Files.createDirectory(disk).resolve("x"), "old"); // mounted again
        assertThatThrownBy(() -> SessionStoreMarker.require(store)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("has data but no session-format marker");
    }

    @ParameterizedTest
    @ValueSource(strings = {"engine/logs", "archive/a/b"})
    @DisplayName("a link inside to a disk that is not there is data: refused with no marker, and taken with one")
    void aLinkInsideToAMissingDiskIsData(final String link) throws IOException {
        Files.createDirectories(store.resolve(link).getParent());
        Files.createSymbolicLink(store.resolve(link), dir.resolve("unmounted"));
        assertThatThrownBy(() -> SessionStoreMarker.require(store)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("has data but no session-format marker");
        assertThat(store.resolve("session-format")).doesNotExist();

        write("session-format", "2\n");
        assertThatCode(() -> SessionStoreMarker.require(store)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("an engine or archive that is not a directory is not taken as empty")
    void aFileInADirectorysPlaceIsNotEmpty() throws IOException {
        write("engine", "not a directory");
        assertThatThrownBy(() -> SessionStoreMarker.require(store)).isInstanceOf(IOException.class);
        assertThat(store.resolve("session-format")).doesNotExist();
    }

    private void assertRefused(final String problem) throws IOException {
        Map<String, String> before = contents();
        assertThatThrownBy(() -> SessionStoreMarker.require(store)).isInstanceOf(IllegalStateException.class)
                .hasMessage("Start-up refused. The order-entry session store at " + store + " " + problem
                        + ". The session store was not opened or changed. Stop the venue and move engine, archive"
                        + " and sequence-resets out of " + store + " together. Do not delete them. Then start"
                        + " again.");
        assertThat(contents()).as("the store").isEqualTo(before);
    }

    private void write(final String file, final String text) throws IOException {
        Path path = store.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, text);
    }

    /// Every file in the store, with what is in it.
    private Map<String, String> contents() throws IOException {
        Map<String, String> found = new TreeMap<>();
        try (Stream<Path> files = Files.walk(store)) {
            for (final Path file : files.filter(Files::isRegularFile).toList()) {
                found.put(store.relativize(file).toString(), Files.readString(file));
            }
        }
        return found;
    }
}
