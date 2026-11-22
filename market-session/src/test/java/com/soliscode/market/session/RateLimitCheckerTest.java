/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.SessionRateLimitContext.Outcome;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 027: the throttle's decisions at step 11 and at the arrival-order gate (T-0375).
@Tag("unit")
class RateLimitCheckerTest {

    private static RateLimitSettings venue(final double capacity, final double refill) {
        RateLimitSettings s = RateLimitSettings.withDefaults(true);
        s.setSessionCapacity(capacity);
        s.setSessionRefillPerSecond(refill);
        return s;
    }

    private static SessionRateLimitContext ctx(final RateLimitSettings venue) {
        return new SessionRateLimitContext("S", SessionThrottleSettings.ofVenue(venue), null);
    }

    private static RateLimitChecker checker(final RateLimitSettings venue) {
        return new RateLimitChecker(MessageWeightTable.defaults(), venue);
    }

    private static String step11(final RateLimitChecker c, final SessionRateLimitContext ctx, final String type) {
        c.gate(type, ctx, 100);
        return c.check(type, ctx);
    }

    @Test
    @DisplayName("AC-RL-01/04: messages within capacity pass; capacity+1 is rejected with the session text")
    void burstUpToCapacityPassesAndOneMoreIsRejected() {
        RateLimitSettings v = venue(3, 0);
        RateLimitChecker c = checker(v);
        SessionRateLimitContext ctx = ctx(v);
        for (int i = 0; i < 3; i++) {
            assertThat(step11(c, ctx, "D")).isNull();
        }
        assertThat(step11(c, ctx, "D")).isEqualTo("Rate limit exceeded: session message rate");
        assertThat(ctx.outcome()).isEqualTo(Outcome.REJECTED);
        assertThat(RateLimitChecker.throttled(ctx)).isTrue();
    }

    @Test
    @DisplayName("AC-RL-15: a rejected message consumes no tokens")
    void rejectedMessageConsumesNoTokens() {
        RateLimitSettings v = venue(1, 0);
        RateLimitChecker c = checker(v);
        SessionRateLimitContext ctx = ctx(v);
        assertThat(step11(c, ctx, "D")).isNull();
        assertThat(step11(c, ctx, "D")).isNotNull();
        assertThat(ctx.tokenBucket().tokens()).isZero();
    }

    @Test
    @DisplayName("AC-RL-35/36/38: cancel, mass cancel and quote cancel default to weight 0 and pass an empty bucket")
    void cancelTypesPassAnEmptyBucketByDefault() {
        RateLimitSettings v = venue(1, 0);
        RateLimitChecker c = checker(v);
        SessionRateLimitContext ctx = ctx(v);
        assertThat(step11(c, ctx, "D")).isNull();
        for (final String type : new String[] {"F", "q", "Z"}) {
            assertThat(step11(c, ctx, type)).as(type).isNull();
        }
        assertThat(step11(c, ctx, "S")).as("a Quote at weight 1").isNotNull();
    }

    @Test
    @DisplayName("AC-RL-37: a cancel weight of 0.5 consumes 0.5 and is rejected below it")
    void cancelWeightApplies() {
        RateLimitSettings v = venue(1, 0);
        RateLimitChecker c = new RateLimitChecker(MessageWeightTable.of(1, 0.5, 1, 0, 1, 1, 1, 0), v);
        SessionRateLimitContext ctx = ctx(v);
        assertThat(step11(c, ctx, "F")).isNull();
        assertThat(ctx.tokenBucket().tokens()).isEqualTo(0.5);
        assertThat(step11(c, ctx, "F")).isNull();
        assertThat(step11(c, ctx, "F")).isNotNull();
    }

    @Test
    @DisplayName("AC-RL-39: with the switch off nothing is throttled")
    void switchOffThrottlesNothing() {
        RateLimitSettings v = venue(1, 0);
        v.setEnabled(false);
        RateLimitChecker c = checker(v);
        SessionRateLimitContext ctx = ctx(v);
        for (int i = 0; i < 10; i++) {
            assertThat(step11(c, ctx, "D")).isNull();
        }
    }

    @Test
    @DisplayName("AC-RL-45: action DROP drops an over-limit message")
    void dropActionDrops() {
        RateLimitSettings v = venue(1, 0);
        v.setAction(RateLimitAction.DROP);
        RateLimitChecker c = checker(v);
        SessionRateLimitContext ctx = ctx(v);
        step11(c, ctx, "D");
        step11(c, ctx, "D");
        assertThat(ctx.outcome()).isEqualTo(Outcome.DROPPED);
    }

    @Test
    @DisplayName("AC-RL-46/47: action QUEUE holds an over-limit message; a full queue or a long message is rejected")
    void queueActionHoldsAndBounds() {
        RateLimitSettings v = venue(1, 0);
        v.setAction(RateLimitAction.QUEUE);
        v.setQueueMaxMessages(1);
        RateLimitChecker c = checker(v);
        SessionRateLimitContext ctx = ctx(v);
        step11(c, ctx, "D");
        step11(c, ctx, "D");
        assertThat(ctx.takeOutcome()).isEqualTo(Outcome.HELD);
        ctx.queue().add(new org.agrona.concurrent.UnsafeBuffer(new byte[8]), 0, 8, 'D', 1, 0);

        assertThat(c.gate("D", ctx, 100)).isTrue();
        assertThat(ctx.outcome()).isEqualTo(Outcome.REJECTED);
        assertThat(RateLimitChecker.text(ctx)).isEqualTo("Rate limit exceeded: session message rate, queue full");

        ctx.queue().clear();
        c.gate("D", ctx, ThrottleQueue.SLOT_BYTES + 1);
        c.check("D", ctx);
        assertThat(RateLimitChecker.text(ctx))
                .isEqualTo("Rate limit exceeded: session message rate, message too large to queue");
    }

