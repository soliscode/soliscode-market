/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0270 — the ports a venue reports when it is ready, and the port keys it refuses at `0`.
class BoundPortsTest {

    @Test
    @DisplayName("the readiness line gives the ports bound and the configured ones for ports not bound")
    void theReadinessLineGivesThePortsBoundAndTheConfiguredOnesForPortsNotBound() {
        BoundPorts bound = new BoundPorts();
        bound.bound(BoundPorts.ORDER_ENTRY, 40001);
        bound.bound(BoundPorts.HTTP, 40003);
        StandardEnvironment environment = environment(Map.of(BoundPorts.ORDER_ENTRY, "0",
                BoundPorts.MARKET_DATA, "9877"));

        assertThat(VenueReadinessConfiguration.ports(bound, environment))
                .isEqualTo("order-entry-port=40001, market-data-port=9877, http-port=40003");
    }

    @Test
    @DisplayName("drop copy is reported where it is enabled")
    void dropCopyIsReportedWhereItIsEnabled() {
        BoundPorts bound = new BoundPorts();
        bound.bound(BoundPorts.DROP_COPY, 40002);
        StandardEnvironment environment = environment(Map.of("market.drop-copy.enabled", "true"));

        assertThat(VenueReadinessConfiguration.ports(bound, environment))
                .isEqualTo("order-entry-port=none, market-data-port=none, drop-copy-port=40002");
    }

    @Test
    @DisplayName("T-0439: the binary order-entry port is reported as bound, or as configured where it is enabled")
    void fixpIsReportedWhereItIsEnabled() {
        BoundPorts bound = new BoundPorts();
        assertThat(VenueReadinessConfiguration.ports(bound, environment(Map.of())))
                .doesNotContain("fixp-port");
        assertThat(VenueReadinessConfiguration.ports(bound, environment(Map.of("market.order-entry.fixp.enabled",
                "true")))).endsWith(", fixp-port=9880");
        bound.bound(BoundPorts.FIXP, 40004);
        assertThat(VenueReadinessConfiguration.ports(bound, environment(Map.of())))
                .isEqualTo("order-entry-port=none, market-data-port=none, fixp-port=40004");
    }

    @Test
    @DisplayName("T-0439: the ports planned are kept by key, the latest winning, apart from those bound")
    void plannedPorts() {
        BoundPorts bound = new BoundPorts();
        bound.planned(BoundPorts.ORDER_ENTRY, 9876);
        bound.planned(BoundPorts.HTTP, 8080);
        bound.planned(BoundPorts.HTTP, 8081);
        assertThat(bound.planned()).containsExactlyInAnyOrderEntriesOf(Map.of(BoundPorts.ORDER_ENTRY, 9876,
                BoundPorts.HTTP, 8081));
        assertThat(bound.port(BoundPorts.ORDER_ENTRY)).isEmpty();
    }

    @Test
    @DisplayName("port zero is refused where the port is not bound at start naming the key")
    void portZeroIsRefusedWhereThePortIsNotBoundAtStartNamingTheKey() {
        BoundPorts.requireReportable(BoundPorts.ORDER_ENTRY, 0, true, "n/a");
        BoundPorts.requireReportable(BoundPorts.ORDER_ENTRY, 9876, false, "n/a");
        assertThatThrownBy(() -> BoundPorts.requireReportable(BoundPorts.ORDER_ENTRY, 0, false,
                "a cold-spare session process binds its order-entry acceptor only when it takes over"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("market.order-entry.port=0 is not supported here: a cold-spare");
    }

    private static StandardEnvironment environment(final Map<String, Object> properties) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", properties));
        return environment;
    }
}
