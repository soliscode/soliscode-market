/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.cluster.ClusterSessionTransport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0269 (ADR 043) — an order-entry spare's poller follows its active's journal, then takes over:
/// events past what the active reported wait; after the takeover, those between the end of the
/// active's journal and the fence are possible resends, and later ones are not.
@Tag("unit")
final class FollowingRoutingTest {

    @Test
    @DisplayName("a spare routes what its active reported then everything")
    void aSpareRoutesWhatItsActiveReportedThenEverything() {
        FollowingRouting routing = new FollowingRouting(List.of());

        assertThat(routing.following()).isTrue();
        assertThat(routing.admit(event(0, 5))).as("not reported yet").isFalse();
        routing.reported(id(0, 5));
        routing.reported(id(0, 3)); // an earlier record does not move it back
        assertThat(routing.reportedThrough(0)).isEqualTo(5);
        assertThat(routing.admit(event(0, 5))).isTrue();
        assertThat(routing.admit(event(0, 6))).isFalse();
        assertThat(routing.uncertain(event(0, 4))).as("while following, nothing is sent").isFalse();

        routing.takeOver();
        assertThat(routing.following()).isFalse();
        assertThat(routing.admit(event(0, 6))).isTrue();
        assertThat(routing.uncertain(event(0, 5))).as("reported by the active").isFalse();
        assertThat(routing.uncertain(event(0, 6))).as("past the active's journal").isTrue();

        routing.awaitDrained(new long[] {9});
        assertThat(routing.uncertain(event(0, 9))).as("up to the fence").isTrue();
        assertThat(routing.uncertain(event(0, 10))).as("after the fence: this process's").isFalse();
        routing.onPolled();
        assertThat(routing.drained()).as("no shards to drain").isTrue();
    }

    @Test
    void eventsOutsideTheClusterAreRoutedAsEver() {
        FollowingRouting routing = new FollowingRouting(List.of());
        assertThat(routing.admit(event(-1, 0))).isTrue();
    }

    @Test
    @DisplayName("after the takeover, an event outside the cluster or of an unknown shard is not a resend")
    void outsideTheClusterOrAnUnknownShardIsNotAResend() {
        FollowingRouting routing = new FollowingRouting(List.of());
        routing.takeOver();
        assertThat(routing.uncertain(event(-1, 0))).as("not from the cluster").isFalse();
        assertThat(routing.uncertain(event(4, 1))).as("a shard this process does not know").isFalse();
        routing.awaitDrained(new long[0]);
        assertThat(routing.uncertain(event(0, 1))).as("no fence for the shard: the old process's").isTrue();
        routing.reported(id(4, 8));
        routing.reported(0L);
        assertThat(routing.reportedThrough(0)).as("a report of no shard of this process is ignored").isZero();
    }

    @Test
    @DisplayName("the poller is drained once every shard has routed its events through the fence")
    void thePollerIsDrainedOnceEveryShardHasRoutedThroughTheFence() {
        ClusterSessionTransport first = mock(ClusterSessionTransport.class);
        ClusterSessionTransport second = mock(ClusterSessionTransport.class);
        when(first.drainedThrough(4L)).thenReturn(true);
        when(second.drainedThrough(9L)).thenReturn(false, true);
        FollowingRouting routing = new FollowingRouting(List.of(first, second));

        routing.onPolled();
        assertThat(routing.drained()).as("nothing asked").isFalse();
        routing.awaitDrained(new long[] {4L, 9L});
        routing.onPolled();
        assertThat(routing.drained()).as("the second shard is behind").isFalse();
        routing.onPolled();
        assertThat(routing.drained()).isTrue();
        routing.onPolled();
        assertThat(routing.drained()).isTrue();
    }

    private static long id(final int shard, final long record) {
        return (long) (shard + 1) << 48 | record;
    }

    private static MatchingEvent event(final int shard, final long record) {
        long streamEventId = shard < 0 ? 0L : id(shard, record);
        return new MatchingEvent() {
            @Override public int eventType() { return 1; }
            @Override public long orderId() { return 1; }
            @Override public int execType() { return 0; }
            @Override public long fillPrice() { return 0; }
            @Override public long fillQuantity() { return 0; }
            @Override public long leavesQuantity() { return 0; }
            @Override public long cumulativeQuantity() { return 0; }
            @Override public long eventSeqNo() { return 0; }
            @Override public long receiptTimestampNs() { return 0; }
            @Override public long executionTimestampNs() { return 0; }
            @Override public String clOrdId() { return ""; }
            @Override public long streamEventId() { return streamEventId; }
        };
    }
}
