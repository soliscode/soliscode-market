/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.channels.ByteChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.VenueClock;
import com.soliscode.market.session.LogonGates;

/// The binary order-entry acceptor (Feature 042 design §3, §7; tech design decisions 2, 3): a
/// non-blocking server socket on a [Selector] and its connections, polled by [#poll] on the
/// order-entry library poller's thread, so that the order-context store keeps one mutator.
///
/// Each [#poll] accepts what is pending, then gives every connection one bounded turn (one that
/// throws is logged and closed, so that no client can stop the poller's thread): up to
/// `reads-per-poll` frames read and handled, the store copied at its cursor as far as the socket
/// takes, the timers checked. Selected keys are taken with `selectNow(Consumer)` and one reused
/// consumer, so no iterator is made per poll. A connection is on the selector until it is
/// established; then it leaves it and is read directly each turn (a non-blocking read that finds
/// nothing costs one system call), because the JDK's selectors box each ready key's file
/// descriptor, an allocation per message (PERF-1). The established connections are at most one per
/// configured session, so that cost is bounded by the configuration, and a connection that never
/// establishes costs nothing while it is idle (the user's decision of 2026-11-18, T-0433).
///
/// The configured sessions are given at construction, by client CompID (T-0439 builds them from
/// the sessions whose protocol is FIXP). A Negotiate or Establish naming any other CompID is
/// refused (Credentials).
///
/// Thread safety: none; [#poll], [#endOfDay] and [#close] on the acceptor's thread. [#bind] once,
/// on any thread, before or while it polls (T-0439: a cold spare binds when named active).
/// [#requestEndOfDay] and [#remove] on any thread.
public final class FixpAcceptor implements AutoCloseable {

    /// The Terminate's text when an operator removes the session (T-0439).
    public static final String SESSION_REMOVED = "Session removed";

    /// The most connections accepted in one poll; the selector reports the rest on the next.
    static final int MAX_ACCEPTS_PER_POLL = 16;

    private static final Logger LOG = LoggerFactory.getLogger(FixpAcceptor.class);

    private final Map<String, FixpSession> sessions = new LinkedHashMap<>();
    private final LongSupplier nanoClock;
    private final FixpContext context;
    private final FixpEstablishment establishment;
    private final List<FixpConnection> connections = new ArrayList<>();
    private final Consumer<SelectionKey> onSelected = this::onSelected;
    // Volatile: T-0439 binds on the thread that starts the venue (or names a cold spare active)
    // while the poller's thread polls.
    private volatile @Nullable Selector selector;
    private volatile @Nullable ServerSocketChannel server;
    private long pollNanos;
    private final AtomicBoolean endOfDayRequested = new AtomicBoolean();
    private final AtomicBoolean removalRequested = new AtomicBoolean();

    /// Creates an acceptor.
    ///
    /// @param settings the acceptor's settings
    /// @param sessionsArg the configured FIXP sessions
    /// @param authenticator checks credentials
    /// @param gates the logon gates shared with FIX ([com.soliscode.market.session.ArtioMarketAcceptor#logonGates])
    /// @param clock the venue clock, for the timestamp window
    /// @param nanoClockArg the monotonic clock, for the timers
    /// @param handler takes each application message accepted
    /// @param listener told of each connection established and ended
    public FixpAcceptor(final FixpSettings settings, final Collection<FixpSession> sessionsArg,
            final FixpAuthenticator authenticator, final LogonGates gates, final VenueClock clock,
            final LongSupplier nanoClockArg, final FixpApplicationHandler handler, final FixpSessionListener listener) {
        for (final FixpSession session : sessionsArg) {
            sessions.put(session.compId(), session);
        }
        this.nanoClock = nanoClockArg;
        this.establishment = new FixpEstablishment(settings, sessions, authenticator, gates, clock);
        this.context = new FixpContext(settings, establishment, handler, listener);
    }

    /// T-0522 (ADR 057, section 5): on a matching cluster, sets this gateway's number; a session
    /// assigned to another gateway is refused at its Negotiate.
    ///
    /// @param gateway the gateway's number, its producer id
    public void ownGateway(final int gateway) {
        establishment.ownGateway(gateway);
    }

    /// Binds the server socket.
    ///
    /// @param address where to listen; port 0 picks a free one
    /// @throws UncheckedIOException if it cannot bind
    public void bind(final InetSocketAddress address) {
        try {
            Selector opened = Selector.open();
            ServerSocketChannel channel = ServerSocketChannel.open();
            try {
                channel.configureBlocking(false);
                channel.bind(address);
                channel.register(opened, SelectionKey.OP_ACCEPT);
            } catch (final IOException e) {
                channel.close();
                opened.close();
                throw e;
            }
            this.selector = opened;
            this.server = channel;
            LOG.info("FIXP acceptor listening on {}", channel.getLocalAddress());
        } catch (final IOException e) {
            throw new UncheckedIOException("FIXP: cannot bind " + address, e);
        }
    }

    /// Returns the port the server socket is bound to.
    ///
    /// @return the port
    /// @throws IllegalStateException if it is not bound
    public int localPort() {
        ServerSocketChannel channel = server;
        if (channel == null) {
            throw new IllegalStateException("FIXP acceptor not bound");
        }
        return channel.socket().getLocalPort();
    }

