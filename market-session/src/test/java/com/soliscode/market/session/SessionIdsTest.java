/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0522 (ADR 057, sections 1 to 4): how a gateway numbers its sessions and orders.
@Tag("unit")
class SessionIdsTest {

    @Test
    @DisplayName("outside a cluster a session is its local number and an order id carries the session")
    void outsideAClusterTheLayoutIsAsBefore() {
        SessionIds ids = SessionIds.SINGLE;
        assertThat(ids.onCluster()).isFalse();
        assertThat(ids.producer()).isZero();
        assertThat(ids.session(5)).isEqualTo(5);
        long orderId = ids.orderId(5, 99L);
        assertThat(orderId).isEqualTo((5L << 48) | 99L);
        assertThat(ids.sessionOf(event(orderId, 0))).as("read from the id").isEqualTo(5);
        assertThat(ids.isOwn(event(orderId, (9 << 16) | 1)))
                .as("every event is its one gateway's").isTrue();
    }

    @Test
    @DisplayName("on a cluster a session carries the producer, an order id the producer and the count")
    void onAClusterTheProducerIsInBoth() {
        SessionIds ids = SessionIds.cluster(3);
        int session = ids.session(7);
        assertThat(session).isEqualTo((3 << 16) | 7);
        assertThat(SessionIds.local(session)).isEqualTo(7);
        assertThat(SessionIds.producerOf(session)).isEqualTo(3);
        long orderId = ids.orderId(session, (1L << 48) | 42L);
        assertThat(orderId).as("the count's low 48 bits only").isEqualTo((3L << 48) | 42L);
        assertThat(SessionIds.cluster(4).orderId(SessionIds.cluster(4).session(7), 42L))
                .as("two producers never make the same id").isNotEqualTo(orderId);

        MatchingEvent own = event(orderId, session);
        assertThat(ids.sessionOf(own)).as("read from the event, not the id").isEqualTo(session);
        assertThat(ids.isOwn(own)).isTrue();
        assertThat(ids.isOwn(event(1L, (4 << 16) | 7))).isFalse();
        assertThat(ids.isOwn(event(1L, 0))).as("an event of no session").isTrue();
        assertThat(SessionIds.cluster(4093).session(65535)).as("stays below the dealer ids").isLessThan(0x1000_0000);
    }

    private static MatchingEvent event(final long orderId, final int sessionId) {
        MatchingEvent event = mock(MatchingEvent.class);
        when(event.orderId()).thenReturn(orderId);
        when(event.sessionId()).thenReturn(sessionId);
        return event;
    }

    @Test
    @DisplayName("a gateway's producer id is 1 to 4093 (T-0588: 4094 is the deciding replica's)")
    void theProducerIdIsChecked() {
        assertThatThrownBy(() -> SessionIds.cluster(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SessionIds.cluster(4094)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SessionIds.cluster(4095)).isInstanceOf(IllegalArgumentException.class);
    }
}
