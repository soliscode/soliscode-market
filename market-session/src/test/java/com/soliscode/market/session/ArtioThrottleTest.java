/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Rules RL-12 to RL-19: the throttle's sequences on the acceptor's thread, through a fake acceptor
/// that records what it is asked to do (T-0375).
@Tag("unit")
class ArtioThrottleTest {

    private final List<String> events = new ArrayList<>();
    private final Host host = new Host();
    private final RateLimitSettings venue = RateLimitSettings.withDefaults(true);
    private final ArtioThrottle throttle;
    private final SessionRateLimitContext ctx;
    private final ArtioThrottle.Entry entry;
    private final RateLimitChecker checker;
    /// What the fake acceptor's Logout returns: negative for Artio refusing it.
    private long logoutPosition = 1L;

    ArtioThrottleTest() {
        venue.setSessionCapacity(1);
        venue.setSessionRefillPerSecond(0);
        venue.setAction(RateLimitAction.QUEUE);
        checker = new RateLimitChecker(MessageWeightTable.defaults(), venue);
        ctx = new SessionRateLimitContext("S", SessionThrottleSettings.ofVenue(venue), null);
        throttle = new ArtioThrottle(checker);
        throttle.register(7, host, ctx);
        entry = java.util.Objects.requireNonNull(throttle.entry(7));
    }

    /// An arriving message, as the acceptor runs it: before, gate, translation (step 11 here), after.
    private void arrive(final String type, final String id) {
        UnsafeBuffer m = new UnsafeBuffer((type + ":" + id).getBytes(StandardCharsets.US_ASCII));
        long packed = type.length() == 1 ? type.charAt(0) : (type.charAt(0) | ((long) type.charAt(1) << 8));
        throttle.beforeArrival(entry);
        QueuedRequest request = new QueuedRequest().fix(m, 0, m.capacity(), packed);
        if (throttle.gate(entry, request, type)) {
            return;
        }
        if (checker.check(type, ctx) == null) {
            events.add("processed " + type + ":" + id);
        }
        throttle.afterMessage(entry, request, type);
    }

    /// An arriving message with a `ThrottleInst`, as the acceptor runs it (T-0376).
    private void arrive(final String type, final String id, final int throttleInst) {
        UnsafeBuffer m = new UnsafeBuffer((type + ":" + id).getBytes(StandardCharsets.US_ASCII));
        throttle.beforeArrival(entry);
        QueuedRequest request = new QueuedRequest().fix(m, 0, m.capacity(), type.charAt(0));
        if (throttle.gate(entry, request, type, throttleInst)) {
            return;
        }
        if (checker.check(type, ctx) == null) {
            events.add("processed " + type + ":" + id);
        }
        throttle.afterMessage(entry, request, type);
    }

    /// T-0376: the session uses the throttle extension (Rule TX-1).
    private void extensionOn() {
        ctx.extension(java.util.Objects.requireNonNull(
                new com.soliscode.market.session.fixoe.plugins.fix50sp2standard.Fix50Sp2OeStandardPlugin()
                        .throttleExtension()));
    }

    /// Fills the bucket (capacity 1, no refill) as time would.
    private void refill() {
        ctx.tokenBucket().reset();
    }

    @Test
    @DisplayName("AC-RL-46/49/50: an order queued, then a cancel and a replace for it: released in arrival order")
    void arrivalOrder() {
        arrive("D", "1");
        arrive("D", "2");
        arrive("F", "3");
        arrive("G", "4");
        assertThat(events).containsExactly("processed D:1");
        assertThat(ctx.queue().size()).isEqualTo(3);

        refill();
        throttle.dutyCycle();
        assertThat(events).containsExactly("processed D:1", "released D:2", "released F:3");
        refill();
        throttle.dutyCycle();
        assertThat(events).endsWith("released G:4");
        assertThat(ctx.queue().isEmpty()).isTrue();
    }

