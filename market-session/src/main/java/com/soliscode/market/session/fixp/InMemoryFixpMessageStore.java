/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import org.agrona.concurrent.UnsafeBuffer;

/// Topology A's [FixpMessageStore] (Feature 042 design §3.4): a ring in buffers allocated once, as
/// large as the retention's in-memory bytes (`retention.memory-max-bytes`, ADR 044's bounded
/// memory). It lives as long as the process.
///
/// Thread safety: none (see [FixpMessageStore]).
public final class InMemoryFixpMessageStore extends RingFixpMessageStore {

    private InMemoryFixpMessageStore(final String labelArg, final FixpEvictionListener evictionListenerArg,
            final UnsafeBuffer headerArg, final UnsafeBuffer indexArg, final UnsafeBuffer dataArg) {
        super(labelArg, evictionListenerArg, headerArg, indexArg, dataArg);
    }

    /// Creates an empty store.
    ///
    /// @param label the configured session's name, for the log
    /// @param evictionListener told of each message evicted unwritten
    /// @param geometry its size
    /// @param sessionIdHigh the FIXP session id's high 64 bits
    /// @param sessionIdLow the FIXP session id's low 64 bits
    /// @return the store
    public static InMemoryFixpMessageStore create(final String label, final FixpEvictionListener evictionListener,
            final Geometry geometry, final long sessionIdHigh, final long sessionIdLow) {
        UnsafeBuffer header = new UnsafeBuffer(new byte[HEADER_LENGTH]);
        format(header, geometry, sessionIdHigh, sessionIdLow);
        UnsafeBuffer index = new UnsafeBuffer(new byte[Math.toIntExact(geometry.indexCapacity() * Long.BYTES)]);
        UnsafeBuffer data = new UnsafeBuffer(new byte[Math.toIntExact(geometry.dataCapacity())]);
        return new InMemoryFixpMessageStore(label, evictionListener, header, index, data);
    }

    /// Detaches the buffers (the heap's), so that a later call throws.
    @Override
    public void close() {
        detach();
    }
}
