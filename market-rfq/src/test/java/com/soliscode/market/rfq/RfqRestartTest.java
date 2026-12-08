/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.assertj.core.groups.Tuple;
import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqRunSettings;
import com.soliscode.market.api.RfqSessionState;
import com.soliscode.market.api.RfqTradePrintSink;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.LoggedCommand;
import com.soliscode.market.rfq.RfqEngineTestSupport.RecordingCommandLog;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// ADR 048 (T-0306), ADR 065 (T-0310): the RFQ engine numbers and logs every command and gives both legs of a
/// trade one trade id. A start replays the command log from its start, every event compared with the
/// journal's (a difference, or a journal longer than the replay, refuses the start; events past the journal's
/// end are written), then logs and applies the start command: the run's settings, the run before's sessions
/// cleared, and under END each RFQ still open ended, "Venue restarted", told to its requester and every dealer
/// it invited and kept for their QuoteStatusRequests; under REBUILD the open RFQs go on, their timers re-armed.
@Tag("unit")
@ExtendWith(RfqReplayExtension.class)
class RfqRestartTest {

    private static final int REQUESTER = 1;
    private static final int REQUESTER_PARTICIPANT = 11;
    private static final int DEALER = 0x10000001;
    private static final int DEALER_PARTICIPANT = 21;
    private static final int OTHER_DEALER = 0x10000002;
    private static final int OTHER_DEALER_PARTICIPANT = 22;
    private static final int INSTRUMENT = 100;
    private static final long START = 1_800_000_000_000L;
    private static final int END = RfqRunSettings.RESTART_END;
    private static final int REBUILD = RfqRunSettings.RESTART_REBUILD;

    private final AtomicLong now = new AtomicLong(START);
    private final VenueClock clock = new VenueClock() {
        @Override public long millis() { return now.get(); }
        @Override public double rate() { return 1.0d; }
        @Override public void onAdjust(final Runnable listener) { }
    };
    private final ListRfqEventJournal journal = new ListRfqEventJournal();
    private final RecordingCommandLog commandLog = new RecordingCommandLog();
    private final CapturingTransport timers = new CapturingTransport();
    private final List<Long> prints = new ArrayList<>();
    private RfqEventPublisher publisher;

    private TestRfqEngine engine() {
        DealerRouter dealerRouter = new DealerRouter(Map.of(INSTRUMENT, new int[] {DEALER, OTHER_DEALER}),
                new int[] {DEALER, OTHER_DEALER});
        RfqTradePrintSink sink = (instrumentId, tradeId, price, quantity, bought, nanos) -> prints.add(tradeId);
        RfqTradeReporter tradeReporter = new RfqTradeReporter(sink, () -> true);
        publisher = new RfqEventPublisher(journal, new RfqEngineTestSupport.AlwaysHeldLeaseManager());
        TestRfqEngine e = new TestRfqEngine(new RfqProcessorPool(4, 8, new QuoteTypeEnforcer(false, 1)),
                new RfqCommandConsumer(new MpscArrayQueue<>(16)), publisher,
                new TimerWindowStrategy(60, null, clock), new BestPriceStrategy(),
                dealerRouter, tradeReporter, null, new RfqTimerCommandPublisher(timers),
                new QuoteTypeEnforcer(false, 1), 4, true, false, 0, 0, 0, 0, 120, clock);
        e.setCommandLog(commandLog);
        return e;
    }

    /// A new engine on the same journal and command log, started under `mode`.
    private TestRfqEngine restart(final TestRfqEngine previous, final int mode) {
        return restart(previous, RfqEngineTestSupport.settings(mode));
    }

    private TestRfqEngine restart(final TestRfqEngine previous, final RfqRunSettings settings) {
        TestRfqEngine next = engine();
        next.continueFrom(previous);
        next.start(commandLog, journal.readerAfter(0), RfqEventComparator.FIELDS, settings);
        return next;
    }

    private static TestRfqCommand dealerUp(final int dealer, final int participant) {
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = 8;
        c.sessionId = 50 + (dealer & 0xF);
        c.dealerId = dealer;
        c.participantId = participant;
        return c;
    }

    private static TestRfqCommand request(final long rfqId) {
        TestRfqCommand c = TestRfqCommand.quoteRequest(rfqId, REQUESTER, INSTRUMENT, 0, 100L);
        c.participantId = REQUESTER_PARTICIPANT;
        return c;
    }

