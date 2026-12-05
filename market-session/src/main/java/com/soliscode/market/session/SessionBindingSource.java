/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;

/// T-0092 (Feature 036 §7.2) — where a cold-spare session process learns which host is the
/// region's active session: the orchestrator's active-binding record
/// (`/market/orchestrator/session/<region>/active-binding` in etcd).
///
/// The session layer does not depend on how the record is kept; the application module supplies
/// the etcd implementation.
public interface SessionBindingSource extends AutoCloseable {

    /// Starts delivering the region's active host to `listener`: the current one first (`null`
    /// if no binding has been written), then each change. May call `listener` on a thread of its
    /// own.
    ///
    /// @param listener receives the id of the host named active, or `null` when there is none
    void watch(Consumer<@Nullable String> listener);

    /// T-0522 (ADR 057, section 6): reads the binding from the store itself, not from a watch's copy.
    /// A store out of reach is waited for, never taken as "no binding".
    ///
    /// @return the host the binding names, or `null` when there is none
    @Nullable String read();

    /// T-0522 (ADR 057, section 6): the first start of a deployment: creates the binding, naming
    /// `hostId`, only if none exists. Whether it was created or another was already there, the
    /// caller reads the binding again.
    ///
    /// @param hostId the host the new binding names
    void createIfAbsent(String hostId);

    /// Stops the watch.
    @Override
    void close();
}