    /// T-0469: the throttle's answers are sent on the poller, which cannot wait while the engine may
    /// hold the session: its queue is kept, neither released nor expired, until it can be answered.
    @Test
    @DisplayName("a session whose answers cannot be sent now keeps its queue until they can")
    void aSessionWhoseAnswersCannotBeSentKeepsItsQueue() {
        venue.setQueueMaxWaitMillis(1);
        arrive("D", "1");
        arrive("D", "2");
        host.sendable = false;
        refill();
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        throttle.dutyCycle();
        assertThat(events).containsExactly("processed D:1");
        assertThat(ctx.queue().size()).isEqualTo(1);

        host.sendable = true;
        throttle.dutyCycle();
        assertThat(events).hasSize(2);
        assertThat(ctx.queue().isEmpty()).isTrue();
    }

    /// T-0469 (Codex's review): a venue logout of a session whose answers cannot be sent now waits,
    /// its queue untouched, and is made once they can, rejecting what is queued before the Logout.
    @Test
    @DisplayName("a venue logout of a session whose answers cannot be sent now waits until they can")
    void aVenueLogoutWaitsUntilTheSessionsAnswersCanBeSent() {
        arrive("D", "1");
        arrive("D", "2");
        host.sendable = false;
        int[] logouts = new int[1];
        assertThat(throttle.requestVenueLogout(7, () -> ++logouts[0])).isTrue();
        throttle.dutyCycle();
        throttle.dutyCycle();
        assertThat(logouts[0]).as("not while the engine may hold the session").isZero();
        assertThat(ctx.queue().size()).as("its queue untouched").isEqualTo(1);

        host.sendable = true;
        throttle.dutyCycle();
        assertThat(logouts[0]).isEqualTo(1);
        assertThat(events).as("the queued order rejected first")
                .anyMatch(ev -> ev.startsWith("reject ") && ev.contains("D:2"));
        assertThat(ctx.queue().isEmpty()).isTrue();
    }

    /// T-0469 (Codex's review): a waiting venue logout freezes the queue at once, and is dropped at
    /// the session's disconnection, so that it does not log out the client's next connection.
    @Test
    @DisplayName("a waiting venue logout freezes the queue and is dropped at the disconnection")
    void aWaitingVenueLogoutFreezesTheQueueAndIsDroppedAtTheDisconnection() {
        arrive("D", "1");
        arrive("D", "2");
        host.sendable = false;
        int[] logouts = new int[1];
        assertThat(throttle.requestVenueLogout(7, () -> ++logouts[0])).isTrue();
        throttle.dutyCycle();
        assertThat(ctx.disconnecting()).as("marked at once").isTrue();

        throttle.unregister(7);
        throttle.dutyCycle();
        host.sendable = true;
        throttle.dutyCycle();
        assertThat(logouts[0]).as("dropped with the session").isZero();
    }

    /// T-0469 (Codex's review): a waiting venue logout that fails does not stop the poller.
    @Test
    @DisplayName("a waiting venue logout that fails does not stop the duty cycle")
    void aWaitingVenueLogoutThatFailsDoesNotStopTheDutyCycle() {
        arrive("D", "1");
        host.sendable = false;
        assertThat(throttle.requestVenueLogout(7, () -> {
            throw new IllegalStateException("send failed");
        })).isTrue();
        throttle.dutyCycle();
        host.sendable = true;
        assertThat(throttle.dutyCycle()).as("it ran, and failed inside").isPositive();
    }

    @Test
    @DisplayName("Feature 042 THR-2: a FIXP request is released and rejected with its protocol and its FIXP number")
    void fixpRequestKeepsItsProtocolAndNumber() {
        arrive("D", "1");
        UnsafeBuffer m = new UnsafeBuffer("D:2".getBytes(StandardCharsets.US_ASCII));
        QueuedRequest request = new QueuedRequest().set(OrderEntryProtocol.FIXP, m, 0, 3, 'D', 42L);
        throttle.beforeArrival(entry);
        assertThat(throttle.gate(entry, request, "D")).as("queued behind nothing: not gated yet").isFalse();
        checker.check("D", ctx);
        throttle.afterMessage(entry, request, "D");
        UnsafeBuffer m3 = new UnsafeBuffer("D:3".getBytes(StandardCharsets.US_ASCII));
        throttle.beforeArrival(entry);
        assertThat(throttle.gate(entry, new QueuedRequest().set(OrderEntryProtocol.FIXP, m3, 0, 3, 'D', 43L), "D"))
                .as("behind the queued one").isTrue();
        m.putByte(2, (byte) 'X');
        refill();
        throttle.dutyCycle();
        assertThat(host.origins).containsExactly("FIXP 42");
        assertThat(events).as("a copy of the frame, not the caller's buffer").contains("released D:2");
        assertThat(throttle.requestVenueLogout(7, () -> 1L)).isTrue();
        throttle.dutyCycle();
        assertThat(host.origins).containsExactly("FIXP 42", "FIXP 43");
    }

