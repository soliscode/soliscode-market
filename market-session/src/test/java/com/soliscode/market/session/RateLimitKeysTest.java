/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.TakesEffect;

import static org.assertj.core.api.Assertions.assertThat;

/// Rule RL-19: the throttle's runtime keys, venue and per session (T-0375).
@Tag("unit")
class RateLimitKeysTest {

    private static final SessionRateLimitOverride.Values HFT = new SessionRateLimitOverride.Values(true, 500, 200,
            RateLimitAction.QUEUE, 200, 250L, true, 500, 10, 20.0, true, false);

    private static RateLimitKeys keys() {
        return new RateLimitKeys(RateLimitSettings.Defaults.standard(false), new SessionRateLimitOverrides(List.of(
                SessionRateLimitOverrides.Entry.of("MARKET", "HFT_CLIENT", HFT),
                SessionRateLimitOverrides.Entry.of("MARKET", "A/B C", SessionRateLimitOverride.Values.NONE))));
    }

    @Test
    @DisplayName("every venue key is live, immediate, and defaults to its boot value")
    void venueKeys() {
        RateLimitKeys k = keys();
        assertThat(k.enabled().defaultValue()).isFalse();
        assertThat(k.sessionCapacity().defaultValue()).isEqualTo(100);
        assertThat(k.sessionRefillPerSecond().defaultValue()).isEqualTo(50);
        assertThat(k.action().defaultValue()).isEqualTo(RateLimitAction.REJECT);
        assertThat(k.queueMaxMessages().defaultValue()).isEqualTo(100);
        assertThat(k.queueMaxWaitMillis().defaultValue()).isEqualTo(1000);
        assertThat(k.disconnectEnabled().defaultValue()).isFalse();
        assertThat(k.disconnectMaxThrottled().defaultValue()).isEqualTo(100);
        assertThat(k.disconnectWindowSeconds().defaultValue()).isEqualTo(10);
        assertThat(k.warningThresholdPct().defaultValue()).isZero();
        for (final ConfigKey<?> key : k.all()) {
            assertThat(key.mutability()).as(key.name()).isEqualTo(Mutability.LIVE);
            assertThat(key.takesEffect()).as(key.name()).isEqualTo(TakesEffect.IMMEDIATE);
        }
    }

    @Test
    @DisplayName("out-of-range values are refused")
    void ranges() {
        RateLimitKeys k = keys();
        assertThat(k.sessionCapacity().validator().validate(0, null).valid()).isFalse();
        assertThat(k.queueMaxWaitMillis().validator().validate(0, null).valid()).isFalse();
        assertThat(k.disconnectWindowSeconds().validator().validate(1, null).valid()).isTrue();
        assertThat(k.warningThresholdPct().validator().validate(100.0, null).valid()).isFalse();
        assertThat(k.warningThresholdPct().validator().validate(0.0, null).valid()).isTrue();
        assertThat(k.warningThresholdPct().validator().validate(99.5, null).valid()).isTrue();
    }

    @Test
    @DisplayName("each configured session has a key per field, its default the boot override or inherit")
    void sessionKeys() {
        RateLimitKeys k = keys();
        assertThat(k.sessionKeys()).hasSize(2 * SessionOverrideField.values().length);
        RateLimitKeys.SessionKey capacity = find(k, "rate-limit.sessions.MARKET:HFT_CLIENT.capacity");
        assertThat(capacity.key().defaultValue()).isEqualTo("500");
        assertThat(find(k, "rate-limit.sessions.MARKET:HFT_CLIENT.action").key().defaultValue()).isEqualTo("QUEUE");
        assertThat(find(k, "rate-limit.sessions.MARKET:HFT_CLIENT.queue.max-wait-millis").key().defaultValue())
                .isEqualTo("250");
        RateLimitKeys.SessionKey other = find(k, "rate-limit.sessions.MARKET:A~2FB~20C.capacity");
        assertThat(other.key().defaultValue()).isEqualTo(SessionOverrideField.INHERIT);
        assertThat(capacity.key().validator().validate("inherit", null).valid()).isTrue();
        assertThat(capacity.key().validator().validate("0", null).valid()).isFalse();
        assertThat(capacity.key().validator().validate("ten", null).valid()).isFalse();
        assertThat(find(k, "rate-limit.sessions.MARKET:HFT_CLIENT.action").key().validator()
                .validate("THROTTLE", null).valid()).isFalse();
    }

    @Test
    @DisplayName("AC-RL-66: the weights and the extension's settings have no runtime key")
    void noWeightOrExtensionKeys() {
        Set<String> names = keys().all().stream().map(ConfigKey::name).collect(Collectors.toSet());
        assertThat(names).noneMatch(n -> n.contains("weights") || n.contains("extension"));
    }

    @Test
    @DisplayName("a CompID keeps letters digits dots underscores and dashes and escapes every other character")
    void aCompIdEscapesEveryCharacterOutsideItsSafeSet() {
        assertThat(RateLimitKeys.escape("Az09.m_-M5")).isEqualTo("Az09.m_-M5");
        assertThat(RateLimitKeys.escape(" :[~@")).isEqualTo("~20~3A~5B~7E~40");
    }

    private static RateLimitKeys.SessionKey find(final RateLimitKeys k, final String name) {
        return k.sessionKeys().stream().filter(s -> s.key().name().equals(name)).findFirst().orElseThrow();
    }
}
