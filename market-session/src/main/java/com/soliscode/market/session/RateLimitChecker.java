/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.session.SessionRateLimitContext.Outcome;

/// The message-rate throttle's decisions (Feature 027): the bucket check at step 11 of the
/// pre-trade checks ([#check]), the arrival-order gate before translation ([#gate]), and the
/// order-to-trade ratio check.
///
/// A throttle decision is recorded on the session's [SessionRateLimitContext] as an
/// [Outcome]: the message is held for the queue, dropped, rejected, or rejected with a
/// disconnection to follow. The caller sends nothing for a throttled message: the session layer
/// reads the outcome after the message and acts on it (Rules RL-6, RL-13 to RL-18).
///
/// Thread safety: the session layer's poller thread only; the shared state it reads is
/// [RateLimitSettings]'.
public final class RateLimitChecker {

    private final MessageWeightTable weightTable;
    private final RateLimitSettings settings;
    private final RateLimitMetrics metrics;

    /// Creates a checker.
    ///
    /// @param weightTableArg the message weights
    /// @param settingsArg the venue settings (the OTR threshold and action are read from them)
    /// @param metricsArg the rate-limit metrics
    public RateLimitChecker(final MessageWeightTable weightTableArg, final RateLimitSettings settingsArg,
                            final RateLimitMetrics metricsArg) {
        this.weightTable = weightTableArg;
        this.settings = settingsArg;
        this.metrics = metricsArg;
    }

    /// Creates a checker that records no metrics.
    ///
    /// @param weightTableArg the message weights
    /// @param settingsArg the venue settings
    public RateLimitChecker(final MessageWeightTable weightTableArg, final RateLimitSettings settingsArg) {
        this(weightTableArg, settingsArg, RateLimitMetrics.NOOP);
    }

    /// Returns the message weights.
    ///
    /// @return the weight table
    public MessageWeightTable weightTable() {
        return weightTable;
    }

    /// Returns the metrics this checker records.
    ///
    /// @return the metrics
    public RateLimitMetrics metrics() {
        return metrics;
    }

    /// Returns whether the throttle stopped the message being processed on this session, so that
    /// its caller sends nothing for it.
    ///
    /// @param ctx the session's rate-limit state, or `null`
    /// @return whether it did
    public static boolean throttled(final @Nullable SessionRateLimitContext ctx) {
        return ctx != null && ctx.outcome().throttled();
    }

    /// Step 11: the bucket check, then for orders the order-to-trade ratio check (Rules RL-1,
    /// RL-12, OTR-2). A released message passes the bucket without a second deduction (Rule
    /// RL-16).
    ///
    /// @param msgType the FIX `MsgType`
    /// @param ctx the session's rate-limit state; `null` passes
    /// @return `null` if the message passes; otherwise the `Text` of its rejection, and when the
    ///         throttle stopped it ([#throttled]) the outcome is on `ctx`
    public @Nullable String check(final String msgType, final @Nullable SessionRateLimitContext ctx) {
        if (ctx == null) {
            return null;
        }
        if (!ctx.releasing() && ctx.settings().enabled()) {
            double weight = weightTable.weightFor(msgType);
            boolean passed = weight == 0.0 || ctx.tokenBucket().tryConsume(weight);
            ctx.publishUtilization(ctx.tokenBucket().utilizationPct());
            ctx.checkWarning();
            if (!passed) {
                return overLimit(ctx);
            }
        }
        return otrCheck(msgType, ctx);
    }

    /// The arrival-order gate, run when a message arrives and before it is translated (Rule
    /// RL-15): while the session has messages queued, every order-entry message is over the
    /// limit, and a weight-0 message joins the queue whatever the action.
    ///
    /// @param msgType the FIX `MsgType`
    /// @param ctx the session's rate-limit state
    /// @param length the message's length in bytes
    /// @return whether the gate decided the message (the outcome is on `ctx`)
    public boolean gate(final String msgType, final SessionRateLimitContext ctx, final int length) {
        ctx.beginMessage(length);
        if (!ctx.settings().enabled() || ctx.queue().isEmpty()) {
            return false;
        }
        if (weightTable.weightFor(msgType) == 0.0) {
            enqueue(ctx);
        } else {
            overLimit(ctx);
        }
        return true;
    }

