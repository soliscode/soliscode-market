/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd.metrics;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.ToDoubleFunction;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;


/// Per-plugin and venue-wide Micrometer metrics holder for the F-038 FIX market-data
/// plugin subsystem.
///
/// Counter and gauge handles are created lazily per `formatId` and cached so the hot
/// path performs a single map lookup. Counter increments themselves are allocation-free.
public final class MdFixMetrics {

    /// Meter name for the per-plugin error counter.
    public static final String COUNTER_ERRORS = "md.fix.plugin.errors.total";
    /// Meter name for the per-plugin degraded-event counter.
    public static final String COUNTER_DEGRADED = "md.fix.plugin.degraded.total";
    /// Meter name for the per-plugin missed-frames counter.
    public static final String COUNTER_MISSED_FRAMES = "md.fix.plugin.missed-frames.total";
    /// Meter name for the venue-wide active-subscriptions gauge.
    public static final String GAUGE_SUBSCRIPTIONS_ACTIVE = "md.fix.subscriptions.active";

    private final MeterRegistry registry;

    /// Creates a metrics holder backed by the given Micrometer registry.
    ///
    /// @param meterRegistry the registry meters are registered into
    public MdFixMetrics(final MeterRegistry meterRegistry) {
        this.registry = Objects.requireNonNull(meterRegistry, "meterRegistry");
    }

    /// Returns the per-plugin error counter.
    ///
    /// @param formatId      the plugin's `formatId`
    /// @param schemaVersion the plugin's `schemaVersion`
    /// @return a `Counter` that increments allocation-free
    public Counter errorsCounter(final String formatId, final int schemaVersion) {
        return Counter.builder(COUNTER_ERRORS)
                .tags(tagsFor(formatId, schemaVersion))
                .register(registry);
    }

    /// Returns the per-plugin degraded-event counter.
    ///
    /// @param formatId      the plugin's `formatId`
    /// @param schemaVersion the plugin's `schemaVersion`
    /// @return a `Counter`
    public Counter degradedCounter(final String formatId, final int schemaVersion) {
        return Counter.builder(COUNTER_DEGRADED)
                .tags(tagsFor(formatId, schemaVersion))
                .register(registry);
    }

    /// Returns the per-plugin missed-frames counter (incremented when an
    /// `SpscArrayQueue<FrameSlot>.offer(...)` returns `false`).
    ///
    /// @param formatId      the plugin's `formatId`
    /// @param schemaVersion the plugin's `schemaVersion`
    /// @return a `Counter`
    public Counter missedFramesCounter(final String formatId, final int schemaVersion) {
        return Counter.builder(COUNTER_MISSED_FRAMES)
                .tags(tagsFor(formatId, schemaVersion))
                .register(registry);
    }

    /// Registers a venue-wide gauge tracking the number of active subscriptions.
    /// The gauge backing value is held in the caller-provided `AtomicLong` so the
    /// caller may update it on subscribe / unsubscribe without going through this
    /// class.
    ///
    /// @param activeSubscriptions backing counter; non-null
    public void registerActiveSubscriptionsGauge(final AtomicLong activeSubscriptions) {
        Objects.requireNonNull(activeSubscriptions, "activeSubscriptions");
        final ToDoubleFunction<AtomicLong> reader = AtomicLong::doubleValue;
        Gauge.builder(GAUGE_SUBSCRIPTIONS_ACTIVE, activeSubscriptions, reader)
                .register(registry);
    }

    private static Tags tagsFor(final String formatId, final int schemaVersion) {
        return Tags.of("formatId", formatId, "schemaVersion", Integer.toString(schemaVersion));
    }
}
