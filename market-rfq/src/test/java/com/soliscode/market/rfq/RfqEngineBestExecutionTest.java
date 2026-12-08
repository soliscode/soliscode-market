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
import org.junit.jupiter.api.extension.ExtendWith;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventJournal;
import com.soliscode.market.api.RfqEventReader;
import com.soliscode.market.api.RfqRunSettings;

import static com.soliscode.market.rfq.BestExecutionFixture.DEALER_A;
import static com.soliscode.market.rfq.BestExecutionFixture.DEALER_B;
import static com.soliscode.market.rfq.BestExecutionFixture.INSTRUMENT;
import static com.soliscode.market.rfq.BestExecutionFixture.QTY;
import static com.soliscode.market.rfq.BestExecutionFixture.REQUESTER;
import static com.soliscode.market.rfq.BestExecutionFixture.START;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0309 (RQ-9, Feature 011 design "Journaled once, when the RFQ is released"): the engine journals one
/// best-execution record for each RFQ that opened, when it is released; none for a refused request,
/// none without the lease; a partial record for each RFQ a restart ends, and, at start-up, for each RFQ
/// whose end the journal holds with no record after it (the crash rule).
@Tag("unit")
@ExtendWith(RfqReplayExtension.class)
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
        assertThat(event.bestExecution()).isEqualTo(f.records().get(0));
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
    @RfqReplayExtension.NotReplayed("a standby journals nothing: there is no journal to replay against")
    @DisplayName("without the lease nothing is journaled")
    void withoutTheLeaseNothingIsJournaled() {
        f.leaseHeld = false;

        lastRun(f);

        assertThat(f.records()).isEmpty();
        assertThat(f.journal.all()).isEmpty();
    }

    @Test
    @DisplayName("a start under end journals a complete record for each rfq it ends")
    void aStartUnderEndJournalsACompleteRecordForEachRfqItEnds() {
        lastRun(f);
        int lastRunRecords = f.records().size();
        BestExecutionFixture next = f.nextRun();
        next.now.set(START + 60_000L);

        next.start(RfqRunSettings.RESTART_END);

        List<RfqBestExecution> records = f.records();
        assertThat(records).hasSize(lastRunRecords + 1);
        RfqBestExecution r = records.get(records.size() - 1);
        assertThat(r.rfqId()).isEqualTo(3L);
        assertThat(r.incomplete()).isFalse();
        assertThat(r.outcome()).isEqualTo(RfqBestExecutionView.OUTCOME_VENUE_RESTARTED);
        assertThat(r.endText()).isEqualTo(RfqEngine.VENUE_RESTARTED);
        assertThat(r.instrumentId()).isEqualTo(INSTRUMENT);
        assertThat(r.side()).isEqualTo(1);
        assertThat(r.quantity()).isEqualTo(QTY);
        assertThat(r.openTimeMs()).isEqualTo(START + 6_000L);
        assertThat(r.endTimeMs()).isEqualTo(START + 60_000L);
        assertThat(r.timeInCompetitionMs()).isEqualTo(54_000L);
        assertThat(r.dealersAsked()).isEqualTo(3);
        assertThat(r.quotes()).as("the replay rebuilt its quote").hasSize(1);
        assertThat(r.selectionStrategy()).isEqualTo("BEST_PRICE");
    }

    @Test
    @DisplayName("a record lost with the process is written by the start's replay")
    void aRecordLostWithTheProcessIsWrittenByTheStartsReplay() {
        lastRun(f);
        f.requesterPass(3, START + 8_000L);
        List<RfqEvent> whole = List.copyOf(f.journal.all());
        // The process stopped after RFQ 3's end, before its record.
        f.journal.raw().remove(f.journal.raw().size() - 1);

        f.nextRun().start(RfqRunSettings.RESTART_END);

        assertThat(f.journal.all().subList(0, whole.size())).extracting(RfqEvent::eventType)
                .isEqualTo(whole.stream().map(RfqEvent::eventType).toList());
        assertThat(f.records()).extracting(RfqBestExecution::rfqId).containsExactly(1L, 2L, 3L);
        assertThat(f.records()).noneMatch(RfqBestExecution::incomplete);
    }

    @Test
    @RfqReplayExtension.NotReplayed("a standby journals nothing: there is no journal to replay against")
    @DisplayName("a standby journals nothing at its start")
    void aStandbyJournalsNothingAtItsStart() {
        lastRun(f);
        int size = f.journal.all().size();
        BestExecutionFixture next = f.nextRun();
        next.leaseHeld = false;

        next.start(RfqRunSettings.RESTART_END);

        assertThat(f.journal.all()).hasSize(size);
    }

    private static int indexOf(final List<RfqEvent> events, final Predicate<RfqEvent> test) {
        for (int i = 0; i < events.size(); i++) {
            if (test.test(events.get(i))) {
                return i;
            }
        }
        return -1;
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