    @Test
    @DisplayName("AC-RL-48: a message queued longer than the bound is rejected as expired and never released")
    void expiry() {
        venue.setQueueMaxWaitMillis(1);
        arrive("D", "1");
        arrive("D", "2");
        spin(5);
        throttle.dutyCycle();
        assertThat(events).containsExactly("processed D:1",
                "reject D:D:2 Rate limit exceeded: session message rate, queued message expired");
    }

    @Test
    @DisplayName("AC-RL-63: switched off, the queue is released at once in order, nothing expires, and a later "
            + "cancel follows")
    void switchOffReleasesAll() {
        venue.setQueueMaxWaitMillis(1);
        arrive("D", "1");
        arrive("D", "2");
        arrive("D", "3");
        spin(5);
        venue.setEnabled(false);
        arrive("F", "4");
        assertThat(events).containsExactly("processed D:1", "released D:2", "released D:3", "processed F:4");
    }

    @Test
    @DisplayName("AC-RL-62: action QUEUE to REJECT keeps the queued messages; later arrivals are rejected")
    void actionChange() {
        arrive("D", "1");
        arrive("D", "2");
        venue.setAction(RateLimitAction.REJECT);
        arrive("D", "3");
        assertThat(events).containsExactly("processed D:1",
                "reject D:D:3 Rate limit exceeded: session message rate");
        refill();
        throttle.dutyCycle();
        assertThat(events).endsWith("released D:2");
    }

    @Test
    @DisplayName("AC-RL-54/57: past the disconnection limit: the reject, the queued rejects, then the Logout")
    void disconnection() {
        venue.setDisconnectEnabled(true);
        venue.setDisconnectMaxThrottled(1);
        venue.setQueueMaxMessages(1);
        arrive("D", "1");
        arrive("D", "2");
        arrive("D", "3");
        assertThat(events).containsExactly("processed D:1",
                "reject D:D:3 Rate limit exceeded: session message rate, queue full");
        arrive("D", "4");
        assertThat(events).containsExactly("processed D:1",
                "reject D:D:3 Rate limit exceeded: session message rate, queue full",
                "reject D:D:4 Rate limit exceeded: session message rate, queue full; session will be disconnected",
                "reject D:D:2 Rate limit exceeded: session message rate, queued message discarded at logout",
                "logout Message rate limit exceeded: session disconnected");
        arrive("D", "5");
        assertThat(events).as("nothing is taken once the venue is logging out").hasSize(5);
    }

    @Test
    @DisplayName("AC-RL-57: a queued and released message does not count towards disconnection")
    void releasedNotCounted() {
        venue.setDisconnectEnabled(true);
        venue.setDisconnectMaxThrottled(1);
        for (int i = 0; i < 5; i++) {
            arrive("D", i + "a");
            arrive("D", i + "b");
            refill();
            throttle.dutyCycle();
        }
        assertThat(events).anyMatch(e -> e.startsWith("released"));
        assertThat(events).noneMatch(e -> e.startsWith("logout"));
    }

