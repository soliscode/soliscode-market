/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionRecords;

/// T-0309 (RQ-9): the best-execution records [FileAuditStore] keeps, read back from
/// `{dir}/best-execution-{date}.log` for the admin API.
///
/// - A line repeated by a crash (the same source and position, not 0) is read once; T-0617 (ADR 067, section 4): a
///   line of RFQ's output is a repeat by its identity (source, log incarnation, command number and count).
/// - An RFQ's incomplete record is left out of a day where its complete one is kept (a machine crash
///   can leave both; partial records exist only with persistence, where RFQ ids are unique).
/// - A day's records are in the order they were written, which is the order the RFQs ended.
/// - A line that is not a record (a torn last line after a crash) is skipped and logged.
///
/// Thread safety: safe for concurrent use; each call reads the files afresh.
public final class FileBestExecutionRecords implements RfqBestExecutionRecords {

    private static final Logger LOG = LoggerFactory.getLogger(FileBestExecutionRecords.class);
    private static final String PREFIX = "best-execution-";
    private static final String SUFFIX = ".log";

    private final Path dir;

    /// Creates the reader.
    ///
    /// @param dirArg the audit directory (`{market.eod.output-dir}/audit`)
    public FileBestExecutionRecords(final Path dirArg) {
        this.dir = dirArg;
    }

    @Override
    public Optional<RfqBestExecution> find(final long rfqId) {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, PREFIX + "*" + SUFFIX)) {
            stream.forEach(files::add);
        } catch (final NoSuchFileException e) {
            return Optional.empty();
        } catch (final IOException e) {
            throw new ReadFailedException("Failed to list the best-execution files in " + dir, e);
        }
        // Newest date first: the names sort by date.
        files.sort((a, b) -> b.getFileName().toString().compareTo(a.getFileName().toString()));
        String marker = "\"rfqId\":" + rfqId + ",";
        RfqBestExecution incomplete = null;
        for (final Path file : files) {
            RfqBestExecution[] found = new RfqBestExecution[2]; // the last complete, the last incomplete
            readLines(file, line -> {
                if (!line.contains(marker)) {
                    return;
                }
                BestExecutionRecord parsed = parse(file, line);
                if (parsed == null || parsed.record().rfqId() != rfqId) {
                    return;
                }
                found[parsed.record().incomplete() ? 1 : 0] = parsed.record();
            });
            if (found[0] != null) {
                return Optional.of(found[0]);
            }
            if (incomplete == null && found[1] != null) {
                incomplete = found[1];
            }
        }
        return Optional.ofNullable(incomplete);
    }

    @Override
    public Page forDate(final LocalDate date, final int offset, final int limit) {
        Path file = dir.resolve(PREFIX + date + SUFFIX);
        if (!Files.exists(file)) {
            return new Page(List.of(), false);
        }
        // First pass: the RFQs with a complete record that day.
        Set<Long> complete = new HashSet<>();
        readLines(file, line -> {
            BestExecutionRecord parsed = parse(file, line);
            if (parsed != null && !parsed.record().incomplete()) {
                complete.add(parsed.record().rfqId());
            }
        });
        // Second pass: the page, each repeated line once.
        PageCollector collector = new PageCollector(file, complete, offset, limit);
        readLines(file, collector);
        return new Page(collector.page, collector.more);
    }

    /// The second pass of [#forDate]: keeps the lines of the page, each repeated line once and an
    /// incomplete record only when its RFQ has no complete one.
    private static final class PageCollector implements Consumer<String> {

        private final Path file;
        private final Set<Long> complete;
        private final int offset;
        private final int limit;
        private final Set<Key> seen = new HashSet<>();
        private final List<RfqBestExecution> page;
        private int kept;
        private boolean more;

        PageCollector(final Path fileArg, final Set<Long> completeArg, final int offsetArg, final int limitArg) {
            this.file = fileArg;
            this.complete = completeArg;
            this.offset = offsetArg;
            this.limit = limitArg;
            this.page = new ArrayList<>(Math.min(limitArg, 1024));
        }

        @Override
        public void accept(final String line) {
            if (more) {
                return;
            }
            BestExecutionRecord parsed = parse(file, line);
            if (parsed == null || isRepeatOrSuperseded(parsed)) {
                return;
            }
            int index = kept++;
            if (index < offset) {
                return;
            }
            if (page.size() < limit) {
                page.add(parsed.record());
            } else {
                more = true;
            }
        }

        private boolean isRepeatOrSuperseded(final BestExecutionRecord parsed) {
            if (parsed.position() != 0L && !seen.add(new Key(parsed.source(), parsed.logIncarnation(),
                    parsed.position(), parsed.count()))) {
                return true;
            }
            return parsed.record().incomplete() && complete.contains(parsed.record().rfqId());
        }
    }

    private static void readLines(final Path file, final Consumer<String> each) {
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isBlank()) {
                    each.accept(line);
                }
            }
        } catch (final NoSuchFileException e) {
            // removed meanwhile: nothing to read
        } catch (final IOException | UncheckedIOException e) {
            throw new ReadFailedException("Failed to read " + file, e);
        }
    }

    private static @Nullable BestExecutionRecord parse(final Path file, final String line) {
        try {
            return BestExecutionJson.parse(line);
        } catch (final IllegalArgumentException e) {
            LOG.warn("Skipping a line of {} that is not a best-execution record: {}", file, e.getMessage());
            return null;
        }
    }

    /// A line's identity: its source and position, and (T-0617) its output record's incarnation and count.
    private record Key(int source, long incarnation, long position, int count) {
    }
}
