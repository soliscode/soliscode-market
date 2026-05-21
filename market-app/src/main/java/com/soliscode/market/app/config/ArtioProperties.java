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
        Engine engine) {

    /// Canonical constructor — `@ConstructorBinding` selects this constructor.
    @ConstructorBinding
    public ArtioProperties {
        if (aeronDirectory == null || aeronDirectory.isBlank()) {
            // Empty string ⇒ Aeron uses its default temp-directory selection.
            aeronDirectory = "";
        }
        if (mediaDriverThreadingMode == null || mediaDriverThreadingMode.isBlank()) {
            mediaDriverThreadingMode = "SHARED";
        }
        if (engine == null) {
            engine = Engine.defaults();
        }
    }

    /// Convenience constructor producing an all-defaults instance. `enabled=false`
    /// by default so adding the infrastructure jars doesn't change the venue's
    /// boot behaviour until an operator opts in via `application.yml`.
    public ArtioProperties() {
        this(false, false, "", "SHARED", Engine.defaults());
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
}
