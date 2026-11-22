/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.atomic.AtomicLong;

/// The venue defaults of the message-rate throttle, runtime-adjustable (Feature 027 Rule RL-19,
/// Feature 039), and the order-to-trade ratio settings.
///
/// Each session resolves its effective settings field by field from these defaults and its own
/// [SessionRateLimitOverride] ([SessionThrottleSettings]). A setter bumps only the generation of
/// its own concern (the switch, the bucket, the queue, the breach counter, the warning), so a
/// change resets only the state it concerns: a session's components compare the generation they
/// last saw, and then the effective value, before they change anything.
///
/// The order-to-trade ratio threshold and action are read live and have no generation: no
/// runtime change clears an OTR window. The test-reset generation ([#requestTestReset]) is
/// separate and bumped only by `TestResetService`.
///
/// Thread safety: the values are `volatile` and the generations atomic. Writes come from the
/// admin command thread (or the broadcast tailer in Topology B and C); reads come from the
/// session layer's poller thread.
public final class RateLimitSettings {

    private volatile boolean enabled;
    private volatile double sessionCapacity;
    private volatile double sessionRefillPerSecond;
    private volatile RateLimitAction action;
    private volatile int queueMaxMessages;
    private volatile long queueMaxWaitMillis;
    private volatile boolean disconnectEnabled;
    private volatile int disconnectMaxThrottled;
    private volatile int disconnectWindowSeconds;
    private volatile double warningThresholdPct;
    private volatile double otrMaxRatio;
    private volatile RateLimitChecker.OtrAction otrAction;

    private final AtomicLong switchGeneration = new AtomicLong();
    private final AtomicLong bucketGeneration = new AtomicLong();
    private final AtomicLong queueGeneration = new AtomicLong();
    private final AtomicLong breachGeneration = new AtomicLong();
    private final AtomicLong warningGeneration = new AtomicLong();
    private final AtomicLong testResetGeneration = new AtomicLong();
    /// When the bucket's settings last changed, `System.nanoTime()`.
    private volatile long bucketChangedNanos = System.nanoTime();

    /// Creates the settings from their boot values.
    ///
    /// @param boot the boot values
    public RateLimitSettings(final Defaults boot) {
        this.enabled = boot.enabled();
        this.sessionCapacity = boot.capacity();
        this.sessionRefillPerSecond = boot.refillPerSecond();
        this.action = boot.action();
        this.queueMaxMessages = boot.queueMaxMessages();
        this.queueMaxWaitMillis = boot.queueMaxWaitMillis();
        this.disconnectEnabled = boot.disconnectEnabled();
        this.disconnectMaxThrottled = boot.disconnectMaxThrottled();
        this.disconnectWindowSeconds = boot.disconnectWindowSeconds();
        this.warningThresholdPct = boot.warningThresholdPct();
        this.otrMaxRatio = boot.otrMaxRatio();
        this.otrAction = boot.otrAction();
    }

    /// Creates settings with the documented defaults, the throttle on or off.
    ///
    /// @param enabledArg whether the throttle is on
    /// @return the settings
    public static RateLimitSettings withDefaults(final boolean enabledArg) {
        return new RateLimitSettings(Defaults.standard(enabledArg));
    }

    /// Returns whether the throttle is on for the venue (Rule RL-11).
    ///
    /// @return whether the throttle is on for the venue (Rule RL-11)
    public boolean enabled() {
        return enabled;
    }

    /// Returns the bucket capacity.
    ///
    /// @return the bucket capacity
    public double sessionCapacity() {
        return sessionCapacity;
    }

    /// Returns the refill rate, tokens per second.
    ///
    /// @return the refill rate, tokens per second
    public double sessionRefillPerSecond() {
        return sessionRefillPerSecond;
    }

    /// Returns the throttle action.
    ///
    /// @return the throttle action
    public RateLimitAction action() {
        return action;
    }

    /// Returns the queue length bound.
    ///
    /// @return the queue length bound
    public int queueMaxMessages() {
        return queueMaxMessages;
    }

