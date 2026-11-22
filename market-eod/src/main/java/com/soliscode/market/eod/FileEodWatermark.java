/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// EodWatermark implementation backed by a flat file on local disk.
///
/// File path: `{outputDir`/watermark_{businessDate}_{shardId}.txt}.
/// Written atomically using temp-then-rename, co-located with the settlement
/// output directory.
///
/// Nothing is cached: every call reads the directory, so the files are the only state.
///
/// Thread safety: thread-safe.
public class FileEodWatermark implements EodWatermark {

    private static final Logger LOG = LoggerFactory.getLogger(FileEodWatermark.class);
    private static final String PREFIX = "watermark_";
    /// T-0307: the floor's file, `floor_{shardId}.txt`.
    private static final String FLOOR_PREFIX = "floor_";

    private final Path outputDir;
    private final int shardId;

    /// Creates a file-backed watermark writer.
    ///
    /// @param outputDirArg directory for watermark files
    /// @param shardIdArg the matching shard identifier
    public FileEodWatermark(final Path outputDirArg, final int shardIdArg) {
        this.outputDir = outputDirArg;
        this.shardId = shardIdArg;
    }

    @Override
    public synchronized long lastCommittedPosition(final LocalDate businessDate) {
        Path watermarkFile = watermarkPath(businessDate);
        if (!Files.exists(watermarkFile)) {
            return -1L;
        }
        try {
            String content = Files.readString(watermarkFile, StandardCharsets.UTF_8).trim();
            return Long.parseLong(content);
        } catch (final IOException | NumberFormatException e) {
            LOG.warn("Failed to read EOD watermark file {}: {}", watermarkFile, e.getMessage());
            return -1L;
        }
    }

    /// {@inheritDoc}
    ///
    /// @throws UncheckedIOException if the cut cannot be written: the run must not go on to
    ///         write a settlement file whose cut is not on record
    @Override
    public synchronized void writeAtomic(final LocalDate businessDate, final long position) {
        Path watermarkFile = watermarkPath(businessDate);
        try {
            Files.createDirectories(outputDir);
            // A name of its own: another process that writes to the same directory does not share it.
            Path tempFile = Files.createTempFile(outputDir, PREFIX + businessDate + "_" + shardId + "_", ".tmp");
            try {
                Files.writeString(tempFile, Long.toString(position), StandardCharsets.UTF_8);
                Files.move(tempFile, watermarkFile, StandardCopyOption.ATOMIC_MOVE,
                           StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tempFile);
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to write EOD watermark for date " + businessDate, e);
        }
    }

    @Override
    public synchronized NavigableMap<LocalDate, Long> committed() {
        NavigableMap<LocalDate, Long> cuts = new TreeMap<>();
        if (!Files.isDirectory(outputDir)) {
            return cuts;
        }
        String suffix = "_" + shardId + ".txt";
        try (Stream<Path> files = Files.list(outputDir)) {
            files.forEach(file -> {
                String name = file.getFileName().toString();
                if (!name.startsWith(PREFIX) || !name.endsWith(suffix)) {
                    return;
                }
                try {
                    LocalDate date = LocalDate.parse(name.substring(PREFIX.length(), name.length() - suffix.length()));
                    long position = lastCommittedPosition(date);
                    if (position >= 0) {
                        cuts.put(date, position);
                    }
                } catch (final DateTimeParseException e) {
                    LOG.debug("Not an EOD watermark file: {}", file);
                }
            });
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to list EOD watermarks in " + outputDir, e);
        }
        return cuts;
    }

    @Override
    public synchronized long floor() {
        long floor = readFloor();
        return Math.max(0L, floor);
    }

    @Override
    public synchronized boolean hasFloor() {
        return readFloor() >= 0L;
    }

    /// {@inheritDoc}
    ///
    /// @throws UncheckedIOException if the floor cannot be written
    @Override
    public synchronized void recordFloor(final long position) {
        Path floorFile = outputDir.resolve(FLOOR_PREFIX + shardId + ".txt");
        try {
            Files.createDirectories(outputDir);
            Path tempFile = Files.createTempFile(outputDir, FLOOR_PREFIX + shardId + "_", ".tmp");
            try {
                Files.writeString(tempFile, Long.toString(position), StandardCharsets.UTF_8);
                Files.move(tempFile, floorFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tempFile);
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to write the EOD floor of shard " + shardId, e);
        }
    }

    private long readFloor() {
        Path floorFile = outputDir.resolve(FLOOR_PREFIX + shardId + ".txt");
        if (!Files.exists(floorFile)) {
            return -1L;
        }
        try {
            return Long.parseLong(Files.readString(floorFile, StandardCharsets.UTF_8).trim());
        } catch (final IOException | NumberFormatException e) {
            LOG.warn("Failed to read EOD floor file {}: {}", floorFile, e.getMessage());
            return -1L;
        }
    }

    /// Deletes every cut of this shard (the floor is kept). For the reset between system tests.
    public synchronized void clear() {
        for (final LocalDate date : committed().keySet()) {
            try {
                Files.deleteIfExists(watermarkPath(date));
            } catch (final IOException e) {
                throw new UncheckedIOException("Failed to delete EOD watermark for date " + date, e);
            }
        }
    }

    private Path watermarkPath(final LocalDate businessDate) {
        return outputDir.resolve(PREFIX + businessDate + "_" + shardId + ".txt");
    }
}
