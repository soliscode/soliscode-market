/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.SessionRateLimitOverride;
import com.soliscode.market.session.SessionRateLimitOverrides;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0423: the order-entry sessions whose rate-limit overrides `RateLimitConfiguration` collects, from
/// the firms' sessions and `market.sessions.list[]`.
@Tag("unit")
class RateLimitConfigurationTest {

    private static SessionsProperties.SessionConfig session(final @Nullable String sender, final String target,
                                                            final @Nullable String type,
                                                            final @Nullable Integer capacity) {
        return new SessionsProperties.SessionConfig(sender, target, 30, false, null, type, null, null, null, null,
                capacity == null ? null
                        : new SessionRateLimitProperties(null, capacity, null, null, null, null, null, null));
    }

    private static SessionsProperties sessions(final @Nullable String acceptor,
                                               final List<SessionsProperties.SessionConfig> list) {
        return new SessionsProperties(null, null, null, 0, 0, 0, 0, acceptor, list, null);
    }

    private static List<String> keys(final SessionRateLimitOverrides overrides) {
        List<String> keys = new ArrayList<>();
        for (final SessionRateLimitOverrides.Entry entry : overrides.entries()) {
            keys.add(entry.senderCompId() + "/" + entry.targetCompId());
        }
        return keys;
    }

    @Test
    @DisplayName("every order-entry and RFQ session is present, from the firms and the session list")
    void everyTradingSessionIsPresent() {
        List<FirmsProperties.Firm> firms = new ArrayList<>();
        firms.add(new FirmsProperties.Firm("A", 1, false, List.of(
                session(null, "OE1", null, 50),
                session("VENUE", "MD1", "market_data", null),
                session(null, "DC1", "DROP_COPY", null),
                session(null, "RFQ1", "RFQ", null))));
        firms.add(new FirmsProperties.Firm("B", 2, false, null));
        SessionRateLimitOverrides overrides = new RateLimitConfiguration().sessionRateLimitOverrides(
                new FirmsProperties(firms), sessions("ACCEPTOR", List.of(session("OTHER", "OE2", "order_entry",
                        null))));

        assertThat(keys(overrides)).containsExactly("ACCEPTOR/OE1", "ACCEPTOR/RFQ1", "OTHER/OE2");
        SessionRateLimitOverride oe1 = overrides.find("ACCEPTOR", "OE1");
        assertThat(oe1).isNotNull();
        assertThat(oe1.capacity()).isEqualTo(50);
        SessionRateLimitOverride oe2 = overrides.find("OTHER", "OE2");
        assertThat(oe2).isNotNull();
        assertThat(oe2.capacity()).isNull();
    }

    @Test
    @DisplayName("with no firms or session list, and no acceptor CompID, there are no overrides")
    void noSessions() {
        SessionRateLimitOverrides overrides = new RateLimitConfiguration().sessionRateLimitOverrides(
                new FirmsProperties(null), new SessionsProperties(null, null, null, 0, 0, 0, 0, null, null, null));
        assertThat(keys(overrides)).isEmpty();
    }

    @Test
    @DisplayName("a session with no sender is on the default acceptor CompID")
    void defaultAcceptor() {
        SessionRateLimitOverrides overrides = new RateLimitConfiguration().sessionRateLimitOverrides(
                new FirmsProperties(null), sessions(null, List.of(session(null, "OE1", null, null))));
        assertThat(keys(overrides)).containsExactly(RateLimitConfiguration.DEFAULT_ACCEPTOR_COMP_ID + "/OE1");
    }
}
