package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqCommandLog;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.AnonymousStrategy;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 048 (T-0306): the RFQ engine numbers and logs every command, gives both legs of a trade one
/// trade id, and at a restart reads the RFQ event journal of the last run and, under END, ends each
/// RFQ that was open, "Venue restarted", told to its requester and every dealer it invited, and kept
/// for their QuoteStatusRequests.
@Tag("unit")
class RfqRestartTest {

    private static final int REQUESTER = 1;
    private static final int REQUESTER_PARTICIPANT = 11;
    private static final int DEALER = 0x10000001;
    private static final int DEALER_PARTICIPANT = 21;
    private static final int OTHER_DEALER = 0x10000002;
    private static final int OTHER_DEALER_PARTICIPANT = 22;
    private static final int INSTRUMENT = 100;
    private static final long START = 1_800_000_000_000L;

    private final AtomicLong now = new AtomicLong(START);
    private final VenueClock clock = new VenueClock() {
        @Override public long millis() { return now.get(); }
        @Override public double rate() { return 1.0d; }
        @Override public void onAdjust(final Runnable listener) { }
    };
    private final ListRfqEventJournal journal = new ListRfqEventJournal();
    private final RecordingLog commandLog = new RecordingLog();

    private RfqEngine engine() {
        DealerRouter dealerRouter = new DealerRouter(Map.of(INSTRUMENT, new int[] {DEALER, OTHER_DEALER}),
                new int[] {DEALER, OTHER_DEALER});
        RfqTradeReporter tradeReporter = RfqTradeReporter.none();
        RfqEventPublisher publisher = new RfqEventPublisher(journal, new RfqEngineTestSupport.AlwaysHeldLeaseManager());
        RfqEngine e = new RfqEngine(new RfqProcessorPool(4, 8, new QuoteTypeEnforcer(false, 1)),
                new RfqCommandConsumer(new MpscArrayQueue<>(16)), publisher,
                new TimerWindowStrategy(60, null, clock), new BestPriceStrategy(), new AnonymousStrategy(),
                dealerRouter, tradeReporter, null, new RfqTimerCommandPublisher(new CapturingTransport()),
                new QuoteTypeEnforcer(false, 1), 4, true, false, true, 0, 0, 0, 0, 120, clock);
        e.setCommandLog(commandLog);
        return e;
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

    /// The last run: RFQ 1 open with a quote, RFQ 2 traded.
    private void lastRun(final RfqEngine e) {
        e.onCommand(dealerUp(DEALER, DEALER_PARTICIPANT));
        e.onCommand(dealerUp(OTHER_DEALER, OTHER_DEALER_PARTICIPANT));
        e.onCommand(request(1));
        e.onCommand(quote(1, 11));
        e.onCommand(request(2));
        e.onCommand(quote(2, 12));
        TestRfqCommand hit = TestRfqCommand.hitLift(2, REQUESTER, 12);
        hit.participantId = REQUESTER_PARTICIPANT;
        e.onCommand(hit);
    }

    private List<RfqEvent> after(final int index) {
        return new ArrayList<>(journal.all().subList(index, journal.all().size()));
    }

    @Test
    @DisplayName("every command is numbered and logged with the venue time before it is applied continuing from the "
            + "log")
    void everyCommandIsNumberedAndLoggedWithTheVenueTimeBeforeItIsAppliedContinuingFromTheLog() {
        commandLog.last = 41L;
        RfqEngine e = engine();

        e.onCommand(request(1));
        now.addAndGet(5L);
        e.onCommand(quote(1, 11));

        assertThat(commandLog.entries).extracting(Entry::seqNo).containsExactly(42L, 43L);
        assertThat(commandLog.entries).extracting(Entry::timestampMs).containsExactly(START, START + 5L);
        assertThat(commandLog.entries.get(0).command().commandType()).isEqualTo(1);
        assertThat(e.lastSeqNo()).isEqualTo(43L);
    }

    @Test
    @DisplayName("both legs of a trade carry one trade id from the executing commands number")
    void bothLegsOfATradeCarryOneTradeIdFromTheExecutingCommandsNumber() {
        RfqEngine e = engine();
        lastRun(e);

        List<RfqEvent> fills = journal.all().stream().filter(ev -> ev.eventType() == RfqEvent.TRADE_EXECUTED).toList();
        long hitSeqNo = commandLog.entries.get(commandLog.entries.size() - 1).seqNo();

        assertThat(fills).hasSize(2);
        assertThat(fills).extracting(RfqEvent::tradeId).containsOnly((15L << 59) | (hitSeqNo << 20) | 1);
        assertThat(fills).extracting(RfqEvent::participantId)
                .containsExactlyInAnyOrder(REQUESTER_PARTICIPANT, DEALER_PARTICIPANT);
    }

    @Test
    @DisplayName("a restart ends each rfq that was open to its requester and every dealer it invited and not one that "
            + "traded")
    void aRestartEndsEachRfqThatWasOpenToItsRequesterAndEveryDealerItInvitedAndNotOneThatTraded() {
        lastRun(engine());
        int lastRunEvents = journal.all().size();

        RfqEngine restarted = engine();
        long tail = restarted.recover(journal.readerAfter(0));
        restarted.restart();

        assertThat(tail).isEqualTo(lastRunEvents);
        List<RfqEvent> ends = after(lastRunEvents).stream()
                .filter(ev -> ev.eventType() == RfqEvent.RFQ_ENDED).toList();
        assertThat(ends).allSatisfy(ev -> {
            assertThat(ev.rfqId()).isEqualTo(1L);
            assertThat(ev.status()).isEqualTo(6);
            assertThat(ev.text()).isEqualTo("Venue restarted");
            assertThat(ev.targetSessionId()).isZero();
        });
        assertThat(ends).extracting(RfqEvent::participantId, RfqEvent::side).containsExactlyInAnyOrder(
                org.assertj.core.groups.Tuple.tuple(REQUESTER_PARTICIPANT, 0),
                org.assertj.core.groups.Tuple.tuple(DEALER_PARTICIPANT, 1),
                org.assertj.core.groups.Tuple.tuple(OTHER_DEALER_PARTICIPANT, 1));
        // The restart is a logged command of its own.
        assertThat(commandLog.entries.get(commandLog.entries.size() - 1).command().commandType()).isEqualTo(12);
    }

    @Test
    @DisplayName("what the restart ended is reported to a quote status request on a new session and after a second "
            + "restart")
    void whatTheRestartEndedIsReportedToAQuoteStatusRequestOnANewSessionAndAfterASecondRestart() {
        lastRun(engine());
        RfqEngine restarted = engine();
        restarted.recover(journal.readerAfter(0));
        restarted.restart();

        // A second restart: what the first ended is still reported (the journal's records).
        RfqEngine again = engine();
        again.recover(journal.readerAfter(0));
        again.restart();
        int before = journal.all().size();

        TestRfqCommand status = new TestRfqCommand();
        status.commandType = 10;
        status.sessionId = 7; // the requester's session in this run
        status.participantId = REQUESTER_PARTICIPANT;
        status.requestRef = 5L;
        again.onCommand(status);

        assertThat(after(before)).singleElement().satisfies(ev -> {
            assertThat(ev.eventType()).isEqualTo(RfqEvent.STATUS_REPORT);
            assertThat(ev.rfqId()).isEqualTo(1L);
            assertThat(ev.status()).isEqualTo(6);
            assertThat(ev.text()).isEqualTo("Venue restarted");
            assertThat(ev.targetSessionId()).isEqualTo(7);
        });
    }

    @Test
    @DisplayName("a second restart ends nothing more")
    void aSecondRestartEndsNothingMore() {
        lastRun(engine());
        RfqEngine restarted = engine();
        restarted.recover(journal.readerAfter(0));
        restarted.restart();
        int before = journal.all().size();

        RfqEngine again = engine();
        again.recover(journal.readerAfter(0));
        again.restart();

        assertThat(after(before)).noneMatch(ev -> ev.eventType() == RfqEvent.RFQ_ENDED);
    }

    @Test
    @DisplayName("what a disconnect ended before the restart is still reported after it")
    void whatADisconnectEndedBeforeTheRestartIsStillReportedAfterIt() {
        RfqEngine e = engine();
        e.onCommand(request(1));
        TestRfqCommand down = new TestRfqCommand();
        down.commandType = 7;
        down.sessionId = REQUESTER;
        down.participantId = REQUESTER_PARTICIPANT;
        e.onCommand(down);

        RfqEngine restarted = engine();
        restarted.recover(journal.readerAfter(0));
        restarted.restart();
        int before = journal.all().size();
        TestRfqCommand status = new TestRfqCommand();
        status.commandType = 10;
        status.sessionId = 9;
        status.participantId = REQUESTER_PARTICIPANT;
        restarted.onCommand(status);

        assertThat(after(before)).singleElement().satisfies(ev -> {
            assertThat(ev.status()).isEqualTo(6);
            assertThat(ev.text()).isEqualTo("Requester disconnected");
        });
    }

    private record Entry(long seqNo, long timestampMs, RfqCommand command) { }

    private static final class RecordingLog implements RfqCommandLog {
        final List<Entry> entries = new ArrayList<>();
        long last;

        @Override
        public void append(final long seqNo, final long timestampMs, final RfqCommand command) {
            entries.add(new Entry(seqNo, timestampMs, command));
        }

        @Override
        public long lastSeqNo() {
            return last;
        }

        @Override
        public void scan(final RfqCommandLog.Visitor visitor) {
            for (final Entry entry : entries) {
                if (!visitor.visit(entry.seqNo(), entry.command())) {
                    return;
                }
            }
        }
    }

    /// T-0307 (ADR 049): each leg names its own account (the requester's from its QuoteRequest, the
    /// dealer's from its Quote) and the venue time of the command that executed.
    @Test
    @DisplayName("a trades legs carry each sides account and the executing commands time")
    void aTradesLegsCarryEachSidesAccountAndTheExecutingCommandsTime() {
        RfqEngine e = engine();
        e.onCommand(dealerUp(DEALER, DEALER_PARTICIPANT));
        TestRfqCommand req = request(2);
        req.accountId = 5;
        e.onCommand(req);
        TestRfqCommand q = quote(2, 12);
        q.accountId = 6;
        e.onCommand(q);
        now.addAndGet(7L);
        TestRfqCommand hit = TestRfqCommand.hitLift(2, REQUESTER, 12);
        hit.participantId = REQUESTER_PARTICIPANT;
        e.onCommand(hit);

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
        RfqEngine e = engine();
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

    /// T-0307 (ADR 049): a journal that ends with a trade's requester leg alone (the process stopped
    /// between the two appends) gets the dealer's leg at the restart, from the logged Quote: its
    /// session, participant and account, the leg's trade id, price, size and time, the other side.
    @Test
    @DisplayName("a journal ending in a lone leg gets the dealers leg at the restart")
    void aJournalEndingInALoneLegGetsTheDealersLegAtTheRestart() {
        RfqEngine e = engine();
        e.onCommand(dealerUp(DEALER, DEALER_PARTICIPANT));
        TestRfqCommand req = request(2);
        req.accountId = 5;
        e.onCommand(req);
        TestRfqCommand q = quote(2, 12);
        q.accountId = 6;
        e.onCommand(q);
        TestRfqCommand hit = TestRfqCommand.hitLift(2, REQUESTER, 12);
        hit.participantId = REQUESTER_PARTICIPANT;
        e.onCommand(hit);
        // The process stopped after the requester's leg.
        int requesterLeg = 0;
        for (int i = 0; i < journal.all().size(); i++) {
            if (journal.all().get(i).eventType() == RfqEvent.TRADE_EXECUTED) {
                requesterLeg = i;
                break;
            }
        }
        RfqEvent lone = journal.all().get(requesterLeg);
        journal.all().subList(requesterLeg + 1, journal.all().size()).clear();

        RfqEngine restarted = engine();
        long tail = restarted.recover(journal.readerAfter(0));

        assertThat(tail).as("before the lone leg: a fresh poller reads both").isEqualTo(requesterLeg);
        assertThat(after(requesterLeg + 1)).singleElement().satisfies(leg -> {
            assertThat(leg.eventType()).isEqualTo(RfqEvent.TRADE_EXECUTED);
            assertThat(leg.targetSessionId()).isEqualTo(DEALER);
            assertThat(leg.participantId()).isEqualTo(DEALER_PARTICIPANT);
            assertThat(leg.accountId()).isEqualTo(6);
            assertThat(leg.tradeId()).isEqualTo(lone.tradeId());
            assertThat(leg.side()).isEqualTo(1 - lone.side());
            assertThat(leg.price()).isEqualTo(lone.price());
            assertThat(leg.quantity()).isEqualTo(lone.quantity());
            assertThat(leg.transactTimeMs()).isEqualTo(lone.transactTimeMs());
        });

        // A second restart finds both legs, and adds nothing.
        int size = journal.all().size();
        engine().recover(journal.readerAfter(0));
        assertThat(journal.all()).hasSize(size);
    }
}
