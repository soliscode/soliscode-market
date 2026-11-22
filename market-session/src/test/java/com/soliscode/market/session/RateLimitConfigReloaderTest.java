/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Principal;
import com.soliscode.market.refdata.InMemorySystemConfigService;

import static org.assertj.core.api.Assertions.assertThat;

/// Rule RL-19: runtime changes of the venue defaults and the per-session overrides (T-0375).
@Tag("unit")
class RateLimitConfigReloaderTest {

    private final InMemorySystemConfigService svc = new InMemorySystemConfigService();
    private final RateLimitSettings.Defaults boot = RateLimitSettings.Defaults.standard(true);
    private final SessionRateLimitOverrides overrides = new SessionRateLimitOverrides(List.of(
            SessionRateLimitOverrides.Entry.of("MARKET", "HFT", new SessionRateLimitOverride.Values(null, 500, null,
                    null, null, null, null, null, null, null, null, null)),
            SessionRateLimitOverrides.Entry.of("MARKET", "PLAIN", SessionRateLimitOverride.Values.NONE)));
    private final RateLimitKeys keys = new RateLimitKeys(boot, overrides);
    private final RateLimitSettings settings = new RateLimitSettings(boot);
    private final AtomicInteger capacityChanges = new AtomicInteger();

    RateLimitConfigReloaderTest() {
        new RateLimitConfigReloader(svc, keys, settings, capacityChanges::incrementAndGet).register();
    }

    private SessionThrottleSettings session(final String target) {
        SessionRateLimitOverride o = overrides.find("MARKET", target);
        return new SessionThrottleSettings(settings, o != null ? o : SessionRateLimitOverride.inheritAll(),
                false, true);
    }

