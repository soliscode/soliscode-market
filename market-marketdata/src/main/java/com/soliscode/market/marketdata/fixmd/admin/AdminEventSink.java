/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd.admin;

/// Strategy interface for delivering drained [AdminEvent] records to the platform's
/// admin broadcast surface.
///
/// In production this is backed by the cross-process `AdminBroadcastChannel`; tests
/// can substitute a collecting implementation to inspect the events emitted by
/// [com.soliscode.market.marketdata.fixmd.SafePluginProxy] under fault injection.
///
/// Each invocation runs on the single [AdminEventWriterThread]; implementations
/// may allocate freely.
@FunctionalInterface
public interface AdminEventSink {

    /// Publishes a `MD-PLUGIN-DEGRADED` admin event. The event instance is owned
    /// by the writer thread for the duration of this call; the writer returns it
    /// to its source pool after this method returns.
    ///
    /// @param event the drained event; non-null
    void publish(AdminEvent event);
}
