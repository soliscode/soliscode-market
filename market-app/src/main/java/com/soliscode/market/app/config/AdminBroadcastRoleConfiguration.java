/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;

import io.aeron.driver.MediaDriver;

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
/// | `AERON` (T-0092) | Over Aeron, across hosts (Topology C+): `AdminBroadcastChannel.aeronWriter` /
///   `aeronReader`, settings under `market.admin.broadcast-channel.aeron` (below). Every reader still
///   gets the writer's whole history, once, in order. |
/// | `IN_PROCESS` | Unsupported in ROLE_DRIVEN — multiple JVMs cannot share an in-process queue.
///   Throws. |
///
/// **Mode** (writer vs reader) is derived from the active role profile:
///
///   - `admin-active` → writer (`tailFromStart=false`); produces commands.
///   - any other role → reader (`tailFromStart=true`); replays prior records
///     at cold start so a restart doesn't drop applied state.
///
/// **`AERON` settings** (`market.admin.broadcast-channel.aeron.*`): `broadcast-channel` (required; the
/// writer's publication, `aeron:udp?control-mode=manual`, and each reader's own endpoint),
/// `broadcast-destinations` (the writer's: every reader's endpoint), `broadcast-stream-id` (4001),
/// `request-channel` (required; the writer's replay-request endpoint), `request-stream-id` (4002),
/// `send-timeout-ms` (2000), `directory` (the media driver; the embedded one by default). The
/// orchestrator's `ManifestHostResolver` sets them.
@Configuration
@Profile({
    "admin-active", "admin-standby",
    "session-active",
    "matching-primary", "matching-standby",
    "market-data-primary", "market-data-standby",
    "audit",
    "rfq-active", "rfq-standby",
    "drop-copy"
})
@ConditionalOnProperty(name = "market.topology", havingValue = "ROLE_DRIVEN")
public class AdminBroadcastRoleConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(AdminBroadcastRoleConfiguration.class);

    private static final String AERON = "market.admin.broadcast-channel.aeron.";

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

    /// T-0092 — the admin broadcast's Aeron client, in `AERON` mode only.
    ///
    /// @param env the venue's configuration
    /// @param mediaDriver the process's embedded media driver
    /// @param guard stops the process in an orderly way if the client terminates
    /// @return the connected client
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "market.admin.broadcast-channel.type", havingValue = "AERON")
    public VenueAeronClient adminBroadcastAeron(final Environment env,
            final ObjectProvider<MediaDriver> mediaDriver, final ObjectProvider<AeronClientTerminationGuard> guard) {
        return VenueAeronClient.connect(env.getProperty(AERON + "directory", ""), mediaDriver.getIfAvailable(),
                guard.getIfAvailable(), "admin-broadcast", AERON + "directory");
    }

    /// Cross-process admin broadcast channel for ROLE_DRIVEN topologies. The
    /// `admin-active` profile gets a writer (PRIMARY); every other role JVM
    /// gets a reader. `CHRONICLE` and (T-0092) `AERON` channel types.
    ///
    /// @param env the Spring environment, used to detect the active role profile
    /// @param aeron the Aeron client, in AERON mode
    /// @return the configured admin broadcast channel
    @Bean(destroyMethod = "close")
    public AdminBroadcastChannel adminBroadcastChannel(final Environment env,
            final ObjectProvider<VenueAeronClient> aeron) {
        boolean isWriter = env.acceptsProfiles(Profiles.of("admin-active"));
        String mode = isWriter ? "PRIMARY" : "TAILER";

        if ("CHRONICLE".equalsIgnoreCase(channelType)) {
            if (chroniclePath == null || chroniclePath.isBlank()) {
                throw new IllegalStateException(
                    "market.admin.broadcast-channel.type=CHRONICLE requires "
                    + "market.admin.broadcast-channel.chronicle-path to be set");
            }
            LOG.info("AdminBroadcastChannel mode={} type=CHRONICLE path={}", mode, chroniclePath);
            return new AdminBroadcastChannel(chroniclePath, /*tailFromStart=*/!isWriter);
        }

        if ("AERON".equalsIgnoreCase(channelType)) {
            String broadcast = required(env, "broadcast-channel");
            int broadcastStream = env.getProperty(AERON + "broadcast-stream-id", Integer.class, 4001);
            String requests = required(env, "request-channel");
            int requestStream = env.getProperty(AERON + "request-stream-id", Integer.class, 4002);
            LOG.info("AdminBroadcastChannel mode={} type=AERON broadcast={} requests={}", mode, broadcast, requests);
            return isWriter
                    ? AdminBroadcastChannel.aeronWriter(aeron.getObject().aeron(), broadcast, broadcastStream,
                            List.of(env.getProperty(AERON + "broadcast-destinations", String[].class, new String[0])),
                            requests, requestStream, env.getProperty(AERON + "send-timeout-ms", Long.class, 2000L))
                    : AdminBroadcastChannel.aeronReader(aeron.getObject().aeron(), broadcast, broadcastStream,
                            requests, requestStream);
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

    private static String required(final Environment env, final String key) {
        String value = env.getProperty(AERON + key, "");
        if (value.isBlank()) {
            throw new IllegalStateException("market.admin.broadcast-channel.type=AERON requires " + AERON + key);
        }
        return value;
    }
}