    @Test
    @DisplayName("AC-RL-53: a venue logout rejects the queued messages first; a client disconnect discards them")
    void logouts() {
        arrive("D", "1");
        arrive("D", "2");
        assertThat(throttle.requestVenueLogout(7, () -> {
            events.add("logout");
            return 1L;
        })).isTrue();
        throttle.dutyCycle();
        assertThat(events).containsExactly("processed D:1",
                "reject D:D:2 Rate limit exceeded: session message rate, queued message discarded at logout",
                "logout");

        SessionRateLimitContext other = new SessionRateLimitContext("T", SessionThrottleSettings.ofVenue(venue), null);
        throttle.register(8, host, other);
        other.tokenBucket().tryConsume(1);
        ArtioThrottle.Entry e = java.util.Objects.requireNonNull(throttle.entry(8));
        UnsafeBuffer m = new UnsafeBuffer("D:9".getBytes(StandardCharsets.US_ASCII));
        throttle.gate(e, new QueuedRequest().fix(m, 0, 3, 'D'), "D");
        checker.check("D", other);
        throttle.afterMessage(e, new QueuedRequest().fix(m, 0, 3, 'D'), "D");
        assertThat(other.queue().size()).isEqualTo(1);
        throttle.unregister(8);
        throttle.dutyCycle();
        assertThat(other.queue().isEmpty()).isTrue();
        assertThat(events).hasSize(3);
    }

    @Test
    @DisplayName("AC-RL-45: action DROP sends nothing")
    void drop() {
        venue.setAction(RateLimitAction.DROP);
        arrive("D", "1");
        arrive("D", "2");
        assertThat(events).containsExactly("processed D:1", "dropped D:2");
    }

    @Test
    @DisplayName("AC-RL-16: the warning is sent through the acceptor")
    void warning() {
        venue.setSessionCapacity(10);
        venue.setWarningThresholdPct(95);
        ctx.tokenBucket().reset();
        arrive("D", "1");
        assertThat(events).containsExactly("processed D:1", "warn Rate limit warning: 9/10 tokens remaining (90%)");
    }

    @Test
    @DisplayName("an expiry in the duty cycle that passes the disconnection limit logs out, and the cycle goes "
            + "on")
    void expiryDisconnectionInTheDutyCycle() {
        venue.setQueueMaxWaitMillis(1);
        venue.setDisconnectEnabled(true);
        venue.setDisconnectMaxThrottled(1);
        SessionRateLimitContext second = new SessionRateLimitContext("T", SessionThrottleSettings.ofVenue(venue),
                null);
        throttle.register(8, host, second);
        ArtioThrottle.Entry e8 = java.util.Objects.requireNonNull(throttle.entry(8));
        // the other session queues first, so the session that disconnects is last in the cycle's list
        second.tokenBucket().tryConsume(1);
        UnsafeBuffer m = new UnsafeBuffer("D:9".getBytes(StandardCharsets.US_ASCII));
        throttle.gate(e8, new QueuedRequest().fix(m, 0, 3, 'D'), "D");
        checker.check("D", second);
        throttle.afterMessage(e8, new QueuedRequest().fix(m, 0, 3, 'D'), "D");
        arrive("D", "1");
        arrive("D", "2");
        arrive("D", "3");
        spin(5);
        throttle.dutyCycle(); // must not throw out of the poller
        assertThat(events).contains("logout Message rate limit exceeded: session disconnected");
        assertThat(events).as("the other session's queue is drained in the same cycle")
                .contains("reject D:D:9 Rate limit exceeded: session message rate, queued message expired");
        assertThat(second.queue().isEmpty()).isTrue();
        throttle.dutyCycle();
    }

    @Test
    @DisplayName("a Logout Artio refuses is not sent again by the throttle: Artio retries a back-pressured one")
    void refusedLogoutIsNotRetried() {
        venue.setAction(RateLimitAction.REJECT);
        venue.setDisconnectEnabled(true);
        venue.setDisconnectMaxThrottled(1);
        logoutPosition = Long.MIN_VALUE;
        arrive("D", "1");
        arrive("D", "2");
        arrive("D", "3");
        throttle.dutyCycle();
        throttle.dutyCycle();
        assertThat(events.stream().filter(e -> e.startsWith("logout"))).hasSize(1);
        assertThat(throttle.dutyCycle()).as("no work left to spin on").isZero();
    }

