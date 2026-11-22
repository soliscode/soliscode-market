/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.marketdata;

import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.fix.ArtioFixView;
import com.soliscode.market.test.fix.FakeFixVenue;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Tag("unit")
class SnapshotShapeWaitTest {

    private static final Duration WAIT = Duration.ofSeconds(2);

    @Test
    void theLastSnapshotOfTheShapeBeforeTheQueueGoesQuietIsReturned() {
        BlockingQueue<FixView> queue = new LinkedBlockingQueue<>();
        FixView oneBid = snapshot("268=1|269=0|270=10|271=5|");
        FixView firstMatch = snapshot("268=2|269=0|270=10|271=5|269=1|270=11|271=5|");
        FixView laterMatch = snapshot("268=2|269=0|270=10|271=7|269=1|270=11|271=7|");
        queue.add(oneBid);
        queue.add(firstMatch);
        queue.add(laterMatch);

        assertThat(SnapshotShapeWait.await(queue, "AAPL", 1, 1, WAIT)).isSameAs(laterMatch);
    }

    @Test
    void aTimeoutListsTheShapesSeen() {
        BlockingQueue<FixView> queue = new LinkedBlockingQueue<>();
        queue.add(snapshot("268=1|269=0|270=10|271=5|"));

        assertThatThrownBy(() -> SnapshotShapeWait.await(queue, "AAPL", 2, 0, Duration.ofMillis(100)))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("No snapshot with 2 bids and 0 asks for symbol=AAPL")
                .hasMessageContaining("observed=1 snapshots")
                .hasMessageContaining("shapes(bids/asks@ms)=[1/0@");
    }

    @Test
    void aTimeoutWithNothingDeliveredSaysSo() {
        assertThatThrownBy(() -> SnapshotShapeWait.await(new LinkedBlockingQueue<>(), "AAPL", 1, 1,
                Duration.ofMillis(50)))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("observed=0 snapshots (NONE delivered");
    }

    @Test
    void anInterruptEndsTheWait() {
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> SnapshotShapeWait.await(new LinkedBlockingQueue<>(), "AAPL", 1, 1, WAIT))
                    .isInstanceOf(AssertionError.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void entriesAreCountedByTypeAcrossTheGroup() {
        FixView view = snapshot("268=3|269=0|270=10|269=0|270=9|269=1|270=11|");

        assertThat(SnapshotShapeWait.countEntries(view, '0')).isEqualTo(2);
        assertThat(SnapshotShapeWait.countEntries(view, '1')).isEqualTo(1);
        assertThat(SnapshotShapeWait.countEntries(view, '2')).isZero();
    }

    @Test
    void aViewNotCapturedAsBytesCountsItsOneEntry() {
        FixView view = mock(FixView.class);
        when(view.isSetField(FixTags.MD_ENTRY_TYPE)).thenReturn(true);
        when(view.getChar(FixTags.MD_ENTRY_TYPE)).thenReturn('1');

        assertThat(SnapshotShapeWait.countEntries(view, '1')).isEqualTo(1);
        assertThat(SnapshotShapeWait.countEntries(view, '0')).isZero();
        assertThat(SnapshotShapeWait.countEntries(mock(FixView.class), '1')).isZero();
    }

    static FixView snapshot(final String entries) {
        return new ArtioFixView(FakeFixVenue.frame("35=W|34=2|262=R1|55=AAPL|" + entries));
    }
}
