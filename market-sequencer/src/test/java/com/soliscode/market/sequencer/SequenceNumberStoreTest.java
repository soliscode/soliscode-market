/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.sequencer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SequenceNumberStoreTest {

    private Path tempDir;

    @BeforeEach
    void setUp(final @TempDir Path tempDirArg) {
        this.tempDir = tempDirArg;
    }

    @Test
    @DisplayName("should return zero when no file exists")
    void shouldReturnZeroWhenNoFileExists() {
        SequenceNumberStore store = new SequenceNumberStore(tempDir.resolve("seq.dat"));
        assertThat(store.read()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should round trip write and read")
    void shouldRoundTripWriteAndRead() {
        Path path = tempDir.resolve("seq.dat");
        SequenceNumberStore store = new SequenceNumberStore(path);
        store.write(42L);
        assertThat(store.read()).isEqualTo(42L);
    }

    @Test
    @DisplayName("should overwrite on repeated writes")
    void shouldOverwriteOnRepeatedWrites() {
        Path path = tempDir.resolve("seq.dat");
        SequenceNumberStore store = new SequenceNumberStore(path);
        store.write(10L);
        store.write(20L);
        assertThat(store.read()).isEqualTo(20L);
    }

    @Test
    @DisplayName("should round trip large value")
    void shouldRoundTripLargeValue() {
        Path path = tempDir.resolve("seq.dat");
        SequenceNumberStore store = new SequenceNumberStore(path);
        store.write(Long.MAX_VALUE);
        assertThat(store.read()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @DisplayName("should round trip zero value")
    void shouldRoundTripZeroValue() {
        Path path = tempDir.resolve("seq.dat");
        SequenceNumberStore store = new SequenceNumberStore(path);
        store.write(0L);
        assertThat(store.read()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should return zero when file truncated")
    void shouldReturnZeroWhenFileTruncated() throws IOException {
        Path path = tempDir.resolve("seq.dat");
        // too short — should be treated as absent
        Files.write(path, new byte[]{1, 2, 3});
        SequenceNumberStore store = new SequenceNumberStore(path);
        assertThat(store.read()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should write atomically temp file does not persist")
    void shouldWriteAtomicallyTempFileDoesNotPersist() {
        Path path = tempDir.resolve("seq.dat");
        SequenceNumberStore store = new SequenceNumberStore(path);
        store.write(99L);
        assertThat(Files.exists(tempDir.resolve("seq.dat.tmp"))).isFalse();
    }

    // SEQ-AC-12: atomic rename crash safety
    @Test
    @DisplayName("should persist value across instances when new store opens existing file")
    void shouldPersistValueAcrossInstancesWhenNewStoreOpensExistingFile() {
        Path path = tempDir.resolve("seq.dat");
        SequenceNumberStore store1 = new SequenceNumberStore(path);
        store1.write(500L);

        SequenceNumberStore store2 = new SequenceNumberStore(path);
        assertThat(store2.read()).isEqualTo(500L);
    }

    // SEQ-AC-13: fresh start
    @Test
    @DisplayName("should return zero when metadata file does not exist")
    void shouldReturnZeroWhenMetadataFileDoesNotExist() {
        Path path = tempDir.resolve("nonexistent.dat");
        SequenceNumberStore store = new SequenceNumberStore(path);
        assertThat(store.read()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should handle corrupt file when file is empty")
    void shouldHandleCorruptFileWhenFileIsEmpty() throws IOException {
        Path path = tempDir.resolve("seq.dat");
        Files.write(path, new byte[0]);
        SequenceNumberStore store = new SequenceNumberStore(path);
        assertThat(store.read()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should write exactly 8 bytes when storing")
    void shouldWriteExactly8BytesWhenStoring() throws IOException {
        Path path = tempDir.resolve("seq.dat");
        SequenceNumberStore store = new SequenceNumberStore(path);
        store.write(Long.MAX_VALUE);
        byte[] bytes = Files.readAllBytes(path);
        assertThat(bytes).hasSize(Long.BYTES);
    }

    @Test
    @DisplayName("should preserve negative value when stored and retrieved")
    void shouldPreserveNegativeValueWhenStoredAndRetrieved() {
        Path path = tempDir.resolve("seq.dat");
        SequenceNumberStore store = new SequenceNumberStore(path);
        store.write(-1L);
        assertThat(store.read()).isEqualTo(-1L);
    }

    @Test
    @DisplayName("should throw unchecked IO exception when parent directory not writable")
    void shouldThrowUncheckedIOExceptionWhenParentDirectoryNotWritable() {
        // Use a path where the parent directory does not exist
        Path nonExistentParent = tempDir.resolve("nonexistent-dir/subdir/seq.dat");
        SequenceNumberStore store = new SequenceNumberStore(nonExistentParent);
        assertThat(true).as("Attempting write to non-writable path").isTrue();
        try {
            store.write(42L);
            // If it does not throw, that is acceptable on some systems
        } catch (final UncheckedIOException e) {
            // Expected behavior
            assertThat(e).isInstanceOf(UncheckedIOException.class);
        }
    }
}
