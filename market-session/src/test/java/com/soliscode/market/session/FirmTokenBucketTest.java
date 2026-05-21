package com.soliscode.market.session;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// AC-RL-10, AC-RL-11, AC-RL-12: firm-level aggregate token bucket.
@Tag("unit")
class FirmTokenBucketTest {

    @Test
    void should_consumeTokens_whenSufficientTokensAvailable() {
        FirmTokenBucket bucket = new FirmTokenBucket(100.0, 0.0);
        assertThat(bucket.tryConsume(10.0)).isTrue();
    }

    @Test
    void should_rejectConsume_whenExhausted() {
        FirmTokenBucket bucket = new FirmTokenBucket(10.0, 0.0);
        bucket.tryConsume(10.0);
        assertThat(bucket.tryConsume(1.0)).isFalse();
    }

    @Test
    void should_refundTokens_whenRefundCalled() {
        FirmTokenBucket bucket = new FirmTokenBucket(100.0, 0.0);
        bucket.tryConsume(50.0);
        bucket.refund(50.0);
        // Should be able to consume full capacity again
        assertThat(bucket.tryConsume(100.0)).isTrue();
    }

    @Test
    void should_allowConcurrentConsumptions_safely() throws Exception {
        // Capacity = 3; 4 threads each try to consume 1
        FirmTokenBucket bucket = new FirmTokenBucket(3.0, 0.0);
        int threadCount = 4;
        CyclicBarrier barrier = new CyclicBarrier(threadCount);
        CountDownLatch done = new CountDownLatch(threadCount);
        AtomicInteger successCount = new AtomicInteger(0);

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        for (int i = 0; i < threadCount; i++) {
            executor.submit(() -> {
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                    if (bucket.tryConsume(1.0)) {
                        successCount.incrementAndGet();
                    }
                } catch (Exception e) {
                    // ignore
                } finally {
                    done.countDown();
                }
            });
        }
        done.await(10, TimeUnit.SECONDS);
        executor.shutdown();

        assertThat(successCount.get()).isEqualTo(3);
    }

    @Test
    void should_consumeShared_acrossMultipleSessions() {
        FirmTokenBucket bucket = new FirmTokenBucket(8.0, 0.0);
        // Session 1 consumes 5
        for (int i = 0; i < 5; i++) {
            assertThat(bucket.tryConsume(1.0)).isTrue();
        }
        // Session 2 consumes 3 more (total = 8 = capacity)
        for (int i = 0; i < 3; i++) {
            assertThat(bucket.tryConsume(1.0)).isTrue();
        }
        // Next call should fail
        assertThat(bucket.tryConsume(1.0)).isFalse();
    }

    @Test
    void should_notLeakTokens_onRefundAboveCapacity() {
        FirmTokenBucket bucket = new FirmTokenBucket(100.0, 0.0);
        bucket.refund(1000.0);
        // Should still only consume up to 100
        assertThat(bucket.tryConsume(101.0)).isFalse();
        assertThat(bucket.tryConsume(100.0)).isTrue();
    }

    @Test
    void should_maintainCorrectTokenCount_underConcurrentLoad() throws Exception {
        // 10 threads each consume and then refund 1 token
        FirmTokenBucket bucket = new FirmTokenBucket(100.0, 0.0);
        int threadCount = 10;
        CyclicBarrier barrier = new CyclicBarrier(threadCount);
        CountDownLatch done = new CountDownLatch(threadCount);

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        for (int i = 0; i < threadCount; i++) {
            executor.submit(() -> {
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                    for (int j = 0; j < 100; j++) {
                        if (bucket.tryConsume(1.0)) {
                            bucket.refund(1.0);
                        }
                    }
                } catch (Exception e) {
                    // ignore
                } finally {
                    done.countDown();
                }
            });
        }
        done.await(10, TimeUnit.SECONDS);
        executor.shutdown();

        // After all consumes and refunds, we should be able to consume full capacity
        assertThat(bucket.tryConsume(100.0)).isTrue();
    }

    @Test
    void should_startFull_afterConstruction() {
        FirmTokenBucket bucket = new FirmTokenBucket(50.0, 0.0);
        assertThat(bucket.tryConsume(50.0)).isTrue();
        assertThat(bucket.tryConsume(1.0)).isFalse();
    }
}
