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
@ConfigurationProperties(prefix = "market.md-sbe")
public record MdSbeProperties(
        boolean enabled,
        DefaultPlugin defaultPlugin,
        ControlPlane controlPlane) {

    @ConstructorBinding
    public MdSbeProperties {
        if (defaultPlugin == null) {
            defaultPlugin = DefaultPlugin.defaults();
        }
        if (controlPlane == null) {
            controlPlane = ControlPlane.defaults();
        }
    }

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

        public DefaultPlugin() {
            this(true, Channels.defaults(), Encode.defaults(),
                    Retransmission.defaults(), Snapshot.defaults());
        }

        public static DefaultPlugin defaults() {
            return new DefaultPlugin();
        }

        /// Aeron channel URIs + stream IDs. Empty-string URIs disable the
        /// corresponding bean (`live-b`, `snapshot`).
        public record Channels(
                String liveA,
                int liveAStreamId,
                String liveB,
                int liveBStreamId,
                String snapshot,
                int snapshotStreamId) {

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

            public Channels() {
                this("aeron:udp?endpoint=239.10.0.1:14001", 1, "", 2, "", 3);
            }

            public static Channels defaults() {
                return new Channels();
            }
        }

        public record Encode(int bufferBytes) {
            @ConstructorBinding
            public Encode {
                if (bufferBytes <= 0) {
                    bufferBytes = 8192;
                }
            }

            public Encode() {
                this(8192);
            }

            public static Encode defaults() {
                return new Encode();
            }
        }

        /// Retransmission ring buffer sizing. `bufferEvents <= 0` disables the
        /// retransmission store bean entirely.
        public record Retransmission(int bufferEvents, int arenaBytes) {
            @ConstructorBinding
            public Retransmission { /* zero values left as-is to allow "disable" semantics */ }

            public Retransmission() {
                this(100_000, 0);
            }

            public static Retransmission defaults() {
                return new Retransmission();
            }
        }

        /// Periodic snapshot refresh + its own retransmission ring sizing.
        public record Snapshot(int refreshIntervalSeconds, Retransmission retransmission) {
            @ConstructorBinding
            public Snapshot {
                if (refreshIntervalSeconds <= 0) {
                    refreshIntervalSeconds = 30;
                }
                if (retransmission == null) {
                    retransmission = new Retransmission(10_000, 0);
                }
            }

            public Snapshot() {
                this(30, new Retransmission(10_000, 0));
            }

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
        @ConstructorBinding
        public ControlPlane {
            if (type == null || type.isEmpty()) {
                type = "FIX";
            }
            if (fix == null) {
                fix = Fix.defaults();
            }
        }

        public ControlPlane() {
            this("FIX", Fix.defaults());
        }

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
            @ConstructorBinding
            public Fix {
                if (port <= 0) {
                    port = 9580;
                }
                if (sessions == null) {
                    sessions = List.of();
                }
            }

            public Fix() {
                this(9580, 0, List.of());
            }

            public static Fix defaults() {
                return new Fix();
            }
        }

        /// A configured FIX session pair for the SBE control-plane acceptor.
        ///
        /// @param senderCompId the venue (acceptor) CompID
        /// @param targetCompId the client CompID
        public record Session(String senderCompId, String targetCompId) {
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
