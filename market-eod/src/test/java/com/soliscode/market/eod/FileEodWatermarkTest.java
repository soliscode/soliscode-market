package com.soliscode.market.eod;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class FileEodWatermarkTest {

    private static final LocalDate DATE = LocalDate.of(2025, 1, 15);

    private Path tempDir;

    @BeforeEach
    void setUp(final @TempDir Path tempDirArg) {
        this.tempDir = tempDirArg;
    }

    @Test
    void should_returnNegativeOne_whenNoFileExists() {
        FileEodWatermark wm = new FileEodWatermark(tempDir, 0);
        assertThat(wm.lastCommittedPosition(DATE)).isEqualTo(-1L);
    }

    @Test
    void should_persistAndReadPosition() {
        FileEodWatermark wm = new FileEodWatermark(tempDir, 0);
        wm.writeAtomic(DATE, 42L);
        assertThat(wm.lastCommittedPosition(DATE)).isEqualTo(42L);
    }

    @Test
    void should_overwriteExistingPosition() {
        FileEodWatermark wm = new FileEodWatermark(tempDir, 0);
        wm.writeAtomic(DATE, 10L);
        wm.writeAtomic(DATE, 99L);
        assertThat(wm.lastCommittedPosition(DATE)).isEqualTo(99L);
    }

    @Test
    void should_trackSeparatePositions_perDate() {
        FileEodWatermark wm = new FileEodWatermark(tempDir, 0);
        LocalDate date1 = LocalDate.of(2025, 1, 15);
        LocalDate date2 = LocalDate.of(2025, 1, 16);
        wm.writeAtomic(date1, 100L);
        wm.writeAtomic(date2, 200L);
        assertThat(wm.lastCommittedPosition(date1)).isEqualTo(100L);
        assertThat(wm.lastCommittedPosition(date2)).isEqualTo(200L);
    }

    @Test
    void should_useDifferentFiles_perShard() {
        FileEodWatermark shard0 = new FileEodWatermark(tempDir, 0);
        FileEodWatermark shard1 = new FileEodWatermark(tempDir, 1);
        shard0.writeAtomic(DATE, 10L);
        shard1.writeAtomic(DATE, 20L);
        assertThat(shard0.lastCommittedPosition(DATE)).isEqualTo(10L);
        assertThat(shard1.lastCommittedPosition(DATE)).isEqualTo(20L);
    }

    @Test
    void should_handleCorruptWatermarkFile() throws IOException {
        Path watermarkFile = tempDir.resolve("watermark_" + DATE + "_0.txt");
        Files.writeString(watermarkFile, "corrupt");
        FileEodWatermark wm = new FileEodWatermark(tempDir, 0);
        assertThat(wm.lastCommittedPosition(DATE)).isEqualTo(-1L);
    }

    @Test
    void should_surviveRestart() {
        FileEodWatermark wm1 = new FileEodWatermark(tempDir, 0);
        wm1.writeAtomic(DATE, 42L);
        // Simulate restart with new instance
        FileEodWatermark wm2 = new FileEodWatermark(tempDir, 0);
        assertThat(wm2.lastCommittedPosition(DATE)).isEqualTo(42L);
    }
}
