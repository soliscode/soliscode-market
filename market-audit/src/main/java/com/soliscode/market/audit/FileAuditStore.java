/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;

/// T-0307 (ADR 049): audit trade records in daily files, `{dir}/trades-{trading date}.log`, one line
/// per record (CSV or JSON lines, [TradeRecordFormatter]), each naming its source and position, and
/// each durable source's position in `{dir}/position-{source}`, written only after the batch is
/// flushed. A stop between the flush and the position repeats that batch's lines at the restart, and a
/// write that fails part-way (lines already on disk, the retry writing the batch again) repeats them
/// without one; a reader drops a line whose source and position it has read. Lines fed by the pollers
/// have position 0 and no such key: a repeat of theirs cannot be told apart.
///
/// T-0309 (RQ-9): best-execution records go to `{dir}/best-execution-{trading date}.log`, one JSON
/// object per line ([BestExecutionJson]), written and flushed with the batch's trade lines before the
/// position, and read back by [FileBestExecutionRecords].
///
/// T-0524 (ADR 063, section 3): the records of a matching cluster's output are appended to the same daily files,
/// each line with its record's identity, and the places reached in each shard are kept in one state file
/// ([OutputPlacesFile]) with the lengths of the files a batch appends to: a start or a retry cuts back what an
/// unfinished batch appended, so a crash between the lines and the places loses none and writes none twice.
/// T-0617 (ADR 067, section 4): RFQ's output's best-execution records go the same way to the daily best-execution
/// files, each line with its record's identity.
///
/// Thread safety: the recorder's thread only.
public final class FileAuditStore implements AuditStore {

    private final Path dir;
    private final TradeRecordFormatter formatter;
    private @Nullable BufferedWriter writer;
    private int writerDate;
    private @Nullable BufferedWriter bestExecutionWriter;
    private int bestExecutionDate;
    private final OutputPlacesFile outputPlaces;

    /// Creates the store.
    ///
    /// @param dirArg the directory (`{market.eod.output-dir}/audit`)
    /// @param format the line format
    public FileAuditStore(final Path dirArg, final TradeRecordFormatter.Format format) {
        this.dir = dirArg;
        this.formatter = new TradeRecordFormatter(format);
        this.outputPlaces = new OutputPlacesFile(dirArg);
    }

    @Override
    public @Nullable OutputPlace outputPlace(final int shard, final long firstIncarnation) {
        try {
            return outputPlaces.place(shard, firstIncarnation);
        } catch (final IOException e) {
            throw new AuditWriteException("Failed to read the audit places in " + dir, e);
        }
    }

    @Override
    public void writeOutput(final List<? extends AuditRecord> records, final List<OutputPlace> places) {
        Map<String, StringBuilder> lines = new LinkedHashMap<>();
        for (final AuditRecord record : records) {
            // T-0617 (ADR 067, section 4): RFQ's output gives best-execution records too, each line with its identity.
            switch (record) {
                case TradeRecord trade -> lines.computeIfAbsent(tradeFileName(trade.tradeDate()),
                        name -> new StringBuilder()).append(formatter.format(trade)).append(System.lineSeparator());
                case BestExecutionRecord bestExecution -> lines.computeIfAbsent(
                        bestExecutionFileName(bestExecution.tradeDate()), name -> new StringBuilder())
                        .append(BestExecutionJson.format(bestExecution)).append(System.lineSeparator());
            }
        }
        try {
            Files.createDirectories(dir);
            outputPlaces.begin(List.copyOf(lines.keySet()));
            boolean created = false;
            for (final Map.Entry<String, StringBuilder> file : lines.entrySet()) {
                created |= append(dir.resolve(file.getKey()), file.getValue());
            }
            if (created) {
                OutputPlacesFile.force(dir); // a new daily file's name, before the places that rely on it
            }
            outputPlaces.commit(places);
        } catch (final IOException | RuntimeException e) {
            closeWriter();
            // Read the state file again, and cut back now what this batch appended, before any other source writes.
            outputPlaces.forget();
            try {
                outputPlaces.recover();
            } catch (final IOException | RuntimeException cut) {
                e.addSuppressed(cut); // the next write recovers first
            }
            throw new AuditWriteException("Failed to write " + records.size() + " audit record(s) of the output in "
                    + dir, e);
        }
    }

