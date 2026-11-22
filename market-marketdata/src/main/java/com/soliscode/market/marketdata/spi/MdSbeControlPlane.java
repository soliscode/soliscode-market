/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.spi;

import java.util.List;

/// SPI for the subscriber-facing control plane that handles
/// authentication, entitlement checking, subscribe / unsubscribe, and
/// channel-access discovery for the SBE MD subsystem.
///
/// F-037 ships one in-tree default implementation backed by a FIX
/// acceptor (`FixControlPlane`, Milestone 6) that reuses the venue's
/// firm/session model. Third-party plugins can ship REST / gRPC /
/// proprietary control planes by implementing this SPI.
///
/// Discovery: same as {@link MdSbeFormatPlugin} — `ServiceLoader.load(
/// MdSbeControlPlane.class)` at boot.
///
/// ## Lifecycle
///
/// 1. ServiceLoader instantiates (no-arg constructor).
/// 2. Registry calls {@link #start()} after format plugins are running.
/// 3. Subscribers connect to the control plane's listener (FIX
///    acceptor / HTTP server / etc.); the implementation accepts the
///    connection, authenticates, and dispatches subscribe requests.
/// 4. Registry calls {@link #stop()} at venue shutdown.
///
/// ## Threading
///
/// Implementations own their listener thread(s). {@link #deliverSnapshot}
/// MAY be called from any thread; implementations route to their own
/// snapshot-emit path.
public interface MdSbeControlPlane {

    /// Stable name. Examples: `fix`, `rest`, `grpc`.
    /// Used in logs + `/actuator/info`.
    ///
    /// @return the stable control-plane name
    String name();

    /// Open the listener + accept connections.
    ///
    /// @throws Exception if the listener cannot be opened
    void start() throws Exception;

    /// Close the listener + drop in-flight connections.
    void stop();

    /// Returns the list of channels the given subscriber session is
    /// entitled to receive on. Called by the implementation itself
    /// when handling a subscribe request, then echoed back to the
    /// subscriber in the subscribe-accept reply (Rule CTL-3).
    ///
    /// @param sessionId opaque session identifier; format depends on
    ///                  the control-plane implementation (FIX session
    ///                  id string, REST auth-token subject, etc.)
    /// @return non-null list; empty list = subscriber has no
    ///         entitlements (the subscribe is rejected before
    ///         reaching this method in normal cases)
    List<MdSbeChannelAccess> channelsFor(String sessionId);

    /// Requests an immediate snapshot delivery for the given subscriber
    /// + instrument pair (Rule REC-4). Called by the implementation
    /// when accepting a fresh subscribe. The snapshot is emitted by
    /// the active format plugin(s) — the control plane invokes a
    /// callback the registry wires up at start time.
    ///
    /// Phase 1 implementation is single-instrument-at-a-time; bulk
    /// subscribes call this in a loop.
    ///
    /// @param sessionId    the subscribing session
    /// @param instrumentId the instrument to snapshot
    void deliverSnapshot(String sessionId, int instrumentId);
}
