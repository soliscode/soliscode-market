/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

/// T-0522 (ADR 057, section 5): the start-up checks of `market.session.gateways`, the number of
/// gateways the orchestrator gives the session and admin processes.
///
/// - It is 1 to 4093 (T-0588: 4094 is the deciding replica's producer id), and above 1 only on a
///   matching cluster.
/// - Above 1, what runs inside a gateway on the assumption that it sees every execution of the
///   venue is refused, until its own step builds it from the output: drop copy (T-0524) and
///   settlement files (T-0523).
/// - Every configured session names one of the gateways.
public final class GatewayCountCheck {

    /// The setting.
    public static final String GATEWAYS = "market.session.gateways";
    private static final int MAX_GATEWAYS = 4093;

    private GatewayCountCheck() {
    }

    /// The number of gateways, 1 when not set.
    ///
    /// @param environment the venue's configuration
    /// @return the number
    public static int gateways(final Environment environment) {
        return environment.getProperty(GATEWAYS, Integer.class, 1);
    }

    /// Adds a message to `errors` for each check that fails.
    ///
    /// @param environment the venue's configuration
    /// @param sessions the configured sessions (`market.sessions.list`)
    /// @param dropCopyEnabled whether drop copy is on
    /// @param errors where the messages go
    public static void validate(final Environment environment, final SessionsProperties sessions,
            final boolean dropCopyEnabled, final List<String> errors) {
        int gateways = gateways(environment);
        if (gateways < 1 || gateways > MAX_GATEWAYS) {
            errors.add(GATEWAYS + " is " + gateways + "; it must be from 1 to " + MAX_GATEWAYS);
            return;
        }
        if (gateways > 1) {
            // Checked in a session process: a member, a replica or a market-data process has no matching
            // channel to the cluster, and the manifest validator refuses several gateways off a cluster.
            if (environment.matchesProfiles("session-active")
                    && !"CLUSTER".equalsIgnoreCase(environment.getProperty("market.transport.matching-channel.type",
                    ""))) {
                errors.add(GATEWAYS + " is " + gateways + ": several gateways need a matching cluster "
                        + "(market.transport.matching-channel.type=CLUSTER)");
            }
            if (dropCopyEnabled) {
                errors.add("drop copy (market.drop-copy.enabled) cannot run with " + GATEWAYS + "=" + gateways
                        + " yet: it pairs a trade's legs as one gateway sees them; T-0524 builds it from the output");
            }
            FirmTotalsSettings.validate(environment, errors); // T-0584
            if (environment.containsProperty("market.eod.output-dir")) {
                errors.add("settlement files (market.eod.output-dir) cannot be written with " + GATEWAYS + "="
                        + gateways + " yet: each gateway would write a part of the day; T-0523 builds them from the "
                        + "output");
            }
        }
        Map<String, Integer> byClient = new HashMap<>();
        checkGateways(sessions.list(), "market.sessions.list", gateways, byClient, errors);
        FirmsProperties firms = Binder.get(environment).bind("market", FirmsProperties.class).orElse(null);
        if (firms != null && firms.firms() != null) {
            for (final FirmsProperties.Firm firm : firms.firms()) {
                checkGateways(firm.sessions(), "market.firms[" + firm.name() + "].sessions", gateways, byClient,
                        errors);
            }
        }
    }

    /// Each session's gateway is one of the venue's, and a client CompID has one gateway across every
    /// configured session (two sessions of one client under two acceptor CompIDs may not differ).
    private static void checkGateways(final @Nullable List<SessionsProperties.SessionConfig> configs,
            final String where, final int gateways, final Map<String, Integer> byClient, final List<String> errors) {
        if (configs == null) {
            return;
        }
        for (final SessionsProperties.SessionConfig config : configs) {
            Integer gateway = config.gateway();
            if (gateway != null && (gateway < 1 || gateway > gateways)) {
                errors.add(where + ": session " + config.targetCompId() + " names gateway " + gateway + "; the venue "
                        + "has gateways 1 to " + gateways + " (" + GATEWAYS + ")");
            }
            Integer other = byClient.putIfAbsent(config.targetCompId(), config.gatewayOrDefault());
            if (other != null && other != config.gatewayOrDefault()) {
                errors.add(where + ": client CompID " + config.targetCompId() + " is on gateways " + other + " and "
                        + config.gatewayOrDefault() + "; a client CompID has one gateway (ADR 057)");
            }
        }
    }
}
