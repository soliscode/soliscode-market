/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.OrderToTradeMonitor;
import com.soliscode.market.session.RateLimitSettings;
import com.soliscode.market.session.SessionRateLimitContext;
import com.soliscode.market.session.SessionThrottleSettings;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0375 (Feature 027 Rule RL-9, AC-RL-27, AC-RL-28): the rate-limit metrics in Micrometer.
@Tag("unit")
class MicrometerRateLimitMetricsTest {

    private static final String S = "FIX.4.4:MARKET->C1";

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final MicrometerRateLimitMetrics metrics = new MicrometerRateLimitMetrics(registry);

    @Test
    @DisplayName("each counter and the wait timer are per session")
    void counters() {
        metrics.rejected(S);
        metrics.rejected(S);
        metrics.dropped(S);
        metrics.queued(S);
        metrics.queueOverflow(S);
        metrics.queueExpired(S);
        metrics.queueDiscarded(S, 3);
        metrics.disconnected(S);
        metrics.warningSent(S);
        metrics.otrBreach(S);
        metrics.queueWait(S, 5_000_000L);
        assertThat(count("rate-limit.session.rejected")).isEqualTo(2.0);
        assertThat(count("rate-limit.session.dropped")).isEqualTo(1.0);
        assertThat(count("rate-limit.session.queued")).isEqualTo(1.0);
        assertThat(count("rate-limit.session.queue.overflow")).isEqualTo(1.0);
        assertThat(count("rate-limit.session.queue.expired")).isEqualTo(1.0);
        assertThat(count("rate-limit.session.queue.discarded")).isEqualTo(3.0);
        assertThat(count("rate-limit.session.disconnected")).isEqualTo(1.0);
        assertThat(count("rate-limit.warning.sent")).isEqualTo(1.0);
        assertThat(count("rate-limit.otr.breach")).isEqualTo(1.0);
        assertThat(registry.get("rate-limit.session.queue.wait").tag("session", S).timer().count()).isEqualTo(1);
    }

    @Test
    @DisplayName("the gauges read the session's published values, and go at its logout")
    void gauges() {
        OrderToTradeMonitor otr = new OrderToTradeMonitor(60);
        SessionRateLimitContext ctx = new SessionRateLimitContext(S,
                SessionThrottleSettings.ofVenue(RateLimitSettings.withDefaults(true)), otr);
        metrics.register(S, ctx);
        assertThat(gauge("rate-limit.session.utilization")).isEqualTo(100.0);
        assertThat(gauge("rate-limit.session.queue.depth")).isZero();
        assertThat(gauge("rate-limit.otr.current")).isZero();
        metrics.unregister(S);
        assertThat(registry.find("rate-limit.session.utilization").gauge()).isNull();
    }

    private double count(final String name) {
        return registry.get(name).tag("session", S).counter().count();
    }

    private double gauge(final String name) {
        return registry.get(name).tag("session", S).gauge().value();
    }
}
