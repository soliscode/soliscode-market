/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.File;
import java.nio.MappedByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.function.LongSupplier;

import org.agrona.DirectBuffer;
import org.agrona.IoUtil;
import org.agrona.concurrent.status.CountersReader;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.aeron.AeronCounters;
import io.aeron.CncFileDescriptor;
import io.aeron.driver.status.StreamCounter;
import uk.co.real_logic.artio.engine.EngineConfiguration;

/// T-0295 — reads a media driver's counters: for an Artio engine that must not start on streams
/// another engine's publications still use, and for the report of an engine that waits too long
/// ([ArchiverStallReporter]).
///
/// **Why an engine waits before it starts.** An Artio engine indexes every FIX message on its
/// library streams and finds each message's archive recording by waiting, with no limit, for the
/// recording's counter (`RecordingIdLookup.getRecordingId`). A publication another engine left on
/// those streams is never recorded by this one. If it still holds messages nobody has read, the
/// new engine joins it at those messages and its indexer waits for good: no session logs on, no
/// library connects, and the engine cannot be closed. Aeron keeps a closed IPC publication until
/// its subscribers reach its end or it lingers out (5 s by default), and keeps a dead client's
/// publications until the driver times the client out. So an engine started on a media driver
/// right after another engine on the same streams closed, or crashed, can wedge. On 2026-10-27 a
/// Topology C test bundle did, one second after the previous bundle's engine closed (T-0295).
///
/// [#awaitStreamsFree] is called before an engine is launched. For an engine that logs messages
/// (only such an engine indexes them, and so only it can wedge this way), it waits until no IPC
/// publication on the engine's library streams remains on its media driver, and fails the start
/// with the publications listed if one stays: either a predecessor that has not gone yet, or
/// another engine on the driver configured on the same streams. An engine that logs nothing
/// starts at once: the market-data engines of the venue processes on one host share that host's
/// driver and its default streams, side by side.
final class DriverCounters {

    /// How long an engine waits for its streams to be free before it refuses to start: longer than
    /// Aeron's default client timeout (10 s) plus its publication linger (5 s), so the publications
    /// of a predecessor that crashed are gone by then.
    static final Duration STREAMS_FREE_TIMEOUT = Duration.ofSeconds(30);

    private static final Logger LOG = LoggerFactory.getLogger(DriverCounters.class);
    private static final String IPC = "aeron:ipc";
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    private DriverCounters() {
    }

    /// For an engine that logs messages, waits until its library streams carry no publication on
    /// its media driver (see the class notes), for up to [#STREAMS_FREE_TIMEOUT]. Returns at once
    /// for an engine that logs nothing.
    ///
    /// @param engineName the engine, for the log
    /// @param cfg        the engine's configuration (its logging, media-driver directory and library
    ///                   streams)
    /// @throws IllegalStateException if a publication is still on one of the streams at the end
    static void awaitStreamsFree(final String engineName, final EngineConfiguration cfg) {
        if (!cfg.logInboundMessages() && !cfg.logOutboundMessages()) {
            return;
        }
        awaitStreamsFree(engineName, cfg.aeronContext().aeronDirectoryName(),
                new int[] {cfg.inboundLibraryStream(), cfg.outboundLibraryStream()},
                STREAMS_FREE_TIMEOUT, System::nanoTime);
    }

