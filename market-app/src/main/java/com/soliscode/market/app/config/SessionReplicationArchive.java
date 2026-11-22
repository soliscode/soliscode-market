/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.File;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.aeron.Aeron;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.client.AeronArchive;
import uk.co.real_logic.artio.engine.EngineConfiguration;

/// T-0269 (ADR 043) — an order-entry session process's Aeron Archive, on the process's media
/// driver: its Artio engine logs every message of its sessions here (so a client's resend request
/// is answered with the messages themselves), and the active's session journal is recorded here for
/// the spare to replay. Remote clients (the other session process) reach it at the control endpoint;
/// local ones (the engine, the journal's recorder) on the driver's IPC, on a local control stream of
/// its own (other archives share the driver: the matching cluster member's).
///
/// The archive starts empty each time: what it held belongs to a process that is gone.
public final class SessionReplicationArchive implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(SessionReplicationArchive.class);

    private final SessionReplicationSettings settings;
    private final String aeronDirectory;
    private final Archive archive;
    private final Aeron aeron;
    private final AeronArchive client;

    /// Launches the archive and connects a client to it.
    ///
    /// @param settingsArg the replication settings
    /// @param aeronDirectoryArg the process's media driver
    public SessionReplicationArchive(final SessionReplicationSettings settingsArg, final String aeronDirectoryArg) {
        this.settings = settingsArg;
        this.aeronDirectory = aeronDirectoryArg;
        this.archive = Archive.launch(new Archive.Context()
                .aeronDirectoryName(aeronDirectoryArg)
                .archiveDir(new File(settingsArg.archiveDir()))
                .deleteArchiveOnStart(true)
                .threadingMode(ArchiveThreadingMode.SHARED)
                .controlChannel("aeron:udp?endpoint=" + settingsArg.archiveControlEndpoint())
                .localControlStreamId(settingsArg.localControlStreamId())
                .replicationChannel("aeron:udp?endpoint=" + settingsArg.host() + ":0")
                .recordingEventsEnabled(false)
                .archiveId(settingsArg.archiveId()));
        this.aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(aeronDirectoryArg));
        this.client = AeronArchive.connect(localContext());
        LOG.info("Session replication archive at {} ({}), control {}", settingsArg.archiveDir(),
                settingsArg.archiveId(), settingsArg.archiveControlEndpoint());
    }

    /// Points an Artio engine's archive client at this archive.
    ///
    /// @param cfg the engine's configuration
    public void configure(final EngineConfiguration cfg) {
        cfg.aeronArchiveContext()
                .aeronDirectoryName(aeronDirectory)
                .controlRequestChannel("aeron:ipc")
                .controlRequestStreamId(settings.localControlStreamId())
                .controlResponseChannel("aeron:ipc");
    }

    /// A local client's context for this archive.
    ///
    /// @return the context (a new one each call)
    public AeronArchive.Context localContext() {
        return new AeronArchive.Context()
                .aeron(aeron)
                .ownsAeronClient(false)
                .controlRequestChannel("aeron:ipc")
                .controlRequestStreamId(settings.localControlStreamId())
                .controlResponseChannel("aeron:ipc");
    }

    /// The process's Aeron client (on the archive's driver).
    ///
    /// @return the client
    public Aeron aeron() {
        return aeron;
    }

    /// The local archive client.
    ///
    /// @return the client
    public AeronArchive client() {
        return client;
    }

    /// The replication settings.
    ///
    /// @return the settings
    public SessionReplicationSettings settings() {
        return settings;
    }

    @Override
    public void close() {
        client.close();
        archive.close();
        aeron.close();
    }
}
