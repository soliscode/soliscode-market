/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import com.soliscode.market.api.RfqEvent;

/// T-0617: an RFQ event as RFQ's output gives it, for the tests of its consumers.
///
/// @param eventType the type
/// @param rfqId the RFQ
/// @param participantId the participant
/// @param text a context record's CompID or client id
/// @param venueId a context record's venue id
/// @param clientIdKind a context record's kind of client id
/// @param tradeId a leg's trade id; a cut's or a `VENUE_COMMAND_TAKEN`'s venue command id
/// @param accountId a leg's account
/// @param instrumentId the instrument
/// @param side a leg's side
/// @param price a leg's price; a cut's date
/// @param quantity a leg's quantity
/// @param schemaVersion the schema version it was written at
record OutputRfqEvent(int eventType, long rfqId, int participantId, String text, long venueId, int clientIdKind,
        long tradeId, int accountId, int instrumentId, int side, long price, long quantity, int schemaVersion)
        implements RfqEvent {

    /// A participant's CompID.
    static OutputRfqEvent participant(final int participant, final String compId) {
        return new OutputRfqEvent(PARTICIPANT, 0L, participant, compId, 0L, 0, 0L, 0, 0, 0, 0L, 0L, 21);
    }

    /// A requester's QuoteReqID for an RFQ.
    static OutputRfqEvent request(final long rfqId, final int participant, final String quoteReqId) {
        return new OutputRfqEvent(RFQ_CONTEXT, rfqId, participant, quoteReqId, rfqId, CLIENT_ID_QUOTE_REQ_ID, 0L, 0,
                0, 0, 0L, 0L, 21);
    }

    /// One leg of a trade.
    static OutputRfqEvent leg(final long rfqId, final long tradeId, final int account, final int side,
            final long quantity) {
        return new OutputRfqEvent(TRADE_EXECUTED, rfqId, 0, "", 0L, 0, tradeId, account, 3, side, 10_000L, quantity,
                21);
    }

    /// A leg written at an old schema version.
    static OutputRfqEvent oldLeg(final long rfqId, final long tradeId) {
        return new OutputRfqEvent(TRADE_EXECUTED, rfqId, 0, "", 0L, 0, tradeId, 0, 3, 0, 10_000L, 5L, 9);
    }

    /// An end-of-day marker.
    static OutputRfqEvent cut(final long date) {
        return new OutputRfqEvent(EOD_CUT, 0L, 0, "", 0L, 0, 0L, 0, 0, 0, date, 0L, 21);
    }

    /// Another kind of event.
    static OutputRfqEvent other(final int type, final long rfqId) {
        return new OutputRfqEvent(type, rfqId, 0, "", 0L, 0, 0L, 0, 3, 0, 0L, 0L, 21);
    }

    @Override
    public int targetSessionId() {
        return 0;
    }

    @Override
    public int status() {
        return 0;
    }

    @Override
    public long quoteId() {
        return 0L;
    }

    @Override
    public long transactTimeMs() {
        return 1_762_200_000_000L;
    }
}
