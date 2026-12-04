/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.SessionRateLimitContext.Outcome;

/// Runs the message-rate throttle for the order-entry acceptor (Feature 027): the arrival-order
/// gate, the outcome of a throttled message (held, dropped, rejected, or rejected with a
/// disconnection), the queue's expiry and release on each duty cycle and each arrival, and the
/// queue at a logout (Rules RL-12 to RL-18).
///
/// Each session's protocol ([ThrottleHost], one per session: FIX's acceptor or a FIXP session)
/// translates and dispatches, and sends the replies; this class decides when (Feature 042 Rule
/// THR-2). Everything but [#requestVenueLogout] runs on the order-entry library's poller thread,
/// the thread that receives the sessions' messages.
final class ArtioThrottle {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioThrottle.class);
    /// T-0376 (Rule TX-4): how often a runtime change of the announced limits is looked for.
    private static final long LIMITS_CHECK_INTERVAL_NANOS = 100_000_000L;

    private final RateLimitChecker checker;
    private final RateLimitMetrics metrics;
    private final ConcurrentHashMap<Integer, Entry> bySessionId = new ConcurrentHashMap<>();
    /// The sessions with messages queued, poller thread only.
    private final List<Entry> active = new ArrayList<>();
    private final ConcurrentLinkedQueue<Runnable> requests = new ConcurrentLinkedQueue<>();
    /// T-0469: venue logouts waiting until their session's answers can be sent (poller thread only).
    private final List<VenueLogout> deferredLogouts = new ArrayList<>();
    /// The head of a queue, handed to a session's host; poller thread only.
    private final QueuedRequest head = new QueuedRequest();
    /// T-0376 (Rule TX-4): when the announced limits of the sessions with the extension were last
    /// compared with what they were told, on `System.nanoTime()`; poller thread only.
    private long limitsCheckedNanos = System.nanoTime();

    /// Creates the throttle runner.
    ///
    /// @param checkerArg the throttle's decisions
    ArtioThrottle(final RateLimitChecker checkerArg) {
        this.checker = checkerArg;
        this.metrics = checkerArg.metrics();
    }

    /// Registers a session at logon.
    ///
    /// @param intSessionId its venue-internal id
    /// @param host the session's protocol side
    /// @param ctx its rate-limit state
    void register(final int intSessionId, final ThrottleHost host, final SessionRateLimitContext ctx) {
        bySessionId.put(intSessionId, new Entry(host, ctx));
        metrics.register(ctx.sessionKey(), ctx);
    }

    /// Points a session's entry at a new host for it (a session taken over offline whose
    /// participant has logged on, T-0269), so that its replies go to the live session.
    ///
    /// @param intSessionId its venue-internal id
    /// @param host the live session's host
    void rebind(final int intSessionId, final ThrottleHost host) {
        Entry e = bySessionId.get(intSessionId);
        if (e != null) {
            e.host = host;
        }
    }

    /// Forgets a session at its disconnection. Its queued messages are discarded without reply,
    /// counted (Rule RL-17): the client logged out or the connection was lost, or the venue's own
    /// logout has already rejected them.
    ///
    /// @param intSessionId its venue-internal id
    void unregister(final int intSessionId) {
        Entry e = bySessionId.remove(intSessionId);
        if (e == null) {
            return;
        }
        metrics.unregister(e.ctx.sessionKey());
        requests.add(() -> {
            active.remove(e);
            // T-0469: a venue logout waiting for the session is not made on its next connection.
            deferredLogouts.removeIf(r -> r.e() == e);
            int n = e.ctx.queue().size();
            if (n > 0) {
                e.ctx.queue().clear();
                metrics.queueDiscarded(e.ctx.sessionKey(), n);
                LOG.warn("Rate limit: {} queued message(s) of {} discarded without reply at its disconnection",
                        n, e.ctx.sessionKey());
            }
        });
    }

    /// Returns a session's entry, or `null`.
    ///
    /// @param intSessionId its venue-internal id
    /// @return the entry
    @Nullable Entry entry(final int intSessionId) {
        return bySessionId.get(intSessionId);
    }

    /// Before an application message from a session is looked at: applies a test reset and a
    /// change of the switch, and drains the session's queue, so that what it releases goes ahead
    /// of the message.
    ///
    /// @param e the session
    void beforeArrival(final Entry e) {
        runRequests();
        sync(e);
        drain(e);
    }

    /// The arrival-order gate (Rule RL-15), for an order-entry message the throttle counts.
    ///
    /// @param e the session
    /// @param request the message
    /// @param msgType its `MsgType`, or its FIX counterpart's
    /// @return whether the gate decided the message, which then goes no further
    boolean gate(final Entry e, final QueuedRequest request, final String msgType) {
        return gate(e, request, msgType, SessionRateLimitContext.NO_THROTTLE_INST);
    }

    /// The arrival-order gate (Rule RL-15), for an order-entry message the throttle counts, with the
    /// message's `ThrottleInst (1685)`, which on a session with the extension chooses the action of a
    /// message over the limit, here and at step 11 (T-0376, Rule TX-5).
    ///
    /// @param e the session
    /// @param request the message
    /// @param msgType its `MsgType`, or its FIX counterpart's
    /// @param throttleInst its `ThrottleInst`, or [SessionRateLimitContext#NO_THROTTLE_INST]
    /// @return whether the gate decided the message, which then goes no further
    boolean gate(final Entry e, final QueuedRequest request, final String msgType, final int throttleInst) {
        e.ctx.requestThrottleInst(throttleInst);
        if (e.ctx.disconnecting()) {
            LOG.warn("Rate limit: 35={} on {} not taken: the venue is logging the session out", msgType,
                    e.ctx.sessionKey());
            return true;
        }
        if (!checker.gate(msgType, e.ctx, request.length())) {
            return false;
        }
        act(e, request, msgType);
        return true;
    }

    /// After a message has been processed: acts on the throttle's outcome at step 11, if it
    /// stopped the message, and sends a warning that fell due.
    ///
    /// @param e the session
    /// @param request the message
    /// @param msgType its `MsgType`, or its FIX counterpart's
    void afterMessage(final Entry e, final QueuedRequest request, final String msgType) {
        if (e.ctx.outcome().throttled()) {
            act(e, request, msgType);
        }
        sendWarning(e);
    }

    /// Returns whether the throttle counts a message type (Rule RL-1).
    ///
    /// @param msgType the `MsgType`
    /// @return whether it does
    boolean counts(final String msgType) {
        return checker.weightTable().isCounted(msgType);
    }

    /// Step 11 for a message the acceptor checks itself (`OrderMassCancelRequest`).
    ///
    /// @param e the session, or `null`
    /// @param msgType the `MsgType`
    /// @return whether the throttle stopped the message
    boolean step11(final @Nullable Entry e, final String msgType) {
        return e != null && checker.check(msgType, e.ctx) != null && RateLimitChecker.throttled(e.ctx);
    }

    /// One duty cycle of the poller: runs the requests from other threads, then drains each queue
    /// that holds messages.
    ///
    /// @return the work done (messages released, expired or rejected)
    int dutyCycle() {
        int work = deferredLogouts() + runRequests() + announceLimitChanges(System.nanoTime());
        if (active.isEmpty()) {
            return work;
        }
        // Downwards, so that a disconnection inside drain, which takes its own entry (at i) out of
        // the list, leaves the entries still to visit (below i) where they are.
        for (int i = active.size() - 1; i >= 0; i--) {
            if (i >= active.size()) {
                continue;
            }
            Entry e = active.get(i);
            try {
                sync(e);
                work += drain(e);
            } catch (final RuntimeException ex) {
                // A fault in one session's queue must not stop the poller that serves every session.
                LOG.error("Rate limit: draining the queue of {} failed", e.ctx.sessionKey(), ex);
            }
            if (i < active.size() && active.get(i) == e && e.ctx.queue().isEmpty()) {
                active.remove(i);
            }
        }
        return work;
    }

    /// Asks for a session to be logged out by the venue, from any thread: on the poller thread,
    /// its queued messages are rejected first, in order (Rule RL-17), and then the `Logout` is sent.
    ///
    /// @param intSessionId its venue-internal id
    /// @param logout sends the `Logout`, returning Artio's position (negative if refused)
    /// @return whether the session has a rate-limit state (else the caller logs it out itself)
    boolean requestVenueLogout(final int intSessionId, final LongSupplier logout) {
        Entry e = bySessionId.get(intSessionId);
        if (e == null) {
            return false;
        }
        requests.add(() -> venueLogout(new VenueLogout(intSessionId, e, logout)));
        return true;
    }

    /// A venue logout asked for, made on the poller thread.
    ///
    /// @param intSessionId the session's venue-internal id
    /// @param e the session's entry
    /// @param logout sends the `Logout`
    private record VenueLogout(int intSessionId, Entry e, LongSupplier logout) { }

    /// Makes a venue logout: the session's queued messages are rejected, in order, then the `Logout`
    /// is sent. T-0469: while its answers cannot be sent ([ThrottleHost#sendable]: the engine may hold
    /// the session) it waits, its queue untouched, and is made at a later duty cycle.
    private void venueLogout(final VenueLogout request) {
        Entry e = request.e();
        // At once, so that nothing queued is released meanwhile: the queue is the logout's to reject.
        e.ctx.markDisconnecting();
        if (!e.host.sendable()) {
            deferredLogouts.add(request);
            return;
        }
        rejectQueued(e);
        logout(e, request.logout());
    }

    /// T-0469: makes the venue logouts that waited and can be made now.
    private int deferredLogouts() {
        if (deferredLogouts.isEmpty()) {
            return 0;
        }
        int made = 0;
        for (int i = deferredLogouts.size() - 1; i >= 0; i--) {
            VenueLogout request = deferredLogouts.get(i);
            if (bySessionId.get(request.intSessionId()) != request.e()) {
                // Its session has gone (its disconnection drops it too).
                deferredLogouts.remove(i);
            } else if (request.e().host.sendable()) {
                deferredLogouts.remove(i);
                try {
                    venueLogout(request);
                } catch (final RuntimeException ex) {
                    // As for every request: one session's failure must not stop the poller.
                    LOG.error("Rate limit: a venue logout of {} failed", request.e().ctx.sessionKey(), ex);
                }
                made++;
            }
        }
        return made;
    }

    /// Sends a `Logout` once. Artio retries a back-pressured `logoutAndDisconnect` itself (the session
    /// goes to `LOGGING_OUT_AND_DISCONNECTING`), and refuses one for a session it holds offline; a
    /// retry here could send a second `Logout`, or spin on a session that can never take one.
    private void logout(final Entry e, final LongSupplier logout) {
        long position = logout.getAsLong();
        if (position < 0L) {
            LOG.warn("Rate limit: the Logout of {} was not sent now (position {}); Artio retries a "
                    + "back-pressured one itself", e.ctx.sessionKey(), position);
        }
    }

    private int runRequests() {
        int n = 0;
        Runnable r;
        while ((r = requests.poll()) != null) {
            try {
                r.run();
            } catch (final RuntimeException ex) {
                LOG.error("Rate limit: a request failed", ex);
            }
            n++;
        }
        return n;
    }

    /// T-0376 (Rule TX-4): at most every [#LIMITS_CHECK_INTERVAL_NANOS], tells each session with the
    /// throttle extension whose announced limits have changed at runtime what they are now.
    ///
    /// @param nowNanos the monotonic time
    /// @return how many sessions were told
    int announceLimitChanges(final long nowNanos) {
        if (nowNanos - limitsCheckedNanos < LIMITS_CHECK_INTERVAL_NANOS) {
            return 0;
        }
        limitsCheckedNanos = nowNanos;
        int told = 0;
        for (final Entry e : bySessionId.values()) {
            if (e.ctx.extension() != null && !e.ctx.disconnecting() && e.ctx.takeAnnouncedLimitsChange()) {
                try {
                    e.host.limitsChanged();
                    told++;
                } catch (final RuntimeException ex) {
                    LOG.error("Rate limit: telling {} its new limits failed", e.ctx.sessionKey(), ex);
                }
            }
        }
        return told;
    }

    private void sync(final Entry e) {
        int discarded = e.ctx.sync();
        if (discarded > 0) {
            metrics.queueDiscarded(e.ctx.sessionKey(), discarded);
            LOG.warn("Rate limit: {} queued message(s) of {} discarded by a test reset", discarded,
                    e.ctx.sessionKey());
        }
    }

    private void act(final Entry e, final QueuedRequest request, final String msgType) {
        SessionRateLimitContext ctx = e.ctx;
        Outcome outcome = ctx.outcome();
        String text = RateLimitChecker.text(ctx);
        ctx.takeOutcome();
        switch (outcome) {
            case HELD -> {
                ctx.queue().ensureCapacity(ctx.queue().size() + 1);
                ctx.queue().add(request, checker.weightTable().weightFor(msgType), System.nanoTime());
                metrics.queued(ctx.sessionKey());
                if (!active.contains(e)) {
                    active.add(e);
                }
            }
            case DROPPED -> e.host.dropped(request);
            case REJECTED -> e.host.reject(request, text, ctx.wasRejectedOnRequest()
                    ? ThrottleHost.REJECT_THROTTLED_ON_REQUEST : ThrottleHost.REJECT_THROTTLE_LIMIT_EXCEEDED);
            case DISCONNECT -> {
                e.host.reject(request, text, ThrottleHost.REJECT_THROTTLE_DISCONNECT);
                disconnect(e);
            }
            default -> { }
        }
    }

    /// Releases and expires the head of a session's queue (design.md, "Queue Release").
    private int drain(final Entry e) {
        SessionRateLimitContext ctx = e.ctx;
        ThrottleQueue queue = ctx.queue();
        if (queue.isEmpty() || ctx.disconnecting() || !e.host.sendable()) {
            return 0;
        }
        int work = 0;
        if (!ctx.settings().enabled()) {
            // switched off: everything is released at once, in order, and nothing expires (Rule RL-19)
            while (!queue.isEmpty()) {
                release(e);
                work++;
            }
            return work;
        }
        long now = System.nanoTime();
        long maxWait = ctx.settings().queueMaxWaitNanos();
        while (!queue.isEmpty() && now - queue.headArrivalNanos() > maxWait) {
            Outcome outcome = checker.expired(ctx);
            String text = RateLimitChecker.text(ctx);
            ctx.takeOutcome();
            e.host.reject(queue.head(head), text, outcome == Outcome.DISCONNECT
                    ? ThrottleHost.REJECT_THROTTLE_DISCONNECT : ThrottleHost.REJECT_THROTTLE_LIMIT_EXCEEDED);
            queue.removeHead();
            work++;
            if (outcome == Outcome.DISCONNECT) {
                disconnect(e);
                return work;
            }
        }
        while (!queue.isEmpty()) {
            double weight = queue.headWeight();
            if (weight > 0.0 && !ctx.tokenBucket().tryConsume(weight)) {
                break;
            }
            release(e);
            work++;
        }
        return work;
    }

    private void release(final Entry e) {
        SessionRateLimitContext ctx = e.ctx;
        ThrottleQueue queue = ctx.queue();
        QueuedRequest request = queue.head(head);
        long arrival = queue.headArrivalNanos();
        // The slot stays readable until it is reused, and a released message is never queued again.
        queue.removeHead();
        metrics.queueWait(ctx.sessionKey(), System.nanoTime() - arrival);
        if (LOG.isDebugEnabled()) {
            LOG.debug("Rate limit: {} releases a queued 35={} after {} ms", ctx.sessionKey(),
                    ArtioMarketAcceptor.msgTypeToString(request.messageType()),
                    (System.nanoTime() - arrival) / 1_000_000L);
        }
        ctx.beginRelease(request.length(), arrival);
        try {
            e.host.process(request);
        } finally {
            ctx.endRelease();
            ctx.takeOutcome();
        }
    }

    /// Rule RL-18: the queued messages are rejected, then the `Logout` is sent.
    private void disconnect(final Entry e) {
        metrics.disconnected(e.ctx.sessionKey());
        e.ctx.markDisconnecting();
        rejectQueued(e);
        LOG.warn("Rate limit: {} logged out after more than {} throttled messages in {} s", e.ctx.sessionKey(),
                e.ctx.settings().disconnectMaxThrottled(), e.ctx.settings().disconnectWindowSeconds());
        logout(e, () -> e.host.logout(ThrottleCause.LOGOUT_TEXT));
    }

    private void rejectQueued(final Entry e) {
        ThrottleQueue queue = e.ctx.queue();
        int n = queue.size();
        while (!queue.isEmpty()) {
            e.host.reject(queue.head(head), ThrottleCause.DISCARDED_AT_LOGOUT.text(),
                    ThrottleHost.REJECT_THROTTLE_LIMIT_EXCEEDED);
            queue.removeHead();
        }
        active.remove(e);
        if (n > 0) {
            metrics.queueDiscarded(e.ctx.sessionKey(), n);
            LOG.warn("Rate limit: {} queued message(s) of {} rejected before the venue's Logout", n,
                    e.ctx.sessionKey());
        }
    }

    private void sendWarning(final Entry e) {
        String warning = e.ctx.takeWarning();
        if (warning != null) {
            e.host.warn(warning);
            metrics.warningSent(e.ctx.sessionKey());
        }
    }

    /// One registered session.
    static final class Entry {
        private volatile ThrottleHost host;
        private final SessionRateLimitContext ctx;

        Entry(final ThrottleHost hostArg, final SessionRateLimitContext ctxArg) {
            this.host = hostArg;
            this.ctx = ctxArg;
        }

        /// Returns the session's rate-limit state.
        ///
        /// @return the state
        SessionRateLimitContext ctx() {
            return ctx;
        }
    }
}
