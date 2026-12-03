/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.cluster.OutputRecordingScan.Place;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0539 (ADR 055, section 8): which peer's checkpoint a replica tries first, and a copy that
/// does not arrive whole and in order.
@Tag("unit")
class CheckpointClientTest {

    @TempDir
    private Path dir;

    private static CheckpointClient.Offer offer(final String peer, final long record, final boolean incomplete) {
        List<Place> places = new ArrayList<>();
        places.add(new Place(1, 1, 0, record, 1, record, record * 64));
        return new CheckpointClient.Offer(peer, 1, 100, new CheckpointFile.Heading(places,
                incomplete ? Map.of(0, 5L) : Map.of()));
    }

    @Test
    @DisplayName("a complete checkpoint is tried before an incomplete one, then the one that is furthest on")
    void completeFirstThenFurthest() {
        List<CheckpointClient.Offer> offers = new ArrayList<>(List.of(offer("behind", 10, false),
                offer("incomplete-and-furthest", 900, true), offer("furthest", 50, false)));

        CheckpointClient.rank(offers);

        assertThat(offers).extracting(CheckpointClient.Offer::peer)
                .containsExactly("furthest", "behind", "incomplete-and-furthest");
    }

    private static UnsafeBuffer chunk(final long correlation, final int type, final long length, final long offset,
            final byte[] bytes) {
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[CheckpointCopy.CHUNK_BYTES_OFFSET + Integer.BYTES
                + bytes.length]);
        buffer.putInt(CheckpointCopy.TYPE_OFFSET, type);
        buffer.putLong(CheckpointCopy.CORRELATION_OFFSET, correlation);
        buffer.putLong(CheckpointCopy.COUNT_OFFSET, 1);
        buffer.putLong(CheckpointCopy.LENGTH_OFFSET, length);
        buffer.putLong(CheckpointCopy.CHUNK_OFFSET_OFFSET, offset);
        buffer.putInt(CheckpointCopy.CHUNK_BYTES_OFFSET, bytes.length);
        buffer.putBytes(CheckpointCopy.CHUNK_BYTES_OFFSET + Integer.BYTES, bytes);
        return buffer;
    }

    @Test
    @DisplayName("chunks are written in order; another request's are passed by")
    void chunksInOrder() throws IOException {
        Path file = dir.resolve("copy.tmp");
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            CheckpointClient.Chunks chunks = new CheckpointClient.Chunks(7, 5, channel);

            UnsafeBuffer first = chunk(7, CheckpointCopy.CHUNK, 5, 0, new byte[] {1, 2, 3});
            chunks.onFragment(first, 0, first.capacity(), null);
            UnsafeBuffer other = chunk(8, CheckpointCopy.CHUNK, 5, 0, new byte[] {9, 9});
            chunks.onFragment(other, 0, other.capacity(), null);
            UnsafeBuffer second = chunk(7, CheckpointCopy.CHUNK, 5, 3, new byte[] {4, 5});
            chunks.onFragment(second, 0, second.capacity(), null);

            assertThat(chunks.failed()).isFalse();
            assertThat(chunks.written()).isEqualTo(5);
        }
        assertThat(Files.readAllBytes(file)).containsExactly(1, 2, 3, 4, 5);
    }

    @Test
    @DisplayName("a chunk out of place, a file of another length, or the answer \"none\" fails the copy")
    void aCopyCutOrOutOfPlaceFails() throws IOException {
        List<UnsafeBuffer> bads = Arrays.asList(chunk(7, CheckpointCopy.CHUNK, 5, 4, new byte[] {4}),
                chunk(7, CheckpointCopy.CHUNK, 6, 3, new byte[] {4}),
                chunk(7, CheckpointCopy.NONE, 0, 0, new byte[0]));
        for (final UnsafeBuffer bad : bads) {
            Path file = Files.createTempFile(dir, "copy", ".tmp");
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
                CheckpointClient.Chunks chunks = new CheckpointClient.Chunks(7, 5, channel);
                UnsafeBuffer first = chunk(7, CheckpointCopy.CHUNK, 5, 0, new byte[] {1, 2, 3});
                chunks.onFragment(first, 0, first.capacity(), null);

                chunks.onFragment(bad, 0, bad.capacity(), null);
                // Nothing after a failure is written, though it would fit.
                UnsafeBuffer late = chunk(7, CheckpointCopy.CHUNK, 5, 3, new byte[] {4, 5});
                chunks.onFragment(late, 0, late.capacity(), null);

                assertThat(chunks.failed()).isTrue();
                assertThat(chunks.written()).isEqualTo(3);
            }
            assertThat(Files.size(file)).isEqualTo(3);
        }
    }
}
