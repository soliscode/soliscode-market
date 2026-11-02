package com.soliscode.market.session;

import java.util.Objects;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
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
    void register_andGet_returnsSameInfo() {
        SessionRegistry.SessionInfo si = info("MARKET", "CLIENT1", 1);
        registry.register(si);
        assertThat(registry.get("MARKET", "CLIENT1")).isSameAs(si);
    }

    /// T-0353: a participant is the same on each of its logons; a session not bound is its own.
    @Test
    void participantOf_isTheCompId_onEachLogon() {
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
    void get_returnsNull_whenNotRegistered() {
        assertThat(registry.get("MARKET", "UNKNOWN")).isNull();
    }

    @Test
    void unregister_removesEntry() {
        registry.register(info("MARKET", "CLIENT1", 1));
        registry.unregister("MARKET", "CLIENT1");
        assertThat(registry.get("MARKET", "CLIENT1")).isNull();
    }

    @Test
    void firmId_returnsFirmId_whenRegistered() {
        registry.register(info("MARKET", "CLIENT1", 7));
        assertThat(registry.firmId("MARKET", "CLIENT1")).isEqualTo(7);
    }

    @Test
    void firmId_returnsZero_whenNotRegistered() {
        assertThat(registry.firmId("MARKET", "UNKNOWN")).isEqualTo(0);
    }

    @Test
    void contains_returnsTrue_whenRegistered() {
        registry.register(info("MARKET", "CLIENT1", 1));
        assertThat(registry.contains("MARKET", "CLIENT1")).isTrue();
    }

    @Test
    void contains_returnsFalse_whenNotRegistered() {
        assertThat(registry.contains("MARKET", "UNKNOWN")).isFalse();
    }

    @Test
    void bindSessionId_andGetBySessionId_returnsInfo() {
        SessionRegistry.SessionInfo si = info("MARKET", "CLIENT1", 1);
        registry.register(si);
        registry.bindSessionId(42, si);
        assertThat(registry.getBySessionId(42)).isSameAs(si);
    }

    @Test
    void unbindSessionId_removesBinding() {
        SessionRegistry.SessionInfo si = info("MARKET", "CLIENT1", 1);
        registry.register(si);
        registry.bindSessionId(42, si);
        registry.unbindSessionId(42);
        assertThat(registry.getBySessionId(42)).isNull();
    }

    @Test
    void firmIdForSession_returnsFirmId_whenBound() {
        SessionRegistry.SessionInfo si = info("MARKET", "CLIENT1", 5);
        registry.register(si);
        registry.bindSessionId(3, si);
        assertThat(registry.firmIdForSession(3)).isEqualTo(5);
    }

    @Test
    void firmIdForSession_returnsZero_whenNotBound() {
        assertThat(registry.firmIdForSession(99)).isEqualTo(0);
    }

    @Test
    void size_reflectsRegisteredCount() {
        assertThat(registry.size()).isEqualTo(0);
        registry.register(info("MARKET", "CLIENT1", 1));
        assertThat(registry.size()).isEqualTo(1);
        registry.register(info("MARKET", "CLIENT2", 2));
        assertThat(registry.size()).isEqualTo(2);
    }

    @Test
    void isAuthorizedForInstrument_returnsTrue_whenAllowedSetEmpty() {
        SessionRegistry.SessionInfo si = info("MARKET", "CLIENT1", 1);
        registry.register(si);
        registry.bindSessionId(1, si);
        assertThat(registry.isAuthorizedForInstrument(1, 999)).isTrue();
    }

    @Test
    void isAuthorizedForInstrument_returnsFalse_whenSessionNotBound() {
        assertThat(registry.isAuthorizedForInstrument(99, 1)).isFalse();
    }

    @Test
    void isAuthorizedForInstrument_withRestrictedSet_allowsMatchingOnly() {
        SessionRegistry.SessionInfo si = new SessionRegistry.SessionInfo(
                "MARKET", "CLIENT1", 1, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(10, 20), true);
        registry.register(si);
        registry.bindSessionId(1, si);
        assertThat(registry.isAuthorizedForInstrument(1, 10)).isTrue();
        assertThat(registry.isAuthorizedForInstrument(1, 99)).isFalse();
    }

    @Test
    void findByTargetCompId_returnsFirstMatch() {
        registry.register(info("MARKET", "CLIENT1", 1));
        registry.register(info("MARKET", "CLIENT2", 2));
        SessionRegistry.SessionInfo found = Objects.requireNonNull(
                registry.findByTargetCompId("CLIENT2"));
        assertThat(found.targetCompId()).isEqualTo("CLIENT2");
    }

    @Test
    void findByTargetCompId_returnsNull_whenNoMatch() {
        registry.register(info("MARKET", "CLIENT1", 1));
        assertThat(registry.findByTargetCompId("UNKNOWN")).isNull();
    }
}
