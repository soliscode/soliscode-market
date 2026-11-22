/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Rules RL-11, RL-19: a session's state across a switch change and a test reset (T-0375).
@Tag("unit")
class SessionRateLimitContextTest {

    @Test
    @DisplayName("AC-RL-64: a switch from off to on starts with a full bucket and an empty breach count")
    void switchOnResets() {
        RateLimitSettings venue = RateLimitSettings.withDefaults(false);
        venue.setSessionCapacity(5);
        venue.setSessionRefillPerSecond(0);
        SessionRateLimitContext ctx = new SessionRateLimitContext("S", SessionThrottleSettings.ofVenue(venue),
                null);
        ctx.tokenBucket().tryConsume(5);
        ctx.breachCounter().recordAndCheck(System.nanoTime(), false, 1, 10);
        venue.setEnabled(true);
        ctx.sync();
        assertThat(ctx.tokenBucket().tokens()).isEqualTo(5.0);
        assertThat(ctx.breachCounter().count(System.nanoTime())).isZero();
    }

    @Test
    @DisplayName("a test reset discards the queue and clears the bucket, breach count and OTR window")
    void testReset() {
        RateLimitSettings venue = RateLimitSettings.withDefaults(true);
        venue.setSessionCapacity(5);
        venue.setSessionRefillPerSecond(0);
        OrderToTradeMonitor otr = new OrderToTradeMonitor(60);
        SessionRateLimitContext ctx = new SessionRateLimitContext("S", SessionThrottleSettings.ofVenue(venue), otr);
        ctx.tokenBucket().tryConsume(5);
        otr.recordOrder();
        ctx.queue().add(new UnsafeBuffer(new byte[4]), 0, 4, 'D', 1, 0);
        assertThat(ctx.sync()).as("nothing to apply").isZero();
        venue.requestTestReset();
        assertThat(ctx.sync()).isEqualTo(1);
        assertThat(ctx.queue().isEmpty()).isTrue();
        assertThat(ctx.tokenBucket().tokens()).isEqualTo(5.0);
        assertThat(otr.currentRatio()).isZero();
    }

    @Test
    @DisplayName("AC-RL-65: a raised queue bound grows the ring at the next sync; a lowered one removes nothing")
    void queueBound() {
        RateLimitSettings venue = RateLimitSettings.withDefaults(true);
        venue.setQueueMaxMessages(2);
        SessionRateLimitContext ctx = new SessionRateLimitContext("S", SessionThrottleSettings.ofVenue(venue), null);
        ctx.queue().add(new UnsafeBuffer(new byte[4]), 0, 4, 'D', 1, 0);
        ctx.queue().add(new UnsafeBuffer(new byte[4]), 0, 4, 'D', 1, 0);
        venue.setQueueMaxMessages(1);
        ctx.sync();
        assertThat(ctx.queue().size()).isEqualTo(2);
        venue.setQueueMaxMessages(5);
        ctx.sync();
        assertThat(ctx.queue().slotCount()).isEqualTo(5);
    }
}
