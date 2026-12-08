/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0614 (ADR 066, section 7): where RFQ runs, and a gateway's stores on RFQ's cluster.
@Tag("unit")
class RfqClusterSettingsTest {

    private static StandardEnvironment env(final Map<String, Object> keys) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", keys));
        return env;
    }

    @Test
    @DisplayName("the mode is as set; unset, a one-member cluster with persistence and an event log, else in memory")
    void theModeDefaultsFromPersistence() {
        Map<String, Object> keys = new HashMap<>();
        assertThat(RfqClusterSettings.modeOf(env(keys))).isEqualTo(RfqClusterSettings.Mode.NONE);
        keys.put("market.persistence.enabled", "true");
        assertThat(RfqClusterSettings.modeOf(env(keys))).as("no event log").isEqualTo(RfqClusterSettings.Mode.NONE);
        keys.put("market.persistence.event-log-path", "/tmp/events");
        assertThat(RfqClusterSettings.modeOf(env(keys))).isEqualTo(RfqClusterSettings.Mode.LOCAL);
        keys.put(RfqClusterSettings.MODE, "remote");
        assertThat(RfqClusterSettings.modeOf(env(keys))).isEqualTo(RfqClusterSettings.Mode.REMOTE);
    }

    @Test
    @DisplayName("a local member sits beside the event log on localhost; a gateway names every member's ingress")
    void theSettingsOfALocalMemberAndAGateway() {
        Map<String, Object> keys = new HashMap<>();
        keys.put("market.persistence.enabled", "true");
        RfqClusterSettings local = RfqClusterSettings.from(env(keys), "/var/venue/events");
        assertThat(local.mode()).isEqualTo(RfqClusterSettings.Mode.NONE);
        keys.put(RfqClusterSettings.MODE, "LOCAL");
        local = RfqClusterSettings.from(env(keys), "/var/venue/events");
        assertThat(local.dir()).hasToString("/var/venue/events-rfq/cluster");
        assertThat(local.ingressEndpoints()).startsWith("0=localhost:");
        assertThat(local.producerId()).isEqualTo(1);

        keys.put(RfqClusterSettings.MODE, "REMOTE");
        keys.put(RfqClusterSettings.PREFIX + "hosts", "10.0.0.1,10.0.0.2,10.0.0.3");
        keys.put(RfqClusterSettings.PREFIX + "base-port", "41400");
        keys.put(RfqClusterSettings.PREFIX + "producer-id", "2");
        RfqClusterSettings gateway = RfqClusterSettings.from(env(keys), null);
        assertThat(gateway.ingressEndpoints()).isEqualTo("0=10.0.0.1:41401,1=10.0.0.2:41411,2=10.0.0.3:41421");
        assertThat(gateway.producerId()).isEqualTo(2);
        assertThat(gateway.dir()).isNull();

        keys.put(RfqClusterSettings.MODE, "LOCAL");
        assertThatThrownBy(() -> RfqClusterSettings.from(env(keys), " "))
                .hasMessageContaining("needs market.persistence.event-log-path");
    }

    @Test
    @DisplayName("a gateway's stores hold no command log, and refuse the start over one of an earlier release")
    void aGatewaysStoresRefuseAnEarlierCommandLog(@TempDir final Path dir) throws Exception {
        try (RfqStores stores = RfqStores.gatewayCopy(dir.resolve("fresh").toString())) {
            assertThat(stores.isDurable()).isTrue();
        }
        Files.createDirectories(dir.resolve("old/commands"));
        assertThatThrownBy(() -> RfqStores.gatewayCopy(dir.resolve("old").toString()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("is of an earlier release");
    }
}