    /// Records a queued message's expiry (Rule RL-14), which may pass the disconnection limit.
    ///
    /// @param ctx the session's rate-limit state
    /// @return [Outcome#REJECTED], or [Outcome#DISCONNECT] if the limit is passed
    public Outcome expired(final SessionRateLimitContext ctx) {
        metrics.queueExpired(ctx.sessionKey());
        return throttled(ctx, ThrottleCause.EXPIRED, false);
    }

    private String overLimit(final SessionRateLimitContext ctx) {
        // T-0376 (Rule TX-5): on a session with the extension, the message's ThrottleInst chooses the
        // action for itself, whatever the session's, DROP included.
        int inst = ctx.requestThrottleInst();
        if (inst == SessionRateLimitContext.THROTTLE_INST_REJECT) {
            ctx.rejectedOnRequest();
            throttled(ctx, ThrottleCause.OVER_LIMIT, false);
            return text(ctx);
        }
        if (inst == SessionRateLimitContext.THROTTLE_INST_QUEUE) {
            enqueue(ctx);
            return text(ctx);
        }
        switch (ctx.settings().action()) {
            case DROP -> throttled(ctx, ThrottleCause.OVER_LIMIT, true);
            case QUEUE -> enqueue(ctx);
            default -> throttled(ctx, ThrottleCause.OVER_LIMIT, false);
        }
        return text(ctx);
    }

    private void enqueue(final SessionRateLimitContext ctx) {
        if (ctx.queue().size() >= ctx.settings().queueMaxMessages()) {
            metrics.queueOverflow(ctx.sessionKey());
            throttled(ctx, ThrottleCause.QUEUE_FULL, false);
        } else if (ctx.currentLength() > ThrottleQueue.SLOT_BYTES) {
            metrics.queueOverflow(ctx.sessionKey());
            throttled(ctx, ThrottleCause.TOO_LARGE, false);
        } else {
            ctx.outcome(Outcome.HELD, ThrottleCause.OVER_LIMIT);
        }
    }

    private Outcome throttled(final SessionRateLimitContext ctx, final ThrottleCause cause, final boolean drop) {
        SessionThrottleSettings s = ctx.settings();
        Outcome outcome;
        if (ctx.breachCounter().recordAndCheck(System.nanoTime(), s.disconnectEnabled(),
                s.disconnectMaxThrottled(), s.disconnectWindowSeconds())) {
            outcome = Outcome.DISCONNECT;
        } else {
            outcome = drop ? Outcome.DROPPED : Outcome.REJECTED;
        }
        if (outcome == Outcome.DROPPED) {
            metrics.dropped(ctx.sessionKey());
        } else {
            metrics.rejected(ctx.sessionKey());
        }
        ctx.outcome(outcome, cause);
        return outcome;
    }

    /// Returns the `Text` of the rejection of the message being processed: its cause's, with the
    /// disconnection notice when it triggers one (Rules RL-6, RL-18).
    ///
    /// @param ctx the session's rate-limit state
    /// @return the text
    public static String text(final SessionRateLimitContext ctx) {
        String text = ctx.cause().text();
        return ctx.outcome() == Outcome.DISCONNECT ? text + ThrottleCause.DISCONNECT_SUFFIX : text;
    }

    private @Nullable String otrCheck(final String msgType, final SessionRateLimitContext ctx) {
        OrderToTradeMonitor otrMonitor = ctx.otrMonitor();
        if (otrMonitor == null || !(MessageWeightTable.MSG_TYPE_NEW_ORDER.equals(msgType)
                || MessageWeightTable.MSG_TYPE_CANCEL_REPLACE.equals(msgType))) {
            return null;
        }
        double ratio = otrMonitor.currentRatio();
        ctx.publishOtrRatio(ratio);
        if (ratio > settings.otrMaxRatio()) {
            metrics.otrBreach(ctx.sessionKey());
            if (settings.otrAction() == OtrAction.REJECT) {
                return "Rate limit exceeded: order-to-trade ratio " + ratio;
            }
        }
        return null;
    }

    /// Action to take when the OTR threshold is breached.
    public enum OtrAction {
        /// Log and emit metric; do not reject the order.
        MONITOR,
        /// Reject the order with a rate limit reason.
        REJECT
    }
}
