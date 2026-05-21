package com.soliscode.market.sequencer;

import java.nio.ByteBuffer;

import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SequencerMetricsTest {

    private static CountersManager newCountersManager() {
        int valuesLength = 4096 * 64;
        return new CountersManager(
                new UnsafeBuffer(ByteBuffer.allocateDirect(valuesLength * 4)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(valuesLength)));
    }

    @Test
    void claimCommandsSequenced_returnsValidSlot() {
        CountersManager mgr = newCountersManager();
        int slot = SequencerMetrics.claimCommandsSequenced(mgr, 0);
        assertThat(slot).isGreaterThanOrEqualTo(0);
    }

    @Test
    void claimDrainBatchSize_returnsValidSlot() {
        CountersManager mgr = newCountersManager();
        int slot = SequencerMetrics.claimDrainBatchSize(mgr, 0);
        assertThat(slot).isGreaterThanOrEqualTo(0);
    }

    @Test
    void claimQueueDepth_returnsValidSlot() {
        CountersManager mgr = newCountersManager();
        int slot = SequencerMetrics.claimQueueDepth(mgr, 1);
        assertThat(slot).isGreaterThanOrEqualTo(0);
    }

    @Test
    void claimAppendLatencyNs_returnsValidSlot() {
        CountersManager mgr = newCountersManager();
        int slot = SequencerMetrics.claimAppendLatencyNs(mgr, 2);
        assertThat(slot).isGreaterThanOrEqualTo(0);
    }

    @Test
    void slotsForDifferentShards_areDistinct() {
        CountersManager mgr = newCountersManager();
        int shard0 = SequencerMetrics.claimCommandsSequenced(mgr, 0);
        int shard1 = SequencerMetrics.claimCommandsSequenced(mgr, 1);
        assertThat(shard0).isNotEqualTo(shard1);
    }
}
