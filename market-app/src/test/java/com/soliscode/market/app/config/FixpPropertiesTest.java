/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import com.soliscode.market.api.SessionProtocol;
import com.soliscode.market.session.fixp.FixpSettings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0439 (Feature 042): every key of `market.order-entry.fixp` binds to the acceptor's settings, and
/// a session's `protocol` binds.
@Tag("unit")
class FixpPropertiesTest {

    private static FixpProperties bind(final Map<String, String> keys) {
        return new Binder(new MapConfigurationPropertySource(keys))
                .bind("market.order-entry.fixp", Bindable.of(FixpProperties.class))
                .orElseGet(FixpProperties::new);
    }

    @Test
    @DisplayName("every key binds, in the settings file's spelling")
    void everyKey() {
        Map<String, String> keys = new HashMap<>();
        String p = "market.order-entry.fixp.";
        keys.put(p + "enabled", "true");
        keys.put(p + "port", "19880");
        keys.put(p + "bind-host", "127.0.0.1");
        keys.put(p + "max-frame-bytes", "8192");
        keys.put(p + "keepalive.min", "200ms");
        keys.put(p + "keepalive.max", "30s");
        keys.put(p + "negotiate-timeout", "2s");
        keys.put(p + "establish-timeout", "3s");
        keys.put(p + "timestamp-skew", "10s");
        keys.put(p + "retransmit.max-count", "100");
        keys.put(p + "retention.max-messages", "5000");
        keys.put(p + "retention.max-bytes", "64MB");
        keys.put(p + "retention.memory-max-bytes", "8MB");
        keys.put(p + "slow-consumer.max-buffer-bytes", "1MB");
        keys.put(p + "slow-consumer.timeout", "5s");
        keys.put(p + "reads-per-poll", "4");
        FixpProperties properties = bind(keys);
        assertThat(properties.enabled()).isTrue();
        assertThat(properties.portOrDefault()).isEqualTo(19880);
        assertThat(properties.bindHostOrDefault()).isEqualTo("127.0.0.1");
        assertThat(properties.settings()).isEqualTo(new FixpSettings(8192, Duration.ofMillis(200),
                Duration.ofSeconds(30), Duration.ofSeconds(2), Duration.ofSeconds(3), Duration.ofSeconds(10), 100,
                1024L * 1024, Duration.ofSeconds(5), 4));
        FixpProperties.Retention retention = properties.retentionOrDefault();
        assertThat(retention.maxMessagesOrDefault()).isEqualTo(5000L);
        assertThat(retention.maxBytesOrDefault()).isEqualTo(64L * 1024 * 1024);
        assertThat(retention.memoryMaxBytesOrDefault()).isEqualTo(8L * 1024 * 1024);
    }

    @Test
    @DisplayName("a value out of its range refuses start-up, naming the key")
    void outOfRange() {
        FixpProperties properties = bind(Map.of("market.order-entry.fixp.max-frame-bytes", "100"));
        assertThatThrownBy(properties::settings).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-frame-bytes");
    }

    @Test
    @DisplayName("SET-1: a session's protocol binds, FIX when left out")
    void sessionProtocol() {
        Binder binder = new Binder(new MapConfigurationPropertySource(Map.of(
                "market.sessions.acceptor-comp-id", "MARKET",
                "market.sessions.list[0].target-comp-id", "BIN1",
                "market.sessions.list[0].protocol", "FIXP",
                "market.sessions.list[1].target-comp-id", "FIX1")));
        SessionsProperties sessions = binder.bind("market.sessions", Bindable.of(SessionsProperties.class)).get();
        assertThat(sessions.list()).extracting(SessionsProperties.SessionConfig::protocolOrDefault)
                .containsExactly(SessionProtocol.FIXP, SessionProtocol.FIX);
    }
}
