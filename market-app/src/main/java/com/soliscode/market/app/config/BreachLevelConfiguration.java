/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.session.AdminCommandHandler;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.BreachDecider;
import com.soliscode.market.session.BreachLevelLists;
import com.soliscode.market.session.BreachReleases;
import com.soliscode.market.session.BreachTotals;
import com.soliscode.market.session.FirmOpenOrderTracker;
import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.LimitResolver;
import com.soliscode.market.session.RestingOrderCounts;
import com.soliscode.market.session.SessionRegistry;

import io.micrometer.core.instrument.MeterRegistry;

/// T-0587 (ADR 059, section 2) — the breach levels' decider in a session process.
///
/// - **On a matching cluster** gateway 1 decides (producer id 1, as for the end of day, ADR 057; a
///   spare that takes producer 1 over decides with it), even with no level set: it takes up and can
///   release a state that the shards hold from an earlier start. It starts once the gateway has read
///   its state back, and runs on the totals thread with several gateways ([GatewayReadBackConfiguration]),
///   else on its own. Any other gateway refuses `BREACH_RELEASE` with a text that names gateway 1.
/// - **Off a cluster** the one session process decides, when a level is set (blocks start empty at
///   a restart, Rule KS-13), on a thread of its own, from its start.
@Configuration
@Profile("session-active")
public class BreachLevelConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(BreachLevelConfiguration.class);

    /// Creates the configuration.
    public BreachLevelConfiguration() {
    }

    /// The decider, where this process decides.
    ///
    /// @param environment the venue's configuration
    /// @param killSwitchRegistry the kill switches, whose store holds the shards' breach records
    /// @param firmExposure the firms' open exposure (N-2F)
    /// @param resting the resting-order counts (R-2)
    /// @param limitResolver the limits' resolver
    /// @param sessionRegistry the configured sessions (the firms to evaluate)
    /// @param matchingTransport the session-side matching transport (off a cluster)
    /// @param cluster the matching cluster's channel, where the matching channel is one
    /// @param adminHandler the session layer's admin handler, which serves `BREACH_RELEASE`
    /// @param meters where the decider's counters go
    /// @param testReset the test reset, where it is enabled: it makes the decider forget its states
    /// @param poller T-0587 review: the outbound poller, whose block sweep ends a cancelling firm's
    ///        suspended orders as the decider applies the state, off a cluster
    /// @return the decision
    @Bean(destroyMethod = "close")
    public BreachDecision breachDecision(final Environment environment, final KillSwitchRegistry killSwitchRegistry,
            final FirmOpenOrderTracker firmExposure, final RestingOrderCounts resting,
            final LimitResolver limitResolver, final SessionRegistry sessionRegistry,
            final ObjectProvider<Transport<MatchingCommand, MatchingEvent>> matchingTransport,
            final ObjectProvider<MatchingChannelCluster> cluster,
            final ObjectProvider<AdminCommandHandler> adminHandler, final ObjectProvider<MeterRegistry> meters,
            final ObjectProvider<TestResetService> testReset, final ObjectProvider<ArtioOutboundEventPoller> poller) {
        BreachLevelLists lists = BreachLevelSettings.resolve(environment);
        MatchingChannelCluster channel = cluster.getIfAvailable();
        AdminCommandHandler admin = adminHandler.getIfAvailable();
        if (channel != null && channel.settings().producerId() != 1) {
            LOG.info("Breach levels: gateway 1 decides them; this gateway {} applies what the shards report",
                    channel.settings().producerId());
            return BreachDecision.none(); // the admin handler refuses BREACH_RELEASE by default
        }
        if (channel == null && lists.isOff()) {
            adminHandler.ifAvailable(handler -> handler.setBreachReleases((firm, limit) -> new BreachReleases.Outcome(
                    true, "no breach levels are set (" + BreachLevelSettings.PREFIX + "): nothing to release")));
            return BreachDecision.none();
        }
        BreachTotals totals = new BreachTotals(firmExposure, resting, limitResolver);
        BreachDecider decider = channel != null
                ? new BreachDecider(lists, killSwitchRegistry.logBlocks(), channel.shardTransports().size(),
                        BreachDecision.perShard(channel.shardTransports()), false, totals,
                        BreachDecision.firms(sessionRegistry, lists.firmsWithOwnLists()), System::nanoTime,
                        BreachDecider.DEFAULT_RESEND_NANOS)
                : new BreachDecider(lists, killSwitchRegistry.logBlocks(), 1,
                        BreachDecision.single(matchingTransport.getObject()), true, totals,
                        BreachDecision.firms(sessionRegistry, lists.firmsWithOwnLists()), System::nanoTime,
                        BreachDecider.DEFAULT_RESEND_NANOS);
        if (admin != null) {
            admin.setBreachReleases(decider);
        }
        meters.ifAvailable(registry -> BreachDecision.meters(registry, decider));
        testReset.ifAvailable(reset -> reset.setBreachDecisionReset(decider::reset));
        // On a cluster the read-back says when it may start; elsewhere the blocks start empty.
        BreachDecision decision = new BreachDecision(decider, totals, () -> channel == null);
        if (channel == null) {
            BreachDecision.followSuspended(decider, poller.getIfAvailable());
            decision.startOwnThread();
        }
        LOG.info("Breach levels: this process decides them ({}); lists: {}", channel == null ? "the session process"
                : "gateway 1", lists.isOff() ? "none" : lists);
        return decision;
    }
}
