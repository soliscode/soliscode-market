/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.cluster;

import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0524 (Codex's review) — the feed resumes from its checkpoint only with a place for every shard: a shard with
/// none would be read from its first record into projections restored from the others', and counted twice.
@Tag("unit")
class ClusterOutputTest {

    @Test
    @DisplayName("a resume needs a place for every shard")
    void aResumeNeedsAPlaceForEveryShard() {
        assertThat(ClusterOutput.placeForEveryShard(Set.of("0:ab", "1:cd"), 2)).isTrue();
        assertThat(ClusterOutput.placeForEveryShard(Set.of("0:ab", "0:ef"), 2)).as("shard 1 has none").isFalse();
        assertThat(ClusterOutput.placeForEveryShard(Set.of("11:ab", "0:cd"), 2)).as("shard 11 is not shard 1")
                .isFalse();
        assertThat(ClusterOutput.placeForEveryShard(Set.of(), 1)).as("nothing saved").isFalse();
    }
}
