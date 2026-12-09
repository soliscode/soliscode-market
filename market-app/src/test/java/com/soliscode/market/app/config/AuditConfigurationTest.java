/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.api.EventLogTailerSupplier;
import com.soliscode.market.api.RfqClientIds;
import com.soliscode.market.audit.AuditFeed;
import com.soliscode.market.audit.AuditTradeRecorder;
import com.soliscode.market.audit.BestExecutionFeed;
import com.soliscode.market.audit.MatchingJournalSource;
import com.soliscode.market.audit.TradeDateFunction;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.ArtioRfqResponsePoller;
import com.soliscode.market.session.RfqIds;
import com.soliscode.market.session.RfqTradeListener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/// T-0307, T-0309: where the audit recorder reads matching's executions and the RFQ trades, and which
/// pollers feed it.
@Tag("unit")
class AuditConfigurationTest {

    private final AuditConfiguration.AuditSources sources =
            new AuditConfiguration.AuditSources(1024, TradeDateFunction.UTC);

    private static AuditConfiguration.MatchingRoute route(final @Nullable EventLogTailerSupplier eventLog,
            final boolean roleDriven, final boolean outbound, final String channelType, final String chroniclePath,
            final String codecType) {
        return new AuditConfiguration.MatchingRoute(eventLog, roleDriven, outbound, channelType, chroniclePath,
                codecType);
    }

    @Test
    void matchingsEventLogIsReadWhereThisProcessHasIt() {
        assertThat(sources.addMatching(route(mock(EventLogTailerSupplier.class), false, true, "IN_PROCESS", "",
                "SBE"))).as("not fed").isFalse();

        assertThat(sources.sources()).singleElement().isInstanceOf(MatchingJournalSource.class);
        assertThat(sources.feed()).isNull();
    }

    @Test
    void roleDrivenWithoutASessionLayerReadsTheTransportsEventsQueue(@TempDir final Path dir) {
        assertThat(sources.addMatching(route(null, true, false, "chronicle", dir.toString(), "TEXT"))).isFalse();
        assertThat(sources.addMatching(route(null, true, false, "CHRONICLE", dir.toString(), "SBE"))).isFalse();

        assertThat(sources.sources()).hasSize(2).allMatch(MatchingJournalSource.class::isInstance);
        assertThat(sources.feed()).isNull();
    }

    @Test
    void theOutboundPollerFeedsWhereNoQueueCanBeRead(@TempDir final Path dir) {
        assertThat(sources.addMatching(route(null, true, true, "CHRONICLE", dir.toString(), "SBE"))).isTrue();

        assertThat(sources.sources()).singleElement().isInstanceOf(AuditFeed.class).isSameAs(sources.feed());
    }

    @Test
    void withNoQueueAndNoSessionLayerNoOrderBookTradeIsRecorded() {
        assertThat(sources.addMatching(route(null, true, false, "AERON", "/q", "SBE"))).isFalse();
        assertThat(sources.addMatching(route(null, true, false, "CHRONICLE", " ", "SBE"))).isFalse();
        assertThat(sources.addMatching(route(null, false, false, "CHRONICLE", "/q", "SBE"))).isFalse();

        assertThat(sources.sources()).isEmpty();
    }

    @Test
    void theResponsePollerFeedsTheRfqTradesSharingTheOutboundPollersFeed(@TempDir final Path dir) {
        sources.addMatching(route(null, false, true, "IN_PROCESS", "", "SBE"));
        AuditFeed matchingFeed = sources.feed();

        BestExecutionFeed bestExecution = sources.addRfq(true, RfqClientIds.NONE, 1024);

        assertThat(bestExecution).isNotNull();
        assertThat(sources.feed()).isSameAs(matchingFeed);
        assertThat(sources.sources()).containsExactly(matchingFeed, bestExecution);
    }

    @Test
    void withoutTheResponsePollerNoRfqTradeIsRecorded() {
        assertThat(sources.addRfq(false, RfqClientIds.NONE, 1024)).isNull();

        assertThat(sources.sources()).isEmpty();
    }

    @Test
    void aProcessWithNothingToReadRecordsNothing(@TempDir final Path dir) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        EodProperties eod = new EodProperties(dir.toString(), null, null, null, null, null);

