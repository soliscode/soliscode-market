/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0524 (ADR 063, section 5) — the output recording's retention: whole segment files from the front, last written
/// longer ago than the retention, never the one being written.
@Tag("unit")
class OutputRetentionTest {

    private static final int SEGMENT = 1 << 20;
    private static final long ID = 3L;
    private static final long NOW = 1_000_000_000L;
    private static final long OLD = NOW - 10_000L;

    @TempDir
    Path archive;

    private MemberArchive.Recording recording(final long start) {
        return new MemberArchive.Recording(ID, start, -1L, 0, SEGMENT, SEGMENT, 1408, 1, "aeron:ipc");
    }

    private void segment(final long base, final long lastWritten) throws IOException {
        Path file = archive.resolve(ID + "-" + base + ".rec");
        Files.write(file, new byte[0]);
        Files.setLastModifiedTime(file, FileTime.fromMillis(lastWritten));
    }

    @Test
    @DisplayName("old segment files are removed from the front, up to the first that is not old")
    void oldSegmentsAreRemovedFromTheFront() throws IOException {
        segment(0, OLD);
        segment(SEGMENT, OLD);
        segment(2L * SEGMENT, NOW); // written since: kept, and so is everything after it
        segment(3L * SEGMENT, OLD);
        segment(4L * SEGMENT, NOW);

        assertThat(OutputRecorder.trimmedStart(archive.toFile(), recording(0L), 4L * SEGMENT + 10, NOW - 1_000L))
                .isEqualTo(2L * SEGMENT);
    }

    @Test
    @DisplayName("the segment being written is never removed, however old")
    void theSegmentBeingWrittenIsKept() throws IOException {
        segment(0, OLD);
        segment(SEGMENT, OLD); // a quiet venue: the last write was long ago

        assertThat(OutputRecorder.trimmedStart(archive.toFile(), recording(0L), SEGMENT + 10, NOW - 1_000L))
                .as("only the first").isEqualTo(SEGMENT);
    }

    @Test
    @DisplayName("nothing old: the recording keeps its start; a start already moved stays")
    void nothingOldChangesNothing() throws IOException {
        segment(SEGMENT, NOW);
        segment(2L * SEGMENT, NOW);

        assertThat(OutputRecorder.trimmedStart(archive.toFile(), recording(SEGMENT), 2L * SEGMENT + 5, NOW - 1_000L))
                .isEqualTo(SEGMENT);
    }
}
