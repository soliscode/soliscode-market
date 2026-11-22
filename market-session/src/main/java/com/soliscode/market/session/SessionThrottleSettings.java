/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// A session's effective throttle settings: its override for a field if it has one, the venue
/// default otherwise, resolved field by field on each read (Feature 027 Rule RL-3).
///
/// Each concern's generation is the sum of the venue's and the override's, so a change to either
/// is seen by the components that depend on that concern, and by no other.
///
/// Thread safety: reads only; see [RateLimitSettings].
public final class SessionThrottleSettings {

    private static final long NANOS_PER_MILLI = 1_000_000L;

    private final RateLimitSettings venue;
    private final SessionRateLimitOverride override;
    private final boolean extensionEnabled;
    private final boolean extensionNotifyOnLogon;

    /// Creates the effective settings of one session.
    ///
    /// @param venueArg the venue defaults
    /// @param overrideArg the session's overrides
    /// @param extensionEnabledDefault the venue default of `extension.enabled`
    /// @param extensionNotifyOnLogonDefault the venue default of `extension.notify-on-logon`
    public SessionThrottleSettings(final RateLimitSettings venueArg, final SessionRateLimitOverride overrideArg,
                                   final boolean extensionEnabledDefault,
                                   final boolean extensionNotifyOnLogonDefault) {
        this.venue = venueArg;
        this.override = overrideArg;
        Boolean ext = overrideArg.extensionEnabled();
        this.extensionEnabled = ext != null ? ext : extensionEnabledDefault;
        Boolean notify = overrideArg.extensionNotifyOnLogon();
        this.extensionNotifyOnLogon = notify != null ? notify : extensionNotifyOnLogonDefault;
    }

    /// Creates the effective settings of a session that overrides nothing.
    ///
    /// @param venueArg the venue defaults
    /// @return the settings
    public static SessionThrottleSettings ofVenue(final RateLimitSettings venueArg) {
        return new SessionThrottleSettings(venueArg, SessionRateLimitOverride.inheritAll(), false, true);
    }

    /// Returns the venue defaults.
    ///
    /// @return the venue defaults
    public RateLimitSettings venue() {
        return venue;
    }

    /// Returns whether the throttle is on for the session.
    ///
    /// @return the effective switch
    public boolean enabled() {
        Boolean v = override.enabled();
        return v != null ? v : venue.enabled();
    }

    /// Returns the bucket capacity.
    ///
    /// @return the effective capacity
    public double capacity() {
        Integer v = override.capacity();
        return v != null ? v : venue.sessionCapacity();
    }

    /// Returns the refill rate, tokens per second.
    ///
    /// @return the effective refill rate
    public double refillPerSecond() {
        Integer v = override.refillPerSecond();
        return v != null ? v : venue.sessionRefillPerSecond();
    }

    /// Returns the throttle action.
    ///
    /// @return the effective action
    public RateLimitAction action() {
        RateLimitAction v = override.action();
        return v != null ? v : venue.action();
    }

    /// Returns the queue length bound.
    ///
    /// @return the effective bound
    public int queueMaxMessages() {
        Integer v = override.queueMaxMessages();
        return v != null ? v : venue.queueMaxMessages();
    }

    /// Returns the longest a message may wait in the queue, in nanoseconds.
    ///
    /// @return the effective bound
    public long queueMaxWaitNanos() {
        Long v = override.queueMaxWaitMillis();
        return (v != null ? v : venue.queueMaxWaitMillis()) * NANOS_PER_MILLI;
    }

    /// Returns whether the session is disconnected on sustained breach.
    ///
    /// @return the effective switch
    public boolean disconnectEnabled() {
        Boolean v = override.disconnectEnabled();
        return v != null ? v : venue.disconnectEnabled();
    }

    /// Returns the throttled messages allowed in the disconnection window.
    ///
    /// @return the effective limit
    public int disconnectMaxThrottled() {
        Integer v = override.disconnectMaxThrottled();
        return v != null ? v : venue.disconnectMaxThrottled();
    }

    /// Returns the disconnection window, seconds.
    ///
    /// @return the effective window
    public int disconnectWindowSeconds() {
        Integer v = override.disconnectWindowSeconds();
        return v != null ? v : venue.disconnectWindowSeconds();
    }

    /// Returns the warning threshold, percent of capacity; 0 means none.
    ///
    /// @return the effective threshold
    public double warningThresholdPct() {
        Double v = override.warningThresholdPct();
        return v != null ? v : venue.warningThresholdPct();
    }

    /// Returns whether the session's settings turn the throttle extension on (Rule TX-1). The
    /// session uses it only when its dialect supports it too.
    ///
    /// @return the effective setting, fixed at logon
    public boolean extensionEnabled() {
        return extensionEnabled;
    }

    /// Returns whether the limits are announced at logon (Rule TX-2).
    ///
    /// @return the effective setting, fixed at logon
    public boolean extensionNotifyOnLogon() {
        return extensionNotifyOnLogon;
    }

    /// Returns the generation of the switch.
    ///
    /// @return the generation
    public long switchGeneration() {
        return venue.switchGeneration() + override.switchGeneration();
    }

    /// Returns when the bucket's settings last changed, the venue's or the override's.
    ///
    /// @return `System.nanoTime()` of the change
    public long bucketChangedNanos() {
        long v = venue.bucketChangedNanos();
        long o = override.bucketChangedNanos();
        return v - o > 0 ? v : o;
    }

    /// Returns the generation of the bucket's settings.
    ///
    /// @return the generation
    public long bucketGeneration() {
        return venue.bucketGeneration() + override.bucketGeneration();
    }

    /// Returns the generation of the action and the queue's settings.
    ///
    /// @return the generation
    public long queueGeneration() {
        return venue.queueGeneration() + override.queueGeneration();
    }

    /// Returns the generation of the disconnection settings.
    ///
    /// @return the generation
    public long breachGeneration() {
        return venue.breachGeneration() + override.breachGeneration();
    }

    /// Returns the generation of the warning threshold.
    ///
    /// @return the generation
    public long warningGeneration() {
        return venue.warningGeneration() + override.warningGeneration();
    }
}