    /// Returns a configured session.
    ///
    /// @param compId its client CompID
    /// @return the session, or `null` if it is not one of the acceptor's
    public @Nullable FixpSession session(final String compId) {
        return sessions.get(compId);
    }

    /// Returns how many connections are open.
    ///
    /// @return the count
    public int connectionCount() {
        return connections.size();
    }

    /// One duty cycle: accepts, then gives every connection a turn.
    ///
    /// @return the work done, 0 when there was none
    public int poll() {
        pollNanos = nanoClock.getAsLong();
        int work = 0;
        if (endOfDayRequested.compareAndSet(true, false)) {
            endOfDay();
            work++;
        }
        if (removalRequested.compareAndSet(true, false)) {
            work += endRemoved();
        }
        Selector current = selector;
        if (current != null) {
            try {
                work += current.selectNow(onSelected);
            } catch (final IOException e) {
                LOG.error("FIXP: the selector failed", e);
            }
        }
        for (int i = connections.size() - 1; i >= 0; i--) {
            FixpConnection connection = connections.get(i);
            try {
                work += connection.poll(pollNanos);
            } catch (final RuntimeException e) {
                LOG.error("FIXP: a connection failed; closing it", e);
                connection.close();
            }
            if (connection.isClosed()) {
                int last = connections.size() - 1;
                connections.set(i, connections.get(last));
                connections.remove(last);
            }
        }
        return work;
    }

    private void onSelected(final SelectionKey key) {
        if (!key.isValid()) {
            return;
        }
        if (key.isAcceptable()) {
            accept();
        } else if (key.isReadable() && key.attachment() instanceof FixpConnection connection) {
            connection.markReadable();
        }
    }

    private void accept() {
        ServerSocketChannel listening = server;
        Selector current = selector;
        if (listening == null || current == null) {
            return;
        }
        SocketChannel channel = null;
        try {
            int accepted = 0;
            for (channel = listening.accept(); channel != null; channel = listening.accept()) {
                channel.configureBlocking(false);
                channel.setOption(StandardSocketOptions.TCP_NODELAY, true);
                FixpConnection connection = new FixpConnection(channel, context, pollNanos, false);
                connection.selectedBy(channel.register(current, SelectionKey.OP_READ, connection));
                connections.add(connection);
                LOG.info("FIXP: connection from {}", channel.getRemoteAddress());
                if (++accepted == MAX_ACCEPTS_PER_POLL) {
                    break;
                }
            }
        } catch (final IOException e) {
            LOG.warn("FIXP: accepting a connection failed", e);
            closeQuietly(channel);
        }
    }

    private static void closeQuietly(final @Nullable SocketChannel channel) {
        if (channel == null) {
            return;
        }
        try {
            channel.close();
        } catch (final IOException e) {
            LOG.debug("FIXP: closing a channel failed", e);
        }
    }

    /// Attaches a channel with no selector, read on every poll (tests).
    ///
    /// @param channel the channel, non-blocking
    /// @return the connection
    FixpConnection attach(final ByteChannel channel) {
        FixpConnection connection = new FixpConnection(channel, context, nanoClock.getAsLong(), true);
        connections.add(connection);
        return connection;
    }

    /// T-0439: an operator has removed a configured session (on any thread): its Negotiates and
    /// Establishes are refused from now on, and its connection, if it has one, is ended at the next
    /// poll with Terminate ([#SESSION_REMOVED]). Its orders are left as a removed FIX session's are,
    /// with no cancel on disconnect (the removal unregisters the session first, as
    /// `ArtioMarketAcceptor.disconnectSession` marks a removed FIX session displaced).
    ///
    /// @param compId the session's client CompID
    /// @return whether it is one of the acceptor's sessions
    public boolean remove(final String compId) {
        FixpSession session = sessions.get(compId);
        if (session == null) {
            return false;
        }
        session.markRemoved();
        removalRequested.set(true);
        LOG.info("FIXP {}: session removed; its connection is ended and its logons refused", compId);
        return true;
    }

    private int endRemoved() {
        int ended = 0;
        for (final FixpConnection connection : connections) {
            FixpSession session = connection.session();
            if (session != null && session.isRemoved() && !connection.isClosed()) {
                connection.terminate(SESSION_REMOVED);
                ended++;
            }
        }
        return ended;
    }

    /// Asks for the end-of-day cut ([#endOfDay]) at the next poll, on the acceptor's thread.
    public void requestEndOfDay() {
        endOfDayRequested.set(true);
    }

    /// The end-of-day cut (design §3.5) for every configured session.
    public void endOfDay() {
        for (final FixpSession session : sessions.values()) {
            session.endOfDay();
        }
    }

    /// Closes the connections, the server socket and the sessions' state and stores.
    @Override
    public void close() {
        for (final FixpConnection connection : connections) {
            connection.close();
        }
        connections.clear();
        try {
            ServerSocketChannel channel = server;
            if (channel != null) {
                channel.close();
            }
            Selector current = selector;
            if (current != null) {
                current.close();
            }
        } catch (final IOException e) {
            LOG.warn("FIXP: closing the server socket failed", e);
        }
        for (final FixpSession session : sessions.values()) {
            session.close();
        }
    }
}
