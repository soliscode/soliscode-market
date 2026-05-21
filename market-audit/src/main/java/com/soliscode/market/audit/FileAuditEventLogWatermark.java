package com.soliscode.market.audit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// File-based watermark persistence.
///
/// Stores the watermark position as a single long value in a small
/// metadata file. Uses atomic rename (write to temp, rename to target)
/// to prevent corruption.
///
/// File path: `{audit.watermark-dir`/shard-{shardId}.watermark}
public class FileAuditEventLogWatermark implements AuditEventLogWatermark {

    private static final Logger log = LoggerFactory.getLogger(FileAuditEventLogWatermark.class);

    private final Path watermarkFile;
    private final Path watermarkTempFile;
    private long currentPosition;

    /// Creates a file-backed watermark for the given shard.
    ///
    /// @param watermarkDir directory containing watermark files
    /// @param shardId zero-based shard index
    public FileAuditEventLogWatermark(final Path watermarkDir, final int shardId) {
        this.watermarkFile = watermarkDir.resolve("shard-" + shardId + ".watermark");
        this.watermarkTempFile = watermarkDir.resolve("shard-" + shardId + ".watermark.tmp");
        this.currentPosition = loadFromDisk();
    }

    @Override
    public long lastCommittedPosition() {
        return currentPosition;
    }

    @Override
    public void advance(final long position) {
        if (position <= currentPosition) {
            throw new IllegalArgumentException(
                "Watermark must advance: current=" + currentPosition + ", requested=" + position);
        }
        currentPosition = position;
        persistToDisk();
    }

    @Override
    public void flush() {
        persistToDisk();
    }

    private long loadFromDisk() {
        if (!Files.exists(watermarkFile)) {
            return -1L;
        }
        try {
            String content = Files.readString(watermarkFile, StandardCharsets.UTF_8).trim();
            return Long.parseLong(content);
        } catch (IOException | NumberFormatException e) {
            log.warn("Failed to read watermark file {}: {}", watermarkFile, e.getMessage());
            return -1L;
        }
    }

    private void persistToDisk() {
        try {
            Files.writeString(watermarkTempFile, Long.toString(currentPosition), StandardCharsets.UTF_8);
            Files.move(watermarkTempFile, watermarkFile, StandardCopyOption.ATOMIC_MOVE,
                       StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.error("Failed to persist watermark to {}: {}", watermarkFile, e.getMessage());
        }
    }
}