    private static TestRfqCommand quote(final long rfqId, final long quoteId) {
        TestRfqCommand c = TestRfqCommand.quote(rfqId, DEALER, quoteId, 99_000L, 100_000L, 100L, 1);
        c.participantId = DEALER_PARTICIPANT;
        return c;
    }

    private static TestRfqCommand hit(final long rfqId, final long quoteId) {
        TestRfqCommand hit = TestRfqCommand.hitLift(rfqId, REQUESTER, quoteId);
        hit.participantId = REQUESTER_PARTICIPANT;
        return hit;
    }

    /// The last run: RFQ 1 open with a quote, RFQ 2 traded.
    private void lastRun(final TestRfqEngine e) {
        e.onCommand(dealerUp(DEALER, DEALER_PARTICIPANT));
        e.onCommand(dealerUp(OTHER_DEALER, OTHER_DEALER_PARTICIPANT));
        e.onCommand(request(1));
        e.onCommand(quote(1, 11));
        e.onCommand(request(2));
        e.onCommand(quote(2, 12));
        e.onCommand(hit(2, 12));
    }

    private List<RfqEvent> after(final int index) {
        return new ArrayList<>(journal.all().subList(index, journal.all().size()));
    }

    // --- the log ----------------------------------------------------------------------------------------

    @Test
    @DisplayName("every command is numbered and logged with the venue time before it is applied continuing from the "
            + "log")
    void everyCommandIsNumberedAndLoggedWithTheVenueTimeBeforeItIsAppliedContinuingFromTheLog() {
        commandLog.last = 41L;
        TestRfqEngine e = engine();

        e.onCommand(request(1));
        now.addAndGet(5L);
        e.onCommand(quote(1, 11));

        // The logons the test's "gateway" sends come first, numbered with the rest.
        int n = commandLog.entries.size();
        assertThat(commandLog.entries).extracting(LoggedCommand::seqNo).isEqualTo(
                java.util.stream.LongStream.rangeClosed(42L, 41L + n).boxed().toList());
        assertThat(commandLog.entries).filteredOn(c -> c.command().commandType() != 8)
                .extracting(LoggedCommand::timestampMs).containsExactly(START, START + 5L);
        assertThat(e.lastSeqNo()).isEqualTo(41L + n);
    }

    @Test
    @DisplayName("both legs of a trade carry one trade id from the executing commands number")
    void bothLegsOfATradeCarryOneTradeIdFromTheExecutingCommandsNumber() {
        TestRfqEngine e = engine();
        lastRun(e);

        List<RfqEvent> fills = journal.all().stream().filter(ev -> ev.eventType() == RfqEvent.TRADE_EXECUTED).toList();
        long hitSeqNo = commandLog.entries.get(commandLog.entries.size() - 1).seqNo();

        assertThat(fills).hasSize(2);
        assertThat(fills).extracting(RfqEvent::tradeId).containsOnly((15L << 59) | (hitSeqNo << 20) | 1);
        assertThat(fills).extracting(RfqEvent::participantId)
                .containsExactlyInAnyOrder(REQUESTER_PARTICIPANT, DEALER_PARTICIPANT);
        assertThat(prints).hasSize(1);
    }

    // --- the replay -------------------------------------------------------------------------------------

    @Test
    @DisplayName("a start replays the log against the journal writing nothing printing nothing and arming nothing")
    void aStartReplaysTheLogAgainstTheJournalWritingNothingPrintingNothingAndArmingNothing() {
        TestRfqEngine first = engine();
        lastRun(first);
        int lastRunEvents = journal.all().size();
        List<RfqEvent> lastRun = List.copyOf(journal.raw());
        timers.sent().clear();
        prints.clear();

        TestRfqEngine restarted = engine();
        restarted.continueFrom(first);
        restarted.start(commandLog, journal.readerAfter(0), RfqEventComparator.FIELDS,
                RfqEngineTestSupport.settings(REBUILD));

        assertThat(publisher.replayCompared()).isEqualTo(lastRunEvents);
        assertThat(publisher.replayWritten()).isZero();
        assertThat(journal.raw().subList(0, lastRunEvents)).isEqualTo(lastRun);
        assertThat(after(lastRunEvents)).as("REBUILD writes nothing at the start").isEmpty();
        assertThat(prints).as("the replayed trade is not printed again").isEmpty();
        assertThat(restarted.latestRfqId()).as("the counters rebuilt").isEqualTo(first.latestRfqId());
        assertThat(restarted.latestQuoteId()).isEqualTo(first.latestQuoteId());
        assertThat(restarted.participantNumber("P" + DEALER_PARTICIPANT))
                .isEqualTo(first.participantNumber("P" + DEALER_PARTICIPANT));
    }

