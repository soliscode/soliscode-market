package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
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
    void should_beEmpty_atInit() {
        assertThat(registry.isEmpty()).isTrue();
        assertThat(registry.size()).isEqualTo(0);
    }

    @Test
    void should_containAfterRegister() {
        registry.register(1, "CLIENT1", "MARKET", 2);
        assertThat(registry.contains("CLIENT1", "MARKET")).isTrue();
    }

    @Test
    void should_containSessionIdAfterRegister() {
        registry.register(1, "CLIENT1", "MARKET", 2);
        assertThat(registry.containsSessionId(1)).isTrue();
    }

    @Test
    void should_hasPendingAfterRegister() {
        registry.register(1, "CLIENT1", "MARKET", 2);
        assertThat(registry.hasPending(1)).isTrue();
    }

    @Test
    void should_decrementAndRemove_whenCountReachesZero() {
        registry.register(1, "CLIENT1", "MARKET", 2);
        registry.decrementAndClearIfZero("CLIENT1", "MARKET");
        assertThat(registry.contains("CLIENT1", "MARKET")).isTrue();
        registry.decrementAndClearIfZero("CLIENT1", "MARKET");
        assertThat(registry.contains("CLIENT1", "MARKET")).isFalse();
    }

    @Test
    void should_removeSessionIdIndex_whenCleared() {
        registry.register(1, "CLIENT1", "MARKET", 1);
        registry.decrementAndClearIfZero("CLIENT1", "MARKET");
        assertThat(registry.containsSessionId(1)).isFalse();
    }

    @Test
    void should_noOp_whenDecrementUnknown() {
        registry.decrementAndClearIfZero("UNKNOWN", "MARKET");
        assertThat(registry.isEmpty()).isTrue();
    }

    @Test
    void should_notContain_whenNotRegistered() {
        assertThat(registry.contains("CLIENT1", "MARKET")).isFalse();
    }

    @Test
    void should_notContainSessionId_whenNotRegistered() {
        assertThat(registry.containsSessionId(99)).isFalse();
    }

    @Test
    void should_reportCorrectSize() {
        registry.register(1, "A", "M", 1);
        registry.register(2, "B", "M", 1);
        assertThat(registry.size()).isEqualTo(2);
    }

    /// Phase 2.3: reconnection blocked until decrementAndClearIfZero reaches zero.
    @Test
    void should_blockReconnect_untilDecrementReachesZero() {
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
    void should_blockReconnect_untilDecrementBySessionIdReachesZero() {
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
    void should_isolateBlocking_acrossCompIdPairs() {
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
