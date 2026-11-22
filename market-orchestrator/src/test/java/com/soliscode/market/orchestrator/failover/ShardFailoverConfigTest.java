/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.failover;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for [ShardFailoverConfig]'s validation.
@Tag("unit")
class ShardFailoverConfigTest {

    @Test
    @DisplayName("a shard's failover config requires its keys and two different members")
    void requiredFields() {
        rejects(() -> new ShardFailoverConfig(-1, "l", "h", "p", "s"), "shardId must be non-negative");
        rejects(() -> new ShardFailoverConfig(0, null, "h", "p", "s"), "leaseKey required");
        rejects(() -> new ShardFailoverConfig(0, " ", "h", "p", "s"), "leaseKey required");
        rejects(() -> new ShardFailoverConfig(0, "l", null, "p", "s"), "handoffKey required");
        rejects(() -> new ShardFailoverConfig(0, "l", "", "p", "s"), "handoffKey required");
        rejects(() -> new ShardFailoverConfig(0, "l", "h", null, "s"), "primaryId required");
        rejects(() -> new ShardFailoverConfig(0, "l", "h", " ", "s"), "primaryId required");
        rejects(() -> new ShardFailoverConfig(0, "l", "h", "p", null), "standbyId required");
        rejects(() -> new ShardFailoverConfig(0, "l", "h", "p", ""), "standbyId required");
        rejects(() -> new ShardFailoverConfig(0, "l", "h", "p", "p"), "primaryId and standbyId must differ (got p)");
        assertThat(new ShardFailoverConfig(0, "l", "h", "p", "s").standbyId()).isEqualTo("s");
    }

    private static void rejects(final ThrowingCallable construct, final String message) {
        assertThatThrownBy(construct).isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }
}