    @Test
    @DisplayName("AC-RL-49/50: with messages queued, a weight-0 cancel joins the queue and a weight-1 message "
            + "is over the limit")
    void gateKeepsArrivalOrder() {
        RateLimitSettings v = venue(100, 0);
        v.setAction(RateLimitAction.REJECT);
        RateLimitChecker c = checker(v);
        SessionRateLimitContext ctx = ctx(v);
        ctx.queue().add(new org.agrona.concurrent.UnsafeBuffer(new byte[8]), 0, 8, 'D', 1, 0);

        assertThat(c.gate("F", ctx, 100)).isTrue();
        assertThat(ctx.outcome()).as("a cancel waits behind the queued order, whatever the action")
                .isEqualTo(Outcome.HELD);
        assertThat(c.gate("D", ctx, 100)).isTrue();
        assertThat(ctx.outcome()).as("REJECT applies though the bucket holds tokens").isEqualTo(Outcome.REJECTED);

        ctx.queue().clear();
        assertThat(c.gate("D", ctx, 100)).as("an empty queue lets the message through").isFalse();
    }

    @Test
    @DisplayName("AC-RL-16: a released message passes step 11 without a second deduction")
    void releasedMessagePassesWithoutDeduction() {
        RateLimitSettings v = venue(1, 0);
        RateLimitChecker c = checker(v);
        SessionRateLimitContext ctx = ctx(v);
        step11(c, ctx, "D");
        ctx.beginRelease(100, 1L);
        assertThat(c.check("D", ctx)).isNull();
        ctx.endRelease();
        assertThat(ctx.tokenBucket().tokens()).isZero();
    }

    @Test
    @DisplayName("AC-RL-54/55: the message past the disconnection limit gets DISCONNECT, under DROP too")
    void disconnectionLimit() {
        RateLimitSettings v = venue(1, 0);
        v.setAction(RateLimitAction.DROP);
        v.setDisconnectEnabled(true);
        v.setDisconnectMaxThrottled(2);
        RateLimitChecker c = checker(v);
        SessionRateLimitContext ctx = ctx(v);
        step11(c, ctx, "D");
        step11(c, ctx, "D");
        assertThat(ctx.outcome()).isEqualTo(Outcome.DROPPED);
        step11(c, ctx, "D");
        assertThat(ctx.outcome()).isEqualTo(Outcome.DROPPED);
        step11(c, ctx, "D");
        assertThat(ctx.outcome()).isEqualTo(Outcome.DISCONNECT);
        assertThat(RateLimitChecker.text(ctx))
                .isEqualTo("Rate limit exceeded: session message rate; session will be disconnected");
    }

    @Test
    @DisplayName("AC-RL-59: with disconnection off, throttling without limit never disconnects")
    void noDisconnectionWhenOff() {
        RateLimitSettings v = venue(1, 0);
        RateLimitChecker c = checker(v);
        SessionRateLimitContext ctx = ctx(v);
        step11(c, ctx, "D");
        for (int i = 0; i < 500; i++) {
            step11(c, ctx, "D");
            assertThat(ctx.outcome()).isEqualTo(Outcome.REJECTED);
        }
    }

    @Test
    @DisplayName("AC-RL-19/20/23: OTR monitor passes, reject rejects, zero trades breach; it applies to orders only")
    void otr() {
        RateLimitSettings v = venue(100, 0);
        v.setOtrMaxRatio(2.0);
        RateLimitChecker c = checker(v);
        OrderToTradeMonitor otr = new OrderToTradeMonitor(60);
        otr.recordOrder();
        SessionRateLimitContext ctx = new SessionRateLimitContext("S", SessionThrottleSettings.ofVenue(v), otr);
        assertThat(step11(c, ctx, "D")).as("MONITOR").isNull();
        v.setOtrAction(RateLimitChecker.OtrAction.REJECT);
        assertThat(step11(c, ctx, "D")).startsWith("Rate limit exceeded: order-to-trade ratio");
        assertThat(RateLimitChecker.throttled(ctx)).as("an OTR reject is not the throttle's").isFalse();
        assertThat(step11(c, ctx, "F")).as("AC-RL-21: a cancel is never rejected by OTR").isNull();
        assertThat(ctx.publishedOtrRatio()).isInfinite();
    }

    @Test
    @DisplayName("AC-RL-16/17/18: the warning falls due once per cycle below the threshold, and never at 0")
    void warning() {
        RateLimitSettings v = venue(10, 0);
        v.setWarningThresholdPct(50);
        RateLimitChecker c = checker(v);
        SessionRateLimitContext ctx = ctx(v);
        for (int i = 0; i < 5; i++) {
            step11(c, ctx, "D");
            assertThat(ctx.takeWarning()).isNull();
        }
        step11(c, ctx, "D");
        assertThat(ctx.takeWarning()).isEqualTo("Rate limit warning: 4/10 tokens remaining (40%)");
        step11(c, ctx, "D");
        assertThat(ctx.takeWarning()).as("at most once per cycle").isNull();

        RateLimitSettings off = venue(10, 0);
        SessionRateLimitContext quiet = ctx(off);
        RateLimitChecker c2 = checker(off);
        for (int i = 0; i < 10; i++) {
            step11(c2, quiet, "D");
            assertThat(quiet.takeWarning()).isNull();
        }
    }
}
