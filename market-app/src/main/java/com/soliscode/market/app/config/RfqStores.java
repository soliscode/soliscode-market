/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Files;
import java.nio.file.Path;

import org.agrona.ExpandableArrayBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RfqCommandLog;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventJournal;
import com.soliscode.market.rfq.RfqCommandSource;
import com.soliscode.market.rfq.RfqEventComparator;
import com.soliscode.market.session.SessionJournalPosition;
import com.soliscode.market.transport.chronicle.ChronicleRfqCommandLog;
import com.soliscode.market.transport.chronicle.ChronicleRfqEventJournal;
import com.soliscode.market.transport.codec.sbe.RfqEventCodec;
import com.soliscode.market.transport.inprocess.InMemoryRfqEventJournal;

/// ADR 048 (T-0306): where RFQ keeps what it is asked and what it decides. With persistence
/// (`market.persistence.enabled`, Topology B/C), next to the event log, under
/// `<event-log-path>-rfq/`: the RFQ command log (`commands`), the RFQ event journal (`events`) and the
/// response poller's reported position (`session-position`). Without (Topology A): an in-memory journal,
/// no log, nothing kept. ADR 065 (T-0310): the clients' ids the session layer echoes come from the
/// journal's context records; there is no context log of its own.
final class RfqStores implements AutoCloseable {

    /// ADR 065 (T-0310, section 5): a start's replay compares each event it makes with the journal's by their
    /// encoded bytes, as the journal's codec writes them. Used on the engine's thread at start-up only.
    static final RfqEventComparator ENCODED = new EncodedComparator();

    private static final Logger LOG = LoggerFactory.getLogger(RfqStores.class);

    private final RfqEventJournal journal;
    private final RfqCommandLog commandLog;
    private final @Nullable SessionJournalPosition positions;
    /// The journal's last position before the restart command, read by the engine's recovery.
    private long recoveredTail;

    private RfqStores(final RfqEventJournal journalArg, final RfqCommandLog commandLogArg,
                      final @Nullable SessionJournalPosition positionsArg) {
        this.journal = journalArg;
        this.commandLog = commandLogArg;
        this.positions = positionsArg;
    }

    /// The stores kept next to the event log.
    ///
    /// @param eventLogPath `market.persistence.event-log-path`
    /// @return the stores
    static RfqStores durable(final String eventLogPath) {
        Path root = Path.of(eventLogPath + "-rfq");
        LOG.info("RFQ command log and event journal under {}", root.toAbsolutePath());
        return new RfqStores(new ChronicleRfqEventJournal(root.resolve("events")),
                new ChronicleRfqCommandLog(root.resolve("commands")),
                SessionJournalPosition.open(root.resolve("session-position")));
    }

    /// T-0614 (ADR 066, sections 5 and 7): a gateway's stores on RFQ's cluster: its copy of RFQ's output (the
    /// journal) and its poller's reported position, under `root`; no command log, the cluster's log being RFQ's.
    /// A command log found there, of a venue before RFQ's cluster, refuses the start: its directories are of
    /// another format, and are moved away, never misread.
    ///
    /// @param root the directory (`<event-log-path>-rfq` in Topologies B and C)
    /// @return the stores
    /// @throws IllegalStateException if the directory holds a command log
    static RfqStores gatewayCopy(final String root) {
        Path dir = Path.of(root);
        Path commands = dir.resolve("commands");
        if (Files.exists(commands)) {
            throw new IllegalStateException("RFQ runs on a cluster of its own (ADR 066): the RFQ command log "
                    + commands.toAbsolutePath() + " is of an earlier release; move " + dir.toAbsolutePath()
                    + " away before starting");
        }
        LOG.info("RFQ's output copied to the journal under {}", dir.toAbsolutePath());
        return new RfqStores(new ChronicleRfqEventJournal(dir.resolve("events")), RfqCommandLog.NONE,
                SessionJournalPosition.open(dir.resolve("session-position")));
    }

    /// Topology A's: an in-memory journal, nothing kept.
    ///
    /// @param capacity the journal's ring size, a power of two
    /// @return the stores
    static RfqStores inMemory(final int capacity) {
        return new RfqStores(new InMemoryRfqEventJournal(capacity), RfqCommandLog.NONE, null);
    }

    boolean isDurable() {
        return positions != null;
    }

    RfqEventJournal journal() {
        return journal;
    }

    RfqCommandLog commandLog() {
        return commandLog;
    }

    /// ADR 065 (T-0310): the command log read from its start, for the start's replay: nothing without
    /// persistence.
    ///
    /// @return the command source
    RfqCommandSource commandSource() {
        if (commandLog instanceof ChronicleRfqCommandLog chronicle) {
            return entry -> chronicle.read(logged -> entry.accept(logged.seqNo(), logged.timestampMs(), logged));
        }
        return RfqCommandSource.EMPTY;
    }

    void recoveredTail(final long tail) {
        this.recoveredTail = tail;
    }

    /// Where the response poller starts: after the position it last reported, or, when it has none
    /// kept, after the last event of earlier runs.
    ///
    /// @return the position
    long pollerStart() {
        SessionJournalPosition p = positions;
        if (p == null) {
            return 0L;
        }
        if (p.fresh()) {
            p.reported(recoveredTail);
        }
        return p.reported();
    }

    /// Keeps the poller's reported position.
    ///
    /// @param position the position
    void reported(final long position) {
        SessionJournalPosition p = positions;
        if (p != null) {
            p.reported(position);
        }
    }

    @Override
    public void close() {
        closeQuietly(journal);
        closeQuietly(commandLog);
        closeQuietly(positions);
    }

    private static void closeQuietly(final @Nullable Object o) {
        if (o instanceof AutoCloseable c) {
            try {
                c.close();
            } catch (final Exception e) {
                LOG.warn("Closing an RFQ store failed", e);
            }
        }
    }

    /// ADR 065: two events compared by the bytes the journal's codec encodes them to.
    private static final class EncodedComparator implements RfqEventComparator {
        private final RfqEventCodec codec = new RfqEventCodec();
        private final ExpandableArrayBuffer made = new ExpandableArrayBuffer(RfqEventCodec.MAX_LENGTH);
        private final ExpandableArrayBuffer journaled = new ExpandableArrayBuffer(RfqEventCodec.MAX_LENGTH);

        @Override
        public boolean same(final RfqEvent madeEvent, final RfqEvent journaledEvent) {
            int a = codec.encode(madeEvent, made, 0);
            int b = codec.encode(journaledEvent, journaled, 0);
            return a == b && equalBytes(a);
        }

        private boolean equalBytes(final int length) {
            for (int i = 0; i < length; i++) {
                if (made.getByte(i) != journaled.getByte(i)) {
                    return false;
                }
            }
            return true;
        }
    }
}
