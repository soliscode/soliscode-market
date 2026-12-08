/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.SessionProtocol;
import com.soliscode.market.marketdata.MdEventPump;
import com.soliscode.market.rfq.RfqTradeReporter;
import com.soliscode.market.session.SessionRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/// T-0614 (ADR 066, sections 5 and 8): a gateway's copy of RFQ's output at its start: who prints, and when the
/// start waits for the copy or is refused.
@Tag("unit")
class RfqClusterConfigurationTest {

    private static final long SHORT = TimeUnit.MILLISECONDS.toNanos(50);

    @Test
    @DisplayName("gateway 1 prints RFQ trades, with or without market data in its process; the others do not")
    void gatewayOnePrints() {
        RfqTradeReporter reporter = RfqTradeReporter.none();
        assertThat(RfqClusterConfiguration.printsFor(1, reporter, mock(MdEventPump.class))).isSameAs(reporter);
        assertThat(RfqClusterConfiguration.printsFor(1, reporter, null)).isSameAs(reporter);
        assertThat(RfqClusterConfiguration.printsFor(2, reporter, null)).isNotSameAs(reporter);
    }

    @Test
    @DisplayName("the start waits for the copy to catch up")
    void theStartWaitsForTheCopy() {
        AtomicInteger polls = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        RfqClusterConfiguration.awaitCopy(() -> polls.incrementAndGet() > 3, () -> null, closed::incrementAndGet,
                TimeUnit.SECONDS.toNanos(10));
        assertThat(closed).hasValue(0);
    }

    @Test
    @DisplayName("a copy that fails, before or as it catches up, or does not catch up in time, refuses the start")
    void aFailedCopyRefusesTheStart() {
        AtomicInteger closed = new AtomicInteger();
        assertThatThrownBy(() -> RfqClusterConfiguration.awaitCopy(() -> false, () -> "another log",
                closed::incrementAndGet, SHORT)).hasMessageContaining("another log");
        AtomicBoolean caughtUp = new AtomicBoolean(true);
        assertThatThrownBy(() -> RfqClusterConfiguration.awaitCopy(caughtUp::get, () -> "refused as it caught up",
                closed::incrementAndGet, SHORT)).hasMessageContaining("refused as it caught up");
        assertThatThrownBy(() -> RfqClusterConfiguration.awaitCopy(() -> false, () -> null,
                closed::incrementAndGet, SHORT)).hasMessageContaining("not caught up in time");
        assertThat(closed).hasValue(3);
    }

    @Test
    @DisplayName("a gateway's copy is kept where the orchestrator names, else beside the event log, else refused")
    void theCopysRoot() {
        RfqClusterSettings.Mode mode = RfqClusterSettings.Mode.REMOTE;
        StandardEnvironment named = env(Map.of(RfqClusterSettings.PREFIX + "journal-path", "/j"));
        assertThat(RfqConfiguration.copyRoot(named, mode, "/log")).isEqualTo("/j");
        assertThat(RfqConfiguration.copyRoot(env(Map.of()), mode, "/log")).isEqualTo("/log-rfq");
        assertThatThrownBy(() -> RfqConfiguration.copyRoot(env(Map.of()), mode, " "))
                .hasMessageContaining("needs a journal");
        assertThatThrownBy(() -> RfqConfiguration.copyRoot(env(Map.of()), mode, null))
                .hasMessageContaining("needs a journal");
    }

    @Test
    @DisplayName("with several gateways each answers for the sessions reference data assigns it; one answers for all")
    void eachGatewaysOwnSessions() {
        SessionRegistry sessions = new SessionRegistry();
        sessions.register(new SessionRegistry.SessionInfo("VENUE", "DEALER2", 1,
                SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true, RfqRole.BOTH, true, SessionProtocol.FIX, 2));
        assertThat(RfqConfiguration.ownCompIds(env(Map.of()), sessions)).isNull();

        Map<String, Object> keys = new HashMap<>(Map.of("market.session.gateways", "2",
                RfqClusterSettings.PREFIX + "producer-id", "2"));
        StandardEnvironment two = env(keys);
        Predicate<String> own = Objects.requireNonNull(RfqConfiguration.ownCompIds(two, sessions));
        assertThat(own.test("DEALER2")).isTrue();
        assertThat(own.test("UNKNOWN")).isFalse();
        keys.put(RfqClusterSettings.PREFIX + "producer-id", "1");
        assertThat(Objects.requireNonNull(RfqConfiguration.ownCompIds(two, sessions)).test("DEALER2")).isFalse();
    }

    /// A settings environment of the given keys, changed by changing the map.
    private static StandardEnvironment env(final Map<String, Object> keys) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", keys));
        return env;
    }
}