    private RateLimitKeys.SessionKey key(final String target, final SessionOverrideField field) {
        String name = RateLimitKeys.sessionKeyName("MARKET", target, field);
        return keys.sessionKeys().stream().filter(k -> k.key().name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("AC-RL-60: a venue capacity change reaches sessions without an override, keeping their tokens")
    void venueCapacityChange() {
        SessionRateLimitContext plain = new SessionRateLimitContext("PLAIN", session("PLAIN"),
                new OrderToTradeMonitor(60));
        SessionRateLimitContext hft = new SessionRateLimitContext("HFT", session("HFT"), new OrderToTradeMonitor(60));
        plain.otrMonitor().recordOrder();
        hft.tokenBucket().tryConsume(499);

        svc.set(keys.sessionCapacity(), 40, Principal.SYSTEM, "lower");

        assertThat(plain.tokenBucket().capacity()).isEqualTo(40.0);
        assertThat(plain.tokenBucket().tokens()).as("kept, capped at the new capacity").isEqualTo(40.0);
        assertThat(hft.tokenBucket().capacity()).as("an override is not touched").isEqualTo(500.0);
        assertThat(hft.tokenBucket().tokens()).as("nor its tokens").isLessThan(2.0);
        assertThat(plain.otrMonitor().currentRatio()).as("nor an OTR window").isInfinite();
        assertThat(capacityChanges).hasValue(1);

        svc.set(keys.queueMaxWaitMillis(), 5, Principal.SYSTEM, "shorter");
        svc.set(keys.disconnectMaxThrottled(), 5, Principal.SYSTEM, "tighter");
        assertThat(hft.tokenBucket().tokens()).as("no bucket is refilled").isLessThan(2.0);
        assertThat(plain.otrMonitor().currentRatio()).isInfinite();
    }

    @Test
    @DisplayName("AC-RL-61: a session override, then inherit, then RESET restores the boot value")
    void sessionOverrideInheritReset() {
        SessionThrottleSettings plain = session("PLAIN");
        svc.set(key("PLAIN", SessionOverrideField.CAPACITY).key(), "7", Principal.SYSTEM, "override");
        assertThat(plain.capacity()).isEqualTo(7.0);
        svc.set(key("PLAIN", SessionOverrideField.CAPACITY).key(), "inherit", Principal.SYSTEM, "back");
        assertThat(plain.capacity()).isEqualTo(100.0);

        SessionThrottleSettings hft = session("HFT");
        svc.set(key("HFT", SessionOverrideField.CAPACITY).key(), "inherit", Principal.SYSTEM, "inherit");
        assertThat(hft.capacity()).isEqualTo(100.0);
        svc.reset(key("HFT", SessionOverrideField.CAPACITY).key(), Principal.SYSTEM, "reset");
        assertThat(hft.capacity()).as("RESET restores the boot override").isEqualTo(500.0);
    }

    @Test
    @DisplayName("each override field reaches its session only")
    void everyField() {
        SessionThrottleSettings plain = session("PLAIN");
        SessionThrottleSettings hft = session("HFT");
        svc.set(key("PLAIN", SessionOverrideField.ENABLED).key(), "false", Principal.SYSTEM, "x");
        svc.set(key("PLAIN", SessionOverrideField.ACTION).key(), "drop", Principal.SYSTEM, "x");
        svc.set(key("PLAIN", SessionOverrideField.QUEUE_MAX_MESSAGES).key(), "3", Principal.SYSTEM, "x");
        svc.set(key("PLAIN", SessionOverrideField.QUEUE_MAX_WAIT_MILLIS).key(), "4", Principal.SYSTEM, "x");
        svc.set(key("PLAIN", SessionOverrideField.DISCONNECT_ENABLED).key(), "true", Principal.SYSTEM, "x");
        svc.set(key("PLAIN", SessionOverrideField.DISCONNECT_MAX_THROTTLED).key(), "5", Principal.SYSTEM, "x");
        svc.set(key("PLAIN", SessionOverrideField.DISCONNECT_WINDOW_SECONDS).key(), "6", Principal.SYSTEM, "x");
        svc.set(key("PLAIN", SessionOverrideField.WARNING_THRESHOLD_PCT).key(), "12.5", Principal.SYSTEM, "x");
        svc.set(key("PLAIN", SessionOverrideField.REFILL_PER_SECOND).key(), "9", Principal.SYSTEM, "x");
        assertThat(plain.enabled()).isFalse();
        assertThat(plain.action()).isEqualTo(RateLimitAction.DROP);
        assertThat(plain.queueMaxMessages()).isEqualTo(3);
        assertThat(plain.queueMaxWaitNanos()).isEqualTo(4_000_000L);
        assertThat(plain.disconnectEnabled()).isTrue();
        assertThat(plain.disconnectMaxThrottled()).isEqualTo(5);
        assertThat(plain.disconnectWindowSeconds()).isEqualTo(6);
        assertThat(plain.warningThresholdPct()).isEqualTo(12.5);
        assertThat(plain.refillPerSecond()).isEqualTo(9.0);
        assertThat(hft.enabled()).isTrue();
        assertThat(hft.action()).isEqualTo(RateLimitAction.REJECT);
        assertThat(hft.queueMaxMessages()).isEqualTo(100);
    }

    @Test
    @DisplayName("each venue key reaches the settings, and RESET restores the boot value")
    void venueKeys() {
        svc.set(keys.enabled(), false, Principal.SYSTEM, "x");
        svc.set(keys.action(), RateLimitAction.QUEUE, Principal.SYSTEM, "x");
        svc.set(keys.queueMaxMessages(), 9, Principal.SYSTEM, "x");
        svc.set(keys.disconnectEnabled(), true, Principal.SYSTEM, "x");
        svc.set(keys.disconnectWindowSeconds(), 3, Principal.SYSTEM, "x");
        svc.set(keys.warningThresholdPct(), 30.0, Principal.SYSTEM, "x");
        svc.set(keys.sessionRefillPerSecond(), 8, Principal.SYSTEM, "x");
        svc.set(keys.otrMaxRatio(), 2.0, Principal.SYSTEM, "x");
        svc.set(keys.otrAction(), RateLimitChecker.OtrAction.REJECT, Principal.SYSTEM, "x");
        assertThat(settings.enabled()).isFalse();
        assertThat(settings.action()).isEqualTo(RateLimitAction.QUEUE);
        assertThat(settings.queueMaxMessages()).isEqualTo(9);
        assertThat(settings.disconnectEnabled()).isTrue();
        assertThat(settings.disconnectWindowSeconds()).isEqualTo(3);
        assertThat(settings.warningThresholdPct()).isEqualTo(30.0);
        assertThat(settings.sessionRefillPerSecond()).isEqualTo(8.0);
        assertThat(settings.otrMaxRatio()).isEqualTo(2.0);
        assertThat(settings.otrAction()).isEqualTo(RateLimitChecker.OtrAction.REJECT);
        svc.reset(keys.enabled(), Principal.SYSTEM, "x");
        svc.reset(keys.action(), Principal.SYSTEM, "x");
        assertThat(settings.enabled()).isTrue();
        assertThat(settings.action()).isEqualTo(RateLimitAction.REJECT);
    }
}