    @Test
    @RfqReplayExtension.NotReplayed("the test changes the journal so that the start is refused")
    @DisplayName("an event that differs from the journals refuses the start naming the command")
    void anEventThatDiffersFromTheJournalsRefusesTheStartNamingTheCommand() {
        TestRfqEngine first = engine();
        lastRun(first);
        int at = journal.all().size() - 1;
        RfqEvent changed = journal.raw().get(at);
        journal.raw().set(at, new RfqEventPublisher.Event(changed.eventType(), changed.targetSessionId(),
                changed.status(), changed.rfqId(), changed.quoteId(), changed.instrumentId(), changed.side(),
                changed.price() + 1, changed.quantity(), 0L, 0L, 0L, 0L, -1, changed.text(), 0L,
                changed.participantId(), 0L, 0, 0L));

        TestRfqEngine restarted = engine();
        assertThatThrownBy(() -> restarted.start(commandLog, journal.readerAfter(0), RfqEventComparator.FIELDS,
                RfqEngineTestSupport.settings(END)))
                .isInstanceOf(RfqReplayMismatchException.class)
                .hasMessageContaining("RFQ command " + commandLog.entries.get(commandLog.entries.size() - 1).seqNo());
        assertThat(journal.raw().get(at)).as("the journal is not changed").isNotSameAs(changed);
    }

    @Test
    @RfqReplayExtension.NotReplayed("the test adds to the journal so that the start is refused")
    @DisplayName("a journal holding events past the replays end refuses the start")
    void aJournalHoldingEventsPastTheReplaysEndRefusesTheStart() {
        lastRun(engine());
        journal.raw().add(journal.raw().get(journal.raw().size() - 1));

        TestRfqEngine restarted = engine();
        assertThatThrownBy(() -> restarted.start(commandLog, journal.readerAfter(0), RfqEventComparator.FIELDS,
                RfqEngineTestSupport.settings(END)))
                .isInstanceOf(RfqReplayMismatchException.class)
                .hasMessageContaining("past the replay");
    }

    @Test
    @DisplayName("the events of a command logged but not all journaled are written at the start unprinted")
    void theEventsOfACommandLoggedButNotAllJournaledAreWrittenAtTheStartUnprinted() {
        TestRfqEngine first = engine();
        lastRun(first);
        List<RfqEvent> whole = List.copyOf(journal.all());
        int requesterLeg = 0;
        for (int i = 0; i < whole.size(); i++) {
            if (whole.get(i).eventType() == RfqEvent.TRADE_EXECUTED) {
                requesterLeg = i;
                break;
            }
        }
        // The process stopped after the requester's leg: the dealer's leg and what follows were never written.
        journal.raw().subList(requesterLeg + 1, journal.raw().size()).clear();
        prints.clear();

        TestRfqEngine restarted = restart(first, REBUILD);

        assertThat(publisher.replayWritten()).isEqualTo(whole.size() - requesterLeg - 1);
        assertThat(journal.all()).hasSize(whole.size());
        for (int i = 0; i < whole.size(); i++) {
            assertThat(RfqEventComparator.sameFields(journal.all().get(i), whole.get(i))).as("event " + i).isTrue();
        }
        assertThat(prints).isEmpty();
        assertThat(restarted.processorOf(2)).isNull();
    }

