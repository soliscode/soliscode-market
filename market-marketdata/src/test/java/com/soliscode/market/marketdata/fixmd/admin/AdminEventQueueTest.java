/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd.admin;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

final class AdminEventQueueTest {

    @Test
    void offerPollFifo() {
        final AdminEventQueue q = new AdminEventQueue(4);
        final AdminEvent a = new AdminEvent();
        final AdminEvent b = new AdminEvent();
        assertThat(q.offer(a)).isTrue();
        assertThat(q.offer(b)).isTrue();
        assertThat(q.poll()).isSameAs(a);
        assertThat(q.poll()).isSameAs(b);
        assertThat(q.poll()).isNull();
    }

    @Test
    void offerReturnsFalseOnOverflow() {
        final AdminEventQueue q = new AdminEventQueue(2);
        assertThat(q.offer(new AdminEvent())).isTrue();
        assertThat(q.offer(new AdminEvent())).isTrue();
        assertThat(q.offer(new AdminEvent())).isFalse();
    }
}