    /// Returns the longest a message may wait in the queue, milliseconds.
    ///
    /// @return the longest a message may wait in the queue, milliseconds
    public long queueMaxWaitMillis() {
        return queueMaxWaitMillis;
    }

    /// Returns whether a session is disconnected on sustained breach (Rule RL-18).
    ///
    /// @return whether a session is disconnected on sustained breach (Rule RL-18)
    public boolean disconnectEnabled() {
        return disconnectEnabled;
    }

    /// Returns the throttled messages allowed in the disconnection window.
    ///
    /// @return the throttled messages allowed in the disconnection window
    public int disconnectMaxThrottled() {
        return disconnectMaxThrottled;
    }

    /// Returns the disconnection window, seconds.
    ///
    /// @return the disconnection window, seconds
    public int disconnectWindowSeconds() {
        return disconnectWindowSeconds;
    }

    /// Returns the warning threshold, percent of capacity; 0 means no warning.
    ///
    /// @return the warning threshold, percent of capacity; 0 means no warning
    public double warningThresholdPct() {
        return warningThresholdPct;
    }

    /// Returns the order-to-trade ratio threshold.
    ///
    /// @return the order-to-trade ratio threshold
    public double otrMaxRatio() {
        return otrMaxRatio;
    }

    /// Returns the order-to-trade ratio action.
    ///
    /// @return the order-to-trade ratio action
    public RateLimitChecker.OtrAction otrAction() {
        return otrAction;
    }

    /// Returns when the bucket's settings last changed.
    ///
    /// @return `System.nanoTime()` of the change
    public long bucketChangedNanos() {
        return bucketChangedNanos;
    }

    /// Returns the generation of the switch.
    ///
    /// @return the generation of the switch
    public long switchGeneration() {
        return switchGeneration.get();
    }

    /// Returns the generation of the bucket's settings.
    ///
    /// @return the generation of the bucket's settings
    public long bucketGeneration() {
        return bucketGeneration.get();
    }

    /// Returns the generation of the action and the queue's settings.
    ///
    /// @return the generation of the action and the queue's settings
    public long queueGeneration() {
        return queueGeneration.get();
    }

    /// Returns the generation of the disconnection settings.
    ///
    /// @return the generation of the disconnection settings
    public long breachGeneration() {
        return breachGeneration.get();
    }

    /// Returns the generation of the warning threshold.
    ///
    /// @return the generation of the warning threshold
    public long warningGeneration() {
        return warningGeneration.get();
    }

    /// Returns the test-reset generation.
    ///
    /// @return the test-reset generation
    public long testResetGeneration() {
        return testResetGeneration.get();
    }

    /// Sets whether the throttle is on for the venue.
    ///
    /// @param value whether the throttle is on for the venue
    public void setEnabled(final boolean value) {
        this.enabled = value;
        switchGeneration.incrementAndGet();
    }

    /// Sets the bucket capacity.
    ///
    /// @param value the bucket capacity
    public void setSessionCapacity(final double value) {
        this.sessionCapacity = value;
        bucketChangedNanos = System.nanoTime();
        bucketGeneration.incrementAndGet();
    }

    /// Sets the refill rate, tokens per second.
    ///
    /// @param value the refill rate, tokens per second
    public void setSessionRefillPerSecond(final double value) {
        this.sessionRefillPerSecond = value;
        bucketChangedNanos = System.nanoTime();
        bucketGeneration.incrementAndGet();
    }

    /// Sets the throttle action.
    ///
    /// @param value the throttle action
    public void setAction(final RateLimitAction value) {
        this.action = value;
        queueGeneration.incrementAndGet();
    }

    /// Sets the queue length bound.
    ///
    /// @param value the queue length bound
    public void setQueueMaxMessages(final int value) {
        this.queueMaxMessages = value;
        queueGeneration.incrementAndGet();
    }

    /// Sets the longest a message may wait, milliseconds.
    ///
    /// @param value the longest a message may wait, milliseconds
    public void setQueueMaxWaitMillis(final long value) {
        this.queueMaxWaitMillis = value;
        queueGeneration.incrementAndGet();
    }

