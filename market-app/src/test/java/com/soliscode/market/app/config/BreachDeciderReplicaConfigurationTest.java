/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.core.convert.support.ConfigurableConversionService;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MembershipService;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0588 (ADR 060, "Settings") — what the `aggregation-replica` role reads for the deciding replica:
/// its mode, the lease's settings, and the firms' limits.
@Tag("unit")
class BreachDeciderReplicaConfigurationTest {

    private static final String LEVELS = "market.risk.breach-levels.firm-open-exposure[0].";

    @Test
    @DisplayName("the mode is off by default, and lease or always; anything else refuses the start")
    void theMode() {
        assertThat(BreachDeciderReplicaConfiguration.mode(environment(Map.of())))
                .isEqualTo(BreachDeciderReplicaConfiguration.Mode.OFF);
        assertThat(BreachDeciderReplicaConfiguration.mode(environment(Map.of(
                "market.aggregation.decider.mode", " Lease "))))
                .isEqualTo(BreachDeciderReplicaConfiguration.Mode.LEASE);
        assertThat(BreachDeciderReplicaConfiguration.mode(environment(Map.of(
                "market.aggregation.decider.mode", "always"))))
                .isEqualTo(BreachDeciderReplicaConfiguration.Mode.ALWAYS);
        assertThatThrownBy(() -> BreachDeciderReplicaConfiguration.mode(environment(Map.of(
                "market.aggregation.decider.mode", "sometimes")))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("off, lease or always");
    }

    @Test
    @DisplayName("off: no decider, with levels set or not")
    void offHasNoDecider() {
        Map<String, Object> settings = new HashMap<>(replica());
        settings.put(LEVELS + "at", "80");
        settings.put(LEVELS + "action", "alert");
        settings.put(LEVELS + "release", "auto");
        settings.put(LEVELS + "release-below", "75");

        BreachDeciderReplicaConfiguration.ReplicaDeciding deciding = deciding(environment(settings));

        assertThat(deciding.worker()).isNull();
        assertThat(deciding.step()).isNull();
        deciding.start();
        deciding.close();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        new BreachDeciderReplicaConfiguration().replicaDeciderMeters(deciding).bindTo(registry);
        assertThat(registry.getMeters()).isEmpty();
    }

    @Test
    @DisplayName("always: a decider with no lease, and its gauges")
    void alwaysDecides() {
        Map<String, Object> settings = new HashMap<>(replica());
        settings.put("market.aggregation.decider.mode", "always");

        try (BreachDeciderReplicaConfiguration.ReplicaDeciding deciding = deciding(environment(settings))) {
            assertThat(deciding.worker()).isNotNull();
            assertThat(deciding.step()).isNotNull();
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            new BreachDeciderReplicaConfiguration().replicaDeciderMeters(deciding).bindTo(registry);
            assertThat(registry.get("aggregation.decider.holder").gauge().value()).isZero();
            assertThat(registry.get("aggregation.decider.wrong-version").gauge().value()).isZero();
            assertThat(registry.get("aggregation.decider.fenced").functionCounter().count()).isZero();
            assertThat(registry.get("aggregation.decider.take-ups").functionCounter().count()).isZero();
            assertThat(registry.get("aggregation.decider.decided").tag("action", "cancel-all").tag("change", "set")
                    .functionCounter().count()).isZero();
        }
    }

    @Test
    @DisplayName("lease: the etcd endpoints and the region are required, and the time to live is at least 2 s")
    void leaseNeedsItsSettings() {
        Map<String, Object> settings = new HashMap<>(replica());
        settings.put("market.aggregation.decider.mode", "lease");
        assertThatThrownBy(() -> deciding(environment(settings))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("etcd-endpoints");

        settings.put("market.aggregation.decider.etcd-endpoints", "http://127.0.0.1:2379");
        settings.put("market.aggregation.decider.region", "r1");
        settings.put("market.aggregation.decider.lease-ttl", "1s");
        assertThatThrownBy(() -> deciding(environment(settings))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 2s");

        settings.put("market.aggregation.decider.lease-ttl", "3s");
        settings.put("market.aggregation.decider.holder-id", "host-2");
        try (BreachDeciderReplicaConfiguration.ReplicaDeciding deciding = deciding(environment(settings))) {
            assertThat(deciding.worker()).as("etcd is asked only once the thread campaigns").isNotNull();
        }
    }

    @Test
    @DisplayName("the firms' limits: the firm open exposure resolved per firm, the one firm resting-order limit, "
            + "and the reference data's firms")
    void theFirmsLimits() {
        MembershipService membership = mock(MembershipService.class);
        when(membership.allFirms()).thenReturn(List.of(new Firm(3, "A", false, false, 0L, 0L)));
        ReplicaDecider.Limits limits = BreachDeciderReplicaConfiguration.limits(risk(5_000L),
                preTrade(12), membership);

        assertThat(limits.limit(3, BreachLimit.FIRM_OPEN_EXPOSURE)).isEqualTo(5_000L);
        assertThat(limits.limit(3, BreachLimit.FIRM_RESTING_ORDERS)).isEqualTo(12L);
        assertThat(limits.firms()).containsExactly(3);
        assertThat(BreachDeciderReplicaConfiguration.limits(risk(0L), preTrade(null), membership)
                .limit(3, BreachLimit.FIRM_RESTING_ORDERS)).as("none set").isZero();
    }

    private static BreachDeciderReplicaConfiguration.ReplicaDeciding deciding(final StandardEnvironment environment) {
        MembershipService membership = mock(MembershipService.class);
        when(membership.allFirms()).thenReturn(List.of());
        return new BreachDeciderReplicaConfiguration().replicaDeciding(environment, risk(0L), preTrade(null),
                membership);
    }

    private static RiskProperties risk(final long firmOpenExposure) {
        return new RiskProperties(0L, 0L, 0L, 0L, 0L, 0L, firmOpenExposure, 0L, new RiskProperties.Persist(false, 0));
    }

    private static PreTradeProperties preTrade(final @Nullable Integer firmResting) {
        return new PreTradeProperties(1_000, null, null, null, firmResting, null);
    }

    private static Map<String, Object> replica() {
        Map<String, Object> settings = new HashMap<>();
        settings.put("market.aggregation.dir", "/var/market/aggregation");
        settings.put("market.aggregation.hosts", "127.0.0.1");
        settings.put("market.aggregation.base-port", "41500");
        settings.put("market.aggregation.replay-endpoint", "127.0.0.1:44500");
        return settings;
    }

    private static StandardEnvironment environment(final Map<String, Object> settings) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.setConversionService((ConfigurableConversionService) ApplicationConversionService
                .getSharedInstance());
        environment.getPropertySources().addFirst(new MapPropertySource("test", settings));
        return environment;
    }
}
