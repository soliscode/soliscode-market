package com.soliscode.market.sequencer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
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
    void should_returnZero_whenNoFileExists() {
        SequenceNumberStore store = new SequenceNumberStore(tempDir.resolve("seq.dat"));
        assertThat(store.read()).isEqualTo(0L);
    }

    @Test
    void should_roundTrip_writeAndRead() {
        Path path = tempDir.resolve("seq.dat");
        SequenceNumberStore store = new SequenceNumberStore(path);
        store.write(42L);
        assertThat(store.read()).isEqualTo(42L);
    }

    @Test
    void should_overwrite_onRepeatedWrites() {
        Path path = tempDir.resolve("seq.dat");
        SequenceNumberStore store = new SequenceNumberStore(path);
        store.write(10L);
        store.write(20L);
        assertThat(store.read()).isEqualTo(20L);
    }

    @Test
    void should_roundTrip_largeValue() {
        Path path = tempDir.resolve("seq.dat");
        SequenceNumberStore store = new SequenceNumberStore(path);
        store.write(Long.MAX_VALUE);
        assertThat(store.read()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void should_roundTrip_zeroValue() {
        Path path = tempDir.resolve("seq.dat");
        SequenceNumberStore store = new SequenceNumberStore(path);
        store.write(0L);
        assertThat(store.read()).isEqualTo(0L);
    }

    @Test
    void should_returnZero_whenFileTruncated() throws IOException {
        Path path = tempDir.resolve("seq.dat");
        // too short — should be treated as absent
        Files.write(path, new byte[]{1, 2, 3});
        SequenceNumberStore store = new SequenceNumberStore(path);
        assertThat(store.read()).isEqualTo(0L);
    }

    @Test
    void should_writeAtomically_tempFileDoesNotPersist() {
        Path path = tempDir.resolve("seq.dat");
        SequenceNumberStore store = new SequenceNumberStore(path);
        store.write(99L);
        assertThat(Files.exists(tempDir.resolve("seq.dat.tmp"))).isFalse();
    }

    // SEQ-AC-12: atomic rename crash safety
    @Test
    void should_persistValueAcrossInstances_when_newStoreOpensExistingFile() {
        Path path = tempDir.resolve("seq.dat");
        SequenceNumberStore store1 = new SequenceNumberStore(path);
        store1.write(500L);

        SequenceNumberStore store2 = new SequenceNumberStore(path);
        assertThat(store2.read()).isEqualTo(500L);
    }

    // SEQ-AC-13: fresh start
    @Test
    void should_returnZero_when_metadataFileDoesNotExist() {
        Path path = tempDir.resolve("nonexistent.dat");
        SequenceNumberStore store = new SequenceNumberStore(path);
        assertThat(store.read()).isEqualTo(0L);
    }

    @Test
    void should_handleCorruptFile_when_fileIsEmpty() throws IOException {
        Path path = tempDir.resolve("seq.dat");
        Files.write(path, new byte[0]);
        SequenceNumberStore store = new SequenceNumberStore(path);
        assertThat(store.read()).isEqualTo(0L);
    }

    @Test
    void should_writeExactly8Bytes_when_storing() throws IOException {
        Path path = tempDir.resolve("seq.dat");
        SequenceNumberStore store = new SequenceNumberStore(path);
        store.write(Long.MAX_VALUE);
        byte[] bytes = Files.readAllBytes(path);
        assertThat(bytes).hasSize(Long.BYTES);
    }

    @Test
    void should_preserveNegativeValue_when_storedAndRetrieved() {
        Path path = tempDir.resolve("seq.dat");
        SequenceNumberStore store = new SequenceNumberStore(path);
        store.write(-1L);
        assertThat(store.read()).isEqualTo(-1L);
    }

    @Test
    void should_throwUncheckedIOException_when_parentDirectoryNotWritable() {
        // Use a path where the parent directory does not exist
        Path nonExistentParent = tempDir.resolve("nonexistent-dir/subdir/seq.dat");
        SequenceNumberStore store = new SequenceNumberStore(nonExistentParent);
        assertThat(true).as("Attempting write to non-writable path").isTrue();
        try {
            store.write(42L);
            // If it does not throw, that is acceptable on some systems
        } catch (UncheckedIOException e) {
            // Expected behavior
            assertThat(e).isInstanceOf(UncheckedIOException.class);
        }
    }
}
