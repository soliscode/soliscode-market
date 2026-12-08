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
import com.soliscode.market.audit.RfqJournalSource;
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
    void theRfqTradesAreReadFromTheJournalOnDisk(@TempDir final Path dir) {
        try (RfqStores durable = RfqStores.durable(dir.resolve("events").toString())) {
            assertThat(sources.addRfq(durable, true, RfqClientIds.NONE, 1024)).isNull();
        }

        assertThat(sources.sources()).singleElement().isInstanceOf(RfqJournalSource.class);
        assertThat(sources.feed()).isNull();
    }

    @Test
    void theResponsePollerFeedsTheRfqTradesSharingTheOutboundPollersFeed(@TempDir final Path dir) {
        sources.addMatching(route(null, false, true, "IN_PROCESS", "", "SBE"));
        AuditFeed matchingFeed = sources.feed();

        BestExecutionFeed bestExecution;
        try (RfqStores inMemory = RfqStores.inMemory(64)) {
            bestExecution = sources.addRfq(inMemory, true, RfqClientIds.NONE, 1024);
        }

        assertThat(bestExecution).isNotNull();
        assertThat(sources.feed()).isSameAs(matchingFeed);
        assertThat(sources.sources()).containsExactly(matchingFeed, bestExecution);
    }

    @Test
    void withoutTheResponsePollerNoRfqTradeIsRecorded() {
        assertThat(sources.addRfq(null, false, RfqClientIds.NONE, 1024)).isNull();
        try (RfqStores inMemory = RfqStores.inMemory(64)) {
            assertThat(sources.addRfq(inMemory, false, RfqClientIds.NONE, 1024)).isNull();
        }

        assertThat(sources.sources()).isEmpty();
    }

    @Test
    void aProcessWithNothingToReadRecordsNothing(@TempDir final Path dir) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        EodProperties eod = new EodProperties(dir.toString(), null, null, null, null, null);

        AuditConfiguration.AuditRecording recording = new AuditConfiguration().auditTradeRecorder(
                beans.getBeanProvider(PersistenceProperties.class), eod,
                beans.getBeanProvider(javax.sql.DataSource.class), beans.getBeanProvider(EventLogTailerSupplier.class),
                beans.getBeanProvider(RfqStores.class), beans,
                beans.getBeanProvider(TradingSessions.class), "SINGLE_PROCESS", "IN_PROCESS", "", "SBE", 1024,
                beans.getBeanProvider(RfqIds.class), 1024, new org.springframework.core.env.StandardEnvironment(),
                beans.getBeanProvider(MatchingChannelCluster.class));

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
                beans.getBeanProvider(RfqStores.class), beans,
                beans.getBeanProvider(TradingSessions.class), "ROLE_DRIVEN", "IN_PROCESS", "", "SBE", 1024,
                beans.getBeanProvider(RfqIds.class), 1024, new org.springframework.core.env.StandardEnvironment(),
                beans.getBeanProvider(MatchingChannelCluster.class));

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
                true, true, bestExecution, null), outbound, rfq);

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
                true, true, null, null), outbound, rfq);
        AuditConfiguration.wireFeeds(new AuditConfiguration.AuditRecording(mock(AuditTradeRecorder.class), feed,
                false, false, null, null), outbound, rfq);
        AuditConfiguration.wireFeeds(new AuditConfiguration.AuditRecording(mock(AuditTradeRecorder.class), feed,
                true, true, new BestExecutionFeed(1024, TradeDateFunction.UTC, RfqClientIds.NONE), null), null, null);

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
                beans.getBeanProvider(RfqStores.class), beans,
                beans.getBeanProvider(TradingSessions.class), "ROLE_DRIVEN", "CLUSTER", "", "SBE", 1024,
                beans.getBeanProvider(RfqIds.class), 1024, environment,
                beans.getBeanProvider(MatchingChannelCluster.class));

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

    @Test
    void onRfqsClusterOnlyGatewayOneReadsRfqsTradesForAudit() {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("rfqResponsePoller", mock(ArtioRfqResponsePoller.class));
        RfqStores stores = RfqStores.inMemory(16);
        beans.addBean("rfqStores", stores);
        Map<String, Object> keys = new HashMap<>(Map.of(RfqClusterSettings.MODE, "REMOTE"));
        StandardEnvironment cluster = env(keys);

        AuditConfiguration.RfqRoute one = AuditConfiguration.rfqRoute(cluster, beans.getBeanProvider(RfqStores.class),
                beans);
        assertThat(one.stores()).isSameAs(stores);
        assertThat(one.responses()).isTrue();

        keys.put(RfqClusterSettings.PREFIX + "producer-id", "2");
        AuditConfiguration.RfqRoute two = AuditConfiguration.rfqRoute(cluster, beans.getBeanProvider(RfqStores.class),
                beans);
        assertThat(two.stores()).isNull();
        assertThat(two.responses()).isFalse();

        AuditConfiguration.RfqRoute none = AuditConfiguration.rfqRoute(env(Map.of()),
                beans.getBeanProvider(RfqStores.class), new StaticListableBeanFactory());
        assertThat(none.responses()).isFalse();
    }

    /// A settings environment of the given keys, changed by changing the map.
    private static StandardEnvironment env(final Map<String, Object> keys) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", keys));
        return env;
    }
}
