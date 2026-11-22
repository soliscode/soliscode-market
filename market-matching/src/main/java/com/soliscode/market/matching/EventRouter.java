/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.EventJournal;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;

/// Where an [InstrumentProcessor]'s events go once it has decided to route them (it holds the
/// lease, and is not replaying).
///
/// ADR 045: with an [EventJournal] (the event log where persistence is on, the in-memory journal
/// in Topology A) the event is appended to it and nothing else: the session layer reads the
/// journal. Without one (the cluster topology, whose session transport is the shard's output
/// stream, or a channel that pushes events) the event is written to the event log, if there is
/// one, and handed to its session's transport, which encodes it at once.
///
/// The event is first copied (with the instrument, T-0271) into a stable entry: the engine's own
/// event objects are reused on the next command.
///
/// Thread safety: used on the matching thread, and by an administrative bust or correction.
final class EventRouter {

    private static final int COPY_RING_SIZE = 64;

    private final int instrumentId;
    private final @Nullable EventLogWriter eventLogWriter;
    private final Transport<MatchingCommand, MatchingEvent>[] sessionTransports;
    private final ClobMatchingEngine.MutableMatchingEventImpl[] copies =
            new ClobMatchingEngine.MutableMatchingEventImpl[COPY_RING_SIZE];
    private int next;
    private volatile @Nullable EventJournal journal;

    EventRouter(final int instrumentIdArg, final @Nullable EventLogWriter eventLogWriterArg,
            final Transport<MatchingCommand, MatchingEvent>[] sessionTransportsArg) {
        this.instrumentId = instrumentIdArg;
        this.eventLogWriter = eventLogWriterArg;
        this.sessionTransports = sessionTransportsArg;
        for (int i = 0; i < COPY_RING_SIZE; i++) {
            copies[i] = new ClobMatchingEngine.MutableMatchingEventImpl();
        }
    }

    /// ADR 045: the journal the session layer reads; `null` to push events to the session
    /// transports instead.
    ///
    /// @param journalArg the journal
    void journal(final @Nullable EventJournal journalArg) {
        this.journal = journalArg;
    }

    /// Routes an event: to the journal, or (without one) to the event log and its session.
    ///
    /// @param event the event
    void route(final MatchingEvent event) {
        ClobMatchingEngine.MutableMatchingEventImpl copy = copy(event);
        EventJournal j = journal;
        if (j != null) {
            j.append(copy);
            return;
        }
        if (eventLogWriter != null) {
            eventLogWriter.append(copy); // Rule P-04: persisted before it is routed
        }
        int sessionId = (int) (copy.orderId() >>> 48);
        if (sessionId >= 0 && sessionId < sessionTransports.length && sessionTransports[sessionId] != null) {
            @SuppressWarnings("unchecked")
            Transport<MatchingEvent, MatchingCommand> sessionTransport =
                    (Transport<MatchingEvent, MatchingCommand>) (Transport<?, ?>) sessionTransports[sessionId];
            sessionTransport.send(copy);
        }
    }

    private ClobMatchingEngine.MutableMatchingEventImpl copy(final MatchingEvent src) {
        ClobMatchingEngine.MutableMatchingEventImpl copy = copies[next];
        next = (next + 1) & (COPY_RING_SIZE - 1);
        copy.eventType(src.eventType())
            .orderId(src.orderId())
            .execType(src.execType())
            .fillPrice(src.fillPrice())
            .fillQuantity(src.fillQuantity())
            .leavesQuantity(src.leavesQuantity())
            .cumulativeQuantity(src.cumulativeQuantity())
            .eventSeqNo(src.eventSeqNo())
            .fillId(src.fillId())
            .refusal(src.refusedCommandType(), src.refusalReason())
            .receiptTimestampNs(src.receiptTimestampNs())
            .executionTimestampNs(src.executionTimestampNs())
            .clOrdId(src.clOrdId())
            .replaceFill(src.isReplaceFill())
            .attribution(src.instrumentId() != 0 ? src.instrumentId() : instrumentId, src.side(), src.accountId());
        return copy;
    }
}
