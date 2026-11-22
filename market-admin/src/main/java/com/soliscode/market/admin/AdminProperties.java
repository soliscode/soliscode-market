/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import java.util.List;

/// Typed config record for all `market.admin.*` configuration keys.
///
/// Immutable after construction. Shared-read across all market-admin classes.
///
/// @param enabled whether the admin module is active
/// @param fix FIX acceptor configuration
/// @param rest REST endpoint configuration
/// @param transport transport configuration for command routing
public record AdminProperties(
    boolean enabled,
    FixConfig fix,
    RestConfig rest,
    TransportConfig transport
) {
    /// Admin FIX acceptor configuration.
    ///
    /// @param port TCP port for the FIX acceptor
    /// @param authorizedCompIds list of authorized CompID pairs
    public record FixConfig(
        int port,
        List<AuthorizedCompId> authorizedCompIds
    ) {}

    /// Authorized CompID pair permitted to connect to the admin FIX session.
    ///
    /// @param senderCompId the client-side CompID
    /// @param targetCompId the server-side CompID
    public record AuthorizedCompId(
        String senderCompId,
        String targetCompId
    ) {}

    /// Admin REST endpoint configuration.
    ///
    /// @param port TCP port for the REST server
    /// @param bindAddress network address to bind the REST server to
    public record RestConfig(
        int port,
        String bindAddress
    ) {}

    /// Transport configuration for admin command routing to other components.
    ///
    /// @param type transport implementation type
    /// @param timeoutMs timeout in milliseconds for command round-trips
    /// @param sessionHost host address for the session transport
    /// @param sessionPort port for the session transport
    /// @param sequencerHost host address for the sequencer transport
    /// @param sequencerPort port for the sequencer transport
    /// @param matchingHost host address for the matching transport
    /// @param matchingPort port for the matching transport
    /// @param marketDataHost host address for the market data transport
    /// @param marketDataPort port for the market data transport
    public record TransportConfig(
        TransportType type,
        long timeoutMs,
        String sessionHost,
        int sessionPort,
        String sequencerHost,
        int sequencerPort,
        String matchingHost,
        int matchingPort,
        String marketDataHost,
        int marketDataPort
    ) {
        /// Supported transport types.
        public enum TransportType {
            /// In-process transport for Topology A (single JVM).
            IN_PROCESS,
            /// Socket-based transport for Topology B/C (separate JVMs).
            SOCKET
        }
    }
}
