package com.soliscode.market.app.config;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/// `market.admin.*` admin interface settings (T-0145 — formerly the
/// `MarketProperties.Admin` nested record).
///
/// @param enabled whether admin is enabled
/// @param fix FIX admin session settings
/// @param rest REST admin settings
/// @param transport admin transport settings
/// @param commandRateLimit max admin commands per second
/// @param broadcast admin broadcast log config (Feature 031 Phase 2;
///                  null disables cross-process propagation)
@ConfigurationProperties(prefix = "market.admin")
public record AdminProperties(
        boolean enabled,
        AdminFix fix,
        AdminRest rest,
        AdminTransportConfig transport,
        int commandRateLimit,
        @Nullable AdminBroadcast broadcast
) {
    /// Canonical constructor — Spring Boot's `@ConstructorBinding` is
    /// required because the record declares an additional convenience
    /// constructor. Without this annotation Spring's record binding is
    /// ambiguous and silently produces a `null` value.
    @ConstructorBinding
    public AdminProperties {
    }

    /// Legacy five-arg constructor — broadcast defaults to null
    /// (disabled), matching pre-Phase-2 behavior.
    ///
    /// @param enabledArg          true to enable the admin subsystem
    /// @param fixArg              admin FIX session settings
    /// @param restArg             admin REST API settings
    /// @param transportArg        admin transport settings
    /// @param commandRateLimitArg per-session admin command rate limit
    public AdminProperties(final boolean enabledArg, final AdminFix fixArg,
                           final AdminRest restArg,
                           final AdminTransportConfig transportArg,
                           final int commandRateLimitArg) {
        this(enabledArg, fixArg, restArg, transportArg, commandRateLimitArg, null);
    }

    /// Admin broadcast log settings. Drives cross-process propagation
    /// of typed config mutations in Topology B/C. Each process opens
    /// the queue at `logPath`; the primary writes, every other
    /// process tails.
    ///
    /// @param logPath       Chronicle Queue directory path (required)
    /// @param mode          `PRIMARY` = write-only (primary process);
    ///                      `TAILER` = read-only (relay/standby);
    ///                      `DISABLED` = no wiring
    /// @param parkNanosOnIdle tailer park-between-polls duration
    public record AdminBroadcast(
            String logPath,
            BroadcastMode mode,
            long parkNanosOnIdle
    ) {}

    /// Discriminator for how a process interacts with the admin
    /// broadcast log.
    public enum BroadcastMode {
        /// Writer only — the primary process in Topology B/C.
        PRIMARY,
        /// Reader only — relay/standby processes.
        TAILER,
        /// No wiring — Topology A, or explicitly disabled.
        DISABLED
    }

    /// Admin FIX session settings.
    ///
    /// @param port admin FIX port
    /// @param authorizedCompIds authorized CompIDs
    public record AdminFix(
            int port,
            List<String> authorizedCompIds
    ) {}

    /// Admin REST API settings.
    ///
    /// @param port REST port
    /// @param bindAddress bind address
    /// @param credentialsPath credentials file path
    /// @param maxAuthFailures max auth failures
    /// @param authLockoutSeconds lockout duration
    /// @param apiKey API key for authentication
    /// @param principalName audit name recorded on mutations made via
    ///                      this API key (default `rest-admin` when unset).
    ///                      Feature 031 Phase 2
    /// @param roles         role strings granted to the API-key principal.
    ///                      Entries are compared against
    ///                      `ConfigKey.requiredRole` at mutation time.
    ///                      Use `VENUE_OPERATOR` for a permissive default,
    ///                      or an empty list to refuse every typed config
    ///                      change. Feature 031 Phase 2
    public record AdminRest(
            int port,
            String bindAddress,
            String credentialsPath,
            int maxAuthFailures,
            int authLockoutSeconds,
            String apiKey,
            String principalName,
            List<String> roles
    ) {
        /// Canonical constructor — Spring Boot's `@ConstructorBinding`
        /// is required because the record declares an additional
        /// convenience constructor.
        @ConstructorBinding
        public AdminRest {
        }

        /// Legacy 6-arg constructor — principals/roles default to a
        /// VENUE_OPERATOR service identity for backwards-compat with
        /// pre-Phase-2 deployments that pre-date the role model.
        ///
        /// @param portArg               REST port
        /// @param bindAddressArg        bind address
        /// @param credentialsPathArg    credentials file path
        /// @param maxAuthFailuresArg    max auth failures before lockout
        /// @param authLockoutSecondsArg lockout duration in seconds
        /// @param apiKeyArg             API key for authentication
        public AdminRest(final int portArg, final String bindAddressArg,
                         final String credentialsPathArg, final int maxAuthFailuresArg,
                         final int authLockoutSecondsArg, final String apiKeyArg) {
            this(portArg, bindAddressArg, credentialsPathArg, maxAuthFailuresArg,
                    authLockoutSecondsArg, apiKeyArg,
                    "rest-admin",
                    List.of("VENUE_OPERATOR"));
        }
    }

    /// Admin transport settings for inter-process communication.
    ///
    /// @param type transport type
    /// @param timeoutMs request timeout
    /// @param sessionHost session layer host
    /// @param sessionPort session layer port
    /// @param sequencerHost sequencer host
    /// @param sequencerPort sequencer port
    /// @param matchingHost matching engine host
    /// @param matchingPort matching engine port
    /// @param marketDataHost market data host
    /// @param marketDataPort market data port
    /// @param tls TLS settings
    public record AdminTransportConfig(
            String type,
            int timeoutMs,
            String sessionHost,
            int sessionPort,
            String sequencerHost,
            int sequencerPort,
            String matchingHost,
            int matchingPort,
            String marketDataHost,
            int marketDataPort,
            AdminTransportTls tls
    ) {
        /// Admin transport TLS settings.
        ///
        /// @param enabled whether TLS is enabled
        public record AdminTransportTls(
                boolean enabled
        ) {}
    }
}
