/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.HashSet;
import java.util.Set;

import com.soliscode.market.api.RfqEvent;

/// ADR 065 (T-0310): seeds the session layer's [RfqIds] for the response poller's tests as the journal would:
/// each participant's `PARTICIPANT` record, each request's, quote's and reference's `RFQ_CONTEXT` record, and
/// each request's acknowledgement and invitation. A participant is numbered by the session id the test uses for
/// it, so that an event's target and its participant are the same number.
final class RfqIdsSeed {

    private final RfqIds ids;
    private final Set<Integer> numbered = new HashSet<>();
    private long rfqIds;
    private long quoteIds;
    private long refs;

    RfqIdsSeed(final RfqIds idsArg) {
        this.ids = idsArg;
    }

    /// The participant `number`, under its CompID, once.
    RfqIdsSeed participant(final int number, final String compId) {
        if (numbered.add(number)) {
            ids.onJournaled(TestRfqEvent.participant(number, compId));
        }
        return this;
    }

    /// A single request of `requester` (CompID `S<requester>`), buying.
    long openRfq(final int requester, final String quoteReqId, final int instrumentId) {
        return openRfq(requester, quoteReqId, instrumentId, 0, "S" + requester);
    }

    /// A single request: its id, its context record, its acknowledgement and an invitation stating its side.
    long openRfq(final int requester, final String quoteReqId, final int instrumentId, final int side,
                 final String compId) {
        participant(requester, compId);
        long rfqId = ++rfqIds;
        ids.onJournaled(TestRfqEvent.request(requester, quoteReqId, rfqId));
        opened(requester, rfqId, instrumentId, side, 0, 0);
        return rfqId;
    }

    /// A list: its id, its context record, and each line's acknowledgement and invitation (grouped, for a
    /// list whose dealers are invited with one QuoteRequest).
    ///
    /// @return the list's id; line `i`'s is the list's id + 1 + `i`
    long openList(final int requester, final String quoteReqId, final boolean whole, final int... instruments) {
        participant(requester, "S" + requester);
        long listId = ++rfqIds;
        ids.onJournaled(TestRfqEvent.request(requester, quoteReqId, listId));
        for (int i = 0; i < instruments.length; i++) {
            opened(requester, ++rfqIds, instruments[i], 0, whole ? i : 0, whole ? instruments.length : 0);
        }
        return listId;
    }

    private void opened(final int requester, final long rfqId, final int instrumentId, final int side,
                        final int groupIndex, final int groupSize) {
        ids.onJournaled(TestRfqEvent.of(RfqEvent.REQUEST_ACCEPTED).participant(requester).rfq(rfqId)
                .instrument(instrumentId));
        ids.onJournaled(TestRfqEvent.of(RfqEvent.INVITATION).rfq(rfqId).instrument(instrumentId).side(side)
                .group(groupIndex, groupSize));
    }

    /// A dealer's quote: its venue id and its context record naming the dealer's own QuoteID.
    long newQuote(final String dealerCompId, final int dealer, final String dealerQuoteId, final long rfqId) {
        participant(dealer, dealerCompId);
        long quoteId = ++quoteIds;
        ids.onJournaled(TestRfqEvent.quote(dealer, dealerQuoteId, quoteId, rfqId));
        return quoteId;
    }

    /// An acceptance's QuoteRespID, under the reference the engine gives.
    long response(final String quoteRespId) {
        long ref = ++refs;
        ids.onJournaled(TestRfqEvent.response(0, quoteRespId, ref, 0L));
        return ref;
    }

    /// A QuoteStatusRequest's QuoteStatusReqID, under the reference the engine gives.
    long statusRequest(final String statusReqId) {
        return statusRequest(0, statusReqId, "");
    }

    /// A QuoteStatusRequest of `participant`'s naming a QuoteID, which an answer that found nothing echoes.
    long statusRequest(final int participant, final String statusReqId, final String named) {
        long ref = ++refs;
        ids.onJournaled(TestRfqEvent.statusRequest(participant, statusReqId, ref));
        if (!named.isEmpty()) {
            ids.onJournaled(TestRfqEvent.statusNamed(participant, named, ref));
        }
        return ref;
    }

    /// The id of line `line` of the list with id `listId`.
    static long line(final long listId, final int line) {
        return listId + 1 + line;
    }
}
