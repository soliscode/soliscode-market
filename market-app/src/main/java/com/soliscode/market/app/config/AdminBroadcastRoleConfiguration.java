package com.soliscode.market.app.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;

/// Role-gated `AdminBroadcastChannel` bean for ROLE_DRIVEN (T-0091 Phase C-4).
///
/// **Activation**: only when `market.topology=ROLE_DRIVEN` AND one of the
/// admin-broadcast roles is active. Mutually exclusive with the legacy
/// `ConfigBroadcastConfiguration` which gates on `market.admin.broadcast.mode`
/// — in ROLE_DRIVEN mode the orchestrator's `ManifestHostResolver` (C-6)
/// passes the per-role channel config via different property names, and this
/// configuration derives the writer-vs-reader role from the active profile.
///
/// **Three-cell matrix** (mirrors the matching-channel pattern from
/// Phase B-3 — see `role-profile-decomposition.md` §"Cross-process transport
/// modes"):
///
/// | `market.admin.broadcast-channel.type` | Behaviour |
/// |---|---|
/// | `CHRONICLE` (Phase C-4) | File-mediated `AdminBroadcastChannel` rooted at `chronicle-path`. Same
///   on-disk queue is opened by `admin-active` (writer) and every consumer role (reader). |
/// | `AERON` (T-0092 scope) | Currently unimplemented — throws at config time. Aeron MDC variant
///   for Topology C+ cross-host. |
/// | `IN_PROCESS` | Unsupported in ROLE_DRIVEN — multiple JVMs cannot share an in-process queue.
///   Throws. |
///
/// **Mode** (writer vs reader) is derived from the active role profile:
///
///   - `admin-active` → writer (`tailFromStart=false`); produces commands.
///   - any other role → reader (`tailFromStart=true`); replays prior records
///     at cold start so a restart doesn't drop applied state.
@Configuration
@Profile({
    "admin-active", "admin-standby",
    "session-active",
    "matching-primary", "matching-standby",
    "market-data-primary", "market-data-standby",
    "audit",
    "rfq-active", "rfq-standby"
})
@ConditionalOnProperty(name = "market.topology", havingValue = "ROLE_DRIVEN")
public class AdminBroadcastRoleConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AdminBroadcastRoleConfiguration.class);

    private final String channelType;
    private final String chroniclePath;

    /// Creates the configuration, capturing the broadcast-channel settings.
    ///
    /// @param channelTypeArg   broadcast-channel type (`CHRONICLE` or `AERON`)
    /// @param chroniclePathArg Chronicle Queue path (required for `CHRONICLE`)
    public AdminBroadcastRoleConfiguration(
            final @Value("${market.admin.broadcast-channel.type:CHRONICLE}") String channelTypeArg,
            final @Value("${market.admin.broadcast-channel.chronicle-path:}") String chroniclePathArg) {
        this.channelType = channelTypeArg;
        this.chroniclePath = chroniclePathArg;
    }

    /// Cross-process admin broadcast channel for ROLE_DRIVEN topologies. The
    /// `admin-active` profile gets a writer (PRIMARY); every other role JVM
    /// gets a tailer. Only the `CHRONICLE` channel type is supported here.
    ///
    /// @param env the Spring environment, used to detect the active role profile
    /// @return the configured admin broadcast channel
    @Bean(destroyMethod = "close")
    public AdminBroadcastChannel adminBroadcastChannel(final Environment env) {
        boolean isWriter = env.acceptsProfiles(Profiles.of("admin-active"));
        String mode = isWriter ? "PRIMARY" : "TAILER";

        if ("CHRONICLE".equalsIgnoreCase(channelType)) {
            if (chroniclePath == null || chroniclePath.isBlank()) {
                throw new IllegalStateException(
                    "market.admin.broadcast-channel.type=CHRONICLE requires "
                    + "market.admin.broadcast-channel.chronicle-path to be set");
            }
            log.info("AdminBroadcastChannel mode={} type=CHRONICLE path={}", mode, chroniclePath);
            return new AdminBroadcastChannel(chroniclePath, /*tailFromStart=*/!isWriter);
        }

        if ("AERON".equalsIgnoreCase(channelType)) {
            throw new IllegalStateException(
                "market.admin.broadcast-channel.type=AERON is not yet implemented — "
                + "T-0092 scope (cross-host Topology C+).");
        }

        if ("IN_PROCESS".equalsIgnoreCase(channelType)) {
            throw new IllegalStateException(
                "market.admin.broadcast-channel.type=IN_PROCESS makes no sense in "
                + "ROLE_DRIVEN mode — multiple JVMs cannot share an in-process queue. "
                + "Use CHRONICLE for Topology B, AERON for Topology C+, or run "
                + "single-JVM mode (market.topology=SINGLE_PROCESS/MULTI_PROCESS_LOCAL).");
        }

        throw new IllegalStateException(
            "Unknown market.admin.broadcast-channel.type='" + channelType
            + "'; expected CHRONICLE or AERON.");
    }

    /// Session-side market-state consumer (T-0091 Phase C-5). Polls the
    /// admin broadcast channel and dispatches `MARKET_STATE_OPEN` /
    /// `MARKET_STATE_CLOSE` to `MarketStateManager`. Gated on the
    /// `session-active` profile so admin/matching/market-data role JVMs
    /// don't spawn a redundant tailer.
    ///
    /// `@Profile("session-active")` on the bean method overrides this
    /// configuration class's broader profile list — Spring picks the
    /// narrower one.
    /// @param channel             the admin broadcast channel to poll
    /// @param marketStateManager  the manager to dispatch market-state changes to
    /// @return the session-side market-state consumer
    @Bean(initMethod = "start", destroyMethod = "stop")
    @Profile("session-active")
    public MarketStateAdminBroadcastConsumer marketStateAdminBroadcastConsumer(
            final AdminBroadcastChannel channel,
            final MarketStateManager marketStateManager) {
        return new MarketStateAdminBroadcastConsumer(channel, marketStateManager);
    }
}