        AuditConfiguration.AuditRecording recording = new AuditConfiguration().auditTradeRecorder(
                beans.getBeanProvider(PersistenceProperties.class), eod,
                beans.getBeanProvider(javax.sql.DataSource.class), beans.getBeanProvider(EventLogTailerSupplier.class),
                beans,
                beans.getBeanProvider(TradingSessions.class), "SINGLE_PROCESS", "IN_PROCESS", "", "SBE", 1024,
                beans.getBeanProvider(RfqIds.class), 1024, new org.springframework.core.env.StandardEnvironment(),
                beans.getBeanProvider(MatchingChannelCluster.class), beans.getBeanProvider(RfqClusterSettings.class),
                beans.getBeanProvider(com.soliscode.market.cluster.RfqClusterMember.class),
                beans.getBeanProvider(RfqClientDriver.class));

        assertThat(recording.recorder()).isInstanceOf(AuditTradeRecorder.class);
        assertThat(recording.feed()).isNull();
        assertThat(recording.feedMatching()).isFalse();
        assertThat(recording.feedRfq()).isFalse();
        assertThat(recording.bestExecutionFeed()).isNull();
    }

    @Test
    void theSessionLayersPollersMakeTheRecordingFed(@TempDir final Path dir) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("artioOutboundEventPoller", mock(ArtioOutboundEventPoller.class));
        beans.addBean("rfqResponsePoller", mock(ArtioRfqResponsePoller.class));
        EodProperties eod = new EodProperties(dir.toString(), null, null, null, null, null);

        AuditConfiguration.AuditRecording recording = new AuditConfiguration().auditTradeRecorder(
                beans.getBeanProvider(PersistenceProperties.class), eod,
                beans.getBeanProvider(javax.sql.DataSource.class), beans.getBeanProvider(EventLogTailerSupplier.class),
                beans,
                beans.getBeanProvider(TradingSessions.class), "ROLE_DRIVEN", "IN_PROCESS", "", "SBE", 1024,
                beans.getBeanProvider(RfqIds.class), 1024, new org.springframework.core.env.StandardEnvironment(),
                beans.getBeanProvider(MatchingChannelCluster.class), beans.getBeanProvider(RfqClusterSettings.class),
                beans.getBeanProvider(com.soliscode.market.cluster.RfqClusterMember.class),
                beans.getBeanProvider(RfqClientDriver.class));

        assertThat(recording.feed()).isNotNull();
        assertThat(recording.feedMatching()).isTrue();
        assertThat(recording.feedRfq()).isTrue();
        assertThat(recording.bestExecutionFeed()).isNotNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void thePollersAreWiredToTheFeedTheyFeed() {
        ArtioOutboundEventPoller outbound = mock(ArtioOutboundEventPoller.class);
        ArtioRfqResponsePoller rfq = mock(ArtioRfqResponsePoller.class);
        AuditFeed feed = new AuditFeed(1024, TradeDateFunction.UTC);
        BestExecutionFeed bestExecution = new BestExecutionFeed(1024, TradeDateFunction.UTC, RfqClientIds.NONE);

        AuditConfiguration.wireFeeds(new AuditConfiguration.AuditRecording(mock(AuditTradeRecorder.class), feed,
                true, true, bestExecution, null, null), outbound, rfq);

        verify(outbound).addExecutionListener(any(Consumer.class));
        verify(rfq).addTradeListener(any(RfqTradeListener.class));
        verify(rfq).addBestExecutionListener(any(Consumer.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aRecordingWithoutAFeedOrItsPollersWiresNothing() {
        ArtioOutboundEventPoller outbound = mock(ArtioOutboundEventPoller.class);
        ArtioRfqResponsePoller rfq = mock(ArtioRfqResponsePoller.class);
        AuditFeed feed = new AuditFeed(1024, TradeDateFunction.UTC);

        AuditConfiguration.wireFeeds(new AuditConfiguration.AuditRecording(mock(AuditTradeRecorder.class), null,
                true, true, null, null, null), outbound, rfq);
        AuditConfiguration.wireFeeds(new AuditConfiguration.AuditRecording(mock(AuditTradeRecorder.class), feed,
                false, false, null, null, null), outbound, rfq);
        AuditConfiguration.wireFeeds(new AuditConfiguration.AuditRecording(mock(AuditTradeRecorder.class), feed,
                true, true, new BestExecutionFeed(1024, TradeDateFunction.UTC, RfqClientIds.NONE), null, null), null,
                null);

        verify(outbound, never()).addExecutionListener(any(Consumer.class));
        verify(rfq, never()).addTradeListener(any(RfqTradeListener.class));
        verify(rfq, never()).addBestExecutionListener(any(Consumer.class));
    }

    /// T-0524 (ADR 063, section 2): on a matching cluster gateway 1 records every shard's output; another gateway
    /// records no order-book trade, nor does gateway 1 without its replay endpoint.
    @Test
    void onAClusterOnlyGatewayOneRecordsTheShardsOutput() {
        org.springframework.core.env.StandardEnvironment environment = new org.springframework.core.env
                .StandardEnvironment();
        java.util.Map<String, Object> settings = new java.util.HashMap<>();
        settings.put("market.transport.matching-channel.cluster.ingress-endpoints",
                "0=10.0.0.1:41501,1=10.0.0.2:41511,2=10.0.0.3:41521");
        settings.put("market.output.resume-after-fork", "0:ab");
        environment.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("t", settings));

        assertThat(AuditConfiguration.clusterSource(environment, cluster(2), TradeDateFunction.UTC))
                .as("gateway 2").isNull();
        assertThat(AuditConfiguration.clusterSource(environment, cluster(1), TradeDateFunction.UTC))
                .as("gateway 1 without its replay endpoint: no source, and a WARN").isNull();
        settings.put("market.eod.replay-endpoint", "10.0.0.1:41003");
        ClusterAuditSource source = AuditConfiguration.clusterSource(environment, cluster(1), TradeDateFunction.UTC);
        assertThat(source).as("gateway 1").isNotNull();
        java.util.List<com.soliscode.market.audit.AuditRecord> records = new java.util.ArrayList<>();
        assertThat(source.poll(records, 10)).as("nothing is read before the gateway is the gateway").isZero();
    }

    /// T-0524 (#493's item 5): on a matching cluster the outbound poller feeds audit no matching trade, even where it
    /// runs: the book's trades come from the output alone (gateway 1's), one method from one log.
    @Test
    void onAClusterThePollerFeedsNoMatchingTrade(@TempDir final Path dir) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("artioOutboundEventPoller", mock(ArtioOutboundEventPoller.class));
        beans.addBean("matchingChannelCluster", cluster(2));
        EodProperties eod = new EodProperties(dir.toString(), null, null, null, null, null);
        org.springframework.core.env.StandardEnvironment environment = new org.springframework.core.env
                .StandardEnvironment();
        environment.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("t",
                java.util.Map.of("market.transport.matching-channel.type", "CLUSTER")));

        AuditConfiguration.AuditRecording recording = new AuditConfiguration().auditTradeRecorder(
                beans.getBeanProvider(PersistenceProperties.class), eod,
                beans.getBeanProvider(javax.sql.DataSource.class), beans.getBeanProvider(EventLogTailerSupplier.class),
                beans,
                beans.getBeanProvider(TradingSessions.class), "ROLE_DRIVEN", "CLUSTER", "", "SBE", 1024,
                beans.getBeanProvider(RfqIds.class), 1024, environment,
                beans.getBeanProvider(MatchingChannelCluster.class), beans.getBeanProvider(RfqClusterSettings.class),
                beans.getBeanProvider(com.soliscode.market.cluster.RfqClusterMember.class),
                beans.getBeanProvider(RfqClientDriver.class));

        assertThat(recording.feedMatching()).isFalse();
        assertThat(recording.feed()).isNull();
        assertThat(recording.clusterSource()).as("gateway 2 records no order-book trade").isNull();
    }

    private static MatchingChannelCluster cluster(final int gateway) {
        MatchingChannelCluster cluster = mock(MatchingChannelCluster.class);
        org.mockito.Mockito.when(cluster.settings()).thenReturn(new MatchingChannelCluster.Settings(
                java.util.List.of(), 4100, "aeron:udp?endpoint=10.0.0.1:0", gateway, 1_000L));
        io.aeron.Aeron aeron = mock(io.aeron.Aeron.class);
        io.aeron.Aeron.Context context = new io.aeron.Aeron.Context().aeronDirectoryName("/tmp/unused");
        org.mockito.Mockito.when(aeron.context()).thenReturn(context);
        org.mockito.Mockito.when(cluster.aeron()).thenReturn(aeron);
        return cluster;
    }

    /// T-0617 (ADR 067, section 4): on RFQ's cluster gateway 1 reads RFQ's trades from RFQ's output, another gateway
    /// none; the audit role given `market.audit.rfq.record` reads them; Topology A's poller feeds them.
    @Test
    void onRfqsClusterOnlyGatewayOneReadsRfqsTradesForAudit() {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("rfqResponsePoller", mock(ArtioRfqResponsePoller.class));
        Map<String, Object> keys = new HashMap<>(Map.of(RfqClusterSettings.MODE, "REMOTE"));
        StandardEnvironment cluster = env(keys);

        assertThat(AuditConfiguration.rfqRoute(cluster, beans)).isEqualTo(AuditConfiguration.RfqRoute.GATEWAY);
        assertThat(AuditConfiguration.rfqRoute(env(Map.of(RfqClusterSettings.MODE, "LOCAL")), beans))
                .isEqualTo(AuditConfiguration.RfqRoute.GATEWAY);

        keys.put(RfqClusterSettings.PREFIX + "producer-id", "2");
        assertThat(AuditConfiguration.rfqRoute(cluster, beans)).isEqualTo(AuditConfiguration.RfqRoute.NONE);
        assertThat(AuditConfiguration.rfqRoute(env(Map.of(RfqClusterSettings.MODE, "MEMBER")), beans))
                .isEqualTo(AuditConfiguration.RfqRoute.NONE);

        assertThat(AuditConfiguration.rfqRoute(env(Map.of()), beans)).as("Topology A")
                .isEqualTo(AuditConfiguration.RfqRoute.FEED);
        assertThat(AuditConfiguration.rfqRoute(env(Map.of()), new StaticListableBeanFactory()))
                .isEqualTo(AuditConfiguration.RfqRoute.NONE);
        assertThat(AuditConfiguration.rfqRoute(env(Map.of("market.audit.rfq.record", "true")),
                new StaticListableBeanFactory())).as("the audit role").isEqualTo(AuditConfiguration.RfqRoute.ROLE);
    }

    /// T-0617 (ADR 067, section 4): the audit role reads RFQ's output with `market.rfq.output.*` and refuses its
    /// start without them; a gateway of RFQ's cluster reads it with its cluster settings, released at once off a
    /// matching cluster; Topology A keeps the poller's feeds.
    @Test
    void rfqsOutputIsRecordedByTheAuditRoleAndGatewayOne(@TempDir final Path dir) {
        StaticListableBeanFactory none = new StaticListableBeanFactory();
        EodProperties eod = new EodProperties(dir.toString(), null, null, null, null, null);
        Map<String, Object> role = new HashMap<>(Map.of("market.audit.rfq.record", "true"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> recording(none, eod, env(role)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("market.rfq.output.hosts");

        role.put("market.rfq.output.hosts", "10.0.0.7");
        role.put("market.rfq.output.base-port", "40400");
        role.put("market.rfq.output.replay-endpoint", "10.0.0.4:41300");
        AuditConfiguration.AuditRecording audit = recording(none, eod, env(role));
        assertThat(audit.rfqSource()).isNotNull();
        assertThat(audit.rfqOutput()).isNotNull();
        assertThat(audit.rfqOutput().ownDriver()).isTrue();
        assertThat(audit.feedRfq()).isFalse();
        assertThat(audit.bestExecutionFeed()).isNull();
        audit.close();

        StaticListableBeanFactory gateway = new StaticListableBeanFactory();
        gateway.addBean("rfqResponsePoller", mock(ArtioRfqResponsePoller.class));
        AuditConfiguration.AuditRecording one = recording(gateway, eod, env(Map.of(RfqClusterSettings.MODE, "LOCAL")));
        assertThat(one.rfqSource()).isNotNull();
        assertThat(one.rfqOutput().ownDriver()).isFalse();
        assertThat(one.bestExecutionFeed()).as("not the poller's feed").isNull();
        one.close();

        AuditConfiguration.AuditRecording topologyA = recording(gateway, eod, env(Map.of()));
        assertThat(topologyA.rfqSource()).isNull();
        assertThat(topologyA.feedRfq()).isTrue();
        assertThat(topologyA.bestExecutionFeed()).isNotNull();
    }

    /// T-0617: gateway 1's read-back releases audit's sources of the shards' output and of RFQ's.
    @Test
    void theReadBackReleasesBothOutputSources(@TempDir final Path dir) {
        GatewayReadBackConfiguration.releaseAudit(null);
        StaticListableBeanFactory gateway = new StaticListableBeanFactory();
        gateway.addBean("rfqResponsePoller", mock(ArtioRfqResponsePoller.class));
        gateway.addBean("matchingChannelCluster", cluster(1));
        EodProperties eod = new EodProperties(dir.toString(), null, null, null, null, null);
        Map<String, Object> keys = new HashMap<>(Map.of(RfqClusterSettings.MODE, "REMOTE",
                "market.transport.matching-channel.type", "CLUSTER", "market.eod.replay-endpoint", "10.0.0.1:41003",
                "market.transport.matching-channel.cluster.ingress-endpoints", "0=10.0.0.1:41501"));
        AuditConfiguration.AuditRecording recording = recording(gateway, eod, env(keys));
        assertThat(recording.clusterSource()).isNotNull();
        assertThat(recording.rfqSource()).isNotNull();
        assertThat(recording.rfqSource().released()).as("on a matching cluster, after the read-back").isFalse();

        GatewayReadBackConfiguration.releaseAudit(recording);

        assertThat(recording.rfqSource().released()).isTrue();
        java.util.List<com.soliscode.market.audit.AuditRecord> records = new java.util.ArrayList<>();
        assertThat(recording.clusterSource().poll(records, 0)).as("released, it has no store yet").isZero();
        recording.close();

        AuditConfiguration.AuditRecording none = recording(new StaticListableBeanFactory(), eod, env(Map.of()));
        GatewayReadBackConfiguration.releaseAudit(none);
        assertThat(none.rfqSource()).isNull();
    }

    /// T-0617: the audit role's settings of RFQ's output.
    @Test
    void theRoleReadsRfqsOutputWithItsOwnSettings() {
        Map<String, Object> keys = new HashMap<>(Map.of("market.rfq.output.hosts", "10.0.0.7, 10.0.0.8",
                "market.rfq.output.base-port", "40400", "market.rfq.output.replay-endpoint", "10.0.0.4:41300"));
        com.soliscode.market.aggregation.OutputFollower.Settings settings =
                RfqOutputReaderSettings.follower(env(keys), "/dev/shm/a", "the role");
        assertThat(settings.replayEndpoint()).isEqualTo("10.0.0.4:41300");
        assertThat(settings.archiveResponseEndpoint()).isEqualTo("10.0.0.4:0");
        assertThat(settings.shards()).hasSize(1);
        keys.put("market.rfq.output.host", "audit-host");
        assertThat(RfqOutputReaderSettings.follower(env(keys), "/dev/shm/a", "the role").egressEndpoint())
                .isEqualTo("audit-host:0");
        keys.put("market.rfq.output.replay-endpoint", "nohost");
        assertThat(RfqOutputReaderSettings.follower(env(keys), "/dev/shm/a", "the role").replayEndpoint())
                .isEqualTo("nohost");
        for (final String missing : java.util.List.of("market.rfq.output.replay-endpoint",
                "market.rfq.output.base-port", "market.rfq.output.hosts")) {
            keys.remove(missing);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> RfqOutputReaderSettings.follower(env(keys),
                    "/dev/shm/a", "the role")).isInstanceOf(IllegalStateException.class).hasMessageContaining(missing);
        }
    }

    private static AuditConfiguration.AuditRecording recording(final StaticListableBeanFactory beans,
            final EodProperties eod, final StandardEnvironment environment) {
        return new AuditConfiguration().auditTradeRecorder(
                beans.getBeanProvider(PersistenceProperties.class), eod,
                beans.getBeanProvider(javax.sql.DataSource.class), beans.getBeanProvider(EventLogTailerSupplier.class),
                beans, beans.getBeanProvider(TradingSessions.class), "SINGLE_PROCESS", "IN_PROCESS", "", "SBE", 1024,
                beans.getBeanProvider(RfqIds.class), 1024, environment,
                beans.getBeanProvider(MatchingChannelCluster.class), beans.getBeanProvider(RfqClusterSettings.class),
                beans.getBeanProvider(com.soliscode.market.cluster.RfqClusterMember.class),
                beans.getBeanProvider(RfqClientDriver.class));
    }

    /// A settings environment of the given keys, changed by changing the map.
    private static StandardEnvironment env(final Map<String, Object> keys) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", keys));
        return env;
    }
}
