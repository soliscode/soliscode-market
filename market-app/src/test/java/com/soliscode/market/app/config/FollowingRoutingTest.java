package com.soliscode.market.app.config;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0269 (ADR 043) — an order-entry spare's poller follows its active's journal, then takes over:
/// events past what the active reported wait; after the takeover, those between the end of the
/// active's journal and the fence are possible resends, and later ones are not.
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
