/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import com.soliscode.market.session.RateLimitMetrics;
import com.soliscode.market.session.SessionRateLimitContext;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;

/// The rate-limit metrics of Feature 027 Rule RL-9 in Micrometer, each tagged with its session.
/// The gauges read only the values the session thread publishes ([SessionRateLimitContext]), so
/// a scrape never touches a session's bucket or queue.
final class MicrometerRateLimitMetrics implements RateLimitMetrics {

    private static final String TAG = "session";

    private final MeterRegistry registry;
    private final Map<String, List<Meter>> gauges = new ConcurrentHashMap<>();

    MicrometerRateLimitMetrics(final MeterRegistry registryArg) {
        this.registry = registryArg;
    }

    @Override
    public void register(final String session, final SessionRateLimitContext context) {
        Tags tags = Tags.of(TAG, session);
        unregister(session);
        gauges.put(session, List.of(
                Gauge.builder("rate-limit.session.queue.depth", context, SessionRateLimitContext::queueDepth)
                        .tags(tags).register(registry),
                Gauge.builder("rate-limit.session.utilization", context,
                        SessionRateLimitContext::publishedUtilizationPct).tags(tags).register(registry),
                Gauge.builder("rate-limit.otr.current", context, SessionRateLimitContext::publishedOtrRatio)
                        .tags(tags).register(registry)));
    }

    @Override
    public void unregister(final String session) {
        List<Meter> meters = gauges.remove(session);
        if (meters != null) {
            for (final Meter m : meters) {
                registry.remove(m);
            }
        }
    }

    @Override
    public void rejected(final String session) {
        count("rate-limit.session.rejected", session, 1);
    }

    @Override
    public void dropped(final String session) {
        count("rate-limit.session.dropped", session, 1);
    }

    @Override
    public void queued(final String session) {
        count("rate-limit.session.queued", session, 1);
    }

    @Override
    public void queueWait(final String session, final long waitNanos) {
        registry.timer("rate-limit.session.queue.wait", TAG, session).record(waitNanos, TimeUnit.NANOSECONDS);
    }

    @Override
    public void queueOverflow(final String session) {
        count("rate-limit.session.queue.overflow", session, 1);
    }

    @Override
    public void queueExpired(final String session) {
        count("rate-limit.session.queue.expired", session, 1);
    }

    @Override
    public void queueDiscarded(final String session, final int count) {
        count("rate-limit.session.queue.discarded", session, count);
    }

    @Override
    public void disconnected(final String session) {
        count("rate-limit.session.disconnected", session, 1);
    }

    @Override
    public void warningSent(final String session) {
        count("rate-limit.warning.sent", session, 1);
    }

    @Override
    public void otrBreach(final String session) {
        count("rate-limit.otr.breach", session, 1);
    }

    private void count(final String name, final String session, final int n) {
        registry.counter(name, TAG, session).increment(n);
    }
}
