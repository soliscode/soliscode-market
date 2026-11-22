/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;

/// One session's overrides of the throttle's venue defaults (Feature 027 Rule RL-3), runtime
/// adjustable (Rule RL-19). A field that is `null` inherits the venue default.
///
/// One instance exists for each configured session, seeded from its `rate-limit` block at boot
/// and held in [SessionRateLimitOverrides]; a session with no entry gets [#inheritAll]. A setter
/// bumps only its own concern's generation, as [RateLimitSettings]' setters do. The extension's
/// two settings are read at logon only and have no setter.
///
/// Thread safety: as [RateLimitSettings].
public final class SessionRateLimitOverride {

    private volatile @Nullable Boolean enabled;
    private volatile @Nullable Integer capacity;
    private volatile @Nullable Integer refillPerSecond;
    private volatile @Nullable RateLimitAction action;
    private volatile @Nullable Integer queueMaxMessages;
    private volatile @Nullable Long queueMaxWaitMillis;
    private volatile @Nullable Boolean disconnectEnabled;
    private volatile @Nullable Integer disconnectMaxThrottled;
    private volatile @Nullable Integer disconnectWindowSeconds;
    private volatile @Nullable Double warningThresholdPct;
    private final @Nullable Boolean extensionEnabled;
    private final @Nullable Boolean extensionNotifyOnLogon;

    private final AtomicLong switchGeneration = new AtomicLong();
    private final AtomicLong bucketGeneration = new AtomicLong();
    private final AtomicLong queueGeneration = new AtomicLong();
    private final AtomicLong breachGeneration = new AtomicLong();
    private final AtomicLong warningGeneration = new AtomicLong();
    /// When the bucket's settings last changed, `System.nanoTime()`.
    private volatile long bucketChangedNanos = System.nanoTime();

    /// Creates an override from its boot values.
    ///
    /// @param boot the boot values; any field may be `null`
    public SessionRateLimitOverride(final Values boot) {
        this.enabled = boot.enabled();
        this.capacity = boot.capacity();
        this.refillPerSecond = boot.refillPerSecond();
        this.action = boot.action();
        this.queueMaxMessages = boot.queueMaxMessages();
        this.queueMaxWaitMillis = boot.queueMaxWaitMillis();
        this.disconnectEnabled = boot.disconnectEnabled();
        this.disconnectMaxThrottled = boot.disconnectMaxThrottled();
        this.disconnectWindowSeconds = boot.disconnectWindowSeconds();
        this.warningThresholdPct = boot.warningThresholdPct();
        this.extensionEnabled = boot.extensionEnabled();
        this.extensionNotifyOnLogon = boot.extensionNotifyOnLogon();
    }

    /// Returns an override that inherits every field.
    ///
    /// @return the override
    public static SessionRateLimitOverride inheritAll() {
        return new SessionRateLimitOverride(Values.NONE);
    }

    /// Returns the switch override, or `null` to inherit.
    ///
    /// @return the value
    public @Nullable Boolean enabled() {
        return enabled;
    }

    /// Returns the capacity override, or `null` to inherit.
    ///
    /// @return the value
    public @Nullable Integer capacity() {
        return capacity;
    }

    /// Returns the refill-rate override, or `null` to inherit.
    ///
    /// @return the value
    public @Nullable Integer refillPerSecond() {
        return refillPerSecond;
    }

    /// Returns the action override, or `null` to inherit.
    ///
    /// @return the value
    public @Nullable RateLimitAction action() {
        return action;
    }

    /// Returns the queue length bound override, or `null` to inherit.
    ///
    /// @return the value
    public @Nullable Integer queueMaxMessages() {
        return queueMaxMessages;
    }

    /// Returns the queue wait bound override, or `null` to inherit.
    ///
    /// @return the value
    public @Nullable Long queueMaxWaitMillis() {
        return queueMaxWaitMillis;
    }

    /// Returns the disconnection switch override, or `null` to inherit.
    ///
    /// @return the value
    public @Nullable Boolean disconnectEnabled() {
        return disconnectEnabled;
    }

    /// Returns the disconnection limit override, or `null` to inherit.
    ///
    /// @return the value
    public @Nullable Integer disconnectMaxThrottled() {
        return disconnectMaxThrottled;
    }

    /// Returns the disconnection window override, or `null` to inherit.
    ///
    /// @return the value
    public @Nullable Integer disconnectWindowSeconds() {
        return disconnectWindowSeconds;
    }

    /// Returns the warning threshold override, or `null` to inherit.
    ///
    /// @return the value
    public @Nullable Double warningThresholdPct() {
        return warningThresholdPct;
    }

    /// Returns the throttle extension switch override, or `null` to inherit (boot only).
    ///
    /// @return the value
    public @Nullable Boolean extensionEnabled() {
        return extensionEnabled;
    }

    /// Returns the logon-notification override, or `null` to inherit (boot only).
    ///
    /// @return the value
    public @Nullable Boolean extensionNotifyOnLogon() {
        return extensionNotifyOnLogon;
    }

