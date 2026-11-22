/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.lang.management.ManagementFactory;
import java.util.Map;
import java.util.function.IntUnaryOperator;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.QuoteSelectionStrategy;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventJournal;
import com.soliscode.market.api.RfqEventReader;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.AlwaysHeldLeaseManager;
import com.soliscode.market.rfq.RfqEngineTestSupport.NoopTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceAndSizeStrategy;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;
import com.soliscode.market.rfq.strategy.WeightedStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0309 (constitution N-10, Feature 011 design "Tests"): completing an RFQ's best-execution record
/// (`finishBestExecution`: the ranks, the strategy's ranking, the cover, the counts) and journaling it
/// (`publishBestExecution`) allocate nothing on the RFQ consumer, under each strategy, with more quotes
/// than TimSort sorts without its scratch array. Measured with the thread's allocated bytes, after a
/// warm-up, against a journal that only counts.
@Tag("unit")
class BestExecutionAllocationTest {

    private static final int DEALERS = 40;
    private static final int INSTRUMENT = 100;
    private static final long START = 1_800_000_000_000L;
    private static final int WARM_UP = 20_000;
    private static final int MEASURED = 5_000;
    private static final IntUnaryOperator PARTICIPANT_OF = dealer -> dealer & 0xFFFF;

    private final VenueClock clock = new VenueClock() {
        @Override public long millis() { return START; }
        @Override public double rate() { return 1.0d; }
        @Override public void onAdjust(final Runnable listener) { }
    };
    private final CountingJournal journal = new CountingJournal();
    private final RfqEventPublisher publisher = new RfqEventPublisher(journal, new AlwaysHeldLeaseManager());

    /// A two-way RFQ under the MINIMUM policy, quoted by every dealer (prices from a few values, so many
    /// tie), then passed by the requester: ended, its quotes intact.
    private RfqProcessor endedRfq() {
        int[] dealers = new int[DEALERS];
        for (int i = 0; i < DEALERS; i++) {
            dealers[i] = 0x10000001 + i;
        }
        RfqProcessor processor = new RfqProcessor(DEALERS, new QuoteTypeEnforcer(false, 1));
        QuoteWindowManager window = new QuoteWindowManager(new TimerWindowStrategy(60, null, clock),
                new RfqTimerCommandPublisher(new NoopTransport()), 120L, clock);
        processor.configure(false, false, 2 /* MINIMUM */);
        publisher.beginCommand(1L, START);
        TestRfqCommand request = TestRfqCommand.quoteRequest(1L, 1, INSTRUMENT, 2 /* two-way */, 100L);
        processor.open(request, new DealerRouter(Map.of(INSTRUMENT, dealers), new int[0]), d -> true, dealers,
                DealerPolicy.OPEN, window, publisher);
        for (int i = 0; i < DEALERS; i++) {
            publisher.beginCommand(2L + i, START + i);
            TestRfqCommand quote = TestRfqCommand.quote(1L, dealers[i], 100L + i, 99_000L + (i % 4) * 10L,
                    100_000L + (i % 3) * 10L, 50L + (i % 5) * 20L, 1);
            assertThat(processor.onQuote(quote, window, publisher, true, 2)).isTrue();
        }
        publisher.beginCommand(100L, START + 1_000L);
        processor.onRequesterPass(publisher);
        assertThat(processor.isTerminal()).isTrue();
        return processor;
    }

    private void finishAndJournal(final RfqProcessor processor, final QuoteSelector selector) {
        processor.finishBestExecution(selector, PARTICIPANT_OF, START + 1_000L);
        publisher.publishBestExecution(processor.bestExecution());
    }

    private void assertAllocatesNothing(final QuoteSelectionStrategy strategy) {
        RfqProcessor processor = endedRfq();
        QuoteSelector selector = new QuoteSelector(strategy);
        for (int i = 0; i < WARM_UP; i++) {
            finishAndJournal(processor, selector);
        }
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long appended = journal.appended;
        long before = threads.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < MEASURED; i++) {
            finishAndJournal(processor, selector);
        }
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;

        assertThat(allocated).as("bytes allocated finishing and journaling %d records", MEASURED).isZero();
        assertThat(journal.appended - appended).isEqualTo(MEASURED);
        assertThat(journal.last).isNotNull();
        RfqEvent last = journal.last;
        assertThat(last.eventType()).isEqualTo(RfqEvent.BEST_EXECUTION);
        assertThat(processor.bestExecution().quoteCount()).isEqualTo(DEALERS);
        assertThat(processor.bestExecution().strategyRank(0)).isPositive();
        assertThat(processor.bestExecution().offerRank(0)).isPositive();
    }

    @Test
    @DisplayName("best price finishing and journaling a record allocates nothing")
    void bestPriceFinishingAndJournalingARecordAllocatesNothing() {
        assertAllocatesNothing(new BestPriceStrategy());
    }

    @Test
    @DisplayName("best price and size finishing and journaling a record allocates nothing")
    void bestPriceAndSizeFinishingAndJournalingARecordAllocatesNothing() {
        assertAllocatesNothing(new BestPriceAndSizeStrategy());
    }

    @Test
    @DisplayName("weighted finishing and journaling a record allocates nothing")
    void weightedFinishingAndJournalingARecordAllocatesNothing() {
        assertAllocatesNothing(new WeightedStrategy(0.7, 0.3));
    }

    /// A journal that only counts what is appended, and keeps the last event.
    private static final class CountingJournal implements RfqEventJournal {
        private long appended;
        private @Nullable RfqEvent last;

        @Override
        public long append(final RfqEvent event) {
            last = event;
            return ++appended;
        }

        @Override
        public RfqEventReader readerAfter(final long position) {
            return new ListRfqEventJournal().readerAfter(0L);
        }
    }
}
