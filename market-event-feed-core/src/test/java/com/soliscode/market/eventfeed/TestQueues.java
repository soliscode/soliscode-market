/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import com.soliscode.market.eventfeed.source.ChronicleFeedSource;

/// Test helpers: a daily-roll queue of `long` records standing in for a venue
/// queue, plus a filesystem snapshot for read-only (I-2) assertions.
final class TestQueues {

    private TestQueues() {
    }

    /// Appends `values` to the queue at `dir` (creating it) and returns their indexes.
    static List<Long> writeLongs(final Path dir, final long... values) {
        List<Long> indexes = new ArrayList<>();
        try (ChronicleQueue queue = ChronicleQueue.singleBuilder(dir).rollCycle(LegacyRollCycles.DAILY).build()) {
            ExcerptAppender appender = queue.createAppender();
            for (final long value : values) {
                try (DocumentContext dc = appender.writingDocument()) {
                    dc.wire().bytes().writeLong(value);
                }
                indexes.add(appender.lastIndexAppended());
            }
        }
        return indexes;
    }

    /// A source over a queue written by [#writeLongs].
    static ChronicleFeedSource<Long> longSource(final String name, final Path dir) {
        return new ChronicleFeedSource<>(name, dir, LegacyRollCycles.DAILY, TestQueues::readLong);
    }

    /// Every regular file under `root` with its size and last-modified time.
    static Map<String, String> snapshot(final Path root) {
        Map<String, String> files = new TreeMap<>();
        if (!Files.exists(root)) {
            return files;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            walk.filter(Files::isRegularFile).forEach(p -> {
                try {
                    BasicFileAttributes attrs = Files.readAttributes(p, BasicFileAttributes.class);
                    files.put(root.relativize(p).toString(), attrs.size() + "@" + attrs.lastModifiedTime());
                } catch (final IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return files;
    }

    /// Recursively deletes `root`.
    static void deleteRecursively(final Path root) {
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (final IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Long readLong(final Bytes<?> bytes) {
        return bytes.readLong();
    }
}