    /// Returns when the bucket's settings last changed.
    ///
    /// @return `System.nanoTime()` of the change
    public long bucketChangedNanos() {
        return bucketChangedNanos;
    }

    /// Returns the generation of the switch override.
    ///
    /// @return the generation
    public long switchGeneration() {
        return switchGeneration.get();
    }

    /// Returns the generation of the bucket overrides.
    ///
    /// @return the generation
    public long bucketGeneration() {
        return bucketGeneration.get();
    }

    /// Returns the generation of the action and queue overrides.
    ///
    /// @return the generation
    public long queueGeneration() {
        return queueGeneration.get();
    }

    /// Returns the generation of the disconnection overrides.
    ///
    /// @return the generation
    public long breachGeneration() {
        return breachGeneration.get();
    }

    /// Returns the generation of the warning override.
    ///
    /// @return the generation
    public long warningGeneration() {
        return warningGeneration.get();
    }

    /// Sets the switch override.
    ///
    /// @param value the value, or `null` to inherit
    public void setEnabled(final @Nullable Boolean value) {
        this.enabled = value;
        switchGeneration.incrementAndGet();
    }

    /// Sets the capacity override.
    ///
    /// @param value the value, or `null` to inherit
    public void setCapacity(final @Nullable Integer value) {
        this.capacity = value;
        bucketChangedNanos = System.nanoTime();
        bucketGeneration.incrementAndGet();
    }

    /// Sets the refill-rate override.
    ///
    /// @param value the value, or `null` to inherit
    public void setRefillPerSecond(final @Nullable Integer value) {
        this.refillPerSecond = value;
        bucketChangedNanos = System.nanoTime();
        bucketGeneration.incrementAndGet();
    }

    /// Sets the action override.
    ///
    /// @param value the value, or `null` to inherit
    public void setAction(final @Nullable RateLimitAction value) {
        this.action = value;
        queueGeneration.incrementAndGet();
    }

    /// Sets the queue length bound override.
    ///
    /// @param value the value, or `null` to inherit
    public void setQueueMaxMessages(final @Nullable Integer value) {
        this.queueMaxMessages = value;
        queueGeneration.incrementAndGet();
    }

    /// Sets the queue wait bound override.
    ///
    /// @param value the value, or `null` to inherit
    public void setQueueMaxWaitMillis(final @Nullable Long value) {
        this.queueMaxWaitMillis = value;
        queueGeneration.incrementAndGet();
    }

    /// Sets the disconnection switch override.
    ///
    /// @param value the value, or `null` to inherit
    public void setDisconnectEnabled(final @Nullable Boolean value) {
        this.disconnectEnabled = value;
        breachGeneration.incrementAndGet();
    }

    /// Sets the disconnection limit override.
    ///
    /// @param value the value, or `null` to inherit
    public void setDisconnectMaxThrottled(final @Nullable Integer value) {
        this.disconnectMaxThrottled = value;
        breachGeneration.incrementAndGet();
    }

    /// Sets the disconnection window override.
    ///
    /// @param value the value, or `null` to inherit
    public void setDisconnectWindowSeconds(final @Nullable Integer value) {
        this.disconnectWindowSeconds = value;
        breachGeneration.incrementAndGet();
    }

    /// Sets the warning threshold override.
    ///
    /// @param value the value, or `null` to inherit
    public void setWarningThresholdPct(final @Nullable Double value) {
        this.warningThresholdPct = value;
        warningGeneration.incrementAndGet();
    }

    /// The values of an override; any field may be `null` (inherit).
    ///
    /// @param enabled the switch
    /// @param capacity the bucket capacity
    /// @param refillPerSecond the refill rate
    /// @param action the throttle action
    /// @param queueMaxMessages the queue length bound
    /// @param queueMaxWaitMillis the queue wait bound, milliseconds
    /// @param disconnectEnabled the disconnection switch
    /// @param disconnectMaxThrottled the throttled messages allowed in the window
    /// @param disconnectWindowSeconds the disconnection window, seconds
    /// @param warningThresholdPct the warning threshold, percent
    /// @param extensionEnabled the throttle extension switch
    /// @param extensionNotifyOnLogon whether the limits are announced at logon
    public record Values(@Nullable Boolean enabled, @Nullable Integer capacity, @Nullable Integer refillPerSecond,
                         @Nullable RateLimitAction action, @Nullable Integer queueMaxMessages,
                         @Nullable Long queueMaxWaitMillis, @Nullable Boolean disconnectEnabled,
                         @Nullable Integer disconnectMaxThrottled, @Nullable Integer disconnectWindowSeconds,
                         @Nullable Double warningThresholdPct, @Nullable Boolean extensionEnabled,
                         @Nullable Boolean extensionNotifyOnLogon) {

        /// Every field inherited.
        public static final Values NONE = new Values(null, null, null, null, null, null, null, null, null, null,
                null, null);
    }
}
