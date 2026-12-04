/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixoe.spi.OeThrottleExtension;

/// One session's rate-limit state (Feature 027): its effective settings, bucket, queue, breach
/// counter, warning state and order-to-trade monitor, and the outcome of the throttle for the
/// message being processed.
///
/// Created at logon whatever the master switch says (Rule RL-11), discarded at logout. Each
/// component applies the runtime changes of its own concern on its next use (Rule RL-19); the
/// switch and the test reset are applied by [#sync], at each message and duty cycle.
///
/// Thread safety: the session layer's poller thread only.
public final class SessionRateLimitContext {

    /// The message carries no `ThrottleInst (1685)`, or the session does not use the extension.
    public static final int NO_THROTTLE_INST = -1;
    /// `ThrottleInst (1685)` 0: reject if the throttle limit is exceeded.
    public static final int THROTTLE_INST_REJECT = 0;
    /// `ThrottleInst (1685)` 1: queue if the throttle limit is exceeded.
    public static final int THROTTLE_INST_QUEUE = 1;

    private final String sessionKey;
    private final SessionThrottleSettings settings;
    private final WeightedTokenBucket bucket;
    private final ThrottleQueue queue;
    private final BreachCounter breach;
    private final @Nullable OrderToTradeMonitor otrMonitor;

    private long seenSwitchGeneration;
    private boolean lastEnabled;
    private long seenTestResetGeneration;
    private long seenWarningGeneration;
    private double lastWarningPct;
    private boolean warningFired;
    private @Nullable String warningDue;

    private boolean releasing;
    private long releaseArrivalNanos;
    private int currentLength;
    private Outcome outcome = Outcome.NONE;
    private ThrottleCause cause = ThrottleCause.OVER_LIMIT;
    private boolean disconnecting;
    /// T-0376 (Rule TX-1): the session dialect's throttle extension, when the session uses it.
    private @Nullable OeThrottleExtension extension;
    /// T-0376 (Rule TX-5): the `ThrottleInst (1685)` of the message being processed, or
    /// [#NO_THROTTLE_INST]; set only on a session that uses the extension.
    private int requestThrottleInst = NO_THROTTLE_INST;
    /// T-0376 (Rule TX-6): the throttle rejected the message because its `ThrottleInst` asked it to.
    private boolean rejectedOnRequest;
    /// T-0376 (Rule TX-4): the generation of the announced limits last looked at.
    private long announcedGeneration;
    /// T-0376 (Rule TX-4): the effective limits last announced to the client.
    private @Nullable AnnouncedLimits announced;
    /// Published by the session thread for the gauges, which other threads read.
    private volatile double publishedUtilizationPct = 100.0;
    private volatile double publishedOtrRatio;

    /// Creates the state of a session at logon: a full bucket, an empty queue and breach count.
    ///
    /// @param sessionKeyArg the session's key, for logs and metrics
    /// @param settingsArg its effective settings
    /// @param otrMonitorArg its order-to-trade monitor, or `null` when OTR monitoring is off
    public SessionRateLimitContext(final String sessionKeyArg, final SessionThrottleSettings settingsArg,
                                   final @Nullable OrderToTradeMonitor otrMonitorArg) {
        this.sessionKey = sessionKeyArg;
        this.settings = settingsArg;
        this.bucket = new WeightedTokenBucket(settingsArg::capacity, settingsArg::refillPerSecond,
                settingsArg::bucketGeneration, settingsArg::bucketChangedNanos);
        this.queue = new ThrottleQueue(settingsArg.queueMaxMessages());
        this.breach = new BreachCounter(settingsArg.disconnectWindowSeconds());
        this.otrMonitor = otrMonitorArg;
        this.seenSwitchGeneration = settingsArg.switchGeneration();
        this.lastEnabled = settingsArg.enabled();
        this.seenTestResetGeneration = settingsArg.venue().testResetGeneration();
        this.seenWarningGeneration = settingsArg.warningGeneration();
        this.lastWarningPct = settingsArg.warningThresholdPct();
    }

    /// Returns the session's key.
    ///
    /// @return the key
    public String sessionKey() {
        return sessionKey;
    }

    /// Returns the session's effective settings.
    ///
    /// @return the settings
    public SessionThrottleSettings settings() {
        return settings;
    }

    /// Returns the session's token bucket.
    ///
    /// @return the bucket
    public WeightedTokenBucket tokenBucket() {
        return bucket;
    }

    /// Returns the session's queue.
    ///
    /// @return the queue
    public ThrottleQueue queue() {
        return queue;
    }

    /// Returns the session's breach counter.
    ///
    /// @return the counter
    public BreachCounter breachCounter() {
        return breach;
    }

    /// Returns the OTR monitor, or `null` when OTR monitoring is off.
    ///
    /// @return the OTR monitor, or `null`
    public @Nullable OrderToTradeMonitor otrMonitor() {
        return otrMonitor;
    }

