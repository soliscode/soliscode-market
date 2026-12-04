/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0376 (Feature 027 Rule TX-6): the marks of the requests released from the throttle's queue.
@Tag("unit")
class ReleasedRequestsTest {

    private final ReleasedRequests released = new ReleasedRequests();

    @Test
    @DisplayName("a mark is taken once, by its session and ClOrdID")
    void aMarkIsTakenOnce() {
        released.record(1L, "C1", SessionRateLimitContext.THROTTLE_INST_QUEUE);

        assertThat(released.take(2L, "C1")).as("another session's").isEqualTo(ReleasedRequests.NOT_RELEASED);
        assertThat(released.take(1L, "")).isEqualTo(ReleasedRequests.NOT_RELEASED);
        assertThat(released.size()).isEqualTo(1);
        assertThat(released.take(1L, new StringBuilder("C1"))).isEqualTo(SessionRateLimitContext.THROTTLE_INST_QUEUE);
        assertThat(released.take(1L, "C1")).isEqualTo(ReleasedRequests.NOT_RELEASED);
        assertThat(released.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("a session's marks go at its disconnection, and no other's")
    void aSessionsMarksGoAtItsDisconnection() {
        released.forget(1L);
        released.record(1L, "C1", SessionRateLimitContext.NO_THROTTLE_INST);
        released.record(1L, "C2", SessionRateLimitContext.NO_THROTTLE_INST);
        released.record(2L, "C1", SessionRateLimitContext.NO_THROTTLE_INST);

        released.forget(1L);

        assertThat(released.size()).isEqualTo(1);
        assertThat(released.take(2L, "C1")).isEqualTo(SessionRateLimitContext.NO_THROTTLE_INST);
    }
}
