/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RfqCommandLog;
import com.soliscode.market.api.RfqEventJournal;
import com.soliscode.market.session.RfqContextLog;
import com.soliscode.market.session.SessionJournalPosition;
import com.soliscode.market.transport.chronicle.ChronicleRfqCommandLog;
import com.soliscode.market.transport.chronicle.ChronicleRfqEventJournal;
import com.soliscode.market.transport.inprocess.InMemoryRfqEventJournal;

/// ADR 048 (T-0306): where RFQ keeps what it is asked and what it decides. With persistence
/// (`market.persistence.enabled`, Topology B/C), next to the event log, under
/// `<event-log-path>-rfq/`: the RFQ command log (`commands`), the RFQ event journal (`events`), the
/// session layer's RFQ context log (`context`) and the response poller's reported position
/// (`session-position`). Without (Topology A): an in-memory journal, no log, nothing kept.
final class RfqStores implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(RfqStores.class);

    private final RfqEventJournal journal;
    private final RfqCommandLog commandLog;
    private final @Nullable RfqContextLog contextLog;
    private final @Nullable SessionJournalPosition positions;
    /// The journal's last position before the restart command, read by the engine's recovery.
    private long recoveredTail;

    private RfqStores(final RfqEventJournal journalArg, final RfqCommandLog commandLogArg,
                      final @Nullable RfqContextLog contextLogArg,
                      final @Nullable SessionJournalPosition positionsArg) {
        this.journal = journalArg;
        this.commandLog = commandLogArg;
        this.contextLog = contextLogArg;
        this.positions = positionsArg;
    }

    /// The stores kept next to the event log.
    ///
    /// @param eventLogPath `market.persistence.event-log-path`
    /// @return the stores
    static RfqStores durable(final String eventLogPath) {
        Path root = Path.of(eventLogPath + "-rfq");
        LOG.info("RFQ command log, event journal and context log under {}", root.toAbsolutePath());
        return new RfqStores(new ChronicleRfqEventJournal(root.resolve("events")),
                new ChronicleRfqCommandLog(root.resolve("commands")), new RfqContextLog(root.resolve("context")),
                SessionJournalPosition.open(root.resolve("session-position")));
    }

    /// Topology A's: an in-memory journal, nothing kept.
    ///
    /// @param capacity the journal's ring size, a power of two
    /// @return the stores
    static RfqStores inMemory(final int capacity) {
        return new RfqStores(new InMemoryRfqEventJournal(capacity), RfqCommandLog.NONE, null, null);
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

    @Nullable RfqContextLog contextLog() {
        return contextLog;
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
        closeQuietly(contextLog);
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
}
