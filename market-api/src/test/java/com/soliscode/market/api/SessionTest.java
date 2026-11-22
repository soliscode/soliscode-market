/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Record validation + `withRemoved` helper for [Session].
@Tag("unit")
class SessionTest {

    @Test
    void rejectsBlankTargetCompId() {
        assertThatThrownBy(() -> new Session(
                "   ", "MARKET", 1, SessionType.ORDER_ENTRY,
                Set.of(), false, false, 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("targetCompId");
    }

    @Test
    void rejectsBlankSenderCompId() {
        assertThatThrownBy(() -> new Session(
                "CLIENT1", "", 1, SessionType.ORDER_ENTRY,
                Set.of(), false, false, 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("senderCompId");
    }

    @Test
    void rejectsNonPositiveFirmId() {
        assertThatThrownBy(() -> new Session(
                "CLIENT1", "MARKET", 0, SessionType.ORDER_ENTRY,
                Set.of(), false, false, 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("firmId");
    }

    @Test
    @SuppressWarnings("NullAway")
    void nullAllowedInstrumentsNormalizeToEmptySet() {
        Session s = new Session(
                "CLIENT1", "MARKET", 1, SessionType.ORDER_ENTRY,
                null, false, false, 0L, 0L);
        assertThat(s.allowedInstrumentIds()).isEmpty();
    }

    @Test
    void withRemovedFlipsFlagAndStampsTimestamp() {
        Session original = new Session(
                "CLIENT1", "MARKET", 3, SessionType.DROP_COPY,
                Set.of(1, 2), true, false, 100L, 100L);
        Session removed = original.withRemoved(500L);
        assertThat(removed.removed()).isTrue();
        assertThat(removed.updatedAtNanos()).isEqualTo(500L);
        assertThat(removed.createdAtNanos()).isEqualTo(100L);
        assertThat(removed.targetCompId()).isEqualTo("CLIENT1");
        assertThat(removed.sessionType()).isEqualTo(SessionType.DROP_COPY);
    }

    @Test
    @SuppressWarnings("NullAway")
    void protocolIsFixUnlessGivenAndKeptOnRemoval() {
        Session old = new Session("CLIENT1", "MARKET", 1, SessionType.ORDER_ENTRY, Set.of(), false, false, 0L, 0L);
        assertThat(old.protocol()).as("T-0439: a session from before the protocol").isEqualTo(SessionProtocol.FIX);
        Session unread = new Session("CLIENT1", "MARKET", 1, SessionType.ORDER_ENTRY, Set.of(), false, false, 0L,
                0L, RfqRole.BOTH, true, null);
        assertThat(unread.protocol()).as("a broadcast record without one").isEqualTo(SessionProtocol.FIX);
        Session fixp = new Session("CLIENT1", "MARKET", 1, SessionType.ORDER_ENTRY, Set.of(), false, false, 0L,
                0L, RfqRole.BOTH, true, SessionProtocol.FIXP);
        assertThat(fixp.withRemoved(5L).protocol()).isEqualTo(SessionProtocol.FIXP);
    }

    @Test
    void sessionUpdateIsEmptyWhenAllFieldsNull() {
        SessionUpdate empty = new SessionUpdate(null, null);
        assertThat(empty.isEmpty()).isTrue();
    }

    @Test
    void sessionUpdateNotEmptyWhenAnyFieldSet() {
        SessionUpdate cod = new SessionUpdate(null, true);
        assertThat(cod.isEmpty()).isFalse();
    }
}
