package com.soliscode.market.session;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// AC-RL-10, AC-RL-11, AC-RL-12: firm-level aggregate token bucket.
@Tag("unit")
class FirmTokenBucketTest {

    @Test
    @DisplayName("should consume tokens when sufficient tokens available")
    void shouldConsumeTokensWhenSufficientTokensAvailable() {
        FirmTokenBucket bucket = new FirmTokenBucket(100.0, 0.0);
        assertThat(bucket.tryConsume(10.0)).isTrue();
    }

    @Test
    @DisplayName("should reject consume when exhausted")
    void shouldRejectConsumeWhenExhausted() {
        FirmTokenBucket bucket = new FirmTokenBucket(10.0, 0.0);
        bucket.tryConsume(10.0);
        assertThat(bucket.tryConsume(1.0)).isFalse();
    }

    @Test
    @DisplayName("should refund tokens when refund called")
    void shouldRefundTokensWhenRefundCalled() {
        FirmTokenBucket bucket = new FirmTokenBucket(100.0, 0.0);
        bucket.tryConsume(50.0);
        bucket.refund(50.0);
        // Should be able to consume full capacity again
        assertThat(bucket.tryConsume(100.0)).isTrue();
    }

    @Test
    @DisplayName("should allow concurrent consumptions safely")
    void shouldAllowConcurrentConsumptionsSafely() throws Exception {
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
                } catch (final Exception e) {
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
    @DisplayName("should consume shared across multiple sessions")
    void shouldConsumeSharedAcrossMultipleSessions() {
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
    @DisplayName("should not leak tokens on refund above capacity")
    void shouldNotLeakTokensOnRefundAboveCapacity() {
        FirmTokenBucket bucket = new FirmTokenBucket(100.0, 0.0);
        bucket.refund(1000.0);
        // Should still only consume up to 100
        assertThat(bucket.tryConsume(101.0)).isFalse();
        assertThat(bucket.tryConsume(100.0)).isTrue();
    }

    @Test
    @DisplayName("should maintain correct token count under concurrent load")
    void shouldMaintainCorrectTokenCountUnderConcurrentLoad() throws Exception {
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
                } catch (final Exception e) {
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
    @DisplayName("should start full after construction")
    void shouldStartFullAfterConstruction() {
        FirmTokenBucket bucket = new FirmTokenBucket(50.0, 0.0);
        assertThat(bucket.tryConsume(50.0)).isTrue();
        assertThat(bucket.tryConsume(1.0)).isFalse();
    }
}