    @Test
    @DisplayName("AC-RL-27: the metrics count what the throttle does")
    void metrics() {
        java.util.Map<String, Integer> counts = new java.util.TreeMap<>();
        RateLimitMetrics recording = new RateLimitMetrics() {
            @Override public void rejected(final String s) { counts.merge("rejected", 1, Integer::sum); }
            @Override public void dropped(final String s) { counts.merge("dropped", 1, Integer::sum); }
            @Override public void queued(final String s) { counts.merge("queued", 1, Integer::sum); }
            @Override public void queueWait(final String s, final long n) { counts.merge("wait", 1, Integer::sum); }
            @Override public void queueOverflow(final String s) { counts.merge("overflow", 1, Integer::sum); }
            @Override public void queueDiscarded(final String s, final int n) {
                counts.merge("discarded", n, Integer::sum);
            }
            @Override public void disconnected(final String s) { counts.merge("disconnected", 1, Integer::sum); }
            @Override public void register(final String s, final SessionRateLimitContext c) {
                counts.merge("registered", 1, Integer::sum);
            }
        };
        RateLimitChecker metered = new RateLimitChecker(MessageWeightTable.defaults(), venue, recording);
        ArtioThrottle t = new ArtioThrottle(metered);
        SessionRateLimitContext c = new SessionRateLimitContext("M", SessionThrottleSettings.ofVenue(venue), null);
        t.register(9, host, c);
        ArtioThrottle.Entry e = java.util.Objects.requireNonNull(t.entry(9));
        venue.setQueueMaxMessages(1);
        for (int i = 0; i < 3; i++) {
            UnsafeBuffer m = new UnsafeBuffer(("D:" + i).getBytes(StandardCharsets.US_ASCII));
            t.beforeArrival(e);
            if (!t.gate(e, new QueuedRequest().fix(m, 0, 3, 'D'), "D")) {
                metered.check("D", c);
                t.afterMessage(e, new QueuedRequest().fix(m, 0, 3, 'D'), "D");
            }
        }
        c.tokenBucket().reset();
        t.dutyCycle();
        assertThat(counts).containsEntry("registered", 1).containsEntry("queued", 1).containsEntry("overflow", 1)
                .containsEntry("rejected", 1).containsEntry("wait", 1);
    }

    @Test
    @DisplayName("step 11 for the acceptor's own checks stops a message only once the bucket is empty")
    void step11StopsAMessageOnlyOnceTheBucketIsEmpty() {
        assertThat(throttle.step11(null, "D")).as("no throttle for the session").isFalse();
        ctx.beginMessage(3);
        assertThat(throttle.step11(entry, "D")).as("the bucket's one token").isFalse();
        ctx.beginMessage(3);
        assertThat(throttle.step11(entry, "D")).isTrue();
        assertThat(RateLimitChecker.throttled(ctx)).isTrue();
    }

