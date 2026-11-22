/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/// `market.md-sbe.*` configuration tree for the F-037 SBE market-data feed.
///
/// Mirrors the [`MdFixProperties`][MdFixProperties] shape — top-level record,
/// nested records for each property block, `@ConstructorBinding` on every
/// compact constructor that has a sibling convenience constructor (per
/// `feedback_record_constructor_binding.md`).
///
/// Separate top-level bean from `MarketProperties`: SBE-related config lives
/// under its own `market.md-sbe.*` namespace so the F-026 `market.market-data.*`
/// and F-005 `market.sessions.*` namespaces stay untouched.
///
/// @param enabled       master switch for the SBE market-data feed subsystem
/// @param defaultPlugin in-tree default-plugin configuration block
/// @param controlPlane  control-plane selection and configuration
@ConfigurationProperties(prefix = "market.md-sbe")
public record MdSbeProperties(
        boolean enabled,
        DefaultPlugin defaultPlugin,
        ControlPlane controlPlane) {

    /// Canonical constructor — applies nested-block defaults for null values.
    @ConstructorBinding
    public MdSbeProperties {
        if (defaultPlugin == null) {
            defaultPlugin = DefaultPlugin.defaults();
        }
        if (controlPlane == null) {
            controlPlane = ControlPlane.defaults();
        }
    }

    /// Convenience constructor producing an all-defaults instance (subsystem off).
    public MdSbeProperties() {
        this(false, DefaultPlugin.defaults(), ControlPlane.defaults());
    }

    /// In-tree default-plugin block. The flat fields below mirror what
    /// `MdSbeConfiguration` previously bound via individual `@Value`
    /// annotations on `market.md-sbe.default-plugin.*`.
    ///
    /// @param enabled        master switch for the in-tree `SbeDefaultPlugin`
    ///                       bean. Deployments shipping a third-party default
    ///                       plugin set this `false` and rely on `ServiceLoader`.
    /// @param channels       Aeron channel URIs and stream IDs (live A/B + snapshot)
    /// @param encode         encode buffer sizing
    /// @param retransmission live-channel retransmission ring buffer sizing
    /// @param snapshot       periodic snapshot refresh config and its own
    ///                       retransmission ring
    public record DefaultPlugin(
            boolean enabled,
            Channels channels,
            Encode encode,
            Retransmission retransmission,
            Snapshot snapshot) {

        /// Canonical constructor — applies default-plugin defaults for null blocks.
        @ConstructorBinding
        public DefaultPlugin {
            if (channels == null) {
                channels = Channels.defaults();
            }
            if (encode == null) {
                encode = Encode.defaults();
            }
            if (retransmission == null) {
                retransmission = Retransmission.defaults();
            }
            if (snapshot == null) {
                snapshot = Snapshot.defaults();
            }
        }

        /// Convenience constructor producing an all-defaults instance (enabled).
        public DefaultPlugin() {
            this(true, Channels.defaults(), Encode.defaults(),
                    Retransmission.defaults(), Snapshot.defaults());
        }

        /// Returns an all-defaults `DefaultPlugin` instance.
        ///
        /// @return a new `DefaultPlugin` with default values
        public static DefaultPlugin defaults() {
            return new DefaultPlugin();
        }

        /// Aeron channel URIs + stream IDs. Empty-string URIs disable the
        /// corresponding bean (`live-b`, `snapshot`).
        ///
        /// @param liveA            live-A channel URI
        /// @param liveAStreamId    live-A Aeron stream id
        /// @param liveB            live-B channel URI, or empty to disable
        /// @param liveBStreamId    live-B Aeron stream id
        /// @param snapshot         snapshot channel URI, or empty to disable
        /// @param snapshotStreamId snapshot Aeron stream id
        public record Channels(
                String liveA,
                int liveAStreamId,
                String liveB,
                int liveBStreamId,
                String snapshot,
                int snapshotStreamId) {

            /// Canonical constructor — applies channel/stream-id defaults.
            @ConstructorBinding
            public Channels {
                if (liveA == null || liveA.isEmpty()) {
                    liveA = "aeron:udp?endpoint=239.10.0.1:14001";
                }
                if (liveB == null) {
                    liveB = "";
                }
                if (snapshot == null) {
                    snapshot = "";
                }
                if (liveAStreamId == 0) {
                    liveAStreamId = 1;
                }
                if (liveBStreamId == 0) {
                    liveBStreamId = 2;
                }
                if (snapshotStreamId == 0) {
                    snapshotStreamId = 3;
                }
            }

            /// Convenience constructor producing an all-defaults instance.
            public Channels() {
                this("aeron:udp?endpoint=239.10.0.1:14001", 1, "", 2, "", 3);
            }

            /// Returns an all-defaults `Channels` instance.
            ///
            /// @return a new `Channels` with default values
            public static Channels defaults() {
                return new Channels();
            }
        }

        /// Encode buffer sizing for the SBE encoder.
        ///
        /// @param bufferBytes encode buffer size in bytes
        public record Encode(int bufferBytes) {
            /// Canonical constructor — applies the default buffer size when unset.
            @ConstructorBinding
            public Encode {
                if (bufferBytes <= 0) {
                    bufferBytes = 8192;
                }
            }

            /// Convenience constructor producing an all-defaults instance.
            public Encode() {
                this(8192);
            }

            /// Returns an all-defaults `Encode` instance.
            ///
            /// @return a new `Encode` with default values
            public static Encode defaults() {
                return new Encode();
            }
        }

        /// Retransmission ring buffer sizing. `bufferEvents <= 0` disables the
        /// retransmission store bean entirely.
        ///
        /// @param bufferEvents number of events retained in the ring, or
        ///                     `<= 0` to disable the retransmission store
        /// @param arenaBytes   backing arena size in bytes
        public record Retransmission(int bufferEvents, int arenaBytes) {
            /// Canonical constructor — zero values are preserved to allow
            /// "disable" semantics.
            @ConstructorBinding
            public Retransmission { /* zero values left as-is to allow "disable" semantics */ }

            /// Convenience constructor producing an all-defaults instance.
            public Retransmission() {
                this(100_000, 0);
            }

            /// Returns an all-defaults `Retransmission` instance.
            ///
            /// @return a new `Retransmission` with default values
            public static Retransmission defaults() {
                return new Retransmission();
            }
        }

        /// Periodic snapshot refresh + its own retransmission ring sizing.
        ///
        /// @param refreshIntervalSeconds seconds between periodic snapshot refreshes
        /// @param retransmission         retransmission ring sizing for the snapshot channel
        public record Snapshot(int refreshIntervalSeconds, Retransmission retransmission) {
            /// Canonical constructor — applies snapshot defaults for unset values.
            @ConstructorBinding
            public Snapshot {
                if (refreshIntervalSeconds <= 0) {
                    refreshIntervalSeconds = 30;
                }
                if (retransmission == null) {
                    retransmission = new Retransmission(10_000, 0);
                }
            }

            /// Convenience constructor producing an all-defaults instance.
            public Snapshot() {
                this(30, new Retransmission(10_000, 0));
            }

            /// Returns an all-defaults `Snapshot` instance.
            ///
            /// @return a new `Snapshot` with default values
            public static Snapshot defaults() {
                return new Snapshot();
            }
        }
    }

    /// Control-plane selection. Default `FIX` selects the in-tree
    /// `FixControlPlane`. Forward-looking: a future REST-based control plane
    /// (T-0100 Phase 3) would set this to `REST`.
    ///
    /// @param type selector: `FIX`, `REST` (Phase 3), or `NONE` (control plane
    ///             disabled — bean not registered)
    /// @param fix FIX-acceptor configuration (T-0101). Only consulted when
    ///            `type=FIX`.
    public record ControlPlane(String type, Fix fix) {
        /// Canonical constructor — applies control-plane defaults for unset values.
        @ConstructorBinding
        public ControlPlane {
            if (type == null || type.isEmpty()) {
                type = "FIX";
            }
            if (fix == null) {
                fix = Fix.defaults();
            }
        }

        /// Convenience constructor producing an all-defaults instance (FIX).
        public ControlPlane() {
            this("FIX", Fix.defaults());
        }

        /// Returns an all-defaults `ControlPlane` instance.
        ///
        /// @return a new `ControlPlane` with default values
        public static ControlPlane defaults() {
            return new ControlPlane();
        }

        /// FIX-acceptor settings for the in-tree
        /// `MdSbeFixControlPlaneAcceptor` (T-0101).
        ///
        /// @param port TCP listen port for the SBE control-plane FIX
        ///             acceptor. Default 9580 per
        ///             `docs/system-design/features/037-sbe-market-data-feed/design.md §9`.
        /// @param retransmissionPort venue-wide retransmission TCP port
        ///                            advertised in subscribe-accept
        ///                            replies via custom tag 10004. Zero
        ///                            means "not advertised" and the tag
        ///                            is omitted from the reply.
        /// @param sessions configured FIX session pairs the acceptor
        ///                 expects (one entry per anticipated client
        ///                 CompID + venue acceptor CompID pair)
        public record Fix(int port, int retransmissionPort, List<Session> sessions) {
            /// Canonical constructor — applies FIX-acceptor defaults for unset values.
            @ConstructorBinding
            public Fix {
                if (port <= 0) {
                    port = 9580;
                }
                if (sessions == null) {
                    sessions = List.of();
                }
            }

            /// Convenience constructor producing an all-defaults instance.
            public Fix() {
                this(9580, 0, List.of());
            }

            /// Returns an all-defaults `Fix` instance.
            ///
            /// @return a new `Fix` with default values
            public static Fix defaults() {
                return new Fix();
            }
        }

        /// A configured FIX session pair for the SBE control-plane acceptor.
        ///
        /// @param senderCompId the venue (acceptor) CompID
        /// @param targetCompId the client CompID
        public record Session(String senderCompId, String targetCompId) {
            /// Canonical constructor — coerces null CompIDs to empty strings.
            @ConstructorBinding
            public Session {
                if (senderCompId == null) {
                    senderCompId = "";
                }
                if (targetCompId == null) {
                    targetCompId = "";
                }
            }
        }
    }
}