    /// Applies a test reset and a change of the switch, if either happened since the last call.
    /// A test reset fills the bucket, empties the breach count, clears the warning and the OTR
    /// window, and empties the queue, returning how many messages it discarded. A switch from off
    /// to on fills the bucket and empties the breach count.
    ///
    /// @return the queued messages a test reset discarded, else 0
    public int sync() {
        int discarded = 0;
        long reset = settings.venue().testResetGeneration();
        if (reset != seenTestResetGeneration) {
            seenTestResetGeneration = reset;
            discarded = queue.size();
            queue.clear();
            bucket.reset();
            breach.clear();
            warningFired = false;
            warningDue = null;
            if (otrMonitor != null) {
                otrMonitor.clear();
            }
        }
        long sw = settings.switchGeneration();
        if (sw != seenSwitchGeneration) {
            seenSwitchGeneration = sw;
            boolean now = settings.enabled();
            if (now && !lastEnabled) {
                bucket.reset();
                breach.clear();
            }
            lastEnabled = now;
        }
        if (queue.slotCount() < settings.queueMaxMessages()) {
            queue.ensureCapacity(settings.queueMaxMessages());
        }
        return discarded;
    }

    /// Checks the warning threshold after a bucket check (Rule RL-8): a warning is due when the
    /// bucket has fallen below the threshold and none has been sent in this cycle; the cycle ends
    /// when the bucket is back at or above it, or the threshold changes.
    public void checkWarning() {
        double pct = settings.warningThresholdPct();
        long gen = settings.warningGeneration();
        if (gen != seenWarningGeneration) {
            seenWarningGeneration = gen;
            if (pct != lastWarningPct) {
                warningFired = false;
                lastWarningPct = pct;
            }
        }
        if (pct <= 0.0) {
            return;
        }
        double utilization = bucket.utilizationPct();
        if (utilization >= pct) {
            warningFired = false;
            return;
        }
        if (!warningFired) {
            warningFired = true;
            warningDue = String.format("Rate limit warning: %d/%d tokens remaining (%d%%)",
                    (long) Math.floor(bucket.tokens()), Math.round(bucket.capacity()), Math.round(utilization));
        }
    }

    /// Returns the warning due, clearing it, or `null` if none is.
    ///
    /// @return the warning's `Text`, or `null`
    public @Nullable String takeWarning() {
        String w = warningDue;
        warningDue = null;
        return w;
    }

    /// Starts processing an arriving message.
    ///
    /// @param length its length in bytes
    public void beginMessage(final int length) {
        currentLength = length;
        outcome = Outcome.NONE;
        rejectedOnRequest = false;
    }

    /// T-0376 (Rule TX-1): records the session dialect's throttle extension, when the session uses
    /// it, at logon. From then the limits announced are those in force now (Rule TX-4).
    ///
    /// @param extensionArg the dialect's extension, or `null` when the session does not use it
    public void extension(final @Nullable OeThrottleExtension extensionArg) {
        this.extension = extensionArg;
        this.announcedGeneration = announcedLimitsGeneration();
        this.announced = AnnouncedLimits.of(settings);
    }

    /// T-0376 (Rule TX-1): the session dialect's throttle extension, when the session uses it.
    ///
    /// @return the extension, or `null`
    public @Nullable OeThrottleExtension extension() {
        return extension;
    }

    /// T-0376 (Rule TX-5): sets the `ThrottleInst (1685)` of the message about to be processed. It is
    /// kept only on a session that uses the extension, and only for the values FIX defines.
    ///
    /// @param throttleInst the instruction, or [#NO_THROTTLE_INST]
    public void requestThrottleInst(final int throttleInst) {
        this.requestThrottleInst = extension != null
                && (throttleInst == THROTTLE_INST_REJECT || throttleInst == THROTTLE_INST_QUEUE)
                ? throttleInst : NO_THROTTLE_INST;
    }

    /// T-0376 (Rule TX-5): the `ThrottleInst (1685)` of the message being processed.
    ///
    /// @return the instruction, or [#NO_THROTTLE_INST]
    public int requestThrottleInst() {
        return requestThrottleInst;
    }

    /// T-0376 (Rule TX-6): records that the throttle rejected the message because its `ThrottleInst`
    /// asked it to.
    void rejectedOnRequest() {
        this.rejectedOnRequest = true;
    }

    /// T-0376 (Rule TX-6): whether the throttle rejected the message because its `ThrottleInst` asked
    /// it to.
    ///
    /// @return whether it did
    public boolean wasRejectedOnRequest() {
        return rejectedOnRequest;
    }

    /// T-0376 (Rule TX-4): whether the effective limits announced to the client have changed since they
    /// were last announced, marking them announced. A setting written with its old value, or a venue
    /// default that the session overrides, changes nothing.
    ///
    /// @return whether they have
    public boolean takeAnnouncedLimitsChange() {
        long now = announcedLimitsGeneration();
        if (now == announcedGeneration) {
            return false;
        }
        announcedGeneration = now;
        AnnouncedLimits limits = AnnouncedLimits.of(settings);
        if (limits.equals(announced)) {
            return false;
        }
        announced = limits;
        return true;
    }

