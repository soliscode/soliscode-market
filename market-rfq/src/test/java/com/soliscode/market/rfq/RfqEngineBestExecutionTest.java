/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqCommandLog;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventJournal;
import com.soliscode.market.api.RfqEventReader;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;

import static com.soliscode.market.rfq.BestExecutionFixture.DEALER_A;
import static com.soliscode.market.rfq.BestExecutionFixture.DEALER_B;
import static com.soliscode.market.rfq.BestExecutionFixture.INSTRUMENT;
import static com.soliscode.market.rfq.BestExecutionFixture.QTY;
import static com.soliscode.market.rfq.BestExecutionFixture.REQUESTER;
import static com.soliscode.market.rfq.BestExecutionFixture.REQUESTER_PARTICIPANT;
import static com.soliscode.market.rfq.BestExecutionFixture.START;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0309 (RQ-9, Feature 011 design "Journaled once, when the RFQ is released"): the engine journals one
/// best-execution record for each RFQ that opened, when it is released; none for a refused request,
/// none without the lease; a partial record for each RFQ a restart ends, and, at start-up, for each RFQ
/// whose end the journal holds with no record after it (the crash rule).
@Tag("unit")
class RfqEngineBestExecutionTest {

    private final BestExecutionFixture f = new BestExecutionFixture();

    /// The last run: RFQ 1 traded, RFQ 2 passed, RFQ 3 left open with a quote.
    private void lastRun(final BestExecutionFixture run) {
        run.engine();
        run.request(1, 0, START);
        run.quote(1, DEALER_A, 11, 99_000L, 100_000L, START + 1_000L);
        run.accept(1, 11, START + 2_000L);
        run.request(2, 0, START + 3_000L);
        run.quote(2, DEALER_B, 21, 99_000L, 100_000L, START + 4_000L);
        run.requesterPass(2, START + 5_000L);
        run.request(3, 1 /* sell */, START + 6_000L);
        run.quote(3, DEALER_A, 31, 99_000L, 0L, START + 7_000L);
    }

    @Test
    @DisplayName("one record per released rfq journal only with the rfqs ids and its end")
    void oneRecordPerReleasedRfqJournalOnlyWithTheRfqsIdsAndItsEnd() {
        CountingJournal raw = new CountingJournal();
        RfqEventPublisher publisher = new RfqEventPublisher(raw, f.lease);

        lastRun(f);

        assertThat(f.records()).extracting(RfqBestExecution::rfqId).containsExactly(1L, 2L);
        assertThat(f.records()).extracting(RfqBestExecution::outcome)
                .containsExactly(RfqBestExecutionView.OUTCOME_TRADED, RfqBestExecutionView.OUTCOME_CANCELLED);
        // Each record follows its RFQ's end, in the same command.
        List<RfqEvent> all = f.journal.all();
        int record = indexOf(all, e -> e.eventType() == RfqEvent.BEST_EXECUTION && e.rfqId() == 2L);
        int end = indexOf(all, e -> e.eventType() == RfqEvent.RFQ_ENDED && e.rfqId() == 2L);
        assertThat(record).isGreaterThan(end);

        // The event itself: no target, no participant, the record's RFQ, instrument and end.
        publisher.publishBestExecution(f.records().get(0));
        assertThat(raw.last).isNotNull();
        RfqEvent event = raw.last;
        assertThat(event.eventType()).isEqualTo(RfqEvent.BEST_EXECUTION);
        assertThat(event.targetSessionId()).isZero();
        assertThat(event.participantId()).isZero();
        assertThat(event.rfqId()).isEqualTo(1L);
        assertThat(event.instrumentId()).isEqualTo(INSTRUMENT);
        assertThat(event.transactTimeMs()).isEqualTo(START + 2_000L);
        assertThat(event.bestExecution()).isSameAs(f.records().get(0));
    }

    @Test
    @DisplayName("the request accepted carries the open time")
    void theRequestAcceptedCarriesTheOpenTime() {
        f.engine();
        f.request(1, 0, START + 42L);

        RfqEvent accepted = f.journal.all().get(indexOf(f.journal.all(),
                e -> e.eventType() == RfqEvent.REQUEST_ACCEPTED));
        assertThat(accepted.transactTimeMs()).isEqualTo(START + 42L);
    }