    /// Waits until no IPC publication on the given streams remains on the media driver in the
    /// given directory. Returns at once when the driver has not created its counters file yet.
    ///
    /// @param engineName the engine, for the log
    /// @param directory  the media-driver directory
    /// @param streamIds  the streams that must be free
    /// @param timeout    how long to wait
    /// @param nanoClock  a monotonic clock in nanoseconds
    /// @throws IllegalStateException if a publication is still on one of the streams at the end
    static void awaitStreamsFree(final String engineName, final @Nullable String directory, final int[] streamIds,
            final Duration timeout, final LongSupplier nanoClock) {
        if (directory == null || directory.isBlank() || !cncFile(directory).exists()) {
            return;
        }
        List<String> remaining = read(directory, reader -> {
            long deadline = nanoClock.getAsLong() + timeout.toNanos();
            List<String> found = publicationsOn(reader, streamIds);
            boolean logged = false;
            while (!found.isEmpty() && nanoClock.getAsLong() - deadline < 0) {
                if (!logged) {
                    LOG.info("Artio engine '{}' waits for {} publication(s) on its streams to go before it starts: {}",
                            engineName, found.size(), found);
                    logged = true;
                }
                LockSupport.parkNanos(POLL_NANOS);
                found = publicationsOn(reader, streamIds);
            }
            return found;
        });
        if (!remaining.isEmpty()) {
            throw new IllegalStateException("Artio engine '" + engineName + "' cannot start: its library streams "
                    + Arrays.toString(streamIds) + " still carry publications on media driver " + directory
                    + " after " + timeout.toSeconds() + " s: " + remaining + ". Another engine on this driver uses"
                    + " the same streams, or a previous engine's publications have not gone (T-0295).");
        }
    }

    /// The IPC publications on the given streams, as their counter labels.
    ///
    /// @param reader    the driver's counters
    /// @param streamIds the streams
    /// @return the publications, in counter order; empty if none
    static List<String> publicationsOn(final CountersReader reader, final int[] streamIds) {
        List<String> found = new ArrayList<>();
        reader.forEach((counterId, typeId, key, label) -> {
            if (typeId == AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID
                    && contains(streamIds, key.getInt(StreamCounter.STREAM_ID_OFFSET))
                    && key.getStringAscii(StreamCounter.CHANNEL_OFFSET).startsWith(IPC)) {
                found.add(label);
            }
        });
        return found;
    }

    /// The media driver's publication, subscription and archive-recording counters, one per line,
    /// or why they could not be read.
    ///
    /// @param directory the media-driver directory
    /// @return the counters
    static String describe(final @Nullable String directory) {
        if (directory == null || directory.isBlank()) {
            return "(no media-driver directory)";
        }
        try {
            return read(directory, DriverCounters::describe);
        } catch (final RuntimeException e) {
            return "(counters unreadable: " + e + ")";
        }
    }

    /// The publication, subscription and archive-recording counters of a reader, one per line.
    ///
    /// @param reader the counters
    /// @return the counters
    static String describe(final CountersReader reader) {
        StringBuilder out = new StringBuilder();
        reader.forEach((counterId, typeId, keyBuffer, label) -> {
            if (typeId == AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID
                    || typeId == AeronCounters.DRIVER_SUBSCRIBER_POSITION_TYPE_ID
                    || typeId == AeronCounters.ARCHIVE_RECORDING_POSITION_TYPE_ID) {
                out.append("  [").append(counterId).append("] ").append(label)
                        .append(" = ").append(reader.getCounterValue(counterId)).append('\n');
            }
        });
        return out.isEmpty() ? "  (none)\n" : out.toString();
    }

    /// Maps the media driver's counters file, applies the function to its counters, and unmaps it.
    private static <T> T read(final String directory, final Function<CountersReader, T> function) {
        MappedByteBuffer mapped = IoUtil.mapExistingFile(cncFile(directory), CncFileDescriptor.CNC_FILE);
        try {
            DirectBuffer meta = CncFileDescriptor.createMetaDataBuffer(mapped);
            return function.apply(new CountersReader(
                    CncFileDescriptor.createCountersMetaDataBuffer(mapped, meta),
                    CncFileDescriptor.createCountersValuesBuffer(mapped, meta)));
        } finally {
            IoUtil.unmap(mapped);
        }
    }

    private static File cncFile(final String directory) {
        return new File(directory, CncFileDescriptor.CNC_FILE);
    }

    private static boolean contains(final int[] values, final int value) {
        for (final int v : values) {
            if (v == value) {
                return true;
            }
        }
        return false;
    }
}
