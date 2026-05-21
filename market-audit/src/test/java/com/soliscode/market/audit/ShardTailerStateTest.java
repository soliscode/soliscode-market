package com.soliscode.market.audit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class ShardTailerStateTest {

    @Test
    @SuppressWarnings("NullAway")
    void should_holdShardIdAndTailer() {
        JdbcAuditEventLogWatermark dummyWatermark = null; // just testing record fields
        ShardTailerState state = new ShardTailerState(0, "tailerObject", dummyWatermark, new int[]{0});
        assertThat(state.shardId()).isEqualTo(0);
        assertThat(state.tailer()).isEqualTo("tailerObject");
    }

    @Test
    @SuppressWarnings("NullAway")
    void should_holdMutableCorruptCounter() {
        int[] corrupt = {0};
        ShardTailerState state = new ShardTailerState(1, null, null, corrupt);
        corrupt[0] = 5;
        assertThat(state.consecutiveCorrupt()[0]).isEqualTo(5);
    }

    @Test
    @SuppressWarnings("NullAway")
    void should_supportValueEquality() {
        int[] c1 = {0};
        int[] c2 = c1;
        ShardTailerState s1 = new ShardTailerState(0, null, null, c1);
        ShardTailerState s2 = new ShardTailerState(0, null, null, c2);
        assertThat(s1).isEqualTo(s2);
    }
}
