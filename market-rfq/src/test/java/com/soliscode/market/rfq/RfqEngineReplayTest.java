/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqRunSettings;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.RecordingCommandLog;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

/// ADR 065 (T-0310): the engine as the gateway drives it, with no test "gateway" between: participants
/// numbered from the logons' CompIDs in log order, the RFQ facts from the entry, the ids from the engine's
/// counters, the clients' own ids checked and resolved by the engine with a context record before any event
/// that echoes them, every decision at the logged time, and the registry's walks in RFQ id order.
@Tag("unit")
@ExtendWith(RfqReplayExtension.class)
class RfqEngineReplayTest {

    private static final int INSTRUMENT = 100;
    private static final long START = 1_800_000_000_000L;
    private static final int REQUESTER = 1;
    private static final int DEALER_A = 2;
    private static final int DEALER_B = 3;

    private final AtomicLong now = new AtomicLong(START);
    private final VenueClock clock = new VenueClock() {
        @Override public long millis() { return now.get(); }
        @Override public double rate() { return 1.0d; }
        @Override public void onAdjust(final Runnable listener) { }
    };
    private final ListRfqEventJournal journal = new ListRfqEventJournal();
    private final RecordingCommandLog log = new RecordingCommandLog();
    private final CapturingTransport timers = new CapturingTransport();
    private final RfqTimerCommandPublisher timerPublisher = new RfqTimerCommandPublisher(timers);
    private final RfqEngine engine = engine(clock);

    private RfqEngine engine(final VenueClock venueClock) {
        RfqProcessorPool pool = new RfqProcessorPool(8, 8, new QuoteTypeEnforcer(false, 1));
        QuoteTypeEnforcer enforcer = new QuoteTypeEnforcer(false, 1);
        BestPriceStrategy selection = new BestPriceStrategy();
        RfqEngine e = new RfqEngine(pool, new RfqCommandConsumer(new MpscArrayQueue<>(16)),
                new RfqEventPublisher(journal, new RfqEngineTestSupport.AlwaysHeldLeaseManager()),
                selection, RfqTradeReporter.none(), null, timerPublisher, enforcer, 8, true, true, 0, 0, 30, 0,
                120L, venueClock);
        e.setCommandLog(log);
        RfqReplayCheck.Run run = RfqReplayCheck.register(e, journal, RfqReplayCheck.EngineArgs.of(pool, enforcer,
                selection, 8, true, true, 0, 0, 30, 0, 120L));
        if (run != null) {
            run.log(log);
        }
        return e;
    }

    /// The run's command log replayed into a new engine on another clock, started under REBUILD.
    private RfqEngine replayed() {
        RfqEngine replay = engine(new VenueClock() {
            @Override public long millis() { return START - 86_400_000L; }
            @Override public double rate() { return 1.0d; }
            @Override public void onAdjust(final Runnable listener) { }
        });
        replay.start(log, journal.readerAfter(0), RfqEventComparator.FIELDS,
                RfqEngineTestSupport.settings(RfqRunSettings.RESTART_REBUILD));
        return replay;
    }

    private static TestRfqCommand logon(final int session, final String compId, final boolean deals) {
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = 8;
        c.sessionId = session;
        c.compId = compId;
        c.firmDeals = deals;
        return c;
    }

    private static TestRfqCommand logon(final int session, final String compId, final boolean deals, final int firm) {
        TestRfqCommand c = logon(session, compId, deals);
        c.firmId = firm;
        return c;
    }

    private static TestRfqCommand logoff(final int session) {
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = 7;
        c.sessionId = session;
        return c;
    }

    private static RfqInstrumentTerms terms(final RfqWindowType type, final long windowMs, final List<String> dealers) {
        return new RfqInstrumentTerms(RfqDisclosure.ANONYMOUS, RfqDealerFeedback.TRADED_AWAY, true, 0L,
                RfqQuoteLife.PAST_CLOSE, 8, 1, 1, false, false, type, windowMs, 1,
                dealers.isEmpty() ? RfqInstrumentTerms.EVERY_DEALER : RfqInstrumentTerms.LISTED, dealers);
    }

