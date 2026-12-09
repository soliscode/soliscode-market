/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Files;
import java.nio.file.Path;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;

import com.soliscode.market.session.SessionJournalPosition;

/// T-0617 (ADR 067, sections 2 and 7): a gateway's RFQ directory (`market.rfq.cluster.gateway-dir`, by default
/// `<event-log-path>-rfq`) and the one thing it keeps there: its response poller's reported position in RFQ's
/// output, a record number, in the `session-position` file (a plain memory-mapped file), with the first incarnation
/// of the RFQ log the position is of in the file's other slot.
///
/// A fresh file, or a position of another RFQ log (RFQ's cluster's directories were replaced), delivers from the
/// first record: on meeting a log other than the file's, the position 0 is written and forced before the log's
/// incarnation is written, so a crash between the two never leaves the new incarnation beside the old log's
/// position.
///
/// A directory holding `events` or `commands` (the journal or command log of an earlier release) refuses the start.
///
/// Thread safety: [#reported(long)] on the poller's thread; [#logIs] on the thread that reads RFQ's output, the
/// poller's (or the start's, before the poller runs).
final class RfqGatewayDir implements AutoCloseable {

    /// [#startPosition]'s answer when the start takes in the whole output as it finds it and delivers none of it.
    static final long TO_THE_END = Long.MAX_VALUE;


    /// The setting naming the directory.
    static final String GATEWAY_DIR = RfqClusterSettings.PREFIX + "gateway-dir";
    /// The setting it replaces, refused.
    static final String JOURNAL_PATH = RfqClusterSettings.PREFIX + "journal-path";

    private static final Logger LOG = LoggerFactory.getLogger(RfqGatewayDir.class);

    /// The file's two slots.
    interface Slots extends AutoCloseable {
        /// The reported position.
        ///
        /// @return the record number
        long reported();

        /// Writes the reported position.
        ///
        /// @param position the record number
        void reported(long position);

        /// The first incarnation of the log the position is of.
        ///
        /// @return the incarnation; 0 for none
        long incarnation();

        /// Writes the first incarnation of the log the position is of.
        ///
        /// @param firstIncarnation the incarnation
        void incarnation(long firstIncarnation);

        /// Writes the slots to the disk now.
        void force();

        @Override
        void close();
    }

    /// Whether the position kept was of another log, or none: the start reads to the output's end.
    private boolean fromTheEnd;
    private final Slots slots;

    RfqGatewayDir(final Slots slotsArg) {
        this.slots = slotsArg;
    }

    /// Opens a gateway's RFQ directory.
    ///
    /// @param root the directory
    /// @return the directory, its position file open
    /// @throws IllegalStateException if it holds a journal or command log of an earlier release
    static RfqGatewayDir open(final String root) {
        Path dir = Path.of(root);
        for (final String old : new String[] {"events", "commands"}) {
            Path found = dir.resolve(old);
            if (Files.exists(found)) {
                throw new IllegalStateException("RFQ's consumers read its cluster's output (ADR 067): "
                        + found.toAbsolutePath() + " is an RFQ " + ("events".equals(old) ? "journal" : "command log")
                        + " of an earlier release; move " + dir.toAbsolutePath() + " away before starting");
            }
        }
        LOG.info("RFQ gateway directory {}", dir.toAbsolutePath());
        return new RfqGatewayDir(new FileSlots(SessionJournalPosition.open(dir.resolve("session-position"))));
    }

    /// Where a gateway's RFQ directory is: `market.rfq.cluster.gateway-dir` (the orchestrator's), else beside the
    /// event log.
    ///
    /// @param environment the settings
    /// @param mode RFQ's cluster mode, a gateway's
    /// @param eventLogPath the event log's path, or `null`
    /// @return the directory
    /// @throws IllegalStateException if `market.rfq.cluster.journal-path` is given, or neither setting is
    static String root(final Environment environment, final RfqClusterSettings.Mode mode,
            final @Nullable String eventLogPath) {
        refuseJournalPath(environment);
        String root = environment.getProperty(GATEWAY_DIR,
                eventLogPath != null && !eventLogPath.isBlank() ? eventLogPath + "-rfq" : "");
        if (root.isBlank()) {
            throw new IllegalStateException(RfqClusterSettings.MODE + "=" + mode + " needs a directory: "
                    + "market.persistence.event-log-path or " + GATEWAY_DIR);
        }
        return root;
    }

    /// Refuses `market.rfq.cluster.journal-path`, the setting of an earlier release, naming the one that replaces it.
    ///
    /// @param environment the settings
    /// @throws IllegalStateException if it is given
    static void refuseJournalPath(final Environment environment) {
        if (environment.containsProperty(JOURNAL_PATH)) {
            throw new IllegalStateException(JOURNAL_PATH + " was replaced by " + GATEWAY_DIR + " (ADR 067): RFQ's "
                    + "consumers read its cluster's output, and the gateway keeps no RFQ journal; set " + GATEWAY_DIR
                    + " instead");
        }
    }

    /// The log met at RFQ's output's first record: a position of another log (or none: a new gateway, or a new
    /// directory) is replaced by 0, forced before the log's incarnation is written, and the start then takes in the
    /// whole output as it finds it and delivers none of it ([#TO_THE_END]): what came before was the venue's before
    /// this gateway, as `master`'s copy reported from its end (ADR 067, section 2, as built).
    ///
    /// @param firstIncarnation the log's first incarnation
    void logIs(final long firstIncarnation) {
        long kept = slots.incarnation();
        if (kept == firstIncarnation) {
            return;
        }
        LOG.info("RFQ gateway: the reported position {} is of RFQ log {}, not of log {}: RFQ's output is taken in to "
                + "its end at the start, and delivered after it", slots.reported(), Long.toHexString(kept),
                Long.toHexString(firstIncarnation));
        fromTheEnd = true;
        slots.reported(0L);
        slots.force();
        slots.incarnation(firstIncarnation);
        slots.force();
    }

    /// Whether the directory holds a position of some RFQ log: this gateway reported before.
    ///
    /// @return whether it does
    boolean holdsLog() {
        return slots.incarnation() != 0L;
    }

    /// Where the poller's start splits RFQ's output: the reported position when it is of the log met; the output's
    /// end at the start ([#TO_THE_END]) for a position of another log or none; 0 when the output holds no record.
    ///
    /// @param firstIncarnation the log's first incarnation; 0 when its output holds no record yet
    /// @return the position
    long startPosition(final long firstIncarnation) {
        if (firstIncarnation == 0L) {
            return 0L;
        }
        logIs(firstIncarnation);
        return fromTheEnd ? TO_THE_END : slots.reported();
    }

    /// Keeps the poller's reported position.
    ///
    /// @param position the record number
    void reported(final long position) {
        slots.reported(position);
    }

    @Override
    public void close() {
        slots.close();
    }

    /// The slots in the session's position file: the reported position, and the log's incarnation in its other slot.
    private record FileSlots(SessionJournalPosition file) implements Slots {
        @Override
        public long reported() {
            return file.reported();
        }

        @Override
        public void reported(final long position) {
            file.reported(position);
        }

        @Override
        public long incarnation() {
            return file.rebuildFrom();
        }

        @Override
        public void incarnation(final long firstIncarnation) {
            file.rebuildFrom(firstIncarnation);
        }

        @Override
        public void force() {
            file.force();
        }

        @Override
        public void close() {
            file.close();
        }
    }
}
