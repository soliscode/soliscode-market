package com.soliscode.market.sequencer;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class EmbeddedSequencerTest {

    @Test
    void should_startAtOne_when_firstSequenceCalled() {
        EmbeddedSequencer seq = new EmbeddedSequencer();
        assertThat(seq.sequence()).isEqualTo(1L);
    }

    @Test
    void should_incrementMonotonically_when_sequenceCalledMultipleTimes() {
        EmbeddedSequencer seq = new EmbeddedSequencer();
        long prev = seq.sequence();
        for (int i = 0; i < 100; i++) {
            long next = seq.sequence();
            assertThat(next).isGreaterThan(prev);
            prev = next;
        }
    }

    @Test
    void should_returnLastAssigned_after_sequence() {
        EmbeddedSequencer seq = new EmbeddedSequencer();
        seq.sequence();
        seq.sequence();
        long last = seq.sequence();
        assertThat(seq.lastAssigned()).isEqualTo(last);
    }

    @Test
    void should_produceUniqueSequences_under_concurrentAccess() throws InterruptedException {
        EmbeddedSequencer seq = new EmbeddedSequencer();
        int threads = 8;
        int callsPerThread = 1000;
        Set<Long> results = Collections.synchronizedSet(new HashSet<>());

        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch latch = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        for (int i = 0; i < threads; i++) {
            executor.submit(() -> {
                try {
                    latch.await();
                    for (int j = 0; j < callsPerThread; j++) {
                        results.add(seq.sequence());
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        latch.countDown();
        done.await();
        executor.shutdown();

        // All sequence numbers should be unique
        assertThat(results).hasSize(threads * callsPerThread);
    }

    @Test
    void should_startFromZeroLastAssigned_before_firstCall() {
        EmbeddedSequencer seq = new EmbeddedSequencer();
        assertThat(seq.lastAssigned()).isEqualTo(0L);
    }

    // SEQ-AC-14: no gaps under concurrent access
    @Test
    void should_returnNoGaps_when_calledConcurrently() throws InterruptedException {
        EmbeddedSequencer seq = new EmbeddedSequencer();
        int threads = 100;
        Set<Long> results = Collections.synchronizedSet(new HashSet<>());

        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch latch = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        for (int i = 0; i < threads; i++) {
            executor.submit(() -> {
                try {
                    latch.await();
                    results.add(seq.sequence());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        latch.countDown();
        done.await();
        executor.shutdown();

        // All values should be unique and form range [1, 100]
        assertThat(results).hasSize(threads);
        for (long i = 1; i <= threads; i++) {
            assertThat(results).contains(i);
        }
    }

    // SEQ-AC-14: thread safety under high contention
    @Test
    void should_beThreadSafe_when_multipleThreadsCallSequenceConcurrently() throws InterruptedException {
        EmbeddedSequencer seq = new EmbeddedSequencer();
        int threadCount = 4;
        int callsPerThread = 500;
        Set<Long> results = Collections.synchronizedSet(new HashSet<>());

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch latch = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threadCount);

        for (int i = 0; i < threadCount; i++) {
            executor.submit(() -> {
                try {
                    latch.await();
                    for (int j = 0; j < callsPerThread; j++) {
                        results.add(seq.sequence());
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        latch.countDown();
        done.await();
        executor.shutdown();

        int total = threadCount * callsPerThread;
        assertThat(results).hasSize(total);
        // All values should be in range [1, total]
        assertThat(results.stream().mapToLong(Long::longValue).max().orElse(0)).isEqualTo(total);
        assertThat(results.stream().mapToLong(Long::longValue).min().orElse(0)).isEqualTo(1);
    }

    @Test
    void should_reflectLastAssignedAfterSequenceCalls() {
        EmbeddedSequencer seq = new EmbeddedSequencer();
        seq.sequence();
        seq.sequence();
        seq.sequence();
        assertThat(seq.lastAssigned()).isEqualTo(3L);
    }
}