    private static TestRfqCommand request(final String quoteReqId, final RfqInstrumentTerms terms) {
        TestRfqCommand c = TestRfqCommand.quoteRequest(0L, REQUESTER, INSTRUMENT, 0, 100L);
        c.clientId = quoteReqId;
        c.terms = terms;
        return c;
    }

    private static TestRfqCommand quote(final int dealer, final long rfqId, final String quoteId, final long offer) {
        TestRfqCommand c = TestRfqCommand.quote(rfqId, dealer, 0L, offer - 1_000L, offer, 100L, 1);
        c.clientId = quoteId;
        return c;
    }

    private void standardLogons() {
        engine.onCommand(logon(DEALER_A, "DLR-A", true));
        engine.onCommand(logon(DEALER_B, "DLR-B", true));
        engine.onCommand(logon(REQUESTER, "BUY-SIDE", false));
    }

    private List<RfqEvent> of(final int type) {
        return journal.all().stream().filter(e -> e.eventType() == type).toList();
    }

    // --- section 4: participants ------------------------------------------------------------------------

    @Test
    @DisplayName("participants are numbered from their compids in log order with a record the first time only")
    void participantsAreNumberedFromTheirCompidsInLogOrderWithARecordTheFirstTimeOnly() {
        standardLogons();
        engine.onCommand(logoff(DEALER_A));
        engine.onCommand(logon(9, "DLR-A", true)); // a new logon, a new session number, the same participant

        assertThat(of(RfqEvent.PARTICIPANT)).extracting(RfqEvent::participantId, RfqEvent::text)
                .containsExactly(tuple(1, "DLR-A"), tuple(2, "DLR-B"), tuple(3, "BUY-SIDE"));
        assertThat(engine.participantNumber("DLR-A")).isEqualTo(1);
        assertThat(engine.liveSessions()).containsEntry(9, 1).doesNotContainKey(DEALER_A);
        assertThat(engine.onlineDealers()).containsExactly(1, 2);
    }

    @Test
    @DisplayName("events name the participant and go to its live session")
    void eventsNameTheParticipantAndGoToItsLiveSession() {
        standardLogons();
        engine.onCommand(request("REQ-1", terms(RfqWindowType.TIMER, 30_000L, List.of())));

        assertThat(of(RfqEvent.INVITATION)).extracting(RfqEvent::targetSessionId, RfqEvent::participantId)
                .containsExactly(tuple(DEALER_A, 1), tuple(DEALER_B, 2));
        assertThat(of(RfqEvent.REQUEST_ACCEPTED)).extracting(RfqEvent::targetSessionId, RfqEvent::participantId)
                .containsExactly(tuple(REQUESTER, 3));
    }

    // --- section 3: the entry's facts ---------------------------------------------------------------------

    @Test
    @DisplayName("an instruments dealer list names compids and a compid no logon named is not asked")
    void anInstrumentsDealerListNamesCompidsAndACompidNoLogonNamedIsNotAsked() {
        standardLogons();
        engine.onCommand(request("REQ-1", terms(RfqWindowType.TIMER, 30_000L, List.of("DLR-B", "NOBODY"))));

        assertThat(of(RfqEvent.INVITATION)).extracting(RfqEvent::participantId).containsExactly(2);
    }