    @Test
    @DisplayName("each run replays under its own start commands settings whatever the next run sets")
    void eachRunReplaysUnderItsOwnStartCommandsSettingsWhateverTheNextRunSets() {
        RfqRunSettings oneAtATime = new RfqRunSettings(END, 4, 8, 1, 16, 120L, 0L, 120_000L, 0, 0, 2_000L, false,
                true, 0, 0, false, 1, 1, RfqRunSettings.SELECTION_BEST_PRICE, 0d, 0d, false, false, 0, -1,
                Long.MAX_VALUE, false, RfqRunSettings.DEALER_LIMIT_KEEP_QUOTE);
        TestRfqEngine first = engine();
        first.start(RfqCommandSource.EMPTY, journal.readerAfter(0), RfqEventComparator.FIELDS, oneAtATime);
        first.onCommand(dealerUp(DEALER, DEALER_PARTICIPANT));
        first.onCommand(request(1));
        first.onCommand(request(2));
        assertThat(journal.all()).filteredOn(ev -> ev.eventType() == RfqEvent.REQUEST_REJECTED).singleElement()
                .satisfies(ev -> assertThat(ev.text()).startsWith("Concurrent RFQ limit exceeded"));

        TestRfqEngine restarted = restart(first, RfqEngineTestSupport.settings(REBUILD));

        assertThat(publisher.replayWritten()).isZero();
        assertThat(restarted.processorOf(1)).isNotNull();
        assertThat(restarted.venueStartTimeMs()).isEqualTo(START);
    }

    // --- END ----------------------------------------------------------------------------------------------

    @Test
    @DisplayName("under end a start ends each rfq that was open to its requester and every dealer it invited and not "
            + "one that traded")
    void underEndAStartEndsEachRfqThatWasOpenToItsRequesterAndEveryDealerItInvitedAndNotOneThatTraded() {
        TestRfqEngine first = engine();
        lastRun(first);
        int lastRunEvents = journal.all().size();

        TestRfqEngine restarted = restart(first, END);

        List<RfqEvent> ends = after(lastRunEvents).stream()
                .filter(ev -> ev.eventType() == RfqEvent.RFQ_ENDED).toList();
        assertThat(ends).allSatisfy(ev -> {
            assertThat(ev.rfqId()).isEqualTo(1L);
            assertThat(ev.status()).isEqualTo(6);
            assertThat(ev.text()).isEqualTo("Venue restarted");
            assertThat(ev.targetSessionId()).isZero();
        });
        assertThat(ends).extracting(RfqEvent::participantId, RfqEvent::side).containsExactlyInAnyOrder(
                Tuple.tuple(REQUESTER_PARTICIPANT, 0),
                Tuple.tuple(DEALER_PARTICIPANT, 1),
                Tuple.tuple(OTHER_DEALER_PARTICIPANT, 1));
        assertThat(after(lastRunEvents)).filteredOn(ev -> ev.eventType() == RfqEvent.BEST_EXECUTION).singleElement()
                .satisfies(ev -> assertThat(ev.bestExecution().outcome())
                        .isEqualTo(RfqBestExecutionView.OUTCOME_VENUE_RESTARTED));
        assertThat(commandLog.entries.get(commandLog.entries.size() - 1).command().commandType()).isEqualTo(12);
        assertThat(restarted.processorOf(1)).isNull();
    }

    @Test
    @DisplayName("what the start ended is reported to a quote status request on a new session and after a second "
            + "start")
    void whatTheStartEndedIsReportedToAQuoteStatusRequestOnANewSessionAndAfterASecondStart() {
        TestRfqEngine first = engine();
        lastRun(first);
        TestRfqEngine again = restart(restart(first, END), END);
        int before = journal.all().size();

        TestRfqCommand status = new TestRfqCommand();
        status.commandType = 10;
        status.sessionId = 7; // the requester's session in this run
        status.participantId = REQUESTER_PARTICIPANT;
        status.requestRef = 5L;
        again.onCommand(status);

        assertThat(after(before)).filteredOn(ev -> ev.eventType() == RfqEvent.STATUS_REPORT).singleElement()
                .satisfies(ev -> {
                    assertThat(ev.rfqId()).isEqualTo(1L);
                    assertThat(ev.status()).isEqualTo(6);
                    assertThat(ev.text()).isEqualTo("Venue restarted");
                    assertThat(ev.targetSessionId()).isEqualTo(7);
                });
    }

    @Test
    @DisplayName("a second start ends nothing more")
    void aSecondStartEndsNothingMore() {
        TestRfqEngine first = engine();
        lastRun(first);
        TestRfqEngine restarted = restart(first, END);
        int before = journal.all().size();

        restart(restarted, END);

        assertThat(after(before)).noneMatch(ev -> ev.eventType() == RfqEvent.RFQ_ENDED);
    }

