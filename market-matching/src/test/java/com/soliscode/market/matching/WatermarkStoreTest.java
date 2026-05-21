package com.soliscode.market.matching;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [WatermarkStore].
///
/// Verifies round-trip persistence, absent-file behaviour, and
/// corrupt-file handling for the matching-layer watermark.
@Tag("unit")
class WatermarkStoreTest {

    private Path tempDir;

    @BeforeEach
    void setUp(final @TempDir Path tempDirArg) {
        this.tempDir = tempDirArg;
    }

    @Test
    void should_returnZero_when_fileDoesNotExist() {
        WatermarkStore store = new WatermarkStore(
                tempDir.resolve("watermark.dat"));
        assertThat(store.read()).isEqualTo(0L);
    }

    @Test
    void should_roundTrip_when_writeAndRead() {
        Path path = tempDir.resolve("watermark.dat");
        WatermarkStore store = new WatermarkStore(path);
        store.write(42L);
        assertThat(store.read()).isEqualTo(42L);
    }

    @Test
    void should_overwritePreviousValue_when_writtenTwice() {
        Path path = tempDir.resolve("watermark.dat");
        WatermarkStore store = new WatermarkStore(path);
        store.write(100L);
        store.write(200L);
        assertThat(store.read()).isEqualTo(200L);
    }

    @Test
    void should_persistAcrossInstances_when_newStoreOpened() {
        Path path = tempDir.resolve("watermark.dat");
        WatermarkStore store1 = new WatermarkStore(path);
        store1.write(999L);

        WatermarkStore store2 = new WatermarkStore(path);
        assertThat(store2.read()).isEqualTo(999L);
    }

    @Test
    void should_returnZero_when_fileIsCorrupt() throws IOException {
        Path path = tempDir.resolve("watermark.dat");
        Files.writeString(path, "not-a-number");
        WatermarkStore store = new WatermarkStore(path);
        assertThat(store.read()).isEqualTo(0L);
    }

    @Test
    void should_returnZero_when_fileIsEmpty() throws IOException {
        Path path = tempDir.resolve("watermark.dat");
        Files.writeString(path, "");
        WatermarkStore store = new WatermarkStore(path);
        assertThat(store.read()).isEqualTo(0L);
    }

    @Test
    void should_handleMaxLongValue_when_written() {
        Path path = tempDir.resolve("watermark.dat");
        WatermarkStore store = new WatermarkStore(path);
        store.write(Long.MAX_VALUE);
        assertThat(store.read()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void should_handleZeroValue_when_written() {
        Path path = tempDir.resolve("watermark.dat");
        WatermarkStore store = new WatermarkStore(path);
        store.write(0L);
        assertThat(store.read()).isEqualTo(0L);
    }
}
