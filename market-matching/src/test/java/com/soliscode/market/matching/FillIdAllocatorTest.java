/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0209 — fill ids derive from the command sequence number.
@Tag("unit")
class FillIdAllocatorTest {

    private final FillIdAllocator allocator = new FillIdAllocator();

    @Test
    @DisplayName("fills of one command count up under its sequence number")
    void fillsOfOneCommandCountUpUnderItsSequenceNumber() {
        allocator.beginCommand(7L);
        long first = allocator.next();
        long second = allocator.next();

        assertThat(first).isEqualTo((7L << FillIdAllocator.FILL_BITS) | 1L);
        assertThat(second).isEqualTo(first + 1);
        assertThat(FillIdAllocator.commandSeqNo(second)).isEqualTo(7L);
    }

    @Test
    @DisplayName("later commands get larger ids and the count restarts")
    void laterCommandsGetLargerIdsAndTheCountRestarts() {
        allocator.beginCommand(7L);
        long ofSeven = allocator.next();
        allocator.next();
        allocator.beginCommand(8L);

        long ofEight = allocator.next();
        assertThat(ofEight).isGreaterThan(ofSeven).isEqualTo((8L << FillIdAllocator.FILL_BITS) | 1L);
    }

    @Test
    @DisplayName("the sign bit stays clear so a correction id never collides with a fill")
    void theSignBitStaysClearSoACorrectionIdNeverCollidesWithAFill() {
        allocator.beginCommand((1L << 43) - 1);
        long fillId = allocator.next();

        assertThat(fillId).isPositive();
        assertThat(fillId ^ Long.MIN_VALUE).isNegative();
    }

    @Test
    @DisplayName("before any command fills are numbered from one")
    void beforeAnyCommandFillsAreNumberedFromOne() {
        assertThat(allocator.next()).isEqualTo(1L);
        assertThat(allocator.next()).isEqualTo(2L);
    }

    @Test
    @DisplayName("a shards fills carry its id and never meet another shards")
    void aShardsFillsCarryItsIdAndNeverMeetAnotherShards() {
        FillIdAllocator other = new FillIdAllocator();
        allocator.shard(1);
        other.shard(2);
        allocator.beginCommand(7L);
        other.beginCommand(7L);

        long ofOne = allocator.next();
        long ofTwo = other.next();
        assertThat(ofOne).isNotEqualTo(ofTwo).isPositive();
        assertThat(ofTwo).isPositive();
        assertThat(FillIdAllocator.shardOf(ofOne)).isEqualTo(1);
        assertThat(FillIdAllocator.shardOf(ofTwo)).isEqualTo(2);
        assertThat(FillIdAllocator.commandSeqNo(ofOne)).isEqualTo(7L);
        assertThat(FillIdAllocator.commandSeqNo(ofTwo)).isEqualTo(7L);
    }

    @Test
    @DisplayName("the highest shard still leaves the sign bit clear")
    void theHighestShardStillLeavesTheSignBitClear() {
        allocator.shard(FillIdAllocator.MAX_SHARD);
        allocator.beginCommand((1L << 39) - 1);
        long fillId = allocator.next();

        assertThat(fillId).isPositive();
        assertThat(FillIdAllocator.shardOf(fillId)).isEqualTo(FillIdAllocator.MAX_SHARD);
    }

    /// ADR 048 (T-0306): shard 15 is RFQ's trade ids'; no matching shard may take it.
    @Test
    @DisplayName("shard 15 is rfqs and refused to matching")
    void shard15IsRfqsAndRefusedToMatching() {
        assertThat(FillIdAllocator.MAX_SHARD).isEqualTo(14);
        org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
                .isThrownBy(() -> allocator.shard(FillIdAllocator.RFQ_SHARD));
        assertThat(FillIdAllocator.shardOf((15L << 59) | (3L << 20) | 1)).isEqualTo(FillIdAllocator.RFQ_SHARD);
    }

    @Test
    @DisplayName("shard zero numbers fills as a single shard venue always has")
    void shardZeroNumbersFillsAsASingleShardVenueAlwaysHas() {
        allocator.shard(0);
        allocator.beginCommand(7L);

        assertThat(allocator.next()).isEqualTo((7L << FillIdAllocator.FILL_BITS) | 1L);
    }
}