    @Test
    @DisplayName("what a disconnect ended before the start is still reported after it")
    void whatADisconnectEndedBeforeTheStartIsStillReportedAfterIt() {
        TestRfqEngine e = engine();
        e.onCommand(request(1));
        TestRfqCommand down = new TestRfqCommand();
        down.commandType = 7;
        down.sessionId = REQUESTER;
        down.participantId = REQUESTER_PARTICIPANT;
        e.onCommand(down);

        TestRfqEngine restarted = restart(e, END);
        int before = journal.all().size();
        TestRfqCommand status = new TestRfqCommand();
        status.commandType = 10;
        status.sessionId = 9;
        status.participantId = REQUESTER_PARTICIPANT;
        restarted.onCommand(status);

        assertThat(after(before)).filteredOn(ev -> ev.eventType() == RfqEvent.STATUS_REPORT).singleElement()
                .satisfies(ev -> {
                    assertThat(ev.status()).isEqualTo(6);
                    assertThat(ev.text()).isEqualTo("Requester disconnected");
                });
    }

    // --- REBUILD -----------------------------------------------------------------------------------------

    @Test
    @DisplayName("under rebuild the open rfqs go on with their timers armed again and no disconnect rule applied")
    void underRebuildTheOpenRfqsGoOnWithTheirTimersArmedAgainAndNoDisconnectRuleApplied() {
        TestRfqEngine first = engine();
        lastRun(first);
        TestRfqCommand expiring = quote(1, 13);
        expiring.expireTimeMs = START + 30_000L;
        first.onCommand(expiring);
        long close = first.processorOf(1).windowCloseTimeEpochMs();
        int lastRunEvents = journal.all().size();
        timers.sent().clear();

        now.set(START + 10_000L);
        TestRfqEngine restarted = restart(first, REBUILD);

        assertThat(after(lastRunEvents)).as("no end, no disconnect rule").isEmpty();
        RfqProcessor open = restarted.processorOf(1);
        assertThat(open).isNotNull();
        assertThat(open.quoteCollector().collectAllActiveQuotes()).hasSize(1);
        // The window and the quote's expiry are armed again, at the deadlines held.
        restarted.timerPublisher().fireExpired(Long.MAX_VALUE);
        assertThat(timers.sent()).extracting(RfqCommand::timerType, RfqCommand::expireTimeMs)
                .containsExactlyInAnyOrder(Tuple.tuple(2, START + 30_000L), Tuple.tuple(1, close));

        // The requester logs on again and trades on the RFQ it opened in the last run.
        restarted.onCommand(hit(1, 13));
        assertThat(after(lastRunEvents)).filteredOn(ev -> ev.eventType() == RfqEvent.TRADE_EXECUTED)
                .extracting(RfqEvent::participantId)
                .containsExactly(REQUESTER_PARTICIPANT, DEALER_PARTICIPANT);
    }

    @Test
    @DisplayName("a deadline held is applied once and a stale or repeated expiry is passed over after a rebuild")
    void aDeadlineHeldIsAppliedOnceAndAStaleOrRepeatedExpiryIsPassedOverAfterARebuild() {
        TestRfqEngine first = engine();
        lastRun(first);
        long close = first.processorOf(1).windowCloseTimeEpochMs();
        TestRfqEngine restarted = restart(first, REBUILD);
        timers.sent().clear();
        int before = journal.all().size();

        now.set(close);
        restarted.onCommand(timer(restarted, 1, close - 1));
        assertThat(restarted.processorOf(1).quotingOpen()).as("not the deadline held").isTrue();
        restarted.onCommand(timer(restarted, 1, close));
        assertThat(restarted.processorOf(1).quotingOpen()).as("the deadline held: quoting closed").isFalse();
        assertThat(restarted.processorOf(1).state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);
        restarted.onCommand(timer(restarted, 1, close));
        assertThat(after(before)).as("a repeated expiry changes nothing").isEmpty();
    }

    private static RfqCommand timer(final TestRfqEngine e, final int timerType, final long deadline) {
        long rfqId = e.ids().venueRfq(1);
        return new MutableTimer(rfqId, timerType, deadline);
    }

