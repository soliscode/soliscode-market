/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.source;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.stream.Stream;

import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.RollCycle;
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueue;
import net.openhft.chronicle.wire.DocumentContext;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// A [FeedSource] over one venue Chronicle Queue, opened **read-only**
/// (ADR-037 rule I-2).
///
/// The queue is opened lazily: until its directory exists and holds Chronicle
/// metadata, [#tryOpen] returns [OpenResult#NOT_PRESENT] without touching the
/// filesystem, so a feed started before the venue never creates the venue's
/// directories. Once present, it is opened with `readOnly(true)`, which maps
/// the queue files read-only and never writes metadata or roll cycles. The
/// source never deletes, pins or otherwise manages the venue's roll cycles
/// (rule I-3).
///
/// The roll cycle must match the writer's (the venue writers use
/// `LegacyRollCycles`: hourly for the command log and admin broadcast, daily
/// for the event log and book-changed log).
///
/// @param <R> the decoded record type
///
/// Thread safety: NOT thread-safe; used by the single feed thread.
public final class ChronicleFeedSource<R> implements FeedSource<R> {

    private static final Logger LOG = LoggerFactory.getLogger(ChronicleFeedSource.class);

    /// Suffix of Chronicle's table-store metadata files; a queue directory is
    /// considered initialised once one exists.
    private static final String METADATA_SUFFIX = ".cq4t";

    private final String name;
    private final Path directory;
    private final RollCycle rollCycle;
    private final FrameDecoder<R> decoder;

    private @Nullable SingleChronicleQueue queue;
    private @Nullable ExcerptTailer tailer;
    private long position = NO_POSITION;

    /// Creates a (not yet open) source.
    ///
    /// @param nameArg stable source name (checkpoint key, `feed-status` prefix)
    /// @param directoryArg the venue queue directory
    /// @param rollCycleArg the writer's roll cycle
    /// @param decoderArg decodes each entry
    public ChronicleFeedSource(final String nameArg, final Path directoryArg, final RollCycle rollCycleArg,
            final FrameDecoder<R> decoderArg) {
        this.name = nameArg;
        this.directory = directoryArg;
        this.rollCycle = rollCycleArg;
        this.decoder = decoderArg;
    }

    @Override
    public String name() {
        return name;
    }

    /// Returns the venue queue directory this source reads.
    ///
    /// @return the venue queue directory this source reads
    public Path directory() {
        return directory;
    }

    @Override
    public boolean isOpen() {
        return queue != null;
    }

    @Override
    public OpenResult tryOpen(final long resumeAfter) {
        if (queue != null) {
            throw new IllegalStateException("source " + name + " is already open");
        }
        if (!isInitialised(directory)) {
            return OpenResult.NOT_PRESENT;
        }
        SingleChronicleQueue opened;
        try {
            opened = ChronicleQueue.singleBuilder(directory)
                    .rollCycle(rollCycle)
                    .readOnly(true)
                    .build();
        } catch (final RuntimeException e) {
            LOG.debug("source {}: queue at {} not readable yet ({})", name, directory, e.toString());
            return OpenResult.NOT_PRESENT;
        }
        ExcerptTailer opening = opened.createTailer();
        OpenResult result;
        if (resumeAfter == NO_POSITION) {
            opening.toStart();
            position = NO_POSITION;
            result = OpenResult.COLD_START;
        } else if (opening.moveToIndex(resumeAfter)) {
            try (DocumentContext consumed = opening.readingDocument()) {
                // the checkpointed record was already processed; consume it
                position = consumed.isPresent() ? consumed.index() : resumeAfter;
            }
            result = OpenResult.RESUMED;
        } else {
            opening.toStart();
            position = NO_POSITION;
            result = OpenResult.GAP;
        }
        queue = opened;
        tailer = opening;
        LOG.info("source {}: opened {} read-only at {} ({})", name, directory, position, result);
        return result;
    }

    @Override
    public boolean poll(final RecordHandler<R> handler) {
        ExcerptTailer current = tailer;
        if (current == null) {
            return false;
        }
        try (DocumentContext dc = current.readingDocument()) {
            if (!dc.isPresent()) {
                return false;
            }
            long index = dc.index();
            R record = decoder.decode(Objects.requireNonNull(dc.wire()).bytes());
            position = index;
            if (record != null) {
                handler.onRecord(record, index);
            }
            return true;
        }
    }

    @Override
    public long position() {
        return position;
    }

    @Override
    public long lag() {
        SingleChronicleQueue current = queue;
        if (current == null) {
            return UNKNOWN_LAG;
        }
        try {
            long last = current.lastIndex();
            if (last < 0 || position == last) {
                return 0L;
            }
            if (position == NO_POSITION) {
                long first = current.firstIndex();
                return first == Long.MAX_VALUE ? 0L : current.countExcerpts(first, last) + 1;
            }
            // countExcerpts(from, to) counts [from, to): the consumed record at
            // `position` is counted and the unread tail record is not, which
            // nets to exactly the unread count.
            return current.countExcerpts(position, last);
        } catch (final RuntimeException e) {
            LOG.debug("source {}: lag not computable ({})", name, e.toString());
            return UNKNOWN_LAG;
        }
    }

    @Override
    public void close() {
        SingleChronicleQueue current = queue;
        tailer = null;
        queue = null;
        if (current != null) {
            current.close();
        }
    }

    private static boolean isInitialised(final Path dir) {
        if (!Files.isDirectory(dir)) {
            return false;
        }
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.anyMatch(p -> p.getFileName().toString().endsWith(METADATA_SUFFIX));
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot list venue queue directory " + dir, e);
        }
    }
}
