/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Rules RL-3, RL-11: each session's state at logon, from the venue defaults and its override (T-0375).
@Tag("unit")
class SessionRateLimitContextFactoryTest {

    private static final SessionRateLimitOverride.Values CAPACITY_ONLY = new SessionRateLimitOverride.Values(
            null, 500, null, null, null, null, null, null, null, null, null, null);

    private static SessionRateLimitContextFactory factory(final RateLimitSettings venue, final boolean otr,
                                                          final SessionRateLimitOverrides overrides) {
        return new SessionRateLimitContextFactory(venue, new RateLimitChecker(MessageWeightTable.defaults(), venue),
                overrides, 60, otr, SessionRateLimitContextFactory.ExtensionDefaults.STANDARD);
    }

    @Test
    @DisplayName("AC-RL-43/25: with nothing configured a session gets a full bucket of 100 refilling at 50")
    void defaults() {
        SessionRateLimitContext ctx = factory(RateLimitSettings.withDefaults(true), false,
                SessionRateLimitOverrides.none()).create("MARKET", "C1", "k");
        assertThat(ctx.tokenBucket().capacity()).isEqualTo(100.0);
        assertThat(ctx.tokenBucket().tokens()).isEqualTo(100.0);
        assertThat(ctx.settings().refillPerSecond()).isEqualTo(50.0);
        assertThat(ctx.queue().isEmpty()).isTrue();
        assertThat(ctx.otrMonitor()).isNull();
    }

    @Test
    @DisplayName("AC-RL-41: an override of capacity alone takes every other field from the venue")
    void fieldByField() {
        RateLimitSettings venue = RateLimitSettings.withDefaults(true);
        venue.setAction(RateLimitAction.DROP);
        SessionRateLimitContextFactory f = factory(venue, false, new SessionRateLimitOverrides(
                List.of(SessionRateLimitOverrides.Entry.of("MARKET", "HFT", CAPACITY_ONLY))));
        SessionRateLimitContext hft = f.create("MARKET", "HFT", "hft");
        SessionRateLimitContext other = f.create("MARKET", "OTHER", "other");
        assertThat(hft.tokenBucket().capacity()).isEqualTo(500.0);
        assertThat(hft.settings().refillPerSecond()).isEqualTo(50.0);
        assertThat(hft.settings().action()).isEqualTo(RateLimitAction.DROP);
        assertThat(other.tokenBucket().capacity()).isEqualTo(100.0);
    }

    @Test
    @DisplayName("AC-RL-40/42: each overridden field, the switch and the extension's included, applies to its session")
    void everyField() {
        RateLimitSettings venue = RateLimitSettings.withDefaults(false);
        SessionRateLimitOverride.Values all = new SessionRateLimitOverride.Values(true, 7, 8,
                RateLimitAction.QUEUE, 9, 10L, true, 11, 12, 13.0, true, false);
        SessionRateLimitContextFactory f = factory(venue, true,
                new SessionRateLimitOverrides(List.of(SessionRateLimitOverrides.Entry.of("MARKET", "S", all))));
        SessionThrottleSettings s = f.create("MARKET", "S", "s").settings();
        assertThat(s.enabled()).isTrue();
        assertThat(s.capacity()).isEqualTo(7.0);
        assertThat(s.refillPerSecond()).isEqualTo(8.0);
        assertThat(s.action()).isEqualTo(RateLimitAction.QUEUE);
        assertThat(s.queueMaxMessages()).isEqualTo(9);
        assertThat(s.queueMaxWaitNanos()).isEqualTo(10_000_000L);
        assertThat(s.disconnectEnabled()).isTrue();
        assertThat(s.disconnectMaxThrottled()).isEqualTo(11);
        assertThat(s.disconnectWindowSeconds()).isEqualTo(12);
        assertThat(s.warningThresholdPct()).isEqualTo(13.0);
        assertThat(s.extensionEnabled()).isTrue();
        assertThat(s.extensionNotifyOnLogon()).isFalse();
        SessionThrottleSettings other = f.create("MARKET", "T", "t").settings();
        assertThat(other.enabled()).as("the venue switch is off for a session without an override").isFalse();
        assertThat(other.extensionEnabled()).isFalse();
        assertThat(other.extensionNotifyOnLogon()).isTrue();
    }

    @Test
    @DisplayName("each capacity below the largest message weight is warned of, the venue's and each session's")
    void eachCapacityBelowTheLargestWeightIsWarnedOf() {
        RateLimitSettings venue = RateLimitSettings.withDefaults(true);
        venue.setSessionCapacity(3);
        MessageWeightTable heavy = MessageWeightTable.of(5.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0);
        SessionRateLimitOverrides overrides = new SessionRateLimitOverrides(List.of(
                SessionRateLimitOverrides.Entry.of("MARKET", "LOW", capacity(2)),
                SessionRateLimitOverrides.Entry.of("MARKET", "HIGH", capacity(10)),
                SessionRateLimitOverrides.Entry.of("MARKET", "NONE", new SessionRateLimitOverride.Values(
                        true, null, null, null, null, null, null, null, null, null, null, null))));
        SessionRateLimitContextFactory f = new SessionRateLimitContextFactory(venue,
                new RateLimitChecker(heavy, venue), overrides, 60, false,
                SessionRateLimitContextFactory.ExtensionDefaults.STANDARD);

        assertThat(f.warnIfCapacityBelowWeights()).as("the venue's 3 and LOW's 2").isEqualTo(2);

        venue.setSessionCapacity(5);
        assertThat(f.warnIfCapacityBelowWeights()).as("LOW's alone").isEqualTo(1);
        assertThat(factory(RateLimitSettings.withDefaults(true), false, SessionRateLimitOverrides.none())
                .warnIfCapacityBelowWeights()).isZero();
    }

    private static SessionRateLimitOverride.Values capacity(final int capacity) {
        return new SessionRateLimitOverride.Values(null, capacity, null, null, null, null, null, null, null, null,
                null, null);
    }

    @Test
    @DisplayName("Rule RL-11: OTR monitoring depends on its own setting, not on the switch")
    void otrIndependentOfSwitch() {
        SessionRateLimitContext ctx = factory(RateLimitSettings.withDefaults(false), true,
                SessionRateLimitOverrides.none()).create("MARKET", "C1", "k");
        assertThat(ctx.otrMonitor()).isNotNull();
    }
}
