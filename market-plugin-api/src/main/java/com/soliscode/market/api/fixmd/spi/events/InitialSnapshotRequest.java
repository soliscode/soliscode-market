/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixmd.spi.events;

import com.soliscode.market.api.Session;

/// Synthetic event the platform enqueues when a session subscribes to an instrument
/// and the platform needs to deliver the initial `MarketDataSnapshotFullRefresh`
/// before any subsequent incremental refreshes.
///
/// Identifies the `(session, instrumentId)` pair currently waiting in the
/// `PENDING_SNAPSHOT` state. The matching dispatch thread observes this event,
/// produces a one-shot snapshot, and transitions the subscription to `ACTIVE` once
/// the framed snapshot is in the writer queue.
public interface InitialSnapshotRequest {

    /// Returns the instrument identifier the subscriber is waiting on.
    ///
    /// @return the instrument ID
    int instrumentId();

    /// Returns the subscriber session.
    ///
    /// @return the session
    Session session();
}
