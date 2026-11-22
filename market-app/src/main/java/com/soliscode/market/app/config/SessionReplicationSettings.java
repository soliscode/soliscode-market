/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.springframework.core.env.Environment;

/// T-0269 (ADR 043) — the settings of an order-entry session process's replication to its spare,
/// under `market.session.replication.`:
///
/// | Key | Default | |
/// |-----|---------|---|
/// | `enabled` | `false` | replicate (both the active and its cold spare set it) |
/// | `archive-dir` | (required) | the process's Aeron Archive (its engine's message log and the session journal) |
/// | `archive-control-endpoint` | (required) | `host:port` of this process's archive, for the other process |
/// | `peer-archive-control-endpoint` | (required) | `host:port` of the other session process's archive |
/// | `replay-endpoint` | (required) | `host:port` where this process receives the other's journal |
/// | `archive-id` | the control port | the archive's id, distinct for each archive of a host |
/// | `journal-stream-id` | 7401 | the journal's stream |
/// | `replay-stream-id` | 7402 | the stream the journal is replayed on |
/// | `local-control-stream-id` | 7410 | the archive's local control stream (unlike other archives on the driver) |
/// | `outbound-margin` | 100000 | how far above the last replicated number a taken-over session's own numbers start |
/// | `sequence-interval-ms` | 20 | how often the active records its sessions' sequence numbers |
///
/// The orchestrator's `ManifestHostResolver` sets them for both session roles of Topology D.
///
/// @param enabled whether to replicate
/// @param archiveDir the archive's directory
/// @param archiveControlEndpoint this archive's control endpoint
/// @param peerArchiveControlEndpoint the other process's archive control endpoint
/// @param replayEndpoint where this process receives the other's journal
/// @param archiveId the archive's id
/// @param journalStreamId the journal's stream id
/// @param replayStreamId the replay's stream id
/// @param localControlStreamId the archive's local control stream id
/// @param outboundMargin the margin above the last replicated outbound number
/// @param sequenceIntervalMs how often sequence numbers are recorded
public record SessionReplicationSettings(boolean enabled, String archiveDir, String archiveControlEndpoint,
        String peerArchiveControlEndpoint, String replayEndpoint, long archiveId, int journalStreamId,
        int replayStreamId, int localControlStreamId, int outboundMargin, long sequenceIntervalMs) {

    /// The keys' prefix.
    public static final String PREFIX = "market.session.replication.";

    /// Reads the settings.
    ///
    /// @param environment the venue's configuration
    /// @return the settings; with `enabled=false` the others are not read
    public static SessionReplicationSettings of(final Environment environment) {
        boolean enabled = environment.getProperty(PREFIX + "enabled", Boolean.class, false);
        if (!enabled) {
            return new SessionReplicationSettings(false, "", "", "", "", 0L, 0, 0, 0, 0, 0L);
        }
        String control = required(environment, "archive-control-endpoint");
        long defaultId = Long.parseLong(control.substring(control.lastIndexOf(':') + 1));
        return new SessionReplicationSettings(true,
                required(environment, "archive-dir"),
                control,
                required(environment, "peer-archive-control-endpoint"),
                required(environment, "replay-endpoint"),
                environment.getProperty(PREFIX + "archive-id", Long.class, defaultId),
                environment.getProperty(PREFIX + "journal-stream-id", Integer.class, 7401),
                environment.getProperty(PREFIX + "replay-stream-id", Integer.class, 7402),
                environment.getProperty(PREFIX + "local-control-stream-id", Integer.class, 7410),
                environment.getProperty(PREFIX + "outbound-margin", Integer.class, 100_000),
                environment.getProperty(PREFIX + "sequence-interval-ms", Long.class, 20L));
    }

    /// The host of this process's archive control endpoint (where it receives replies too).
    ///
    /// @return the host
    public String host() {
        return archiveControlEndpoint.substring(0, archiveControlEndpoint.lastIndexOf(':'));
    }

    private static String required(final Environment environment, final String key) {
        String value = environment.getProperty(PREFIX + key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(PREFIX + key + " is required with " + PREFIX + "enabled=true");
        }
        return value;
    }
}
