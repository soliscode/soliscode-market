/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.client.AeronArchive;
import uk.co.real_logic.artio.engine.EngineConfiguration;

/// T-0237 (the exchange model) — where the order-entry engine keeps its sessions: their sequence
/// numbers (the engine's log directory) and their messages (an Aeron Archive on the process's
/// media driver, in which the engine logs every message sent and received). A participant's resend
/// request is answered from it, the reports made while the participant was logged off among them
/// ([com.soliscode.market.session.OfflineSessions]).
///
/// **Where.** `market.persistence.session-path` when it is set: there both are kept across
/// restarts, and a session's numbers continue after one. The directory is the process's own (the
/// archive refuses a second process). Without it, they are working files (`market.work-dir`),
/// removed when the process stops: numbers are kept across logons for the process's life.
///
/// **Size.** The archive keeps about a day: at each end of day the sessions' numbers start again
/// and what came before is pruned ([com.soliscode.market.session.DailySequenceReset]).
///
/// The session replication (T-0269, ADR 043) has an archive of its own, [SessionReplicationArchive];
/// a process with it does not make this one.
public final class OrderEntrySessionStore implements AutoCloseable {

    /// The archive's local control stream, unlike the other archives on a driver (the session
    /// replication's is 7410).
    static final int LOCAL_CONTROL_STREAM_ID = 7420;
    static final String SEQUENCE_RESETS_FILE = "sequence-resets";

    private static final Logger LOG = LoggerFactory.getLogger(OrderEntrySessionStore.class);

    private final String aeronDirectory;
    private final Path engineDirectory;
    private final @Nullable Path kept;
    private final @Nullable Archive archive;

    /// Launches the archive.
    ///
    /// @param path the directory the sessions are kept in across restarts, or `null` for working files
    /// @param aeronDirectoryArg the process's media driver
    /// @param tempArtifacts where working files go
    public OrderEntrySessionStore(final @Nullable Path path, final String aeronDirectoryArg,
            final ArtioTempArtifacts tempArtifacts) {
        this(path, aeronDirectoryArg, tempArtifacts, false);
    }

    private OrderEntrySessionStore(final @Nullable Path path, final String aeronDirectoryArg,
            final ArtioTempArtifacts tempArtifacts, final boolean replicated) {
        this.aeronDirectory = aeronDirectoryArg;
        this.kept = replicated ? null : path;
        Path archiveDirectory;
        if (kept != null) {
            requireFormat(kept); // T-0182: before anything in it is created or opened
            engineDirectory = kept.resolve("engine");
            archiveDirectory = kept.resolve("archive");
        } else {
            engineDirectory = tempArtifacts.newPath("artio-session-oe");
            archiveDirectory = tempArtifacts.newPath("artio-session-oe-archive");
        }
        try {
            Files.createDirectories(engineDirectory);
        } catch (final IOException e) {
            throw new IllegalStateException("cannot create the order-entry session store " + engineDirectory
                    + ": " + e.getMessage(), e);
        }
        if (replicated) {
            this.archive = null;
            return;
        }
        try {
            Files.createDirectories(archiveDirectory);
        } catch (final IOException e) {
            throw new IllegalStateException("cannot create the order-entry session archive " + archiveDirectory
                    + ": " + e.getMessage(), e);
        }
        this.archive = Archive.launch(new Archive.Context()
                .aeronDirectoryName(aeronDirectoryArg)
                .archiveDir(new File(archiveDirectory.toString()))
                .deleteArchiveOnStart(false)
                .threadingMode(ArchiveThreadingMode.SHARED)
                .controlChannelEnabled(false)
                .localControlStreamId(LOCAL_CONTROL_STREAM_ID)
                // The archive's own client (for replication, which this archive does not do).
                .archiveClientContext(new AeronArchive.Context().controlResponseChannel("aeron:ipc"))
                .replicationChannel("aeron:udp?endpoint=localhost:0")
                .recordingEventsEnabled(false));
        LOG.info("Order-entry sessions kept in {} ({})", kept != null ? kept : engineDirectory,
                kept != null ? "across restarts" : "for the process's life");
    }

    private static void requireFormat(final Path store) {
        try {
            SessionStoreMarker.require(store);
        } catch (final IOException e) {
            // The texts that making engine and archive gives, below.
            String at = e instanceof FileAlreadyExistsException exists ? exists.getFile() : store.toString();
            String what = at.equals(store.resolve("archive").toString()) ? "archive " : "store ";
            throw new IllegalStateException("cannot create the order-entry session " + what + at + ": "
                    + e.getMessage(), e);
        }
    }

    /// The store of a process with the session replication, whose archive holds the sessions'
    /// messages ([SessionReplicationArchive], which starts empty each time): only the engine's log
    /// directory, a working file.
    ///
    /// @param aeronDirectoryArg the process's media driver
    /// @param tempArtifacts where working files go
    /// @return the store
    public static OrderEntrySessionStore replicated(final String aeronDirectoryArg,
            final ArtioTempArtifacts tempArtifacts) {
        return new OrderEntrySessionStore(null, aeronDirectoryArg, tempArtifacts, true);
    }

    /// Points the order-entry engine at the store: its log directory, kept across starts, and its
    /// archive client (with the session replication, the replication's archive configures that).
    ///
    /// @param cfg the engine's configuration
    public void configure(final EngineConfiguration cfg) {
        cfg.logFileDir(engineDirectory.toString())
                .deleteLogFileDirOnStart(false);
        if (archive == null) {
            return;
        }
        cfg.aeronArchiveContext()
                .aeronDirectoryName(aeronDirectory)
                .controlRequestChannel("aeron:ipc")
                .controlRequestStreamId(LOCAL_CONTROL_STREAM_ID)
                .controlResponseChannel("aeron:ipc");
    }

    /// The file of the daily sequence resets, kept beside the sessions; `null` for working files.
    ///
    /// @return the file, or `null`
    public @Nullable Path sequenceResetsFile() {
        Path p = kept;
        return p == null ? null : p.resolve(SEQUENCE_RESETS_FILE);
    }

    @Override
    public void close() {
        Archive a = archive;
        if (a != null) {
            a.close();
        }
    }
}