    /// A timer's expiry with the engine's own RFQ id.
    private record MutableTimer(long rfqId, int timerType, long expireTimeMs) implements RfqCommand {
        @Override public int commandType() { return 5; }
        @Override public int sessionId() { return 0; }
        @Override public int side() { return 0; }
        @Override public int quoteType() { return 0; }
        @Override public long quoteId() { return 0L; }
        @Override public int instrumentId() { return 0; }
        @Override public long bidPrice() { return 0L; }
        @Override public long askPrice() { return 0L; }
        @Override public long bidQuantity() { return 0L; }
        @Override public long askQuantity() { return 0L; }
        @Override public long quantity() { return 0L; }
    }

    @Test
    @DisplayName("a start clears the run befores sessions and dealers online in both modes")
    void aStartClearsTheRunBeforesSessionsAndDealersOnlineInBothModes() {
        for (final int mode : new int[] {END, REBUILD}) {
            TestRfqEngine first = engine();
            lastRun(first);
            assertThat(first.liveSessions()).isNotEmpty();
            assertThat(first.onlineDealers()).hasSize(2);

            TestRfqEngine restarted = restart(first, mode);

            assertThat(restarted.liveSessions()).as("mode " + mode).isEmpty();
            assertThat(restarted.onlineDealers()).isEmpty();
            journal.raw().clear();
            commandLog.entries.clear();
        }
    }

    // --- the run --------------------------------------------------------------------------------------------

    /// T-0307 (ADR 049): each leg names its own account (the requester's from its QuoteRequest, the
    /// dealer's from its Quote) and the venue time of the command that executed.
    @Test
    @DisplayName("a trades legs carry each sides account and the executing commands time")
    void aTradesLegsCarryEachSidesAccountAndTheExecutingCommandsTime() {
        TestRfqEngine e = engine();
        e.onCommand(dealerUp(DEALER, DEALER_PARTICIPANT));
        TestRfqCommand req = request(2);
        req.accountId = 5;
        e.onCommand(req);
        TestRfqCommand q = quote(2, 12);
        q.accountId = 6;
        e.onCommand(q);
        now.addAndGet(7L);
        e.onCommand(hit(2, 12));

        List<RfqEvent> fills = journal.all().stream().filter(ev -> ev.eventType() == RfqEvent.TRADE_EXECUTED).toList();
        assertThat(fills).extracting(RfqEvent::targetSessionId).containsExactly(REQUESTER, DEALER);
        assertThat(fills).extracting(RfqEvent::accountId).containsExactly(5, 6);
        assertThat(fills).extracting(RfqEvent::transactTimeMs).containsOnly(START + 7L);
    }

    /// T-0307 (ADR 049): the end-of-day cut is logged like every command and journaled, its date in
    /// the price; no RFQ changes.
    @Test
    @DisplayName("the end of day cut is logged and journaled and ends no rfq")
    void theEndOfDayCutIsLoggedAndJournaledAndEndsNoRfq() {
        TestRfqEngine e = engine();
        e.onCommand(dealerUp(DEALER, DEALER_PARTICIPANT));
        e.onCommand(request(1));
        int before = journal.all().size();
        TestRfqCommand cut = new TestRfqCommand();
        cut.commandType = 13;
        cut.quantity = 20_261_104L;

        e.onCommand(cut);

        assertThat(commandLog.entries.get(commandLog.entries.size() - 1).command().commandType()).isEqualTo(13);
        assertThat(after(before)).singleElement().satisfies(ev -> {
            assertThat(ev.eventType()).isEqualTo(RfqEvent.EOD_CUT);
            assertThat(ev.price()).isEqualTo(20_261_104L);
        });
    }

