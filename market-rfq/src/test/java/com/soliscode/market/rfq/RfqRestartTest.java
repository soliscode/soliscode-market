package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.jctools.queues.MpscArrayQueue;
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
        RfqTradeReporter tradeReporter = new RfqTradeReporter(null,
                new RfqTradeReporter.MutableFillEvent[] {new RfqTradeReporter.MutableFillEvent()}, null);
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
    void everyCommand_isNumberedAndLoggedWithTheVenueTime_beforeItIsApplied_continuingFromTheLog() {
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
    void bothLegsOfATrade_carryOneTradeId_fromTheExecutingCommandsNumber() {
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
    void aRestart_endsEachRfqThatWasOpen_toItsRequesterAndEveryDealerItInvited_andNotOneThatTraded() {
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
    void whatTheRestartEnded_isReportedToAQuoteStatusRequest_onANewSession_andAfterASecondRestart() {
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
    void aSecondRestart_endsNothingMore() {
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
    void whatADisconnectEnded_beforeTheRestart_isStillReportedAfterIt() {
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
    }
}