    /// The effective settings a `ThrottleParamsGrp` and its text describe (Rule TX-4).
    private record AnnouncedLimits(boolean enabled, double capacity, double refillPerSecond, RateLimitAction action,
            int queueMaxMessages, long queueMaxWaitNanos, boolean disconnectEnabled, int disconnectMaxThrottled,
            int disconnectWindowSeconds) {

        static AnnouncedLimits of(final SessionThrottleSettings s) {
            return new AnnouncedLimits(s.enabled(), s.capacity(), s.refillPerSecond(), s.action(), s.queueMaxMessages(),
                    s.queueMaxWaitNanos(), s.disconnectEnabled(), s.disconnectMaxThrottled(),
                    s.disconnectWindowSeconds());
        }
    }

    /// The settings a `ThrottleParamsGrp` and its text describe: the switch, the bucket, the action
    /// and queue, and the disconnection (Rule TX-4); not the warning threshold.
    private long announcedLimitsGeneration() {
        return settings.switchGeneration() + settings.bucketGeneration() + settings.queueGeneration()
                + settings.breachGeneration();
    }

    /// Starts processing a message released from the queue (Rule RL-16): its rate-limit step
    /// passes without a second deduction, and its time of receipt is its arrival.
    ///
    /// @param length its length in bytes
    /// @param arrivalNanos its arrival on `System.nanoTime()`
    public void beginRelease(final int length, final long arrivalNanos) {
        beginMessage(length);
        releasing = true;
        releaseArrivalNanos = arrivalNanos;
    }

    /// Ends the processing of a released message.
    public void endRelease() {
        releasing = false;
    }

    /// Returns whether the message being processed was released from the queue.
    ///
    /// @return whether it was
    public boolean releasing() {
        return releasing;
    }

    /// Returns the arrival on `System.nanoTime()` of the message being released.
    ///
    /// @return the time
    public long releaseArrivalNanos() {
        return releaseArrivalNanos;
    }

    /// Returns the length of the message being processed.
    ///
    /// @return the length in bytes
    public int currentLength() {
        return currentLength;
    }

    /// Records the throttle's outcome for the message being processed.
    ///
    /// @param outcomeArg the outcome
    /// @param causeArg its cause, for a rejection
    public void outcome(final Outcome outcomeArg, final ThrottleCause causeArg) {
        this.outcome = outcomeArg;
        this.cause = causeArg;
    }

    /// Returns the throttle's outcome for the message being processed.
    ///
    /// @return the outcome
    public Outcome outcome() {
        return outcome;
    }

    /// Returns the cause of the throttle's rejection of the message being processed.
    ///
    /// @return the cause
    public ThrottleCause cause() {
        return cause;
    }

    /// Returns the throttle's outcome for the message being processed, and clears it.
    ///
    /// @return the outcome
    public Outcome takeOutcome() {
        Outcome o = outcome;
        outcome = Outcome.NONE;
        return o;
    }

    /// Returns whether the venue is logging the session out under Rule RL-18 or Rule RL-17.
    ///
    /// @return whether it is
    public boolean disconnecting() {
        return disconnecting;
    }

    /// Marks the session as being logged out by the venue.
    public void markDisconnecting() {
        disconnecting = true;
    }

    /// Publishes the bucket fill and the OTR ratio for the gauges (Rule RL-9).
    ///
    /// @param utilizationPct the bucket fill, percent of capacity
    void publishUtilization(final double utilizationPct) {
        this.publishedUtilizationPct = utilizationPct;
    }

    /// Publishes the OTR ratio for the gauges (Rule RL-9).
    ///
    /// @param ratio the ratio
    void publishOtrRatio(final double ratio) {
        this.publishedOtrRatio = ratio;
    }

    /// Returns the bucket fill last published, percent of capacity; safe from any thread.
    ///
    /// @return the fill
    public double publishedUtilizationPct() {
        return publishedUtilizationPct;
    }

    /// Returns the OTR ratio last published; safe from any thread.
    ///
    /// @return the ratio
    public double publishedOtrRatio() {
        return publishedOtrRatio;
    }

    /// Returns the number of messages queued; read by the gauges from another thread, so the value
    /// may be a moment old.
    ///
    /// @return the count
    public int queueDepth() {
        return queue.publishedSize();
    }

    /// What the throttle did with a message.
    public enum Outcome {
        /// Nothing: the message goes on.
        NONE,
        /// It is to be queued; nothing is sent now.
        HELD,
        /// It is discarded without reply.
        DROPPED,
        /// It is rejected.
        REJECTED,
        /// It is rejected, and the session then logged out (Rule RL-18).
        DISCONNECT;

        /// Returns whether the throttle stopped the message.
        ///
        /// @return whether it did
        public boolean throttled() {
            return this != NONE;
        }
    }
}