    @Test
    @DisplayName("a refused request has no record")
    void aRefusedRequestHasNoRecord() {
        f.engine();
        f.now.set(START);
        // No dealer may answer an instrument without dealers: refused by the processor, then released.
        RfqEngineTestSupport.TestRfqCommand c = RfqEngineTestSupport.TestRfqCommand.quoteRequest(1, REQUESTER, 999,
                0, QTY);
        f.engine.onCommand(c);

        assertThat(f.journal.all()).anyMatch(e -> e.eventType() == RfqEvent.REQUEST_REJECTED);
        assertThat(f.records()).isEmpty();
        // The processor is clean for the next RFQ.
        f.request(2, 0, START + 1_000L);
        f.requesterPass(2, START + 2_000L);
        assertThat(f.records()).extracting(RfqBestExecution::rfqId).containsExactly(2L);
    }

    @Test
    @DisplayName("without the lease nothing is journaled")
    void withoutTheLeaseNothingIsJournaled() {
        f.leaseHeld = false;

        lastRun(f);

        assertThat(f.records()).isEmpty();
        assertThat(f.journal.all()).isEmpty();
    }

    @Test
    @DisplayName("a restart journals a partial record for each rfq it ends")
    void aRestartJournalsAPartialRecordForEachRfqItEnds() {
        lastRun(f);
        int lastRunRecords = f.records().size();
        BestExecutionFixture next = new BestExecutionFixture(f.journal);
        next.bareEngine(new BestPriceStrategy(), false, 0);
        next.engine.recover(f.journal.readerAfter(0));
        next.now.set(START + 60_000L);

        next.engine.restart();

        List<RfqBestExecution> records = f.records();
        assertThat(records).hasSize(lastRunRecords + 1);
        RfqBestExecution r = records.get(records.size() - 1);
        assertThat(r.rfqId()).isEqualTo(3L);
        assertThat(r.incomplete()).isTrue();
        assertThat(r.outcome()).isEqualTo(RfqBestExecutionView.OUTCOME_VENUE_RESTARTED);
        assertThat(r.endText()).isEqualTo(RfqEngine.VENUE_RESTARTED);
        assertThat(r.instrumentId()).isEqualTo(INSTRUMENT);
        assertThat(r.side()).isEqualTo(1);
        assertThat(r.quantity()).isEqualTo(QTY);
        assertThat(r.requesterParticipantId()).isEqualTo(REQUESTER_PARTICIPANT);
        assertThat(r.openTimeMs()).isEqualTo(START + 6_000L);
        assertThat(r.endTimeMs()).isEqualTo(START + 60_000L);
        assertThat(r.timeInCompetitionMs()).isEqualTo(54_000L);
        assertThat(r.dealersAsked()).isEqualTo(3);
        assertThat(r.dealers()).extracting(RfqBestExecution.Dealer::participantId).containsExactly(21, 22, 23);
        assertThat(r.quotes()).isEmpty();
        assertThat(r.selectionStrategy()).isEqualTo("BEST_PRICE");
    }

    @Test
    @DisplayName("a restarted rfq opened before this release has no open time and no time in competition")
    void aRestartedRfqOpenedBeforeThisReleaseHasNoOpenTimeAndNoTimeInCompetition() {
        lastRun(f);
        ListRfqEventJournal old = rewritten(f.journal, 0, e -> false, true);
        BestExecutionFixture next = new BestExecutionFixture(old);
        next.bareEngine(new BestPriceStrategy(), false, 0);
        next.engine.recover(old.readerAfter(0));
        next.now.set(START + 60_000L);

        next.engine.restart();

        RfqBestExecution r = next.records().get(next.records().size() - 1);
        assertThat(r.rfqId()).isEqualTo(3L);
        assertThat(r.openTimeMs()).isZero();
        assertThat(r.timeInCompetitionMs()).isZero();
    }

