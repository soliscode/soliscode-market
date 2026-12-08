/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;

/// ADR 065 (T-0310): the RFQ engine and the response poller, as far as the gateway's tests need them: for each
/// command the gateway sends, the ids the engine gives and the journal's records and events about them, taken
/// into the gateway's [RfqIds] as the poller takes them in. The engine numbers each session's CompID the
/// first time it sees it; it gives RFQ ids (a list's id, then its lines'), quote ids and response references
/// from counters.
final class RfqEngineEcho {

    private final RfqIds ids;
    private final SessionRegistry registry;
    private final Map<String, Integer> participants = new HashMap<>();
    private final Map<RfqCommand, Long> given = new IdentityHashMap<>();
    private final boolean wholeList;
    private long rfqIds;
    private long quoteIds;
    private long refs;

    RfqEngineEcho(final RfqIds idsArg, final SessionRegistry registryArg) {
        this(idsArg, registryArg, false);
    }

    RfqEngineEcho(final RfqIds idsArg, final SessionRegistry registryArg, final boolean wholeListArg) {
        this.ids = idsArg;
        this.registry = registryArg;
        this.wholeList = wholeListArg;
    }

    /// The participant number of a session's CompID, numbered (with its `PARTICIPANT` record) the first time.
    int participantOf(final int sessionId) {
        String compId = registry.participantOf(sessionId);
        return participants.computeIfAbsent(compId, c -> {
            int n = participants.size() + 1;
            ids.onJournaled(TestRfqEvent.participant(n, c));
            return n;
        });
    }

    /// The command went to the engine: the id it gives (an RFQ's or a list's, a quote's, a reference), the
    /// context record of its client id and, for a request, its acknowledgement and an invitation, taken into
    /// the ids. Nothing for `null`.
    ///
    /// @return the command, as given
    @Nullable RfqCommand sent(final @Nullable RfqCommand cmd) {
        if (cmd == null) {
            return null;
        }
        int participant = participantOf(cmd.sessionId());
        String clientId = cmd.clientId().toString();
        switch (cmd.commandType()) {
            case 1 -> given.put(cmd, request(cmd, participant, clientId));
            case 2 -> {
                if (ids.dealerQuote(registry.participantOf(cmd.sessionId()), clientId) != null) {
                    // a QuoteID used again: refused, its context naming no quote
                    ids.onJournaled(TestRfqEvent.context(participant, RfqEvent.CLIENT_ID_QUOTE_ID, clientId, 0L,
                            cmd.rfqId()));
                    return cmd;
                }
                long quoteId = ++quoteIds;
                ids.onJournaled(TestRfqEvent.quote(participant, clientId, quoteId, cmd.rfqId()));
                given.put(cmd, quoteId);
            }
            case 4, 10 -> {
                long ref = ++refs;
                ids.onJournaled(TestRfqEvent.context(participant, cmd.commandType() == 4
                        ? RfqEvent.CLIENT_ID_QUOTE_RESP_ID : RfqEvent.CLIENT_ID_QUOTE_STATUS_REQ_ID, clientId, ref,
                        cmd.rfqId()));
                String named = cmd.quoteClientId().toString();
                if (cmd.commandType() == 10 && !named.isEmpty()) {
                    ids.onJournaled(TestRfqEvent.context(participant, RfqEvent.CLIENT_ID_STATUS_QUOTE_ID, named, ref,
                            cmd.rfqId()));
                }
                given.put(cmd, ref);
            }
            default -> { }
        }
        return cmd;
    }

    private long request(final RfqCommand cmd, final int participant, final String clientId) {
        long id = ++rfqIds;
        ids.onJournaled(TestRfqEvent.request(participant, clientId, id));
        if (cmd.lineCount() == 0) {
            opened(participant, id, cmd.instrumentId(), cmd.side(), 0, 0);
            return id;
        }
        for (int i = 0; i < cmd.lineCount(); i++) {
            opened(participant, ++rfqIds, cmd.lineInstrumentId(i), cmd.lineSide(i), wholeList ? i : 0,
                    wholeList ? cmd.lineCount() : 0);
        }
        return id;
    }

    private void opened(final int participant, final long rfqId, final int instrumentId, final int side,
                        final int groupIndex, final int groupSize) {
        ids.onJournaled(TestRfqEvent.of(RfqEvent.REQUEST_ACCEPTED).participant(participant).rfq(rfqId)
                .instrument(instrumentId));
        ids.onJournaled(TestRfqEvent.of(RfqEvent.INVITATION).rfq(rfqId).instrument(instrumentId).side(side)
                .group(groupIndex, groupSize));
    }

    /// The id the engine gave the command: an RFQ's (or a list's), a quote's, a reference; 0 for none.
    long idOf(final @Nullable RfqCommand cmd) {
        Long id = cmd != null ? given.get(cmd) : null;
        return id != null ? id : 0L;
    }

    /// The highest RFQ id given (a list's last line's).
    long lastRfqId() {
        return rfqIds;
    }
}
