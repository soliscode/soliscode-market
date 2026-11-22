/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

/// Told when a configured session's connection is established and when it ends (Feature 042 design
/// §3.5). [FixpOrderEntry] registers the session at [#onEstablished] and hangs cancel on disconnect
/// (SET-3) and the throttle's discard on [#onDisconnected], which fires for every end of an
/// established connection: lost, a Terminate from either side, a lapsed keepalive, a slow consumer,
/// the graceful finish.
///
/// Thread safety: called on the acceptor's thread.
public interface FixpSessionListener {

    /// The listener that does nothing.
    FixpSessionListener NONE = new FixpSessionListener() {
    };

    /// A connection was established for the session.
    ///
    /// @param session the configured session
    default void onEstablished(final FixpSession session) {
    }

    /// The session's established connection ended.
    ///
    /// @param session the configured session
    default void onDisconnected(final FixpSession session) {
    }
}