    @Test
    @DisplayName("the crash rule journals a partial record for each end with no record after it before any command")
    void theCrashRuleJournalsAPartialRecordForEachEndWithNoRecordAfterItBeforeAnyCommand() {
        lastRun(f);
        // A crash after RFQ 1's and RFQ 2's ends lost their records: the journal holds neither.
        ListRfqEventJournal crashed = rewritten(f.journal, RfqEngine.BEST_EXECUTION_SCHEMA_VERSION,
                e -> e.eventType() == RfqEvent.BEST_EXECUTION, false);
        int size = crashed.all().size();
        BestExecutionFixture next = new BestExecutionFixture(crashed);
        next.bareEngine(new BestPriceStrategy(), false, 0);
        next.engine.setCommandLog(new LastTime(START + 9_000L));

        long tail = next.engine.recover(crashed.readerAfter(0));

        assertThat(tail).isEqualTo(size);
        List<RfqBestExecution> records = next.records();
        assertThat(records).extracting(RfqBestExecution::rfqId).containsExactly(1L, 2L);
        assertThat(records).allMatch(RfqBestExecution::incomplete);
        assertThat(records).allMatch(r -> r.endTimeMs() == START + 9_000L);
        RfqBestExecution traded = records.get(0);
        assertThat(traded.outcome()).isEqualTo(RfqBestExecutionView.OUTCOME_TRADED);
        assertThat(traded.tradeId()).isNotZero();
        assertThat(traded.executedQuoteId()).isEqualTo(11L);
        assertThat(traded.tradePrice()).isEqualTo(100_000L);
        assertThat(traded.tradeQuantity()).isEqualTo(QTY);
        assertThat(traded.tradeSide()).as("T-0312: from the requester's fill").isEqualTo(
                RfqBestExecutionView.TRADE_SIDE_BUY);
        assertThat(traded.openTimeMs()).isEqualTo(START);
        assertThat(traded.timeInCompetitionMs()).isEqualTo(9_000L);
        assertThat(traded.requesterParticipantId()).isEqualTo(REQUESTER_PARTICIPANT);
        assertThat(traded.instrumentId()).isEqualTo(INSTRUMENT);
        RfqBestExecution passed = records.get(1);
        assertThat(passed.outcome()).isEqualTo(RfqBestExecutionView.OUTCOME_CANCELLED);
        assertThat(passed.endText()).isEqualTo("The requester passed");
        assertThat(passed.tradeId()).isZero();
        assertThat(passed.tradeSide()).isEqualTo(RfqBestExecutionView.TRADE_SIDE_NONE);

        // RFQ 3, open, is the restart's to end, with its own partial record.
        next.now.set(START + 10_000L);
        next.engine.restart();
        assertThat(next.records()).extracting(RfqBestExecution::rfqId).containsExactly(1L, 2L, 3L);
    }

    @Test
    @DisplayName("the crash rule's partial record of a two-way request takes the side traded from the requester's "
            + "fill")
    void theCrashRulesPartialRecordOfATwoWayRequestTakesTheSideFromTheRequestersFill() {
        f.engine();
        f.request(1, 2 /* two-way */, START);
        f.quote(1, DEALER_A, 11, 99_000L, 100_000L, START + 1_000L);
        f.accept(1, 11, START + 2_000L, RfqCommand.RESPONSE_SIDE_SELL);
        ListRfqEventJournal crashed = rewritten(f.journal, RfqEngine.BEST_EXECUTION_SCHEMA_VERSION,
                e -> e.eventType() == RfqEvent.BEST_EXECUTION, false);
        BestExecutionFixture next = new BestExecutionFixture(crashed);
        next.bareEngine(new BestPriceStrategy(), false, 0);
        next.engine.setCommandLog(new LastTime(START + 9_000L));

        next.engine.recover(crashed.readerAfter(0));

        assertThat(next.records()).singleElement().satisfies(r -> {
            assertThat(r.side()).isEqualTo(2);
            assertThat(r.tradeSide()).isEqualTo(RfqBestExecutionView.TRADE_SIDE_SELL);
            assertThat(r.tradePrice()).isEqualTo(99_000L);
        });
    }

    @Test
    @DisplayName("the crash rule counts no end written before version 11 nor an end whose record follows")
    void theCrashRuleCountsNoEndWrittenBeforeVersion11NorAnEndWhoseRecordFollows() {
        lastRun(f);
        ListRfqEventJournal older = rewritten(f.journal, RfqEngine.BEST_EXECUTION_SCHEMA_VERSION - 1,
                e -> e.eventType() == RfqEvent.BEST_EXECUTION, false);
        BestExecutionFixture next = new BestExecutionFixture(older);
        next.bareEngine(new BestPriceStrategy(), false, 0);
        next.engine.recover(older.readerAfter(0));
        assertThat(next.records()).isEmpty();

        ListRfqEventJournal recorded = rewritten(f.journal, RfqEngine.BEST_EXECUTION_SCHEMA_VERSION, e -> false,
                false);
        int records = (int) recorded.all().stream().filter(e -> e.eventType() == RfqEvent.BEST_EXECUTION).count();
        BestExecutionFixture again = new BestExecutionFixture(recorded);
        again.bareEngine(new BestPriceStrategy(), false, 0);
        again.engine.recover(recorded.readerAfter(0));
        assertThat(again.records()).hasSize(records);
    }

