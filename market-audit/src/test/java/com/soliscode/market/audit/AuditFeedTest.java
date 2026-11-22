/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0307 (ADR 049): the pollers' feed keeps executions in order, never waits, and drops and counts
/// when full; several producers lose nothing that fits.
@Tag("unit")
class AuditFeedTest {

    @Test
    @DisplayName("executions and rfq legs are read in order and other events are not kept")
    void executionsAndRfqLegsAreReadInOrderAndOtherEventsAreNotKept() {
        AuditFeed feed = new AuditFeed(1024, TradeDateFunction.UTC);
        feed.offerMatching(AuditFixtures.fill(2, 55L, 100L, 4, 1, 1L, 10L));
        feed.offerMatching(AuditFixtures.fill(0, 0L, 100L, 4, 1, 0L, 0L));
        feed.offerRfq(AuditFixtures.leg(77L, 3L, 5, 0, 2L, 20L));

        List<AuditRecord> read = new ArrayList<>();
        assertThat(feed.poll(read, 10)).isEqualTo(2);

        assertThat(AuditFixtures.trades(read)).extracting(TradeRecord::mechanismName)
                .containsExactly("ORDER_BOOK", "RFQ");
        assertThat(AuditFixtures.trades(read)).extracting(TradeRecord::tradeId).containsExactly(55L, 77L);
        assertThat(read.get(1).source()).isEqualTo(TradeRecord.SOURCE_RFQ);
        assertThat(feed.poll(read, 10)).isZero();
    }

    @Test
    @DisplayName("a full feed drops and counts and takes more once read")
    void aFullFeedDropsAndCountsAndTakesMoreOnceRead() {
        AuditFeed feed = new AuditFeed(1024, TradeDateFunction.UTC);
        for (int i = 0; i < 1024; i++) {
            assertThat(feed.offerRfq(AuditFixtures.leg(i, 1L, 0, 0, 1L, 1L))).isTrue();
        }

        assertThat(feed.offerRfq(AuditFixtures.leg(9_999L, 1L, 0, 0, 1L, 1L))).isFalse();
        assertThat(feed.dropped()).isEqualTo(1L);
        List<AuditRecord> read = new ArrayList<>();
        feed.poll(read, 1);
        assertThat(feed.offerRfq(AuditFixtures.leg(10_000L, 1L, 0, 0, 1L, 1L))).isTrue();
    }

    @Test
    @DisplayName("several producers lose nothing that fits")
    void severalProducersLoseNothingThatFits() throws InterruptedException {
        AuditFeed feed = new AuditFeed(1 << 16, TradeDateFunction.UTC);
        int producers = 4;
        int each = 10_000;
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int p = 0; p < producers; p++) {
            final int base = p * each;
            Thread t = new Thread(() -> {
                try {
                    start.await();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < each; i++) {
                    feed.offerRfq(AuditFixtures.leg(base + i, 1L, 0, 0, 1L, 1L));
                }
            });
            t.start();
            threads.add(t);
        }
        start.countDown();
        Set<Long> seen = new HashSet<>();
        List<AuditRecord> read = new ArrayList<>();
        while (seen.size() < producers * each) {
            read.clear();
            feed.poll(read, 512);
            AuditFixtures.trades(read).forEach(r -> seen.add(r.tradeId()));
        }
        for (final Thread t : threads) {
            t.join();
        }

        assertThat(seen).hasSize(producers * each);
        assertThat(feed.dropped()).isZero();
    }

    @Test
    @DisplayName("a capacity that is not a power of two is refused")
    void aCapacityThatIsNotAPowerOfTwoIsRefused() {
        assertThatThrownBy(() -> new AuditFeed(1000, TradeDateFunction.UTC))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