    @Test
    @DisplayName("a restricted requester with no dealer firm allowed is refused no eligible dealers")
    void aRestrictedRequesterWithNoDealerFirmAllowedIsRefusedNoEligibleDealers() {
        standardLogons();
        TestRfqCommand restricted = request("REQ-1", terms(RfqWindowType.TIMER, 30_000L, List.of()));
        restricted.relationshipsRestricted = true;
        engine.onCommand(restricted);

        assertThat(of(RfqEvent.REQUEST_REJECTED)).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo("No eligible dealers for this instrument"));
    }

    @Test
    @DisplayName("an rfq keeps the facts of its entry whatever a later entry carries before and after a replay")
    void anRfqKeepsTheFactsOfItsEntryWhateverALaterEntryCarriesBeforeAndAfterAReplay() {
        standardLogons();
        engine.onCommand(request("REQ-1", terms(RfqWindowType.TIMER, 30_000L, List.of())));
        // The gateway's resolver changed: the instrument's next request carries another window and dealer list.
        engine.onCommand(request("REQ-2", terms(RfqWindowType.TIMER, 5_000L, List.of("DLR-B"))));

        for (final RfqEngine e : List.of(engine, replayed())) {
            RfqProcessor first = e.processorOf(1L);
            RfqProcessor second = e.processorOf(2L);
            assertThat(first).isNotNull();
            assertThat(second).isNotNull();
            assertThat(first.windowCloseTimeEpochMs()).isEqualTo(START + 30_000L);
            assertThat(first.held().windowDurationMs()).isEqualTo(30_000L);
            assertThat(first.invitedCount()).as("every dealer, as its entry said").isEqualTo(2);
            assertThat(second.windowCloseTimeEpochMs()).isEqualTo(START + 5_000L);
            assertThat(second.invitedCount()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("an every dealer request invites the same dealers on replay under each relationship policy")
    void anEveryDealerRequestInvitesTheSameDealersOnReplayUnderEachRelationshipPolicy() {
        engine.onCommand(logon(DEALER_A, "DLR-A", true, 10));
        engine.onCommand(logon(DEALER_B, "DLR-B", true, 20));
        engine.onCommand(logon(REQUESTER, "BUY-SIDE", false, 30));
        TestRfqCommand unrestricted = request("REQ-1", terms(RfqWindowType.TIMER, 30_000L, List.of()));
        TestRfqCommand aSet = request("REQ-2", terms(RfqWindowType.TIMER, 30_000L, List.of()));
        aSet.relationshipsRestricted = true;
        aSet.allowedDealerFirms = new int[] {20};
        TestRfqCommand anEmptySet = request("REQ-3", terms(RfqWindowType.TIMER, 30_000L, List.of()));
        anEmptySet.relationshipsRestricted = true;
        for (final TestRfqCommand r : List.of(unrestricted, aSet, anEmptySet)) {
            r.firmId = 30;
            engine.onCommand(r);
        }
        List<RfqEvent> made = List.copyOf(journal.all());

        replayed();

        assertThat(of(RfqEvent.INVITATION)).extracting(RfqEvent::rfqId, RfqEvent::participantId)
                .containsExactly(tuple(1L, 1), tuple(1L, 2), tuple(2L, 2));
        assertThat(of(RfqEvent.REQUEST_REJECTED)).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo("No eligible dealers for this instrument"));
        assertThat(journal.all()).as("the replay made the same events, and the start under REBUILD none")
                .isEqualTo(made);
    }

    // --- section 4: ids and the clients' ids --------------------------------------------------------------

    @Test
    @DisplayName("the engine gives the rfq quote and response ids from its counters")
    void theEngineGivesTheRfqQuoteAndResponseIdsFromItsCounters() {
        standardLogons();
        engine.onCommand(request("REQ-1", terms(RfqWindowType.TIMER, 30_000L, List.of())));
        engine.onCommand(request("REQ-2", terms(RfqWindowType.TIMER, 30_000L, List.of())));
        engine.onCommand(quote(DEALER_A, 2L, "Q-A", 100_000L));
        engine.onCommand(quote(DEALER_B, 1L, "Q-B", 100_000L));

        assertThat(of(RfqEvent.REQUEST_ACCEPTED)).extracting(RfqEvent::rfqId).containsExactly(1L, 2L);
        assertThat(of(RfqEvent.QUOTE_PRESENTED)).extracting(RfqEvent::rfqId, RfqEvent::quoteId)
                .containsExactly(tuple(2L, 1L), tuple(1L, 2L));
        assertThat(engine.latestRfqId()).isEqualTo(2L);
        assertThat(engine.latestQuoteId()).isEqualTo(2L);
    }

    @Test
    @DisplayName("a context record comes before the first event echoing a clients id refusals included")
    void aContextRecordComesBeforeTheFirstEventEchoingAClientsIdRefusalsIncluded() {
        standardLogons();
        engine.onCommand(request("REQ-1", terms(RfqWindowType.TIMER, 30_000L, List.of())));
        int before = journal.all().size();
        engine.onCommand(request("REQ-1", terms(RfqWindowType.TIMER, 30_000L, List.of())));

        List<RfqEvent> events = journal.all();
        int context = indexOf(events, RfqEvent.RFQ_CONTEXT, 0);
        assertThat(context).isLessThan(indexOf(events, RfqEvent.REQUEST_ACCEPTED, 0));
        assertThat(events.get(context)).satisfies(e -> {
            assertThat(e.clientIdKind()).isEqualTo(RfqEvent.CLIENT_ID_QUOTE_REQ_ID);
            assertThat(e.text()).isEqualTo("REQ-1");
            assertThat(e.venueId()).isEqualTo(1L);
            assertThat(e.participantId()).isEqualTo(3);
            assertThat(e.commandSeqNo()).isEqualTo(log.entries.get(3).seqNo());
        });
        List<RfqEvent> refusal = events.subList(before, events.size());
        assertThat(refusal).extracting(RfqEvent::eventType)
                .containsExactly(RfqEvent.RFQ_CONTEXT, RfqEvent.REQUEST_REJECTED);
        assertThat(refusal.get(0).venueId()).as("no RFQ given").isZero();
        assertThat(refusal.get(1).text()).isEqualTo("Duplicate QuoteReqID: REQ-1");
    }

    private static int indexOf(final List<RfqEvent> events, final int type, final int from) {
        for (int i = from; i < events.size(); i++) {
            if (events.get(i).eventType() == type) {
                return i;
            }
        }
        return -1;
    }

    @Test
    @DisplayName("a quotereqid is the sessions a new logon starts afresh")
    void aQuotereqidIsTheSessionsANewLogonStartsAfresh() {
        standardLogons();
        engine.onCommand(request("REQ-1", terms(RfqWindowType.TIMER, 30_000L, List.of())));
        engine.onCommand(logoff(REQUESTER));
        engine.onCommand(logon(REQUESTER, "BUY-SIDE", false));
        engine.onCommand(request("REQ-1", terms(RfqWindowType.TIMER, 30_000L, List.of())));

        assertThat(of(RfqEvent.REQUEST_REJECTED)).isEmpty();
        assertThat(of(RfqEvent.REQUEST_ACCEPTED)).extracting(RfqEvent::rfqId).containsExactly(1L, 2L);
    }

    @Test
    @DisplayName("a dealers quoteid used again is refused and a quoterespid used again too")
    void aDealersQuoteidUsedAgainIsRefusedAndAQuoterespidUsedAgainToo() {
        standardLogons();
        engine.onCommand(request("REQ-1", terms(RfqWindowType.TIMER, 30_000L, List.of())));
        engine.onCommand(request("REQ-2", terms(RfqWindowType.TIMER, 30_000L, List.of())));
        engine.onCommand(quote(DEALER_A, 1L, "Q-A", 100_000L));
        engine.onCommand(quote(DEALER_A, 2L, "Q-A", 100_000L));
        assertThat(of(RfqEvent.QUOTE_STATUS)).filteredOn(e -> e.status() == 5).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo("QuoteID Q-A has already been used"));

        TestRfqCommand counter = TestRfqCommand.hitLift(1L, REQUESTER, 1L);
        counter.clientId = "RESP-1";
        counter.side = 6; // a pass: the id is used whatever the response
        engine.onCommand(counter);
        TestRfqCommand again = TestRfqCommand.hitLift(2L, REQUESTER, 1L);
        again.clientId = "RESP-1";
        engine.onCommand(again);
        assertThat(of(RfqEvent.RESPONSE_REJECTED)).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo("QuoteRespID RESP-1 has already been used"));
    }

    @Test
    @DisplayName("a cancel and a status request find the dealers quote by its own quoteid")
    void aCancelAndAStatusRequestFindTheDealersQuoteByItsOwnQuoteid() {
        standardLogons();
        engine.onCommand(request("REQ-1", terms(RfqWindowType.TIMER, 30_000L, List.of())));
        engine.onCommand(quote(DEALER_A, 1L, "Q-A", 100_000L));

        TestRfqCommand status = new TestRfqCommand();
        status.commandType = 10;
        status.sessionId = DEALER_A;
        status.quoteClientId = "Q-A";
        status.clientId = "STATUS-1";
        engine.onCommand(status);
        assertThat(of(RfqEvent.STATUS_REPORT)).singleElement().satisfies(e -> {
            assertThat(e.quoteId()).isEqualTo(1L);
            assertThat(e.status()).isZero();
        });

        TestRfqCommand cancel = new TestRfqCommand();
        cancel.commandType = 3;
        cancel.sessionId = DEALER_A;
        cancel.quoteClientId = "Q-A";
        engine.onCommand(cancel);
        assertThat(of(RfqEvent.QUOTE_STATUS)).filteredOn(e -> e.targetSessionId() == DEALER_A)
                .extracting(RfqEvent::quoteId, RfqEvent::status).contains(tuple(1L, 1));

        TestRfqCommand unknown = new TestRfqCommand();
        unknown.commandType = 3;
        unknown.sessionId = DEALER_A;
        unknown.quoteClientId = "Q-X";
        engine.onCommand(unknown);
        assertThat(of(RfqEvent.QUOTE_STATUS)).last()
                .satisfies(e -> assertThat(e.text()).isEqualTo("Unknown QuoteID: Q-X"));
    }

    @Test
    @DisplayName("an unknown quoteid journals its refused context before the answer that echoes it")
    void anUnknownQuoteidJournalsItsRefusedContextBeforeTheAnswerThatEchoesIt() {
        standardLogons();
        TestRfqCommand unknown = new TestRfqCommand();
        unknown.commandType = 3;
        unknown.sessionId = DEALER_A;
        unknown.quoteClientId = "Q-X";
        engine.onCommand(unknown);

        List<RfqEvent> all = journal.all();
        RfqEvent answer = all.getLast();
        assertThat(answer.eventType()).isEqualTo(RfqEvent.QUOTE_STATUS);
        assertThat(answer.text()).isEqualTo("Unknown QuoteID: Q-X");
        assertThat(all.get(all.size() - 2)).satisfies(c -> {
            assertThat(c.eventType()).isEqualTo(RfqEvent.RFQ_CONTEXT);
            assertThat(c.clientIdKind()).isEqualTo(RfqEvent.CLIENT_ID_QUOTE_ID);
            assertThat(c.venueId()).as("refused").isZero();
            assertThat(c.text()).isEqualTo("Q-X");
            assertThat(c.participantId()).isEqualTo(answer.participantId());
        });
    }

    @Test
    @DisplayName("a status request journals the quoteid it named under its reference")
    void aStatusRequestJournalsTheQuoteidItNamedUnderItsReference() {
        standardLogons();
        TestRfqCommand own = new TestRfqCommand();
        own.commandType = 10;
        own.sessionId = DEALER_A;
        own.clientId = "SR-1";
        own.quoteClientId = "Q-X";
        engine.onCommand(own);
        TestRfqCommand venue = new TestRfqCommand();
        venue.commandType = 10;
        venue.sessionId = REQUESTER;
        venue.clientId = "SR-1";
        venue.quoteClientId = "Q9";
        venue.quoteId = 9L;
        engine.onCommand(venue);

        assertThat(of(RfqEvent.RFQ_CONTEXT)).filteredOn(e -> e.clientIdKind() == RfqEvent.CLIENT_ID_STATUS_QUOTE_ID)
                .extracting(RfqEvent::venueId, RfqEvent::text).containsExactly(tuple(1L, "Q-X"), tuple(2L, "Q9"));
        assertThat(of(RfqEvent.STATUS_REPORT)).extracting(RfqEvent::requestRef, RfqEvent::status, RfqEvent::text)
                .containsExactly(tuple(1L, 9, "Unknown QuoteID: Q-X"), tuple(2L, 9, ""));
    }

    @Test
    @DisplayName("a dealer's own QuoteID shaped like a venue id finds its own quote, whatever the gateway parsed")
    void aDealersOwnQuoteIdShapedLikeAVenueIdFindsItsOwnQuote() {
        standardLogons();
        engine.onCommand(request("REQ-1", terms(RfqWindowType.TIMER, 30_000L, List.of())));
        engine.onCommand(quote(DEALER_A, 1L, "Q7", 100_000L));
        TestRfqCommand status = new TestRfqCommand();
        status.commandType = 10;
        status.sessionId = DEALER_A;
        status.clientId = "SR-1";
        status.quoteClientId = "Q7";
        status.quoteId = 7L; // the gateway, not yet having read the quote's context, took it for a venue id
        engine.onCommand(status);

        assertThat(of(RfqEvent.STATUS_REPORT)).as("its own quote is reported, not 'not found'")
                .isNotEmpty().allSatisfy(e -> assertThat(e.status()).isNotEqualTo(9));
    }

    // --- section 1: the logged time; section 5: the replay -------------------------------------------------

    @Test
    @DisplayName("a replay on another clock decides as the run did every decision at the logged time")
    void aReplayOnAnotherClockDecidesAsTheRunDidEveryDecisionAtTheLoggedTime() {
        standardLogons();
        engine.onCommand(request("REQ-1", terms(RfqWindowType.TIMER, 30_000L, List.of())));
        now.addAndGet(1_000L);
        TestRfqCommand expiring = quote(DEALER_A, 1L, "Q-A", 100_000L);
        expiring.expireTimeMs = START + 5_000L;
        engine.onCommand(expiring);
        now.addAndGet(9_000L);
        TestRfqCommand late = TestRfqCommand.hitLift(1L, REQUESTER, 1L);
        engine.onCommand(late); // refused: the quote's ValidUntilTime passed at the hit's logged time
        int events = journal.all().size();

        RfqEngine replay = engine(new VenueClock() {
            @Override public long millis() { return START - 86_400_000L; }
            @Override public double rate() { return 1.0d; }
            @Override public void onAdjust(final Runnable listener) { }
        });
        replay.start(log, journal.readerAfter(0), RfqEventComparator.FIELDS,
                RfqEngineTestSupport.settings(RfqRunSettings.RESTART_REBUILD));

        assertThat(journal.all()).hasSize(events);
        assertThat(of(RfqEvent.REQUEST_ACCEPTED)).singleElement()
                .satisfies(e -> assertThat(e.expireTimeMs()).isEqualTo(START + 30_000L));
        assertThat(of(RfqEvent.RESPONSE_REJECTED)).singleElement().satisfies(e -> assertThat(e.text())
                .isEqualTo("Quote no longer active: its ValidUntilTime has passed"));
    }

    @Test
    @DisplayName("a selection timer applies only at the deadline the rfq holds")
    void aSelectionTimerAppliesOnlyAtTheDeadlineTheRfqHolds() {
        standardLogons();
        engine.onCommand(request("REQ-1", terms(RfqWindowType.TIMER, 30_000L, List.of())));
        engine.onCommand(quote(DEALER_A, 1L, "Q-A", 100_000L));
        now.set(START + 30_000L);
        timers.sent().clear();
        timerPublisher.fireExpired(START + 30_000L);
        List.copyOf(timers.sent()).forEach(engine::onCommand);
        RfqProcessor open = engine.processorOf(1L);
        assertThat(open).isNotNull();
        long deadline = open.held().selectionDeadlineMs();
        assertThat(deadline).as("30 s from the logged time of the window's close").isEqualTo(START + 60_000L);

        TestRfqCommand stale = new TestRfqCommand();
        stale.commandType = 5;
        stale.timerType = 3;
        stale.rfqId = 1L;
        stale.quoteId = open.selectionGeneration();
        stale.expireTimeMs = deadline - 1;
        engine.onCommand(stale);
        assertThat(engine.processorOf(1L)).as("not the deadline held").isNotNull();
        stale.expireTimeMs = deadline;
        engine.onCommand(stale);
        assertThat(engine.processorOf(1L)).as("the deadline held: the RFQ expired").isNull();
    }

    // --- section 5: ordered walks -----------------------------------------------------------------------

    @Test
    @DisplayName("a walk that writes events goes in rfq id order")
    void aWalkThatWritesEventsGoesInRfqIdOrder() {
        standardLogons();
        for (int i = 1; i <= 5; i++) {
            TestRfqCommand r = request("REQ-" + i, terms(RfqWindowType.TIMER, 30_000L, List.of()));
            r.instrumentId = INSTRUMENT + i;
            engine.onCommand(r);
        }
        engine.onCommand(logoff(REQUESTER));

        assertThat(of(RfqEvent.RFQ_ENDED)).filteredOn(e -> e.participantId() == 3).extracting(RfqEvent::rfqId)
                .containsExactly(1L, 2L, 3L, 4L, 5L);
    }
}
