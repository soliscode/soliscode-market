/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import com.soliscode.market.api.RfqEvent;

/// ADR 065 (T-0310): an RFQ event for the session layer's tests, set field by field: the engine's events,
/// and its journal-only records (`PARTICIPANT`, `RFQ_CONTEXT`, `RISK_CHECK`, `RISK_RESOLVED`).
final class TestRfqEvent implements RfqEvent {

    private int eventType;
    private int target;
    private int status;
    private long rfqId;
    private long quoteId;
    private int instrumentId = 1;
    private int side;
    private long price;
    private long quantity;
    private long offerPrice;
    private long expireTimeMs;
    private int quoteType = -1;
    private String text = "";
    private long requestRef;
    private int participantId;
    private long tradeId;
    private int accountId;
    private int groupIndex;
    private int groupSize;
    private int counterpartyId;
    private long checkId;
    private long commandSeqNo;
    private long venueId;
    private int clientIdKind;
    private int firmId;
    private int counterpartySide;
    private long counterpartyPrice;
    private long counterpartyQuantity;
    private int counterpartyFirmId;
    private int counterpartyAccountId;
    private long transactTimeMs;
    private long recordNumber;
    private long logIncarnation;

    /// An event of the type.
    static TestRfqEvent of(final int type) {
        TestRfqEvent e = new TestRfqEvent();
        e.eventType = type;
        return e;
    }

    /// A `PARTICIPANT` record: the engine numbered a CompID.
    static TestRfqEvent participant(final int number, final String compId) {
        return of(PARTICIPANT).participant(number).text(compId).instrument(0);
    }

    /// An `RFQ_CONTEXT` record.
    static TestRfqEvent context(final int participant, final int kind, final String clientId, final long venueId,
                                final long rfqId) {
        TestRfqEvent e = of(RFQ_CONTEXT).participant(participant).text(clientId).rfq(rfqId).instrument(0);
        e.clientIdKind = kind;
        e.venueId = venueId;
        return e;
    }

    /// A requester's QuoteReqID behind a request's (or a list's) id.
    static TestRfqEvent request(final int participant, final String quoteReqId, final long rfqId) {
        return context(participant, CLIENT_ID_QUOTE_REQ_ID, quoteReqId, rfqId, rfqId);
    }

    /// A dealer's own QuoteID behind a venue quote id.
    static TestRfqEvent quote(final int participant, final String dealerQuoteId, final long quoteId,
                              final long rfqId) {
        return context(participant, CLIENT_ID_QUOTE_ID, dealerQuoteId, quoteId, rfqId);
    }

    /// A QuoteRespID behind a response reference.
    static TestRfqEvent response(final int participant, final String quoteRespId, final long ref, final long rfqId) {
        return context(participant, CLIENT_ID_QUOTE_RESP_ID, quoteRespId, ref, rfqId);
    }

    /// A QuoteStatusReqID behind a status request's reference.
    static TestRfqEvent statusRequest(final int participant, final String statusReqId, final long ref) {
        return context(participant, CLIENT_ID_QUOTE_STATUS_REQ_ID, statusReqId, ref, 0L);
    }

    /// The QuoteID a status request named, behind its reference.
    static TestRfqEvent statusNamed(final int participant, final String named, final long ref) {
        return context(participant, RfqEvent.CLIENT_ID_STATUS_QUOTE_ID, named, ref, 0L);
    }

    TestRfqEvent target(final int v) { this.target = v; return this; }
    TestRfqEvent status(final int v) { this.status = v; return this; }
    TestRfqEvent rfq(final long v) { this.rfqId = v; return this; }
    TestRfqEvent quote(final long v) { this.quoteId = v; return this; }
    TestRfqEvent instrument(final int v) { this.instrumentId = v; return this; }
    TestRfqEvent side(final int v) { this.side = v; return this; }
    TestRfqEvent price(final long v) { this.price = v; return this; }
    TestRfqEvent offer(final long v) { this.offerPrice = v; return this; }
    TestRfqEvent quantity(final long v) { this.quantity = v; return this; }
    TestRfqEvent expire(final long v) { this.expireTimeMs = v; return this; }
    TestRfqEvent quoteType(final int v) { this.quoteType = v; return this; }
    TestRfqEvent text(final String v) { this.text = v; return this; }
    TestRfqEvent ref(final long v) { this.requestRef = v; return this; }
    TestRfqEvent participant(final int v) { this.participantId = v; return this; }
    TestRfqEvent trade(final long v) { this.tradeId = v; return this; }
    TestRfqEvent record(final long number, final long incarnation) {
        this.recordNumber = number;
        this.logIncarnation = incarnation;
        return this;
    }
    TestRfqEvent account(final int v) { this.accountId = v; return this; }
    TestRfqEvent group(final int index, final int size) { this.groupIndex = index; this.groupSize = size; return this; }
    TestRfqEvent counterparty(final int v) { this.counterpartyId = v; return this; }
    TestRfqEvent check(final long v) { this.checkId = v; return this; }
    TestRfqEvent firm(final int v) { this.firmId = v; return this; }
    TestRfqEvent transactTime(final long v) { this.transactTimeMs = v; return this; }

    /// A `RISK_CHECK`'s dealer leg.
    TestRfqEvent dealerLeg(final int participant, final int firm, final int account, final int legSide,
                           final long legPrice, final long legQuantity) {
        this.counterpartyId = participant;
        this.counterpartyFirmId = firm;
        this.counterpartyAccountId = account;
        this.counterpartySide = legSide;
        this.counterpartyPrice = legPrice;
        this.counterpartyQuantity = legQuantity;
        return this;
    }

    @Override public int eventType() { return eventType; }
    @Override public int targetSessionId() { return target; }
    @Override public int status() { return status; }
    @Override public long rfqId() { return rfqId; }
    @Override public long quoteId() { return quoteId; }
    @Override public int instrumentId() { return instrumentId; }
    @Override public int side() { return side; }
    @Override public long price() { return price; }
    @Override public long quantity() { return quantity; }
    @Override public long offerPrice() { return offerPrice; }
    @Override public long expireTimeMs() { return expireTimeMs; }
    @Override public int quoteType() { return quoteType; }
    @Override public String text() { return text; }
    @Override public long requestRef() { return requestRef; }
    @Override public int participantId() { return participantId; }
    @Override public long tradeId() { return tradeId; }
    @Override public long recordNumber() { return recordNumber; }
    @Override public long logIncarnation() { return logIncarnation; }
    @Override public int accountId() { return accountId; }
    @Override public long transactTimeMs() { return transactTimeMs; }
    @Override public int groupIndex() { return groupIndex; }
    @Override public int groupSize() { return groupSize; }
    @Override public int counterpartyId() { return counterpartyId; }
    @Override public long checkId() { return checkId; }
    @Override public long commandSeqNo() { return commandSeqNo; }
    @Override public long venueId() { return venueId; }
    @Override public int clientIdKind() { return clientIdKind; }
    @Override public int firmId() { return firmId; }
    @Override public int counterpartySide() { return counterpartySide; }
    @Override public long counterpartyPrice() { return counterpartyPrice; }
    @Override public long counterpartyQuantity() { return counterpartyQuantity; }
    @Override public int counterpartyFirmId() { return counterpartyFirmId; }
    @Override public int counterpartyAccountId() { return counterpartyAccountId; }
}
