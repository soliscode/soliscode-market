/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.kafka;

import java.util.Arrays;
import java.util.List;

import org.springframework.core.env.Environment;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.RfqOutput;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

/// T-0617 (ADR 067, sections 1 and 8): the settings of the feed's reader of RFQ's recorded output, as every process
/// that reads it and is not a gateway is given them:
///
/// - `market.rfq.output.hosts`: RFQ's members' hosts, comma-separated, by member id; not set, the feed reads no
///   RFQ.
/// - `market.rfq.output.base-port` (required with the hosts): RFQ's cluster's first port, the venue's
///   `market.rfq.cluster.base-port`.
/// - `market.rfq.output.replay-endpoint` (required with the hosts): where the members' archives send the feed's
///   replays, this host and a port.
/// - `market.rfq.output.host`: this host, for the archive-response and egress endpoints (`host:0`); by default the
///   replay endpoint's host.
/// - `market.rfq.output.aeron-dir`: the reader's media driver; by default the cluster runtime's own, or one of
///   the reader's own under the temporary directory.
///
/// The setting it replaces, `market.event-feed.rfq-event-log-path`, refuses the feed's start.
final class RfqOutputSettings {

    /// The prefix of the settings.
    static final String PREFIX = "market.rfq.output.";
    /// The setting of the RFQ journal the feed read before T-0617.
    static final String GONE_JOURNAL_PATH = "market.event-feed.rfq-event-log-path";

    private RfqOutputSettings() {
    }

    /// Refuses a setting this release no longer has.
    ///
    /// @param environment the settings
    /// @throws IllegalStateException if `market.event-feed.rfq-event-log-path` is given
    static void refuseGoneSettings(final Environment environment) {
        if (environment.containsProperty(GONE_JOURNAL_PATH)) {
            throw new IllegalStateException(GONE_JOURNAL_PATH + " is no longer read: the feed reads RFQ's recorded "
                    + "output (ADR 067). Remove it, and set " + PREFIX + "hosts, " + PREFIX + "base-port, " + PREFIX
                    + "host and " + PREFIX + "replay-endpoint");
        }
    }

    /// Whether the feed reads RFQ's output.
    ///
    /// @param environment the settings
    /// @return whether RFQ's hosts are set
    static boolean reads(final Environment environment) {
        return !environment.getProperty(PREFIX + "hosts", "").isBlank();
    }

    /// What the feed says at its start when it reads no RFQ.
    ///
    /// @param queueRuntime whether the feed reads Topology B's queues, whose venue always runs RFQ's cluster
    /// @return the notice
    static Notice withoutRfq(final boolean queueRuntime) {
        if (queueRuntime) {
            return new Notice(true, "Event feed: " + PREFIX + "hosts is not set: the feed reads no RFQ trades. To read "
                    + "them set " + PREFIX + "hosts, " + PREFIX + "base-port, " + PREFIX + "host and " + PREFIX
                    + "replay-endpoint, and set the venue's market.rfq.cluster.base-port to the same port (without it "
                    + "the venue's one-member RFQ cluster searches for free ports)");
        }
        return new Notice(false, "Event feed: the feed reads no RFQ (" + PREFIX + "hosts is not set)");
    }

    /// Whether the reader needs a media driver of its own beside the feed's running one.
    ///
    /// @param environment the settings
    /// @param runningDirectory the running driver's directory
    /// @return whether it does: the reader is given another directory
    static boolean ownDriver(final Environment environment, final String runningDirectory) {
        String dir = environment.getProperty(PREFIX + "aeron-dir", "").strip();
        return !dir.isEmpty() && !dir.equals(runningDirectory);
    }

    /// Starts the reader's own media driver.
    ///
    /// @param environment the settings
    /// @return the driver
    static MediaDriver launchDriver(final Environment environment) {
        MediaDriver.Context context = new MediaDriver.Context().threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true).dirDeleteOnShutdown(true);
        String dir = environment.getProperty(PREFIX + "aeron-dir", "").strip();
        context.aeronDirectoryName(dir.isEmpty()
                ? context.aeronDirectoryName() + "-event-feed-rfq-" + ProcessHandle.current().pid() : dir);
        return MediaDriver.launch(context);
    }

    /// The reader's settings.
    ///
    /// @param environment the settings
    /// @param aeronDirectory the reader's media driver
    /// @return the settings
    /// @throws IllegalStateException if the base port or the replay endpoint is not set
    static OutputFollower.Settings follower(final Environment environment, final String aeronDirectory) {
        List<String> hosts = Arrays.stream(environment.getProperty(PREFIX + "hosts", "").split(","))
                .map(String::strip).filter(h -> !h.isEmpty()).toList();
        Integer basePort = environment.getProperty(PREFIX + "base-port", Integer.class);
        String replay = environment.getProperty(PREFIX + "replay-endpoint", "").strip();
        if (basePort == null || replay.isEmpty()) {
            throw new IllegalStateException("the event feed reading RFQ's output (" + PREFIX + "hosts) requires "
                    + PREFIX + "base-port (the venue's market.rfq.cluster.base-port) and " + PREFIX
                    + "replay-endpoint (this host and a port, where the members' archives send its replays)");
        }
        int colon = replay.lastIndexOf(':');
        String replayHost = colon < 0 ? replay : replay.substring(0, colon);
        String host = environment.getProperty(PREFIX + "host", "").strip();
        String anyPort = (host.isEmpty() ? replayHost : host) + ":0";
        return RfqOutput.settings(hosts, basePort, aeronDirectory, replay, anyPort, anyPort);
    }

    /// What the feed logs at its start.
    ///
    /// @param warn whether it is a warning, else information
    /// @param text the text
    record Notice(boolean warn, String text) {
    }
}
