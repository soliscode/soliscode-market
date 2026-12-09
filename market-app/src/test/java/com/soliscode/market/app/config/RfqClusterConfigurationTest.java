/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
import static org.mockito.Mockito.mock;

/// T-0614 (ADR 066, section 5), T-0617 (ADR 067, section 3): a gateway's RFQ wiring: who prints RFQ's trades, and
/// whose participants a gateway answers for.
@Tag("unit")
class RfqClusterConfigurationTest {

    @Test
    @DisplayName("gateway 1 prints RFQ trades where market data runs in its process; no other gateway does")
    void gatewayOnePrints() {
        RfqTradeReporter reporter = RfqTradeReporter.none();
        assertThat(RfqClusterConfiguration.printsFor(1, reporter, mock(MdEventPump.class))).isSameAs(reporter);
        assertThat(RfqClusterConfiguration.printsFor(1, reporter, null)).isNotSameAs(reporter);
        assertThat(RfqClusterConfiguration.printsFor(2, reporter, mock(MdEventPump.class))).isNotSameAs(reporter);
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
