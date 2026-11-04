package com.soliscode.market.audit;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;

import org.jspecify.annotations.Nullable;

/// T-0307 (ADR 049): audit trade records in daily files, `{dir}/trades-{trading date}.log`, one line
/// per record (CSV or JSON lines, [TradeRecordFormatter]), each naming its source and position, and
/// each durable source's position in `{dir}/position-{source}`, written only after the batch is
/// flushed. A stop between the flush and the position repeats that batch's lines at the restart, and a
/// write that fails part-way (lines already on disk, the retry writing the batch again) repeats them
/// without one; a reader drops a line whose source and position it has read. Lines fed by the pollers
/// have position 0 and no such key: a repeat of theirs cannot be told apart.
///
/// Thread safety: the recorder's thread only.
public final class FileAuditStore implements AuditStore {

    private final Path dir;
    private final TradeRecordFormatter formatter;
    private @Nullable BufferedWriter writer;
    private int writerDate;

    /// Creates the store.
    ///
    /// @param dirArg the directory (`{market.eod.output-dir}/audit`)
    /// @param format the line format
    public FileAuditStore(final Path dirArg, final TradeRecordFormatter.Format format) {
        this.dir = dirArg;
        this.formatter = new TradeRecordFormatter(format);
    }

    @Override
    public long position(final int source) {
        Path file = dir.resolve("position-" + source);
        if (!Files.exists(file)) {
            return -1L;
        }
        try {
            return Long.parseLong(Files.readString(file, StandardCharsets.UTF_8).trim());
        } catch (IOException | NumberFormatException e) {
            throw new AuditWriteException("Failed to read the audit position in " + file, e);
        }
    }

    @Override
    public void write(final List<TradeRecord> records, final int source, final long position) {
        try {
            for (TradeRecord record : records) {
                BufferedWriter w = writerFor(record.tradeDate());
                w.append(formatter.format(record));
                w.newLine();
            }
            BufferedWriter w = writer;
            if (w != null) {
                w.flush();
            }
        } catch (IOException e) {
            closeWriter();
            throw new AuditWriteException("Failed to write " + records.size() + " audit trade record(s) in " + dir, e);
        }
        if (source >= 0) {
            keepPosition(source, position);
        }
    }

    private BufferedWriter writerFor(final int tradeDate) throws IOException {
        BufferedWriter w = writer;
        if (w == null || tradeDate != writerDate) {
            if (w != null) {
                w.close();
            }
            Files.createDirectories(dir);
            String date = String.format("%04d-%02d-%02d", tradeDate / 10_000, tradeDate / 100 % 100, tradeDate % 100);
            w = Files.newBufferedWriter(dir.resolve("trades-" + date + ".log"), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            writer = w;
            writerDate = tradeDate;
        }
        return w;
    }

    private void keepPosition(final int source, final long position) {
        Path file = dir.resolve("position-" + source);
        try {
            Files.createDirectories(dir);
            Path temp = Files.createTempFile(dir, "position-" + source + "_", ".tmp");
            try {
                Files.writeString(temp, Long.toString(position), StandardCharsets.UTF_8);
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) {
            throw new AuditWriteException("Failed to write the audit position in " + file, e);
        }
    }

    private void closeWriter() {
        BufferedWriter w = writer;
        writer = null;
        if (w != null) {
            try {
                w.close();
            } catch (IOException e) {
                // the next write opens the file again
            }
        }
    }

    @Override
    public void close() {
        closeWriter();
    }
}
