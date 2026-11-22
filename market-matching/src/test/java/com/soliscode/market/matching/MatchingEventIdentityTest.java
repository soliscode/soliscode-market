/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0404: an event-log record's identity matches an event only when its type, order, exec type,
/// fill id, fill quantity and leaves all agree; timestamps do not count.
@Tag("unit")
class MatchingEventIdentityTest {

    @Test
    @DisplayName("an event matches the identity only when every compared field agrees")
    void anEventMatchesTheIdentityOnlyWhenEveryComparedFieldAgrees() {
        MatchingEventIdentity identity = new MatchingEventIdentity();
        identity.set(1, 42L, 2, 9L, 10L, 0L);

        assertThat(identity.matches(event(1, 42L, 2, 9L, 10L, 0L).executionTimestampNs(123L)))
                .as("a different timestamp still matches").isTrue();
        assertThat(identity.matches(event(5, 42L, 2, 9L, 10L, 0L))).as("event type").isFalse();
        assertThat(identity.matches(event(1, 43L, 2, 9L, 10L, 0L))).as("order").isFalse();
        assertThat(identity.matches(event(1, 42L, 1, 9L, 10L, 0L))).as("exec type").isFalse();
        assertThat(identity.matches(event(1, 42L, 2, 8L, 10L, 0L))).as("fill id").isFalse();
        assertThat(identity.matches(event(1, 42L, 2, 9L, 11L, 0L))).as("fill quantity").isFalse();
        assertThat(identity.matches(event(1, 42L, 2, 9L, 10L, 1L))).as("leaves").isFalse();
    }

    @Test
    @DisplayName("a copied identity matches what the original matches")
    void aCopiedIdentityMatchesWhatTheOriginalMatches() {
        MatchingEventIdentity original = new MatchingEventIdentity();
        original.set(1, 42L, 2, 9L, 10L, 0L);
        MatchingEventIdentity copy = new MatchingEventIdentity();

        copy.copyOf(original);

        assertThat(copy.matches(event(1, 42L, 2, 9L, 10L, 0L))).isTrue();
        assertThat(copy.toString()).isEqualTo(original.toString()).contains("orderId=42");
    }

    private static ClobMatchingEngine.MutableMatchingEventImpl event(final int eventType, final long orderId,
            final int execType, final long fillId, final long fillQuantity, final long leaves) {
        ClobMatchingEngine.MutableMatchingEventImpl event = new ClobMatchingEngine.MutableMatchingEventImpl();
        event.eventType(eventType).orderId(orderId).execType(execType).fillQuantity(fillQuantity)
                .leavesQuantity(leaves);
        event.fillId(fillId);
        return event;
    }
}
