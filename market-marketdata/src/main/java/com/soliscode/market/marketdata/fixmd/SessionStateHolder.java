/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

/// Mutable holder wrapping a single `volatile` [SessionState] field.
///
/// Reachable from the (otherwise immutable) [SubscriberSnapshot] record so that the
/// transition `PENDING_SNAPSHOT` → `ACTIVE` is a single volatile write — no
/// copy-on-write rebuild of the registry snapshot is required for state changes.
public final class SessionStateHolder {

    private volatile SessionState state;

    /// Creates a holder seeded with the given initial state.
    ///
    /// @param initial the initial session state
    public SessionStateHolder(final SessionState initial) {
        this.state = initial;
    }

    /// Returns the current session state.
    ///
    /// @return the current session state
    public SessionState state() {
        return state;
    }

    /// Sets the state. Single-writer expected: only the writer thread performs this
    /// transition during initial-snapshot completion.
    ///
    /// @param newState the new state
    public void setState(final SessionState newState) {
        this.state = newState;
    }
}