    @Test
    @DisplayName("AC-RL-72: under DROP, an order with ThrottleInst=1 is queued; under QUEUE, ThrottleInst=0 rejects")
    void throttleInstChoosesTheAction() {
        extensionOn();
        venue.setAction(RateLimitAction.DROP);
        arrive("D", "1", SessionRateLimitContext.NO_THROTTLE_INST);
        arrive("D", "2", SessionRateLimitContext.THROTTLE_INST_QUEUE);
        assertThat(ctx.queue().size()).isEqualTo(1);
        venue.setAction(RateLimitAction.QUEUE);
        arrive("D", "3", SessionRateLimitContext.THROTTLE_INST_REJECT);

        assertThat(events).containsExactly("processed D:1", "reject D:3 380=10");
        assertThat(ctx.queue().size()).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-RL-74: over the limit is 380=8, and so is a message queued by ThrottleInst=1 that expires")
    void overTheLimitAndExpiredAreReason8() {
        extensionOn();
        venue.setAction(RateLimitAction.REJECT);
        venue.setQueueMaxWaitMillis(1);
        arrive("D", "1", SessionRateLimitContext.NO_THROTTLE_INST);
        arrive("G", "2", SessionRateLimitContext.NO_THROTTLE_INST);
        arrive("D", "3", SessionRateLimitContext.THROTTLE_INST_QUEUE);
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        throttle.dutyCycle();

        assertThat(events).containsExactly("processed D:1", "reject G:2 380=8", "reject D:3 380=8");
    }

    @Test
    @DisplayName("AC-RL-75: the message that triggers a disconnection is 380=9, then the Logout")
    void theDisconnectingMessageIsReason9() {
        extensionOn();
        venue.setAction(RateLimitAction.REJECT);
        venue.setDisconnectEnabled(true);
        venue.setDisconnectMaxThrottled(1);
        venue.setDisconnectWindowSeconds(10);
        arrive("D", "1", SessionRateLimitContext.NO_THROTTLE_INST);
        arrive("D", "2", SessionRateLimitContext.NO_THROTTLE_INST);
        arrive("D", "3", SessionRateLimitContext.NO_THROTTLE_INST);

        assertThat(events).containsExactly("processed D:1", "reject D:2 380=8", "reject D:3 380=9",
                "logout " + ThrottleCause.LOGOUT_TEXT);
    }

    @Test
    @DisplayName("TX-5: without the extension, ThrottleInst is not read")
    void withoutTheExtensionThrottleInstIsNotRead() {
        venue.setAction(RateLimitAction.DROP);
        arrive("D", "1", SessionRateLimitContext.NO_THROTTLE_INST);
        arrive("D", "2", SessionRateLimitContext.THROTTLE_INST_QUEUE);

        assertThat(events).containsExactly("processed D:1", "dropped D:2");
        assertThat(ctx.requestThrottleInst()).isEqualTo(SessionRateLimitContext.NO_THROTTLE_INST);
    }

    @Test
    @DisplayName("TX-4: a runtime change of an extension session's limits is announced once, at the next check")
    void aRuntimeChangeIsAnnouncedOnce() {
        extensionOn();
        long now = System.nanoTime() + 1_000_000_000L;
        assertThat(throttle.announceLimitChanges(now)).isZero();

        venue.setSessionCapacity(5);
        assertThat(throttle.announceLimitChanges(now + 1L)).as("not before the interval has passed").isZero();
        assertThat(throttle.announceLimitChanges(now + 200_000_000L)).isEqualTo(1);
        assertThat(throttle.announceLimitChanges(now + 400_000_000L)).isZero();
        assertThat(events).containsExactly("limits changed");
    }

    private final class Host implements ThrottleHost {
        /// The protocol and FIXP number of each FIXP request released or rejected.
        private final List<String> origins = new ArrayList<>();
        private boolean sendable = true;

        @Override
        public boolean sendable() {
            return sendable;
        }

        @Override
        public void process(final QueuedRequest request) {
            String type = ArtioMarketAcceptor.msgTypeToString(request.messageType());
            assertThat(checker.check(type, ctx)).isNull();
            events.add("released " + text(request));
            origin(request);
        }

        @Override
        public void reject(final QueuedRequest request, final String text) {
            origin(request);
            events.add("reject " + ArtioMarketAcceptor.msgTypeToString(request.messageType()) + ":"
                    + text(request) + " " + text);
        }

        @Override
        public void reject(final QueuedRequest request, final String text, final int extensionReason) {
            if (ctx.extension() == null) {
                reject(request, text);
                return;
            }
            events.add("reject " + text(request) + " 380=" + extensionReason);
        }

        @Override
        public void limitsChanged() {
            events.add("limits changed");
        }

        @Override
        public void dropped(final QueuedRequest request) {
            events.add("dropped " + text(request));
        }

        @Override
        public void warn(final String text) {
            events.add("warn " + text);
        }

        @Override
        public long logout(final String text) {
            events.add("logout " + text);
            return logoutPosition;
        }

        private void origin(final QueuedRequest request) {
            if (request.protocol() == OrderEntryProtocol.FIXP) {
                origins.add(request.protocol() + " " + request.seqNum());
            }
        }

        private String text(final QueuedRequest request) {
            byte[] b = new byte[request.length()];
            request.buffer().getBytes(request.offset(), b);
            return new String(b, StandardCharsets.US_ASCII);
        }
    }

    /// Lets `millis` pass on the monotonic clock.
    private static void spin(final long millis) {
        long until = System.nanoTime() + millis * 1_000_000L;
        while (System.nanoTime() < until) {
            Thread.onSpinWait();
        }
    }
}
