package com.soliscode.market.eod;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// EodWatermark implementation backed by a flat file on local disk.
///
/// File path: `{outputDir`/watermark_{businessDate}_{shardId}.txt}.
/// Written atomically using temp-then-rename, co-located with the settlement
/// output directory.
///
/// Thread safety: single-threaded access by EodProcessor.
public class FileEodWatermark implements EodWatermark {

    private static final Logger log = LoggerFactory.getLogger(FileEodWatermark.class);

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
    public long lastCommittedPosition(final LocalDate businessDate) {
        Path watermarkFile = watermarkPath(businessDate);
        if (!Files.exists(watermarkFile)) {
            return -1L;
        }
        try {
            String content = Files.readString(watermarkFile, StandardCharsets.UTF_8).trim();
            return Long.parseLong(content);
        } catch (IOException | NumberFormatException e) {
            log.warn("Failed to read EOD watermark file {}: {}", watermarkFile, e.getMessage());
            return -1L;
        }
    }

    @Override
    public void writeAtomic(final LocalDate businessDate, final long position) {
        Path watermarkFile = watermarkPath(businessDate);
        Path tempFile = outputDir.resolve("watermark_" + businessDate + "_" + shardId + ".tmp");
        try {
            Files.writeString(tempFile, Long.toString(position), StandardCharsets.UTF_8);
            Files.move(tempFile, watermarkFile, StandardCopyOption.ATOMIC_MOVE,
                       StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.error("Failed to write EOD watermark for date {}: {}", businessDate, e.getMessage());
        }
    }

    private Path watermarkPath(final LocalDate businessDate) {
        return outputDir.resolve("watermark_" + businessDate + "_" + shardId + ".txt");
    }
}
