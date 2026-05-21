package com.soliscode.market.matching;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Reads and writes the last processed sequencer-log position (watermark) for crash recovery.
///
/// Written by the matching thread on graceful shutdown; read on startup to resume
/// from the correct log position.
///
/// Thread safety: NOT thread-safe. Written exclusively by the matching thread.
public final class WatermarkStore {

    private static final Logger log = LoggerFactory.getLogger(WatermarkStore.class);

    private final Path filePath;

    /// Creates a watermark store backed by the given file.
    ///
    /// @param filePathArg the file path to store the watermark value
    public WatermarkStore(final Path filePathArg) {
        this.filePath = filePathArg;
    }

    /// Reads the last persisted sequence number.
    ///
    /// @return the watermark, or 0 if the file does not exist
    public long read() {
        if (!Files.exists(filePath)) {
            return 0L;
        }
        try {
            String content = Files.readString(filePath).trim();
            return Long.parseLong(content);
        } catch (IOException | NumberFormatException e) {
            log.warn("Failed to read watermark from {}: {}", filePath, e.getMessage());
            return 0L;
        }
    }

    /// Persists the given sequence number.
    ///
    /// @param seqNo the sequence number to write
    public void write(final long seqNo) {
        try {
            Files.writeString(filePath, Long.toString(seqNo),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException e) {
            log.error("Failed to write watermark {} to {}: {}", seqNo, filePath, e.getMessage());
        }
    }
}