    /// Sets whether to disconnect on sustained breach.
    ///
    /// @param value whether to disconnect on sustained breach
    public void setDisconnectEnabled(final boolean value) {
        this.disconnectEnabled = value;
        breachGeneration.incrementAndGet();
    }

    /// Sets the throttled messages allowed in the window.
    ///
    /// @param value the throttled messages allowed in the window
    public void setDisconnectMaxThrottled(final int value) {
        this.disconnectMaxThrottled = value;
        breachGeneration.incrementAndGet();
    }

    /// Sets the disconnection window, seconds.
    ///
    /// @param value the disconnection window, seconds
    public void setDisconnectWindowSeconds(final int value) {
        this.disconnectWindowSeconds = value;
        breachGeneration.incrementAndGet();
    }

    /// Sets the warning threshold, percent (0 disables the warning).
    ///
    /// @param value the warning threshold, percent (0 disables the warning)
    public void setWarningThresholdPct(final double value) {
        this.warningThresholdPct = value;
        warningGeneration.incrementAndGet();
    }

    /// Sets the order-to-trade ratio threshold.
    ///
    /// @param value the order-to-trade ratio threshold
    public void setOtrMaxRatio(final double value) {
        this.otrMaxRatio = value;
    }

    /// Sets the order-to-trade ratio action.
    ///
    /// @param value the order-to-trade ratio action
    public void setOtrAction(final RateLimitChecker.OtrAction value) {
        this.otrAction = value;
    }

    /// Asks every session to reset its throttle state on its own thread, at its next message or
    /// duty cycle: full bucket, empty breach count, warning cleared, OTR window cleared, and its
    /// queue discarded. Only `TestResetService` calls it.
    public void requestTestReset() {
        testResetGeneration.incrementAndGet();
    }

    /// The boot values of the venue defaults.
    ///
    /// @param enabled whether the throttle is on
    /// @param capacity the bucket capacity
    /// @param refillPerSecond the refill rate, tokens per second
    /// @param action the throttle action
    /// @param queueMaxMessages the queue length bound
    /// @param queueMaxWaitMillis the longest a message may wait, milliseconds
    /// @param disconnectEnabled whether to disconnect on sustained breach
    /// @param disconnectMaxThrottled the throttled messages allowed in the window
    /// @param disconnectWindowSeconds the disconnection window, seconds
    /// @param warningThresholdPct the warning threshold, percent; 0 = none
    /// @param otrMaxRatio the order-to-trade ratio threshold
    /// @param otrAction the order-to-trade ratio action
    public record Defaults(boolean enabled, double capacity, double refillPerSecond, RateLimitAction action,
                           int queueMaxMessages, long queueMaxWaitMillis, boolean disconnectEnabled,
                           int disconnectMaxThrottled, int disconnectWindowSeconds, double warningThresholdPct,
                           double otrMaxRatio, RateLimitChecker.OtrAction otrAction) {

        /// The default capacity.
        public static final int CAPACITY = 100;
        /// The default refill rate.
        public static final int REFILL_PER_SECOND = 50;
        /// The default queue length bound.
        public static final int QUEUE_MAX_MESSAGES = 100;
        /// The default longest wait, milliseconds.
        public static final int QUEUE_MAX_WAIT_MILLIS = 1000;
        /// The default number of throttled messages allowed in the window.
        public static final int DISCONNECT_MAX_THROTTLED = 100;
        /// The default disconnection window, seconds.
        public static final int DISCONNECT_WINDOW_SECONDS = 10;

        /// The documented defaults (Feature 027, "Configuration"), the OTR check never breaching.
        ///
        /// @param enabledArg whether the throttle is on
        /// @return the defaults
        public static Defaults standard(final boolean enabledArg) {
            return new Defaults(enabledArg, CAPACITY, REFILL_PER_SECOND, RateLimitAction.REJECT,
                    QUEUE_MAX_MESSAGES, QUEUE_MAX_WAIT_MILLIS, false, DISCONNECT_MAX_THROTTLED,
                    DISCONNECT_WINDOW_SECONDS, 0.0, Double.MAX_VALUE, RateLimitChecker.OtrAction.MONITOR);
        }
    }
}
