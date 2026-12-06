/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import com.soliscode.market.api.MatchingEvent;

/// T-0522 (ADR 057, sections 1 to 4): how a gateway numbers its sessions and its orders, by the
/// deployment's layout.
///
/// - **On a matching cluster** the gateway is a producer (1 to 4093; T-0588: 4094 is the deciding
///   replica's). A session is
///   `(producer << 16) | local number`, carried in commands and events as a field of its own, and
///   an order id is `[producer:16][count:48]`. A gateway keeps only the events of its own
///   producer's sessions.
/// - **Outside one** (Topologies A, B and C) there is one gateway and no producer: a session is its
///   local number and an order id is `[session:16][count:48]` (ADR 022), so the session of an event
///   is read from its order id, as the Chronicle event log of B and C carries no session.
///
/// Thread safety: immutable.
public final class SessionIds {

    /// The layout outside a matching cluster.
    public static final SessionIds SINGLE = new SessionIds(0);

    private static final long COUNT_MASK = (1L << 48) - 1;
    private static final int LOCAL_MASK = 0xFFFF;

    private final int producer;

    private SessionIds(final int producerArg) {
        this.producer = producerArg;
    }

    /// The layout of a gateway that is producer `producerId` of a matching cluster.
    ///
    /// @param producerId the gateway's producer id, 1 to 4093
    /// @return the layout
    /// @throws IllegalArgumentException if the id is out of range
    public static SessionIds cluster(final int producerId) {
        if (producerId < 1 || producerId > 4093) {
            throw new IllegalArgumentException("a gateway's producer id is 1 to 4093, not " + producerId);
        }
        return new SessionIds(producerId);
    }

    /// The gateway's producer id, 0 outside a matching cluster.
    ///
    /// @return the producer id
    public int producer() {
        return producer;
    }

    /// Whether this is a matching cluster's layout.
    ///
    /// @return whether on a cluster
    public boolean onCluster() {
        return producer != 0;
    }

    /// The session of a local number.
    ///
    /// @param local the gateway's local number, 1 to 65535
    /// @return the session
    public int session(final int local) {
        return producer == 0 ? local : (producer << 16) | (local & LOCAL_MASK);
    }

    /// The local number of a session.
    ///
    /// @param session the session
    /// @return its local number
    public static int local(final int session) {
        return session & LOCAL_MASK;
    }

    /// The producer of a session on a matching cluster (0 outside one).
    ///
    /// @param session the session
    /// @return its producer
    public static int producerOf(final int session) {
        return session >>> 16;
    }

    /// The order id of a session's order with the given count.
    ///
    /// @param session the order's session
    /// @param count the count, of which the low 48 bits are used
    /// @return the order id
    public long orderId(final int session, final long count) {
        long top = producer == 0 ? session : producer;
        return (top << 48) | (count & COUNT_MASK);
    }

    /// The session of an event: its own field on a cluster, its order id's top 16 bits outside.
    ///
    /// @param event the event
    /// @return the session, 0 if it belongs to none
    public int sessionOf(final MatchingEvent event) {
        return producer == 0 ? (int) (event.orderId() >>> 48) : event.sessionId();
    }

    /// Whether an event is this gateway's to handle: outside a cluster every event; on a cluster an
    /// event of one of its producer's sessions, or of no session.
    ///
    /// @param event the event
    /// @return whether this gateway's
    public boolean isOwn(final MatchingEvent event) {
        if (producer == 0) {
            return true;
        }
        int session = event.sessionId();
        return session == 0 || producerOf(session) == producer;
    }
}
