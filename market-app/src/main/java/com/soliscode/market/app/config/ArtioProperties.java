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
@ConfigurationProperties(prefix = "market.artio")
public record ArtioProperties(
        boolean enabled,
        boolean externalDriver,
        String aeronDirectory,
        String mediaDriverThreadingMode,
        Engine engine,
        MarketData marketData) {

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
    }

    /// Convenience constructor producing an all-defaults instance. `enabled=false`
    /// by default so adding the infrastructure jars doesn't change the venue's
    /// boot behaviour until an operator opts in via `application.yml`.
    public ArtioProperties() {
        this(false, false, "", "DEDICATED", Engine.defaults(), MarketData.defaults());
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
    public record MarketData(
            boolean enabled,
            int port,
            int libraryPollIdleMs) {

        @ConstructorBinding
        public MarketData {
            if (port <= 0) {
                port = 9877;
            }
            if (libraryPollIdleMs < 0) {
                libraryPollIdleMs = 0;
            }
            // libraryPollIdleMs == 0 selects busy-spin (no parkNanos between
            // polls) — the low-latency default. Operators can set a positive
            // value to trade latency for CPU under low-volume conditions.
        }

        /// Returns an all-defaults `MarketData` instance (off).
        public static MarketData defaults() {
            return new MarketData(false, 9877, 0);
        }
    }
}
