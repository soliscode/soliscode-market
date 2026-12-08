/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.HashMap;
import java.util.Map;

import com.soliscode.market.api.RfqBestExecution;

/// ADR 065 (T-0310): the ids the tests use (their own RFQ ids, quote ids and response references, as the
/// session layer once gave them) and the ids the engine gives (from its counters), both ways, so that the
/// tests written against the old ids still read the same. A test id the engine never gave is sent in a space
/// of its own (high bits set), so that it names nothing the engine gave, and comes back as it went.
class TestIds {

    /// The space of the test ids the engine never gave.
    static final long UNKNOWN = 1L << 40;

    private final Map<Long, Long> rfqToVenue = new HashMap<>();
    private final Map<Long, Long> rfqToTest = new HashMap<>();
    private final Map<Long, Long> quoteToVenue = new HashMap<>();
    private final Map<Long, Long> quoteToTest = new HashMap<>();
    private final Map<Long, Long> refToTest = new HashMap<>();
    /// The test participant id behind each engine participant number (0: none named).
    private final Map<Integer, Integer> participantToTest = new HashMap<>();

    void rfq(final long test, final long venue) {
        rfqToVenue.put(test, venue);
        rfqToTest.put(venue, test);
    }

    void quote(final long test, final long venue) {
        quoteToVenue.put(test, venue);
        quoteToTest.put(venue, test);
    }

    void ref(final long test, final long venue) {
        refToTest.put(venue, test);
    }

    void participant(final int number, final int test) {
        participantToTest.put(number, test);
    }

    long venueRfq(final long test) {
        return test == 0 ? 0 : rfqToVenue.getOrDefault(test, test | UNKNOWN);
    }

    long testRfq(final long venue) {
        return venue == 0 ? 0 : rfqToTest.getOrDefault(venue, venue & ~UNKNOWN);
    }

    long venueQuote(final long test) {
        return test == 0 ? 0 : quoteToVenue.getOrDefault(test, test | UNKNOWN);
    }

    long testQuote(final long venue) {
        return venue == 0 ? 0 : quoteToTest.getOrDefault(venue, venue & ~UNKNOWN);
    }

    long testRef(final long venue) {
        return venue == 0 ? 0 : refToTest.getOrDefault(venue, venue);
    }

    int testParticipant(final int number) {
        return number == 0 ? 0 : participantToTest.getOrDefault(number, 0);
    }

    /// A best-execution record with the test's ids in place of the engine's.
    RfqBestExecution map(final RfqBestExecution r) {
        return new RfqBestExecution(r.venueStartTimeMs(), testRfq(r.rfqId()), r.instrumentId(), r.side(),
            r.quantity(), r.quoteType(), testParticipant(r.requesterParticipantId()), r.requesterFirmId(),
            r.requesterAccountId(), r.executionMode(), r.presentation(), r.selectionStrategy(), r.openTimeMs(),
            r.quotingClosedTimeMs(), r.endTimeMs(), r.timeInCompetitionMs(), r.outcome(), r.endText(), r.tradeId(),
            testQuote(r.executedQuoteId()), r.tradePrice(), r.tradeQuantity(), r.tradeSide(), r.coverPrice(),
            testQuote(r.coverQuoteId()), r.dealersAsked(), r.firmsAsked(), r.dealersAnswering(), r.dealersQuoting(),
            r.dealersPassing(), r.quotesNotListed(), r.incomplete(), r.venueRfqId(), r.requesterCompId(),
            r.quoteReqId(),
            r.dealers().stream().map(d -> new RfqBestExecution.Dealer(testParticipant(d.participantId()), d.firmId(),
                d.quoted(), d.passed(), d.firstResponseTimeMs(), d.compId())).toList(),
            r.quotes().stream().map(q -> new RfqBestExecution.QuoteLine(testQuote(q.quoteId()),
                testParticipant(q.dealerParticipantId()), q.dealerFirmId(), q.quoteType(), q.bidPrice(),
                q.offerPrice(), q.bidSize(), q.offerSize(), q.validUntilTimeMs(), q.receivedTimeMs(), q.endedTimeMs(),
                q.end(), q.bidRank(), q.offerRank(), q.strategyRank(), q.venueQuoteId(), q.dealerCompId(),
                q.dealerQuoteId())).toList());
    }

    /// Takes over another map's ids (a restarted engine's tests go on with the same ids).
    void copyFrom(final TestIds other) {
        rfqToVenue.putAll(other.rfqToVenue);
        rfqToTest.putAll(other.rfqToTest);
        quoteToVenue.putAll(other.quoteToVenue);
        quoteToTest.putAll(other.quoteToTest);
        refToTest.putAll(other.refToTest);
        participantToTest.putAll(other.participantToTest);
    }

    /// Whether the engine gave this RFQ id for a test id.
    boolean knowsVenueRfq(final long venue) {
        return rfqToTest.containsKey(venue);
    }

    /// The identity: a processor or publisher driven without an engine.
    static TestIds identity() {
        return new TestIds() {
            @Override long venueRfq(final long test) { return test; }
            @Override long testRfq(final long venue) { return venue; }
            @Override long venueQuote(final long test) { return test; }
            @Override long testQuote(final long venue) { return venue; }
            @Override long testRef(final long venue) { return venue; }
            @Override int testParticipant(final int number) { return number; }
        };
    }
}
