/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.agrona.collections.Long2ObjectHashMap;
import org.jspecify.annotations.Nullable;

import uk.co.real_logic.artio.session.Session;

/// The [ArtioSessionSink] of each Artio session the outbound poller reports to, made the first time
/// the session is seen and kept, so that routing a report allocates nothing. Keyed by Artio's session
/// id; a new object for the same id (a re-logon, or the session held offline) replaces the kept sink.
///
/// Not thread-safe: confined to the outbound poller's thread.
final class ArtioSessionSinks {

    private final OeOutboundSender sender;
    private final Long2ObjectHashMap<ArtioSessionSink> bySessionId = new Long2ObjectHashMap<>();

    /// Creates an empty cache.
    ///
    /// @param senderArg the order-entry dialect's sender
    ArtioSessionSinks(final OeOutboundSender senderArg) {
        this.sender = senderArg;
    }

    /// Returns the sink of a session.
    ///
    /// @param session the session, or `null`
    /// @return its sink, or `null` for no session
    @Nullable ArtioSessionSink of(final @Nullable Session session) {
        if (session == null) {
            return null;
        }
        ArtioSessionSink sink = bySessionId.get(session.id());
        if (sink == null || !sink.wraps(session)) {
            sink = new ArtioSessionSink(session, sender);
            bySessionId.put(session.id(), sink);
        }
        return sink;
    }
}
