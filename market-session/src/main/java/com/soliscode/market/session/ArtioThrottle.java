package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.LongSupplier;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.SessionRateLimitContext.Outcome;

import uk.co.real_logic.artio.session.Session;

/// Runs the message-rate throttle for the order-entry acceptor (Feature 027): the arrival-order
/// gate, the outcome of a throttled message (held, dropped, rejected, or rejected with a
/// disconnection), the queue's expiry and release on each duty cycle and each arrival, and the
/// queue at a logout (Rules RL-12 to RL-18).
///
/// The acceptor ([Host]) translates and dispatches, and sends the replies; this class decides
/// when. Everything but [#requestVenueLogout] runs on the order-entry library's poller thread,
/// the thread that receives the sessions' messages.
final class ArtioThrottle {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioThrottle.class);

    private final RateLimitChecker checker;
    private final RateLimitMetrics metrics;
    private final Host host;
    private final ConcurrentHashMap<Integer, Entry> bySessionId = new ConcurrentHashMap<>();
    /// The sessions with messages queued, poller thread only.
    private final List<Entry> active = new ArrayList<>();
    private final ConcurrentLinkedQueue<Runnable> requests = new ConcurrentLinkedQueue<>();

    /// Creates the throttle runner.
    ///
    /// @param checkerArg the throttle's decisions
    /// @param hostArg the acceptor
    ArtioThrottle(final RateLimitChecker checkerArg, final Host hostArg) {
        this.checker = checkerArg;
        this.metrics = checkerArg.metrics();
        this.host = hostArg;
    }

    /// Registers a session at logon.
    ///
    /// @param intSessionId its venue-internal id
    /// @param session the Artio session
    /// @param ctx its rate-limit state
    void register(final int intSessionId, final Session session, final SessionRateLimitContext ctx) {
        bySessionId.put(intSessionId, new Entry(intSessionId, session, ctx));
        metrics.register(ctx.sessionKey(), ctx);
    }

    /// Points a session's entry at a new Artio object for it (a session taken over offline whose
    /// participant has logged on, T-0269), so that its replies go to the live object.
    ///
    /// @param intSessionId its venue-internal id
    /// @param session the live Artio session
    void rebind(final int intSessionId, final Session session) {
        Entry e = bySessionId.get(intSessionId);
        if (e != null) {
            e.session = session;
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
    /// @param buffer the message's buffer
    /// @param offset its offset
    /// @param length its length
    /// @param messageType its packed `MsgType`
    /// @param msgType its `MsgType`
    /// @return whether the gate decided the message, which then goes no further
    boolean gate(final Entry e, final DirectBuffer buffer, final int offset, final int length,
                 final long messageType, final String msgType) {
        if (e.ctx.disconnecting()) {
            LOG.warn("Rate limit: 35={} on {} not taken: the venue is logging the session out", msgType,
                    e.ctx.sessionKey());
            return true;
        }
        if (!checker.gate(msgType, e.ctx, length)) {
            return false;
        }
        act(e, buffer, offset, length, messageType, msgType);
        return true;
    }

    /// After a message has been processed: acts on the throttle's outcome at step 11, if it
    /// stopped the message, and sends a warning that fell due.
    ///
    /// @param e the session
    /// @param buffer the message's buffer
    /// @param offset its offset
    /// @param length its length
    /// @param messageType its packed `MsgType`
    /// @param msgType its `MsgType`
    void afterMessage(final Entry e, final DirectBuffer buffer, final int offset, final int length,
                      final long messageType, final String msgType) {
        if (e.ctx.outcome().throttled()) {
            act(e, buffer, offset, length, messageType, msgType);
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
        int work = runRequests();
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
        requests.add(() -> {
            e.ctx.markDisconnecting();
            rejectQueued(e);
            logout(e, logout);
        });
        return true;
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

    private void sync(final Entry e) {
        int discarded = e.ctx.sync();
        if (discarded > 0) {
            metrics.queueDiscarded(e.ctx.sessionKey(), discarded);
            LOG.warn("Rate limit: {} queued message(s) of {} discarded by a test reset", discarded,
                    e.ctx.sessionKey());
        }
    }

    private void act(final Entry e, final DirectBuffer buffer, final int offset, final int length,
                     final long messageType, final String msgType) {
        SessionRateLimitContext ctx = e.ctx;
        Outcome outcome = ctx.outcome();
        String text = RateLimitChecker.text(ctx);
        ctx.takeOutcome();
        switch (outcome) {
            case HELD -> {
                ctx.queue().ensureCapacity(ctx.queue().size() + 1);
                ctx.queue().add(buffer, offset, length, messageType, checker.weightTable().weightFor(msgType),
                        System.nanoTime());
                metrics.queued(ctx.sessionKey());
                if (!active.contains(e)) {
                    active.add(e);
                }
            }
            case DROPPED -> host.dropped(e.session, buffer, offset, length, messageType);
            case REJECTED -> host.reject(e.session, e.intSessionId, buffer, offset, length, messageType, text);
            case DISCONNECT -> {
                host.reject(e.session, e.intSessionId, buffer, offset, length, messageType, text);
                disconnect(e);
            }
            default -> { }
        }
    }

    /// Releases and expires the head of a session's queue (design.md, "Queue Release").
    private int drain(final Entry e) {
        SessionRateLimitContext ctx = e.ctx;
        ThrottleQueue queue = ctx.queue();
        if (queue.isEmpty() || ctx.disconnecting()) {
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
            host.reject(e.session, e.intSessionId, queue.headBuffer(), 0, queue.headLength(),
                    queue.headMessageType(), text);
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
        DirectBuffer buffer = queue.headBuffer();
        int length = queue.headLength();
        long messageType = queue.headMessageType();
        long arrival = queue.headArrivalNanos();
        // The slot stays readable until it is reused, and a released message is never queued again.
        queue.removeHead();
        metrics.queueWait(ctx.sessionKey(), System.nanoTime() - arrival);
        if (LOG.isDebugEnabled()) {
            LOG.debug("Rate limit: {} releases a queued 35={} after {} ms", ctx.sessionKey(),
                    ArtioMarketAcceptor.msgTypeToString(messageType), (System.nanoTime() - arrival) / 1_000_000L);
        }
        ctx.beginRelease(length, arrival);
        try {
            host.process(e.session, e.intSessionId, buffer, 0, length, messageType);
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
        logout(e, () -> host.logout(e.session, ThrottleCause.LOGOUT_TEXT));
    }

    private void rejectQueued(final Entry e) {
        ThrottleQueue queue = e.ctx.queue();
        int n = queue.size();
        while (!queue.isEmpty()) {
            host.reject(e.session, e.intSessionId, queue.headBuffer(), 0, queue.headLength(),
                    queue.headMessageType(), ThrottleCause.DISCARDED_AT_LOGOUT.text());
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
            host.warn(e.session, warning);
            metrics.warningSent(e.ctx.sessionKey());
        }
    }

    /// One registered session.
    static final class Entry {
        private final int intSessionId;
        private volatile Session session;
        private final SessionRateLimitContext ctx;

        Entry(final int intSessionIdArg, final Session sessionArg, final SessionRateLimitContext ctxArg) {
            this.intSessionId = intSessionIdArg;
            this.session = sessionArg;
            this.ctx = ctxArg;
        }

        /// Returns the session's rate-limit state.
        ///
        /// @return the state
        SessionRateLimitContext ctx() {
            return ctx;
        }
    }

    /// What the throttle needs of the acceptor.
    interface Host {
        /// Processes a message released from the queue as if it had just arrived, past the gate:
        /// it is translated and checked from the start (Rule RL-16).
        ///
        /// @param session the session
        /// @param intSessionId its venue-internal id
        /// @param buffer the message's buffer
        /// @param offset its offset
        /// @param length its length
        /// @param messageType its packed `MsgType`
        void process(Session session, int intSessionId, DirectBuffer buffer, int offset, int length,
                     long messageType);

        /// Sends the throttle's rejection of a message, for its type (Rule RL-6).
        ///
        /// @param session the session
        /// @param intSessionId its venue-internal id
        /// @param buffer the message's buffer
        /// @param offset its offset
        /// @param length its length
        /// @param messageType its packed `MsgType`
        /// @param text the rejection's `Text`
        void reject(Session session, int intSessionId, DirectBuffer buffer, int offset, int length, long messageType,
                    String text);

        /// Logs a dropped message (Rule RL-13).
        ///
        /// @param session the session
        /// @param buffer the message's buffer
        /// @param offset its offset
        /// @param length its length
        /// @param messageType its packed `MsgType`
        void dropped(Session session, DirectBuffer buffer, int offset, int length, long messageType);

        /// Sends the rate-limit warning (Rule RL-8).
        ///
        /// @param session the session
        /// @param text the warning's `Text`
        void warn(Session session, String text);

        /// Sends the `Logout` and disconnects.
        ///
        /// @param session the session
        /// @param text the `Logout`'s `Text`
        /// @return Artio's position; negative if the `Logout` was not sent
        long logout(Session session, String text);
    }
}
