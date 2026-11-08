package com.soliscode.market.transport.inprocess;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionEvent;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventReader;
import com.soliscode.market.transport.codec.sbe.BestExecutionFixtures;
import com.soliscode.market.transport.codec.sbe.RfqEventCodec;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0309 (RQ-9): Topology A's ring holds an immutable copy of a best-execution event, since the
/// engine reuses the event object and its record; every other event as it is.
@Tag("unit")
class InMemoryRfqEventJournalTest {

    @Test
    @DisplayName("a best execution event is kept as a copy unchanged by the engines next record")
    void aBestExecutionEventIsKeptAsACopyUnchangedByTheEnginesNextRecord() {
        InMemoryRfqEventJournal journal = new InMemoryRfqEventJournal(8);
        RfqBestExecution original = BestExecutionFixtures.record(3L, 2, 4, "Expired");
        BestExecutionFixtures.MutableView view = new BestExecutionFixtures.MutableView(original);
        BestExecutionFixtures.ReusedEvent reused = new BestExecutionFixtures.ReusedEvent(view);
        RfqEventReader reader = journal.readerAfter(0L);

        long first = journal.append(reused);
        view.change(4L, "Traded", 1L);
        long second = journal.append(reused);

        assertThat(first).isEqualTo(1L);
        assertThat(second).isEqualTo(2L);
        RfqEvent kept = reader.poll();
        assertThat(kept).isInstanceOf(RfqBestExecutionEvent.class).isNotSameAs(reused);
        assertThat(kept.eventType()).isEqualTo(RfqEvent.BEST_EXECUTION);
        assertThat(kept.schemaVersion()).isZero();
        assertThat(((RfqBestExecutionEvent) kept).record()).isEqualTo(original);
        RfqBestExecution next = ((RfqBestExecutionEvent) reader.poll()).record();
        assertThat(next.rfqId()).isEqualTo(4L);
        assertThat(next.endText()).isEqualTo("Traded");
        assertThat(next.bidPrice(0)).isEqualTo(1L);
    }

    @Test
    @DisplayName("an immutable best execution event and other events are kept as they are")
    void anImmutableBestExecutionEventAndOtherEventsAreKeptAsTheyAre() {
        InMemoryRfqEventJournal journal = new InMemoryRfqEventJournal(8);
        RfqBestExecutionEvent immutable = new RfqBestExecutionEvent(BestExecutionFixtures.record(3L, 1, 1, ""));
        RfqEventCodec.Journaled ended = new RfqEventCodec.Journaled(RfqEvent.RFQ_ENDED, 5, 4, 1L, 0L, 3, 0, 0L, 0L,
                0L, 0L, 0L, 0L, -1, 0L, 6, 0L, "Expired", 0, 0L);
        RfqEventReader reader = journal.readerAfter(0L);

        journal.append(immutable);
        journal.append(ended);

        assertThat(reader.poll()).isSameAs(immutable);
        assertThat(reader.poll()).isSameAs(ended);
    }
}
