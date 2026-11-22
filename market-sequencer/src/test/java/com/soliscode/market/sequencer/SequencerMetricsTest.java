/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.sequencer;

import java.nio.ByteBuffer;

import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("claim commands sequenced returns valid slot")
    void claimCommandsSequencedReturnsValidSlot() {
        CountersManager mgr = newCountersManager();
        int slot = SequencerMetrics.claimCommandsSequenced(mgr, 0);
        assertThat(slot).isGreaterThanOrEqualTo(0);
    }

    @Test
    @DisplayName("claim drain batch size returns valid slot")
    void claimDrainBatchSizeReturnsValidSlot() {
        CountersManager mgr = newCountersManager();
        int slot = SequencerMetrics.claimDrainBatchSize(mgr, 0);
        assertThat(slot).isGreaterThanOrEqualTo(0);
    }

    @Test
    @DisplayName("claim queue depth returns valid slot")
    void claimQueueDepthReturnsValidSlot() {
        CountersManager mgr = newCountersManager();
        int slot = SequencerMetrics.claimQueueDepth(mgr, 1);
        assertThat(slot).isGreaterThanOrEqualTo(0);
    }

    @Test
    @DisplayName("claim append latency ns returns valid slot")
    void claimAppendLatencyNsReturnsValidSlot() {
        CountersManager mgr = newCountersManager();
        int slot = SequencerMetrics.claimAppendLatencyNs(mgr, 2);
        assertThat(slot).isGreaterThanOrEqualTo(0);
    }

    @Test
    @DisplayName("slots for different shards are distinct")
    void slotsForDifferentShardsAreDistinct() {
        CountersManager mgr = newCountersManager();
        int shard0 = SequencerMetrics.claimCommandsSequenced(mgr, 0);
        int shard1 = SequencerMetrics.claimCommandsSequenced(mgr, 1);
        assertThat(shard0).isNotEqualTo(shard1);
    }
}
