/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Objects;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `SessionRegistry` — registration, lookup, binding, and authorization.
@Tag("unit")
class SessionRegistryTest {

    private SessionRegistry registry;

    private static SessionRegistry.SessionInfo info(final String sender, final String target, final int firmId) {
        return new SessionRegistry.SessionInfo(
                sender, target, firmId, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true);
    }

    @BeforeEach
    void setUp() {
        registry = new SessionRegistry();
    }

    @Test
    @DisplayName("register and get returns same info")
    void registerAndGetReturnsSameInfo() {
        SessionRegistry.SessionInfo si = info("MARKET", "CLIENT1", 1);
        registry.register(si);
        assertThat(registry.get("MARKET", "CLIENT1")).isSameAs(si);
    }

    /// T-0353: a participant is the same on each of its logons; a session not bound is its own.
    @Test
    @DisplayName("participant of is the comp id on each logon")
    void participantOfIsTheCompIdOnEachLogon() {
        SessionRegistry.SessionInfo si = info("MARKET", "DEALER1", 1);
        registry.register(si);
        registry.bindSessionId(3, si);
        assertThat(registry.participantOf(3)).isEqualTo("DEALER1");
        registry.unbindSessionId(3);
        registry.bindSessionId(9, si);
        assertThat(registry.participantOf(9)).isEqualTo("DEALER1");
        assertThat(registry.participantOf(4)).isNotEqualTo(registry.participantOf(5))
                .doesNotContain("DEALER1");
    }

    @Test
    @DisplayName("get returns null when not registered")
    void getReturnsNullWhenNotRegistered() {
        assertThat(registry.get("MARKET", "UNKNOWN")).isNull();
    }

    @Test
    @DisplayName("unregister removes entry")
    void unregisterRemovesEntry() {
        registry.register(info("MARKET", "CLIENT1", 1));
        registry.unregister("MARKET", "CLIENT1");
        assertThat(registry.get("MARKET", "CLIENT1")).isNull();
    }

    @Test
    @DisplayName("firm id returns firm id when registered")
    void firmIdReturnsFirmIdWhenRegistered() {
        registry.register(info("MARKET", "CLIENT1", 7));
        assertThat(registry.firmId("MARKET", "CLIENT1")).isEqualTo(7);
    }

    @Test
    @DisplayName("firm id returns zero when not registered")
    void firmIdReturnsZeroWhenNotRegistered() {
        assertThat(registry.firmId("MARKET", "UNKNOWN")).isEqualTo(0);
    }

    @Test
    @DisplayName("contains returns true when registered")
    void containsReturnsTrueWhenRegistered() {
        registry.register(info("MARKET", "CLIENT1", 1));
        assertThat(registry.contains("MARKET", "CLIENT1")).isTrue();
    }

    @Test
    @DisplayName("contains returns false when not registered")
    void containsReturnsFalseWhenNotRegistered() {
        assertThat(registry.contains("MARKET", "UNKNOWN")).isFalse();
    }

    @Test
    @DisplayName("bind session id and get by session id returns info")
    void bindSessionIdAndGetBySessionIdReturnsInfo() {
        SessionRegistry.SessionInfo si = info("MARKET", "CLIENT1", 1);
        registry.register(si);
        registry.bindSessionId(42, si);
        assertThat(registry.getBySessionId(42)).isSameAs(si);
    }

    @Test
    @DisplayName("unbind session id removes binding")
    void unbindSessionIdRemovesBinding() {
        SessionRegistry.SessionInfo si = info("MARKET", "CLIENT1", 1);
        registry.register(si);
        registry.bindSessionId(42, si);
        registry.unbindSessionId(42);
        assertThat(registry.getBySessionId(42)).isNull();
    }

    @Test
    @DisplayName("firm id for session returns firm id when bound")
    void firmIdForSessionReturnsFirmIdWhenBound() {
        SessionRegistry.SessionInfo si = info("MARKET", "CLIENT1", 5);
        registry.register(si);
        registry.bindSessionId(3, si);
        assertThat(registry.firmIdForSession(3)).isEqualTo(5);
    }

    @Test
    @DisplayName("firm id for session returns zero when not bound")
    void firmIdForSessionReturnsZeroWhenNotBound() {
        assertThat(registry.firmIdForSession(99)).isEqualTo(0);
    }

    @Test
    @DisplayName("size reflects registered count")
    void sizeReflectsRegisteredCount() {
        assertThat(registry.size()).isEqualTo(0);
        registry.register(info("MARKET", "CLIENT1", 1));
        assertThat(registry.size()).isEqualTo(1);
        registry.register(info("MARKET", "CLIENT2", 2));
        assertThat(registry.size()).isEqualTo(2);
    }

    @Test
    @DisplayName("is authorized for instrument returns true when allowed set empty")
    void isAuthorizedForInstrumentReturnsTrueWhenAllowedSetEmpty() {
        SessionRegistry.SessionInfo si = info("MARKET", "CLIENT1", 1);
        registry.register(si);
        registry.bindSessionId(1, si);
        assertThat(registry.isAuthorizedForInstrument(1, 999)).isTrue();
    }

    @Test
    @DisplayName("is authorized for instrument returns false when session not bound")
    void isAuthorizedForInstrumentReturnsFalseWhenSessionNotBound() {
        assertThat(registry.isAuthorizedForInstrument(99, 1)).isFalse();
    }

    @Test
    @DisplayName("is authorized for instrument with restricted set allows matching only")
    void isAuthorizedForInstrumentWithRestrictedSetAllowsMatchingOnly() {
        SessionRegistry.SessionInfo si = new SessionRegistry.SessionInfo(
                "MARKET", "CLIENT1", 1, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(10, 20), true);
        registry.register(si);
        registry.bindSessionId(1, si);
        assertThat(registry.isAuthorizedForInstrument(1, 10)).isTrue();
        assertThat(registry.isAuthorizedForInstrument(1, 99)).isFalse();
    }

    @Test
    @DisplayName("find by target comp id returns first match")
    void findByTargetCompIdReturnsFirstMatch() {
        registry.register(info("MARKET", "CLIENT1", 1));
        registry.register(info("MARKET", "CLIENT2", 2));
        SessionRegistry.SessionInfo found = Objects.requireNonNull(
                registry.findByTargetCompId("CLIENT2"));
        assertThat(found.targetCompId()).isEqualTo("CLIENT2");
    }

    @Test
    @DisplayName("find by target comp id returns null when no match")
    void findByTargetCompIdReturnsNullWhenNoMatch() {
        registry.register(info("MARKET", "CLIENT1", 1));
        assertThat(registry.findByTargetCompId("UNKNOWN")).isNull();
    }
}
