package com.soliscode.market.app.config;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0270 — the ports a venue reports when it is ready, and the port keys it refuses at `0`.
class BoundPortsTest {

    @Test
    void theReadinessLine_givesThePortsBound_andTheConfiguredOnesForPortsNotBound() {
        BoundPorts bound = new BoundPorts();
        bound.bound(BoundPorts.ORDER_ENTRY, 40001);
        bound.bound(BoundPorts.HTTP, 40003);
        StandardEnvironment environment = environment(Map.of(BoundPorts.ORDER_ENTRY, "0",
                BoundPorts.MARKET_DATA, "9877"));

        assertThat(VenueReadinessConfiguration.ports(bound, environment))
                .isEqualTo("order-entry-port=40001, market-data-port=9877, http-port=40003");
    }

    @Test
    void dropCopy_isReportedWhereItIsEnabled() {
        BoundPorts bound = new BoundPorts();
        bound.bound(BoundPorts.DROP_COPY, 40002);
        StandardEnvironment environment = environment(Map.of("market.drop-copy.enabled", "true"));

        assertThat(VenueReadinessConfiguration.ports(bound, environment))
                .isEqualTo("order-entry-port=none, market-data-port=none, drop-copy-port=40002");
    }

    @Test
    void portZero_isRefused_whereThePortIsNotBoundAtStart_namingTheKey() {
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
