/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;

import org.agrona.collections.IntHashSet;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;

import com.soliscode.market.aggregation.TotalsClient;
import com.soliscode.market.aggregation.TotalsCopy;
import com.soliscode.market.cluster.ShardFreshness;
import com.soliscode.market.session.PreTradeValidator;
import com.soliscode.market.session.PublishedTotalsGuard;
import com.soliscode.market.session.SessionRegistry;

import io.aeron.Aeron;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/// T-0584 (ADR 058, sections 3 to 5) — a gateway's copy of the other gateways' published totals, on
/// a matching cluster with more than one gateway: the copy, its subscription to the replicas, and
/// the guard that the pre-trade checks read.
///
/// With one gateway there is no other producer: no copy is made, and the checks count this gateway
/// alone, as before.
final class GatewayTotals {

    private static final Logger LOG = LoggerFactory.getLogger(GatewayTotals.class);

    private GatewayTotals() {
    }

    /// Starts the copy and its subscription, gives the guard to the checks, and registers the copy's
    /// gauges: `session.firm-totals.age` (milliseconds; -1 with no copy), `session.firm-totals.stale`
    /// (0 or 1) and the counter `session.firm-totals.stale-rejections`.
    ///
    /// @param environment the venue's configuration
    /// @param aeron the gateway's Aeron client
    /// @param evidence each shard's evidence
    ///        ([com.soliscode.market.cluster.ClusterSessionTransport#freshness()], set by
    ///        [MatchingChannelCluster] with several gateways), `null` for a shard without
    /// @param replicas the replicas' gateway endpoints
    /// @param answerHost this host, as the replicas reach it
    /// @param producerId this gateway's producer id
    /// @param sessions the configured sessions (which firms have a session on another gateway)
    /// @param validator the pre-trade checks, or `null` where there are none
    /// @param registry where the gauges go, or `null` for none
    /// @param decision T-0587: the breach levels' decider, which runs on the totals thread after each
    ///        step and reads the copy (ADR 059, section 2); [BreachDecision#none()] where this gateway
    ///        does not decide
    /// @return the client, to close with the gateway; `null` with one gateway
    static @Nullable TotalsClient start(final Environment environment, final Aeron aeron,
            final List<@Nullable ShardFreshness> evidence, final List<String> replicas, final String answerHost,
            final int producerId, final SessionRegistry sessions, final @Nullable PreTradeValidator validator,
            final @Nullable MeterRegistry registry, final BreachDecision decision) {
        if (GatewayCountCheck.gateways(environment) <= 1) {
            return null;
        }
        List<ShardFreshness> shards = new ArrayList<>(evidence.size());
        for (final ShardFreshness shard : evidence) {
            if (shard == null) {
                throw new IllegalStateException("a gateway's shard has no freshness evidence: several gateways need "
                        + "the session-active profile on a matching cluster");
            }
            shards.add(shard);
        }
        TotalsCopy copy = new TotalsCopy(shards);
        FirmsElsewhere firms = new FirmsElsewhere(sessions, producerId);
        PublishedTotalsGuard guard = new PublishedTotalsGuard(copy, FirmTotalsSettings.maxAge(environment).toNanos(),
                FirmTotalsSettings.whenStale(environment), firms, System::nanoTime);
        TotalsClient client = new TotalsClient(aeron, replicas, answerHost, producerId, copy, System::nanoTime,
                environment.getProperty(GatewayReadBackConfiguration.PREFIX + "allow-incomplete", Boolean.class,
                        Boolean.FALSE));
        // The state, its log line and the firms follow the age and the registry on the totals thread, with no
        // order needed; the order-entry thread only reads.
        decision.setOthers(copy);
        client.onTick(() -> {
            guard.refresh();
            firms.refresh();
            decision.tick(client.accepted());
        });
        if (registry != null) {
            Gauge.builder("session.firm-totals.age", guard, g -> {
                long age = g.ageNanos();
                return age == Long.MAX_VALUE ? -1.0 : age / 1_000_000.0;
            }).register(registry);
            Gauge.builder("session.firm-totals.stale", guard, g -> g.stale() ? 1 : 0).register(registry);
            FunctionCounter.builder("session.firm-totals.stale-rejections", guard,
                    PublishedTotalsGuard::rejectedCount).register(registry);
        }
        client.start();
        if (validator != null) {
            validator.setPublishedTotals(guard);
        }
        LOG.info("Gateway {} keeps a copy of the other gateways' totals from {} (max age {}, when stale {})",
                producerId, replicas, FirmTotalsSettings.maxAge(environment), FirmTotalsSettings.whenStale(
                        environment));
        return client;
    }

    /// Whether a firm has a session assigned to another gateway: an immutable set, built again on the
    /// totals thread when the registry changes, and read by the order-entry thread with no lock and no
    /// boxing.
    static final class FirmsElsewhere implements IntPredicate {
        private final SessionRegistry sessions;
        private final int producerId;
        private long version = Long.MIN_VALUE;
        private volatile IntHashSet firms = new IntHashSet();

        FirmsElsewhere(final SessionRegistry sessionsArg, final int producerIdArg) {
            this.sessions = sessionsArg;
            this.producerId = producerIdArg;
            refresh();
        }

        /// Builds the set again if the registry changed. One thread at a time.
        void refresh() {
            long now = sessions.version();
            if (now == version) {
                return;
            }
            version = now;
            IntHashSet elsewhere = new IntHashSet();
            for (final SessionRegistry.SessionInfo info : sessions.sessions()) {
                if (info.gateway() != producerId) {
                    elsewhere.add(info.firmId());
                }
            }
            firms = elsewhere;
        }

        @Override
        public boolean test(final int firmId) {
            return firms.contains(firmId);
        }
    }
}