    @Test
    @DisplayName("a standby journals no partial record")
    void aStandbyJournalsNoPartialRecord() {
        lastRun(f);
        ListRfqEventJournal crashed = rewritten(f.journal, RfqEngine.BEST_EXECUTION_SCHEMA_VERSION,
                e -> e.eventType() == RfqEvent.BEST_EXECUTION, false);
        BestExecutionFixture next = new BestExecutionFixture(crashed);
        next.leaseHeld = false;
        next.bareEngine(new BestPriceStrategy(), false, 0);

        next.engine.recover(crashed.readerAfter(0));
        next.engine.restart();

        assertThat(next.records()).isEmpty();
    }

    private static int indexOf(final List<RfqEvent> events, final Predicate<RfqEvent> test) {
        for (int i = 0; i < events.size(); i++) {
            if (test.test(events.get(i))) {
                return i;
            }
        }
        return -1;
    }

    /// A copy of the journal, each event read back as written under `version`, those `drop` names left
    /// out; `noOpenTime` gives each REQUEST_ACCEPTED no open time, as an entry from before T-0309.
    private static ListRfqEventJournal rewritten(final ListRfqEventJournal from, final int version,
                                                 final Predicate<RfqEvent> drop, final boolean noOpenTime) {
        ListRfqEventJournal to = new ListRfqEventJournal();
        for (final RfqEvent e : from.all()) {
            if (!drop.test(e)) {
                to.all().add(new Rewritten(e, version, noOpenTime && e.eventType() == RfqEvent.REQUEST_ACCEPTED));
            }
        }
        return to;
    }

    /// An event as a durable journal reads it back: its schema version, and, for an older entry, no open
    /// time.
    private record Rewritten(RfqEvent e, int version, boolean noTime) implements RfqEvent {
        @Override public int eventType() { return e.eventType(); }
        @Override public int targetSessionId() { return e.targetSessionId(); }
        @Override public int status() { return e.status(); }
        @Override public long rfqId() { return e.rfqId(); }
        @Override public long quoteId() { return e.quoteId(); }
        @Override public int instrumentId() { return e.instrumentId(); }
        @Override public int side() { return e.side(); }
        @Override public long price() { return e.price(); }
        @Override public long quantity() { return e.quantity(); }
        @Override public long offerPrice() { return e.offerPrice(); }
        @Override public long bidSize() { return e.bidSize(); }
        @Override public long offerSize() { return e.offerSize(); }
        @Override public long expireTimeMs() { return e.expireTimeMs(); }
        @Override public int quoteType() { return e.quoteType(); }
        @Override public String text() { return e.text(); }
        @Override public long requestRef() { return e.requestRef(); }
        @Override public int participantId() { return e.participantId(); }
        @Override public long tradeId() { return e.tradeId(); }
        @Override public int accountId() { return e.accountId(); }
        @Override public long transactTimeMs() { return noTime ? 0L : e.transactTimeMs(); }
        @Override public @Nullable RfqBestExecutionView bestExecution() { return e.bestExecution(); }
        @Override public int schemaVersion() { return version; }
    }

    /// A command log that keeps nothing but the last command's time.
    private record LastTime(long timeMs) implements RfqCommandLog {
        @Override public void append(final long seqNo, final long timestampMs, final RfqCommand command) { }
        @Override public long lastSeqNo() { return 100L; }
        @Override public long lastTimestampMs() { return timeMs; }
    }

    /// A journal that keeps only the last event appended, as appended.
    private static final class CountingJournal implements RfqEventJournal {
        private @Nullable RfqEvent last;
        private final List<RfqEvent> none = new ArrayList<>();

        @Override
        public long append(final RfqEvent event) {
            last = event;
            return 1L;
        }

        @Override
        public RfqEventReader readerAfter(final long position) {
            return new ListRfqEventJournal().readerAfter(none.size());
        }
    }
}
