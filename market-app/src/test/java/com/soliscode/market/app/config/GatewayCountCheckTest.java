/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0522 (ADR 057, section 5): the start-up checks of `market.session.gateways`.
@Tag("unit")
class GatewayCountCheckTest {

    private final Map<String, Object> settings = new HashMap<>();
    private final StandardEnvironment environment = new StandardEnvironment();

    GatewayCountCheckTest() {
        environment.getPropertySources().addFirst(new MapPropertySource("test", settings));
    }

    @Test
    @DisplayName("one gateway, the default, passes and refuses nothing")
    void oneGatewayPasses() {
        settings.put("market.eod.output-dir", "/tmp/eod");
        assertThat(errors(sessions(1), true)).isEmpty();
        assertThat(GatewayCountCheck.gateways(environment)).isEqualTo(1);
    }

    @Test
    @DisplayName("several gateways need a cluster, allow drop copy (T-0606) and settlement files, bound the sessions")
    void severalGatewaysAreChecked() {
        settings.put(GatewayCountCheck.GATEWAYS, "2");
        settings.put("market.eod.output-dir", "/tmp/eod");
        assertThat(errors(sessions(1), false)).as("a member or replica has no matching channel")
                .noneMatch(e -> e.contains("need a matching cluster"));
        environment.setActiveProfiles("session-active");
        List<String> errors = errors(sessions(3), true);
        assertThat(errors).anyMatch(e -> e.contains("need a matching cluster"))
                .noneMatch(e -> e.contains("drop copy"))
                .noneMatch(e -> e.contains("settlement files") || e.contains("market.eod.output-dir"))
                .anyMatch(e -> e.contains("session C names gateway 3"));

        // T-0599 (ADR 062, section 5): settlement files are built from every shard's output, with two gateways.
        settings.put("market.transport.matching-channel.type", "CLUSTER");
        assertThat(errors(sessions(2), false)).isEmpty();
        // T-0606 (ADR 064): on a matching cluster drop copy is the drop-copy role's, whatever the gateways.
        assertThat(errors(sessions(2), true)).singleElement().asString().contains("drop-copy role");
        settings.put(GatewayCountCheck.GATEWAYS, "1");
        assertThat(errors(sessions(1), true)).singleElement().asString().contains("drop-copy role");
    }

    @Test
    @DisplayName("the count is 1 to 4093 (T-0588: 4094 is the deciding replica's), and a firm's sessions are "
            + "bounded too")
    void theCountIsBounded() {
        settings.put(GatewayCountCheck.GATEWAYS, "4094");
        assertThat(errors(sessions(1), false)).singleElement().asString().contains("from 1 to 4093");

        settings.put(GatewayCountCheck.GATEWAYS, "1");
        settings.put("market.firms[0].name", "alpha");
        settings.put("market.firms[0].sessions[0].target-comp-id", "F1");
        settings.put("market.firms[0].sessions[0].gateway", "2");
        assertThat(errors(sessions(1), false)).singleElement().asString()
                .contains("market.firms[alpha].sessions: session F1 names gateway 2");
    }

    @Test
    @DisplayName("a client CompID configured on two gateways is refused")
    void aClientOnTwoGatewaysIsRefused() {
        settings.put(GatewayCountCheck.GATEWAYS, "2");
        settings.put("market.firms[0].name", "alpha");
        settings.put("market.firms[0].sessions[0].sender-comp-id", "OTHER");
        settings.put("market.firms[0].sessions[0].target-comp-id", "C");
        settings.put("market.firms[0].sessions[0].gateway", "1");
        assertThat(errors(sessions(2), false)).singleElement().asString()
                .contains("client CompID C is on gateways 2 and 1");
    }

    private List<String> errors(final SessionsProperties sessions, final boolean dropCopy) {
        List<String> errors = new ArrayList<>();
        GatewayCountCheck.validate(environment, sessions, dropCopy, errors);
        return errors;
    }

    @Test
    @DisplayName("T-0606: a drop-copy session is served by drop copy, not a gateway: its gateway is not checked")
    void aDropCopySessionIsNotAGateways() {
        SessionsProperties.SessionConfig copy = new SessionsProperties.SessionConfig("MARKET", "DC", 30, false, "*",
                "DROP_COPY", null, null, null, null, null, null, 9);
        SessionsProperties sessions = new SessionsProperties(null, null, null, 0, 0, 0, 0, "MARKET", List.of(copy),
                null);
        List<String> errors = new java.util.ArrayList<>();
        GatewayCountCheck.validate(environment, sessions, false, errors);
        assertThat(errors).isEmpty();
    }

    private static SessionsProperties sessions(final int gateway) {
        SessionsProperties.SessionConfig config = new SessionsProperties.SessionConfig("MARKET", "C", 30, true, "*",
                "ORDER_ENTRY", null, null, null, null, null, null, gateway);
        return new SessionsProperties(null, null, null, 0, 0, 0, 0, "MARKET", List.of(config), null);
    }
}
