/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class PendingCancelAllRegistryTest {

    private PendingCancelAllRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new PendingCancelAllRegistry();
    }

    @Test
    @DisplayName("should be empty at init")
    void shouldBeEmptyAtInit() {
        assertThat(registry.isEmpty()).isTrue();
        assertThat(registry.size()).isEqualTo(0);
    }

    @Test
    @DisplayName("should contain after register")
    void shouldContainAfterRegister() {
        registry.register(1, "CLIENT1", "MARKET", 2);
        assertThat(registry.contains("CLIENT1", "MARKET")).isTrue();
    }

    @Test
    @DisplayName("should contain session id after register")
    void shouldContainSessionIdAfterRegister() {
        registry.register(1, "CLIENT1", "MARKET", 2);
        assertThat(registry.containsSessionId(1)).isTrue();
    }

    @Test
    @DisplayName("should has pending after register")
    void shouldHasPendingAfterRegister() {
        registry.register(1, "CLIENT1", "MARKET", 2);
        assertThat(registry.hasPending(1)).isTrue();
    }

    @Test
    @DisplayName("should decrement and remove when count reaches zero")
    void shouldDecrementAndRemoveWhenCountReachesZero() {
        registry.register(1, "CLIENT1", "MARKET", 2);
        registry.decrementAndClearIfZero("CLIENT1", "MARKET");
        assertThat(registry.contains("CLIENT1", "MARKET")).isTrue();
        registry.decrementAndClearIfZero("CLIENT1", "MARKET");
        assertThat(registry.contains("CLIENT1", "MARKET")).isFalse();
    }

    @Test
    @DisplayName("should remove session id index when cleared")
    void shouldRemoveSessionIdIndexWhenCleared() {
        registry.register(1, "CLIENT1", "MARKET", 1);
        registry.decrementAndClearIfZero("CLIENT1", "MARKET");
        assertThat(registry.containsSessionId(1)).isFalse();
    }

    @Test
    @DisplayName("should no op when decrement unknown")
    void shouldNoOpWhenDecrementUnknown() {
        registry.decrementAndClearIfZero("UNKNOWN", "MARKET");
        assertThat(registry.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("should not contain when not registered")
    void shouldNotContainWhenNotRegistered() {
        assertThat(registry.contains("CLIENT1", "MARKET")).isFalse();
    }

    @Test
    @DisplayName("should not contain session id when not registered")
    void shouldNotContainSessionIdWhenNotRegistered() {
        assertThat(registry.containsSessionId(99)).isFalse();
    }

    @Test
    @DisplayName("should report correct size")
    void shouldReportCorrectSize() {
        registry.register(1, "A", "M", 1);
        registry.register(2, "B", "M", 1);
        assertThat(registry.size()).isEqualTo(2);
    }

    /// Phase 2.3: reconnection blocked until decrementAndClearIfZero reaches zero.
    @Test
    @DisplayName("should block reconnect until decrement reaches zero")
    void shouldBlockReconnectUntilDecrementReachesZero() {
        // Initial state: 3 shards in flight, registry blocks reconnect.
        registry.register(1, "CLIENT1", "MARKET", 3);
        assertThat(registry.contains("CLIENT1", "MARKET")).isTrue();
        assertThat(registry.containsSessionId(1)).isTrue();
        assertThat(registry.hasPending(1)).isTrue();

        // First two decrements: still pending.
        registry.decrementAndClearIfZero("CLIENT1", "MARKET");
        assertThat(registry.contains("CLIENT1", "MARKET")).isTrue();
        assertThat(registry.containsSessionId(1)).isTrue();

        registry.decrementAndClearIfZero("CLIENT1", "MARKET");
        assertThat(registry.contains("CLIENT1", "MARKET")).isTrue();
        assertThat(registry.containsSessionId(1)).isTrue();

        // Final decrement clears both indexes — reconnect now permitted.
        registry.decrementAndClearIfZero("CLIENT1", "MARKET");
        assertThat(registry.contains("CLIENT1", "MARKET")).isFalse();
        assertThat(registry.containsSessionId(1)).isFalse();
        assertThat(registry.hasPending(1)).isFalse();
        assertThat(registry.isEmpty()).isTrue();
    }

    /// Phase 2.3: decrementBySessionId variant follows the same blocking semantics.
    @Test
    @DisplayName("should block reconnect until decrement by session id reaches zero")
    void shouldBlockReconnectUntilDecrementBySessionIdReachesZero() {
        registry.register(2, "CLIENT2", "MARKET", 2);
        assertThat(registry.containsSessionId(2)).isTrue();

        registry.decrementBySessionId(2);
        assertThat(registry.containsSessionId(2)).isTrue();

        registry.decrementBySessionId(2);
        assertThat(registry.containsSessionId(2)).isFalse();
        assertThat(registry.contains("CLIENT2", "MARKET")).isFalse();
    }

    /// Phase 2.3: independent CompID pairs do not share blocking state.
    @Test
    @DisplayName("should isolate blocking across comp id pairs")
    void shouldIsolateBlockingAcrossCompIdPairs() {
        registry.register(10, "CLIENT_A", "MARKET", 1);
        registry.register(11, "CLIENT_B", "MARKET", 1);

        registry.decrementAndClearIfZero("CLIENT_A", "MARKET");

        // A is unblocked; B remains blocked.
        assertThat(registry.contains("CLIENT_A", "MARKET")).isFalse();
        assertThat(registry.containsSessionId(10)).isFalse();
        assertThat(registry.contains("CLIENT_B", "MARKET")).isTrue();
        assertThat(registry.containsSessionId(11)).isTrue();
    }
}
