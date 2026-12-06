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
/// - **On a matching cluster** no gateway decides (T-0588, ADR 060): the deciding replica does
///   ([BreachDeciderReplicaConfiguration]). Every gateway applies what the shards report, and queues
///   an operator's `BREACH_RELEASE` for shard 0, where the deciding replica reads it; the answer says
///   it was queued (202), or that it could not be (503).
/// - **Off a cluster** the one session process decides, when a level is set (blocks start empty at
///   a restart, Rule KS-13), on a thread of its own, from its start.
@Configuration
@Profile("session-active")
public class BreachLevelConfiguration {

    /// T-0588: the answer to a release queued for the deciding replica.
    static final String QUEUED_TEXT = "queued for shard 0; the deciding replica applies it";
    /// T-0588: the answer to a release that the gateway could not queue.
    static final String NOT_QUEUED_TEXT = "not queued: the gateway could not take it; try again";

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
        if (channel != null) {
            if (admin != null) {
                admin.setBreachReleases(queuedToShardZero(channel));
            }
            LOG.info("Breach levels: the deciding replica decides them (ADR 060); this gateway {} applies what the "
                    + "shards report, and queues operators' releases for shard 0", channel.settings().producerId());
            return BreachDecision.none();
        }
        if (lists.isOff()) {
            adminHandler.ifAvailable(handler -> handler.setBreachReleases((firm, limit) -> new BreachReleases.Outcome(
                    true, "no breach levels are set (" + BreachLevelSettings.PREFIX + "): nothing to release")));
            return BreachDecision.none();
        }
        BreachTotals totals = new BreachTotals(firmExposure, resting, limitResolver);
        BreachDecider decider = new BreachDecider(lists, killSwitchRegistry.logBlocks(), 1,
                BreachDecision.single(matchingTransport.getObject()), true, totals,
                BreachDecision.firms(sessionRegistry, lists.firmsWithOwnLists()), System::nanoTime,
                BreachDecider.DEFAULT_RESEND_NANOS);
        if (admin != null) {
            admin.setBreachReleases(decider);
        }
        meters.ifAvailable(registry -> BreachDecision.meters(registry, decider));
        testReset.ifAvailable(reset -> reset.setBreachDecisionReset(decider::reset));
        // Off a cluster the blocks start empty (Rule KS-13): the decider starts at once.
        BreachDecision decision = new BreachDecision(decider, totals, () -> true);
        BreachDecision.followSuspended(decider, poller.getIfAvailable());
        decision.startOwnThread();
        LOG.info("Breach levels: this process decides them (the session process); lists: {}", lists);
        return decision;
    }

    /// T-0588 (ADR 060, section 4): on a matching cluster, an operator's release is queued for shard 0,
    /// where the deciding replica reads it; the answer says only whether it was queued.
    ///
    /// @param channel the matching cluster's channel
    /// @return the releases
    static BreachReleases queuedToShardZero(final MatchingChannelCluster channel) {
        return (firm, limit) -> channel.shardTransports().get(BreachDecider.RELEASE_SHARD)
                .send(BreachDecision.releaseCommand(firm, limit))
                ? new BreachReleases.Outcome(true, QUEUED_TEXT, true)
                : new BreachReleases.Outcome(false, NOT_QUEUED_TEXT, true);
    }
}
