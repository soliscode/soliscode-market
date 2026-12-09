/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Arrays;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springframework.core.env.Environment;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.RfqOutput;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

/// T-0617 (ADR 067, section 1, "Settings"): the settings of a reader of RFQ's recorded output in a process that is
/// not a gateway (the `drop-copy` role, `market-data-primary`), as the orchestrator gives them:
///
/// - `market.rfq.output.hosts`: RFQ's members' hosts, comma-separated, by member id; not set, the process reads no
///   RFQ.
/// - `market.rfq.output.base-port` (required with the hosts): RFQ's cluster's first port.
/// - `market.rfq.output.replay-endpoint` (required with the hosts): where the members' archives send the reader's
///   replays, this host and a port.
/// - `market.rfq.output.host`: this host, for the archive-response and egress endpoints (`host:0`); by default the
///   replay endpoint's host.
/// - `market.rfq.output.aeron-dir`: the reader's media driver. Not set, or the process's running driver's: the
///   reader uses the process's driver. Another directory: an embedded driver of the reader's own there.
final class RfqOutputReaderSettings {

    /// The prefix of the settings.
    static final String PREFIX = "market.rfq.output.";

    private RfqOutputReaderSettings() {
    }

    /// Whether the process reads RFQ's output.
    ///
    /// @param environment the settings
    /// @return whether RFQ's hosts are set
    static boolean reads(final Environment environment) {
        return !environment.getProperty(PREFIX + "hosts", "").isBlank();
    }

    /// The reader's media driver: its own when `aeron-dir` names a directory other than the running driver's.
    ///
    /// @param environment the settings
    /// @param runningDirectory the process's running driver's directory
    /// @return the driver launched, or `null` when the reader uses the running one
    static @Nullable MediaDriver ownDriver(final Environment environment, final String runningDirectory) {
        String dir = environment.getProperty(PREFIX + "aeron-dir", "").strip();
        if (dir.isEmpty() || dir.equals(runningDirectory)) {
            return null;
        }
        return MediaDriver.launch(new MediaDriver.Context().threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true).dirDeleteOnShutdown(true).aeronDirectoryName(dir));
    }

    /// The reader's settings.
    ///
    /// @param environment the settings
    /// @param aeronDirectory the reader's media driver
    /// @param who the reader, for the error
    /// @return the settings
    /// @throws IllegalStateException if the hosts, the base port or the replay endpoint is not set
    static OutputFollower.Settings follower(final Environment environment, final String aeronDirectory,
            final String who) {
        List<String> hosts = Arrays.stream(environment.getProperty(PREFIX + "hosts", "").split(","))
                .map(String::strip).filter(h -> !h.isEmpty()).toList();
        Integer basePort = environment.getProperty(PREFIX + "base-port", Integer.class);
        String replay = environment.getProperty(PREFIX + "replay-endpoint", "").strip();
        if (hosts.isEmpty() || basePort == null || replay.isEmpty()) {
            throw new IllegalStateException(who + " reads RFQ's output (ADR 067) and requires " + PREFIX
                    + "hosts (RFQ's members' hosts), " + PREFIX + "base-port (RFQ's cluster's first port) and " + PREFIX
                    + "replay-endpoint (this host and a port, where the members' archives send its replays)");
        }
        int colon = replay.lastIndexOf(':');
        String replayHost = colon < 0 ? replay : replay.substring(0, colon);
        String host = environment.getProperty(PREFIX + "host", "").strip();
        String anyPort = (host.isEmpty() ? replayHost : host) + ":0";
        return RfqOutput.settings(hosts, basePort, aeronDirectory, replay, anyPort, anyPort);
    }

    /// Starts the reader's embedded media driver.
    ///
    /// @param environment the settings: `market.rfq.output.aeron-dir`
    /// @param name what the driver is for, in its default directory's name
    /// @return the driver
    static MediaDriver launchDriver(final Environment environment, final String name) {
        MediaDriver.Context context = new MediaDriver.Context().threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true).dirDeleteOnShutdown(true);
        String dir = environment.getProperty(PREFIX + "aeron-dir", "").strip();
        context.aeronDirectoryName(dir.isEmpty()
                ? context.aeronDirectoryName() + "-" + name + "-rfq-" + ProcessHandle.current().pid() : dir);
        return MediaDriver.launch(context);
    }
}
