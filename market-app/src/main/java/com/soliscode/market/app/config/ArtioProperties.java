/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/// `market.artio.*` configuration tree for the Artio FIX engine (T-0120,
/// ADR 032). Brings up an Aeron Media Driver + a single Artio engine; FIX
/// session configurations (OE / MD / DC / Admin) are added in T-0121 and
/// T-0123.
///
/// Separate top-level bean from `MarketProperties` per the same DIA-1
/// rationale that justified `MdFixProperties` — keeping Artio-related
/// config under its own namespace so the existing `market.sessions.*` keys
/// stay untouched during the QFJ → Artio migration window.
///
/// `@ConstructorBinding` placed on the canonical constructor per
/// `feedback_record_constructor_binding.md` — without it Spring's
/// nested-record binder silently produces nulls under mixed CLI+YAML
/// sources.
///
/// @param enabled                     true to bring up the Aeron Media
///                                    Driver and Artio engine
/// @param externalDriver              true to attach to an
///                                    externally-launched Aeron Media
///                                    Driver instead of embedding one
/// @param aeronDirectory              Aeron driver directory, or empty to
///                                    use Aeron's default temp-directory
///                                    selection
/// @param mediaDriverThreadingMode    Aeron media-driver threading mode
///                                    (e.g. `DEDICATED`, `SHARED`)
/// @param engine                      engine-level configuration
/// @param marketData                  market-data role configuration
/// @param session                     session-layer role configuration
/// @param clientLivenessTimeoutSeconds Aeron client-liveness timeout in
///                                    seconds
@ConfigurationProperties(prefix = "market.artio")
public record ArtioProperties(
        boolean enabled,
        boolean externalDriver,
        String aeronDirectory,
        String mediaDriverThreadingMode,
        Engine engine,
        MarketData marketData,
        Session session,
        long clientLivenessTimeoutSeconds) {

    /// Canonical constructor — `@ConstructorBinding` selects this constructor.
    @ConstructorBinding
    public ArtioProperties {
        if (aeronDirectory == null || aeronDirectory.isBlank()) {
            // Empty string ⇒ Aeron uses its default temp-directory selection.
            aeronDirectory = "";
        }
        if (mediaDriverThreadingMode == null || mediaDriverThreadingMode.isBlank()) {
            mediaDriverThreadingMode = "DEDICATED";
        }
        if (engine == null) {
            engine = Engine.defaults();
        }
        if (marketData == null) {
            marketData = MarketData.defaults();
        }
        if (session == null) {
            session = Session.defaults();
        }
        if (clientLivenessTimeoutSeconds <= 0) {
            // Aeron's default client-liveness timeout is an aggressive 10 s; a
            // transient CPU stall (GC, fork oversubscription) longer than that
            // makes the Aeron client conductor declare the driver dead
            // (DriverTimeoutException: FATAL) and kill all in-process IPC
            // (T-0157). 60 s tolerates realistic stalls while still bounding
            // genuine driver loss. `aeronMediaDriver` also sets
            // publicationUnblockTimeoutNs = 2x this (Aeron requires unblock >
            // liveness).
            clientLivenessTimeoutSeconds = 60L;
        }
    }

    /// Convenience constructor producing an all-defaults instance. `enabled=false`
    /// by default so adding the infrastructure jars doesn't change the venue's
    /// boot behaviour until an operator opts in via `application.yml`.
    public ArtioProperties() {
        this(false, false, "", "DEDICATED", Engine.defaults(), MarketData.defaults(), Session.defaults(), 60L);
    }

    /// Engine-level configuration. T-0120 ships an empty engine (no FIX
    /// session bindings); T-0121 adds the MD session config; T-0123 adds
    /// OE / Admin / DropCopy.
    ///
    /// @param acceptorBindHost bind address for FIX acceptor sockets
    /// @param messageStore     in-memory or aeron-archive (T-0123 onward)
    public record Engine(
            String acceptorBindHost,
            String messageStore) {

        /// Canonical constructor — applies engine defaults for blank values.
        @ConstructorBinding
        public Engine {
            if (acceptorBindHost == null || acceptorBindHost.isBlank()) {
                acceptorBindHost = "0.0.0.0";
            }
            if (messageStore == null || messageStore.isBlank()) {
                messageStore = "in-memory";
            }
        }

        /// Returns an all-defaults `Engine` instance.
        ///
        /// @return a new `Engine` with default values
        public static Engine defaults() {
            return new Engine("0.0.0.0", "in-memory");
        }
    }

    /// T-0121 — Market-data role configuration. When `enabled=true`, the Artio
    /// engine binds its acceptor to `port` and a `FixLibrary` is brought up to
    /// acquire incoming sessions. Defaults to `false` so adding the library
    /// bean infrastructure doesn't change venue boot behaviour until the MD
    /// migration is feature-complete.
    ///
    /// @param enabled            true to bind the Artio engine to the MD port
    ///                           and start the FixLibrary
    /// @param port               TCP port for the MD FIX acceptor (mirrors
    ///                           the legacy `market.market-data.port`)
    /// @param libraryPollIdleMs  idle-strategy park duration on the library
    ///                           poll thread; 1 ms is reasonable for dev
    /// @param inboundLibraryStream  Aeron stream ID the MD engine and its
    ///                           `FixLibrary` use for library → engine traffic
    ///                           (Artio default 1)
    /// @param outboundLibraryStream Aeron stream ID for engine → library
    ///                           traffic (Artio default 2)
    ///
    /// T-0199: every Artio engine sharing one MediaDriver must use disjoint
    /// library streams — an engine hears every library on its streams, so two
    /// MD engines on 1/2 (the Topology C primary and relay in one test JVM)
    /// both execute a library's `initiate` and log the same CompID on twice.
    public record MarketData(
            boolean enabled,
            int port,
            int libraryPollIdleMs,
            int inboundLibraryStream,
            int outboundLibraryStream) {

        private static final int DEFAULT_INBOUND_LIBRARY_STREAM = 1;
        private static final int DEFAULT_OUTBOUND_LIBRARY_STREAM = 2;

        /// Canonical constructor — applies market-data defaults for unset values.
        @ConstructorBinding
        public MarketData {
            if (port <= 0) {
                port = 9877;
            }
            if (libraryPollIdleMs < 0) {
                libraryPollIdleMs = 0;
            }
            if (inboundLibraryStream <= 0) {
                inboundLibraryStream = DEFAULT_INBOUND_LIBRARY_STREAM;
            }
            if (outboundLibraryStream <= 0) {
                outboundLibraryStream = DEFAULT_OUTBOUND_LIBRARY_STREAM;
            }
            // libraryPollIdleMs == 0 selects busy-spin (no parkNanos between
            // polls) — the low-latency default. Operators can set a positive
            // value to trade latency for CPU under low-volume conditions.
        }

        /// Returns an all-defaults `MarketData` instance (off).
        ///
        /// @return a new `MarketData` with default values
        public static MarketData defaults() {
            return new MarketData(false, 9877, 0, DEFAULT_INBOUND_LIBRARY_STREAM,
                    DEFAULT_OUTBOUND_LIBRARY_STREAM);
        }
    }

    /// T-0129 — Session-layer role configuration (Order Entry, Admin,
    /// Drop Copy, RFQ). When `enabled=true`, the Artio path supplies
    /// per-role engines + libraries and the sibling
    /// [com.soliscode.market.session.ArtioMarketAcceptor]
    /// becomes the active acceptor in lieu of the QFJ
    /// `MarketAcceptor`. Defaults off so the QFJ acceptor remains live
    /// until slice 4 of T-0129 atomically flips the wire.
    ///
    /// Each role binds to its own port through a separate FixEngine —
    /// Artio binds one engine to one port (empirical finding from
    /// T-0121).
    ///
    /// T-0304: the RFQ port (`rfq-port`) is retired (ADR 047): RFQ runs on the order-entry port.
    ///
    /// @param enabled              true to bring up the session-layer
    ///                             Artio infrastructure
    /// @param orderEntryPort       TCP port for the OE acceptor
    /// @param adminPort            TCP port for the Admin acceptor
    /// @param dropCopyPort         TCP port for the Drop Copy acceptor
    /// @param libraryPollIdleMs    idle-strategy park duration on the
    ///                             library poll threads; 0 selects
    ///                             busy-spin
    public record Session(
            boolean enabled,
            int orderEntryPort,
            int adminPort,
            int dropCopyPort,
            int libraryPollIdleMs) {

        /// Canonical constructor — applies session-layer defaults for unset ports.
        @ConstructorBinding
        public Session {
            if (orderEntryPort <= 0) {
                orderEntryPort = 9876;
            }
            if (adminPort <= 0) {
                adminPort = 9878;
            }
            if (dropCopyPort <= 0) {
                dropCopyPort = 9879;
            }
            if (libraryPollIdleMs < 0) {
                libraryPollIdleMs = 0;
            }
        }

        /// Returns an all-defaults `Session` instance (off).
        ///
        /// @return a new `Session` with default values
        public static Session defaults() {
            return new Session(false, 9876, 9878, 9879, 0);
        }
    }
}