    /// ADR 065 (section 3): an RFQ keeps the venue settings it opened under across a start: the next run's
    /// settings act on the RFQs it opens.
    @Test
    @DisplayName("an rfq keeps the venue settings it opened under across a rebuild")
    void anRfqKeepsTheVenueSettingsItOpenedUnderAcrossARebuild() {
        TestRfqEngine first = engine(); // negotiation off
        lastRun(first);
        RfqRunSettings negotiating = new RfqRunSettings(REBUILD, 4, 8, 0, 16, 120L, 0L, 120_000L, 0, 0, 2_000L,
                true, true, 0, 0, false, 1, 1, RfqRunSettings.SELECTION_BEST_PRICE, 0d, 0d, false, false, 0, -1,
                Long.MAX_VALUE, false, RfqRunSettings.DEALER_LIMIT_KEEP_QUOTE);
        TestRfqEngine restarted = restart(first, negotiating);
        restarted.onCommand(request(3));
        restarted.onCommand(quote(3, 31));
        int before = journal.all().size();

        restarted.onCommand(counter(1, 11));
        restarted.onCommand(counter(3, 31));

        assertThat(after(before)).filteredOn(ev -> ev.eventType() == RfqEvent.QUOTE_STATUS && ev.status() == 5)
                .extracting(RfqEvent::rfqId).containsExactly(1L);
        assertThat(after(before)).filteredOn(ev -> ev.eventType() == RfqEvent.DEALER_NOTICE)
                .extracting(RfqEvent::rfqId).containsExactly(3L);
    }

    /// ADR 065 (section 2): the selection deadline and the reply window's, held by the RFQs, are armed again
    /// after a rebuild; each run's selection strategy and dealer-limit action come from its start command.
    @Test
    @DisplayName("a rebuild arms again the selection deadline and the reply window the rfqs hold")
    void aRebuildArmsAgainTheSelectionDeadlineAndTheReplyWindowTheRfqsHold() {
        RfqRunSettings weighted = new RfqRunSettings(END, 4, 8, 0, 16, 120L, 0L, 120_000L, 30, 0, 2_000L,
                true, true, 0, 0, false, 1, 1, RfqRunSettings.SELECTION_WEIGHTED, 0.5d, 0.5d, false, false, 0, -1,
                Long.MAX_VALUE, false, RfqRunSettings.DEALER_LIMIT_WITHDRAW_QUOTE);
        TestRfqEngine first = engine();
        first.start(RfqCommandSource.EMPTY, journal.readerAfter(0), RfqEventComparator.FIELDS, weighted);
        first.onCommand(dealerUp(DEALER, DEALER_PARTICIPANT));
        first.onCommand(request(1));
        first.onCommand(quote(1, 11));
        first.onCommand(request(2));
        first.onCommand(quote(2, 12));
        long close = first.processorOf(1).windowCloseTimeEpochMs();
        now.set(close);
        timers.sent().clear();
        first.timerPublisher().fireExpired(close);
        List.copyOf(timers.sent()).forEach(first::onCommand);
        first.onCommand(counter(2, 12));
        long selection = first.processorOf(1).held().selectionDeadlineMs();
        long reply = first.processorOf(2).held().negotiationDeadlineMs();
        assertThat(selection).isEqualTo(close + 30_000L);
        assertThat(reply).as("no reply window of its own: the selection timeout").isEqualTo(close + 30_000L);
        assertThat(first.processorOf(2).held().selectionDeadlineMs()).as("suspended by the counter").isZero();

        RfqRunSettings sized = new RfqRunSettings(REBUILD, 4, 8, 0, 16, 120L, 0L, 120_000L, 0, 0, 2_000L,
                false, true, 0, 0, false, 1, 1, RfqRunSettings.SELECTION_BEST_PRICE_AND_SIZE, 0d, 0d, false, false,
                0, -1, Long.MAX_VALUE, false, RfqRunSettings.DEALER_LIMIT_KEEP_QUOTE);
        TestRfqEngine restarted = restart(first, sized);
        timers.sent().clear();
        restarted.timerPublisher().fireExpired(Long.MAX_VALUE);

        assertThat(timers.sent()).extracting(RfqCommand::rfqId, RfqCommand::timerType, RfqCommand::expireTimeMs)
                .contains(Tuple.tuple(restarted.ids().venueRfq(1), 3, selection),
                        Tuple.tuple(restarted.ids().venueRfq(2), 4, reply));
        assertThat(restarted.processorOf(1).held().selector()).isNotNull();
        assertThat(restarted.processorOf(1).held().withdrawOnDealerLimit()).as("the action it opened under").isTrue();
    }

    private static TestRfqCommand counter(final long rfqId, final long quoteId) {
        TestRfqCommand c = TestRfqCommand.hitLift(rfqId, REQUESTER, quoteId);
        c.side = 1; // a counter
        c.askPrice = 99_500L;
        c.participantId = REQUESTER_PARTICIPANT;
        return c;
    }
}
