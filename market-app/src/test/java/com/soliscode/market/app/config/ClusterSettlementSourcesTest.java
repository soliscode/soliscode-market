/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.time.LocalDate;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.eod.BusinessCalendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0599 (ADR 062, section 2) — settlement's sources on a cluster start their reader once, tell the run once when
/// every shard has caught up, and make a shard whose reader stopped fail the dates it is asked for.
@Tag("unit")
class ClusterSettlementSourcesTest {

    @Test
    @DisplayName("started once, caught up told once, a stopped shard fails its dates, and closed")
    void startedOnceCaughtUpToldOnceAStoppedShardFailsItsDates() throws Exception {
        FakeReading reading = new FakeReading();
        ClusterSettlementSources sources = new ClusterSettlementSources(reading, 2, new BusinessCalendar());
        CountDownLatch told = new CountDownLatch(1);
        AtomicInteger times = new AtomicInteger();
        Runnable caughtUp = () -> {
            times.incrementAndGet();
            told.countDown();
        };

        sources.start(caughtUp);
        sources.start(caughtUp); // a second start changes nothing
        assertThat(reading.starts.get()).isEqualTo(1);
        reading.caughtUp.set(true);
        assertThat(told.await(5, TimeUnit.SECONDS)).isTrue();
        reading.failed = "another log";
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            try {
                sources.shards().get(1).dayEnds().awaitEnd(LocalDate.of(2026, 1, 5), Duration.ZERO);
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
            } catch (final IllegalStateException e) {
                break;
            }
        }
        assertThatThrownBy(() -> sources.shards().get(1).dayEnds().awaitEnd(LocalDate.of(2026, 1, 5),
                Duration.ZERO)).hasMessageContaining("another log");
        assertThat(sources.shards().get(0).dayEnds().awaitEnd(LocalDate.of(2026, 1, 5), Duration.ZERO))
                .as("the other shard reads on").isEqualTo(-1L);
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300)); // two more turns of the watcher
        assertThat(times.get()).as("told once").isEqualTo(1);

        sources.close();
        sources.start(caughtUp);
        assertThat(reading.closed.get()).isTrue();
        assertThat(reading.starts.get()).as("not started again once closed").isEqualTo(1);
    }

    /// A reading whose state the test sets; shard 1 fails when told to.
    private static final class FakeReading implements ClusterSettlementSources.Reading {
        private final AtomicInteger starts = new AtomicInteger();
        private final AtomicBoolean caughtUp = new AtomicBoolean();
        private final AtomicBoolean closed = new AtomicBoolean();
        private volatile @Nullable String failed;

        @Override
        public void start() {
            starts.incrementAndGet();
        }

        @Override
        public boolean caughtUp() {
            return caughtUp.get();
        }

        @Override
        public @Nullable String failure(final int shard) {
            return shard == 1 ? failed : null;
        }

        @Override
        public void close() {
            closed.set(true);
        }
    }
}