    /// Appends lines to a file and forces them.
    ///
    /// @return whether the file was created
    private static boolean append(final Path file, final CharSequence text) throws IOException {
        boolean created = !Files.exists(file);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.APPEND)) {
            ByteBuffer bytes = StandardCharsets.UTF_8.encode(CharBuffer.wrap(text));
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            channel.force(true);
        }
        return created;
    }

    /// The name of a trading date's trade file.
    ///
    /// @param tradeDate the date, `yyyymmdd`
    /// @return `trades-yyyy-mm-dd.log`
    static String tradeFileName(final int tradeDate) {
        return String.format("trades-%04d-%02d-%02d.log", tradeDate / 10_000, tradeDate / 100 % 100,
                tradeDate % 100);
    }

    @Override
    public long position(final int source) {
        Path file = dir.resolve("position-" + source);
        if (!Files.exists(file)) {
            return -1L;
        }
        try {
            return Long.parseLong(Files.readString(file, StandardCharsets.UTF_8).trim());
        } catch (final IOException | NumberFormatException e) {
            throw new AuditWriteException("Failed to read the audit position in " + file, e);
        }
    }

    @Override
    public void write(final List<? extends AuditRecord> records, final int source, final long position) {
        try {
            // T-0524: an output batch that did not finish is cut back before anything else is appended to the
            // daily files it shares (RFQ's lines after it would be cut with it).
            outputPlaces.recover();
            for (final AuditRecord record : records) {
                switch (record) {
                    case TradeRecord trade -> {
                        BufferedWriter w = writerFor(trade.tradeDate());
                        w.append(formatter.format(trade));
                        w.newLine();
                    }
                    case BestExecutionRecord bestExecution -> {
                        BufferedWriter w = bestExecutionWriterFor(bestExecution.tradeDate());
                        w.append(BestExecutionJson.format(bestExecution));
                        w.newLine();
                    }
                }
            }
            BufferedWriter w = writer;
            if (w != null) {
                w.flush();
            }
            BufferedWriter b = bestExecutionWriter;
            if (b != null) {
                b.flush();
            }
        } catch (final IOException | RuntimeException e) {
            closeWriter();
            throw new AuditWriteException("Failed to write " + records.size() + " audit record(s) in " + dir, e);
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
            w = Files.newBufferedWriter(dir.resolve(tradeFileName(tradeDate)), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            writer = w;
            writerDate = tradeDate;
        }
        return w;
    }

    private BufferedWriter bestExecutionWriterFor(final int tradeDate) throws IOException {
        BufferedWriter w = bestExecutionWriter;
        if (w == null || tradeDate != bestExecutionDate) {
            if (w != null) {
                w.close();
            }
            Files.createDirectories(dir);
            w = Files.newBufferedWriter(dir.resolve(bestExecutionFileName(tradeDate)), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            bestExecutionWriter = w;
            bestExecutionDate = tradeDate;
        }
        return w;
    }

    /// T-0309: the name of a trading date's best-execution file.
    ///
    /// @param tradeDate the date, `yyyymmdd`
    /// @return `best-execution-yyyy-mm-dd.log`
    public static String bestExecutionFileName(final int tradeDate) {
        return String.format("best-execution-%04d-%02d-%02d.log", tradeDate / 10_000, tradeDate / 100 % 100,
                tradeDate % 100);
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
        } catch (final IOException e) {
            throw new AuditWriteException("Failed to write the audit position in " + file, e);
        }
    }

    private void closeWriter() {
        BufferedWriter w = writer;
        writer = null;
        BufferedWriter b = bestExecutionWriter;
        bestExecutionWriter = null;
        closeQuietly(w);
        closeQuietly(b);
    }

    private static void closeQuietly(final @Nullable BufferedWriter w) {
        if (w != null) {
            try {
                w.close();
            } catch (final IOException e) {
                // the next write opens the file again
            }
        }
    }

    @Override
    public void close() {
        closeWriter();
    }
}
