/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("should return negative one when no file exists")
    void shouldReturnNegativeOneWhenNoFileExists() {
        FileEodWatermark wm = new FileEodWatermark(tempDir, 0);
        assertThat(wm.lastCommittedPosition(DATE)).isEqualTo(-1L);
    }

    @Test
    @DisplayName("should persist and read position")
    void shouldPersistAndReadPosition() {
        FileEodWatermark wm = new FileEodWatermark(tempDir, 0);
        wm.writeAtomic(DATE, 42L);
        assertThat(wm.lastCommittedPosition(DATE)).isEqualTo(42L);
    }

    @Test
    @DisplayName("should overwrite existing position")
    void shouldOverwriteExistingPosition() {
        FileEodWatermark wm = new FileEodWatermark(tempDir, 0);
        wm.writeAtomic(DATE, 10L);
        wm.writeAtomic(DATE, 99L);
        assertThat(wm.lastCommittedPosition(DATE)).isEqualTo(99L);
    }

    @Test
    @DisplayName("should track separate positions per date")
    void shouldTrackSeparatePositionsPerDate() {
        FileEodWatermark wm = new FileEodWatermark(tempDir, 0);
        LocalDate date1 = LocalDate.of(2025, 1, 15);
        LocalDate date2 = LocalDate.of(2025, 1, 16);
        wm.writeAtomic(date1, 100L);
        wm.writeAtomic(date2, 200L);
        assertThat(wm.lastCommittedPosition(date1)).isEqualTo(100L);
        assertThat(wm.lastCommittedPosition(date2)).isEqualTo(200L);
    }

    @Test
    @DisplayName("should use different files per shard")
    void shouldUseDifferentFilesPerShard() {
        FileEodWatermark shard0 = new FileEodWatermark(tempDir, 0);
        FileEodWatermark shard1 = new FileEodWatermark(tempDir, 1);
        shard0.writeAtomic(DATE, 10L);
        shard1.writeAtomic(DATE, 20L);
        assertThat(shard0.lastCommittedPosition(DATE)).isEqualTo(10L);
        assertThat(shard1.lastCommittedPosition(DATE)).isEqualTo(20L);
    }

    @Test
    @DisplayName("should handle corrupt watermark file")
    void shouldHandleCorruptWatermarkFile() throws IOException {
        Path watermarkFile = tempDir.resolve("watermark_" + DATE + "_0.txt");
        Files.writeString(watermarkFile, "corrupt");
        FileEodWatermark wm = new FileEodWatermark(tempDir, 0);
        assertThat(wm.lastCommittedPosition(DATE)).isEqualTo(-1L);
    }

    @Test
    @DisplayName("should survive restart")
    void shouldSurviveRestart() {
        FileEodWatermark wm1 = new FileEodWatermark(tempDir, 0);
        wm1.writeAtomic(DATE, 42L);
        // Simulate restart with new instance
        FileEodWatermark wm2 = new FileEodWatermark(tempDir, 0);
        assertThat(wm2.lastCommittedPosition(DATE)).isEqualTo(42L);
    }

    @Test
    @DisplayName("committed lists every cut of the shard and position before is the latest earlier one")
    void committedListsEveryCutOfTheShardAndPositionBeforeIsTheLatestEarlierOne(final @TempDir Path dir) {
        FileEodWatermark cuts = new FileEodWatermark(dir, 0);
        new FileEodWatermark(dir, 1).writeAtomic(LocalDate.of(2026, 1, 5), 999L);
        cuts.writeAtomic(LocalDate.of(2026, 1, 5), 10L);
        cuts.writeAtomic(LocalDate.of(2026, 1, 7), 25L);

        // A second instance reads the same files: nothing is held in memory.
        FileEodWatermark reopened = new FileEodWatermark(dir, 0);
        assertThat(reopened.committed()).containsExactly(
                java.util.Map.entry(LocalDate.of(2026, 1, 5), 10L),
                java.util.Map.entry(LocalDate.of(2026, 1, 7), 25L));
        assertThat(reopened.positionBefore(LocalDate.of(2026, 1, 5))).isZero();
        assertThat(reopened.positionBefore(LocalDate.of(2026, 1, 6))).isEqualTo(10L);
        assertThat(reopened.positionBefore(LocalDate.of(2026, 1, 7))).isEqualTo(10L);
        assertThat(reopened.positionBefore(LocalDate.of(2026, 1, 8))).isEqualTo(25L);
    }

    @Test
    @DisplayName("clear deletes the cuts of its shard only")
    void clearDeletesTheCutsOfItsShardOnly(final @TempDir Path dir) {
        FileEodWatermark cuts = new FileEodWatermark(dir, 0);
        FileEodWatermark other = new FileEodWatermark(dir, 1);
        cuts.writeAtomic(LocalDate.of(2026, 1, 5), 10L);
        other.writeAtomic(LocalDate.of(2026, 1, 5), 20L);

        cuts.clear();

        assertThat(cuts.committed()).isEmpty();
        assertThat(other.lastCommittedPosition(LocalDate.of(2026, 1, 5))).isEqualTo(20L);
    }

    @Test
    @DisplayName("a cut that cannot be written is an error")
    void aCutThatCannotBeWrittenIsAnError(final @TempDir Path dir) throws java.io.IOException {
        Path notADirectory = java.nio.file.Files.writeString(dir.resolve("file"), "x");

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> new FileEodWatermark(notADirectory, 0).writeAtomic(LocalDate.of(2026, 1, 5), 1L))
                .isInstanceOf(java.io.UncheckedIOException.class);
    }
}
