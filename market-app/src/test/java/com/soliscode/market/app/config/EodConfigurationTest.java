/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqCommandType;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.session.OrderContextStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/// T-0423: the decisions the end-of-day wiring makes (`EodConfiguration`, `EndOfDayConfiguration`):
/// where settlement reads, its cuts and floor, the shards cut, the records released, the RFQ cut.
@Tag("unit")
class EodConfigurationTest {

    private static PersistenceProperties persistence(final boolean enabled, final String eventLogPath) {
        return new PersistenceProperties(enabled, 0, null, eventLogPath, null);
    }

    private static EodProperties eod(final String outputDir) {
        return new EodProperties(outputDir, "17:00", "America/New_York", null, null, null);
    }

    @Test
    void theEventLogIsReadOnlyWithPersistenceAndAPath() {
        assertThat(EodConfiguration.eventLogDirectory(null)).isNull();
        assertThat(EodConfiguration.eventLogDirectory(persistence(false, "/var/market/events"))).isNull();
        assertThat(EodConfiguration.eventLogDirectory(new PersistenceProperties(true, 0, null, null, null))).isNull();
        assertThat(EodConfiguration.eventLogDirectory(persistence(true, "  "))).isNull();
        assertThat(EodConfiguration.eventLogDirectory(persistence(true, "/var/market/events")))
                .isEqualTo(Path.of("/var/market/events"));
    }

    @Test
    void theOutputDirectoryIsTheSettingElseTheTemporaryDirectorys() {
        assertThat(EodConfiguration.resolveOutputDir(eod("/srv/eod"))).isEqualTo(Path.of("/srv/eod"));
        assertThat(EodConfiguration.resolveOutputDir(new EodProperties(null, null, null, null, null, null)))
                .isEqualTo(Path.of(System.getProperty("java.io.tmpdir"), "market-eod"));
    }

    /// T-0599 (ADR 062, "Settings"): on a matching cluster settlement needs a replay endpoint, and finds each
    /// shard's members from its ingress endpoints.
    @Test
    void settlementOnAClusterNeedsAReplayEndpointAndFindsTheMembersFromTheIngressEndpoints() {
        Map<String, Object> cluster = Map.of(
                "market.transport.matching-channel.cluster.shards", "2",
                "market.transport.matching-channel.cluster.ingress-endpoints", "0=a:9001,1=b:9011,2=c:9021",
                "market.transport.matching-channel.cluster.shard-1.ingress-endpoints", "0=a:9101,1=b:9111,2=c:9121");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> ClusterSettlementSources.settings(environment(cluster), "/dev/shm/aeron"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("market.eod.replay-endpoint");

        Map<String, Object> withReplay = new java.util.HashMap<>(cluster);
        withReplay.put("market.eod.replay-endpoint", "gw1:46000");
        com.soliscode.market.aggregation.OutputFollower.Settings settings =
                ClusterSettlementSources.settings(environment(withReplay), "/dev/shm/aeron");

        assertThat(settings.shards()).hasSize(2);
        assertThat(settings.shards().get(0).hosts()).containsExactly("a", "b", "c");
        assertThat(settings.shards().get(0).basePort()).isEqualTo(9000);
        assertThat(settings.shards().get(1).basePort()).isEqualTo(9100);
        assertThat(settings.archiveResponseEndpoint()).isEqualTo("gw1:0");
        assertThat(settings.egressEndpoint()).isEqualTo("gw1:0");
        assertThat(settings.aeronDirectory()).isEqualTo("/dev/shm/aeron");
    }

    @Test
    void theClusterCutsEachShardAndAnotherChannelOne() {
        assertThat(EodConfiguration.matchingShards(environment(Map.of()))).isEqualTo(1);
        assertThat(EodConfiguration.matchingShards(environment(Map.of(
                "market.transport.matching-channel.type", "AERON",
                "market.transport.matching-channel.cluster.shards", "4")))).isEqualTo(1);
        assertThat(EodConfiguration.matchingShards(environment(Map.of(
                "market.transport.matching-channel.type", "cluster")))).isEqualTo(1);
        assertThat(EodConfiguration.matchingShards(environment(Map.of(
                "market.transport.matching-channel.type", "CLUSTER",
                "market.transport.matching-channel.cluster.shards", "4")))).isEqualTo(4);
    }

    private static StandardEnvironment environment(final Map<String, Object> settings) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", settings));
        return env;
    }

    /// T-0599 (ADR 062): on a matching cluster one source for each shard, read from its recording; off a cluster
    /// one, from the event log with persistence or the matching stream without; the closer closes what is open.
    @Test
    @SuppressWarnings("unchecked")
    void theMatchingSourcesAreOneForEachShardOnAClusterAndOneOffIt(@TempDir final Path dir) throws Exception {
        org.springframework.beans.factory.ObjectProvider<PersistenceProperties> noPersistence = provider(null);
        org.springframework.beans.factory.ObjectProvider<com.soliscode.market.session.ArtioOutboundEventPoller>
                poller = provider(mock(com.soliscode.market.session.ArtioOutboundEventPoller.class));
        org.springframework.beans.factory.ObjectProvider<TestResetService> reset = provider(
                mock(TestResetService.class));
        com.soliscode.market.eod.BusinessCalendar calendar = new com.soliscode.market.eod.BusinessCalendar();
        EodConfiguration config = new EodConfiguration();

        EodConfiguration.MatchingSources inMemory = config.matchingSettlementSources(environment(Map.of()),
                noPersistence, new OrderContextStore(), poller, provider(null), calendar, reset);
        assertThat(inMemory.sources()).hasSize(1);
        assertThat(inMemory.cluster()).isNull();
        assertThat(inMemory.sources().get(0).records()).isInstanceOf(InProcessSettlementCapture.class);
        verify(poller.getIfAvailable()).setExecutionListener(any());
        verify(reset.getIfAvailable()).setSettlementReset(any());
        config.settlementRecordsCloser(inMemory, new EodConfiguration.RfqSettlementSource(null)).destroy();

        EodConfiguration.MatchingSources logged = config.matchingSettlementSources(environment(Map.of()),
                provider(persistence(true, dir.resolve("events").toString())), new OrderContextStore(), poller,
                provider(null), calendar, provider(null));
        assertThat(logged.sources().get(0).records()).isInstanceOf(SettlementEventLog.class);
        config.settlementRecordsCloser(logged, new EodConfiguration.RfqSettlementSource(null)).destroy();

        MatchingChannelCluster channel = mock(MatchingChannelCluster.class);
        io.aeron.Aeron aeron = mock(io.aeron.Aeron.class);
        when(channel.aeron()).thenReturn(aeron);
        when(channel.settings()).thenReturn(new MatchingChannelCluster.Settings(List.of(), 1, "", 1, 0L));
        when(aeron.context()).thenReturn(new io.aeron.Aeron.Context().aeronDirectoryName(dir.toString()));
        EodConfiguration.MatchingSources cluster = config.matchingSettlementSources(environment(Map.of(
                "market.transport.matching-channel.type", "CLUSTER",
                "market.transport.matching-channel.cluster.shards", "2",
                "market.transport.matching-channel.cluster.ingress-endpoints", "0=a:9001",
                "market.transport.matching-channel.cluster.shard-1.ingress-endpoints", "0=a:9101",
                "market.eod.replay-endpoint", "gw:46000")), noPersistence, new OrderContextStore(), poller,
                provider(channel), calendar, provider(null));
        assertThat(cluster.sources()).hasSize(2);
        assertThat(cluster.cluster()).isNotNull();
        // Review of T-0599: gateway 1 without a replay endpoint does not start; a gateway other than gateway 1 makes
        // its sources all the same: their settings are read only when they are started, which it never does.
        Map<String, Object> noReplay = Map.of("market.transport.matching-channel.type", "CLUSTER",
                "market.transport.matching-channel.cluster.ingress-endpoints", "0=a:9001");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> config.matchingSettlementSources(
                environment(noReplay), noPersistence, new OrderContextStore(), poller, provider(channel), calendar,
                provider(null))).hasMessageContaining("market.eod.replay-endpoint");
        when(channel.settings()).thenReturn(new MatchingChannelCluster.Settings(List.of(), 1, "", 2, 0L));
        EodConfiguration.MatchingSources otherGateway = config.matchingSettlementSources(environment(Map.of(
                "market.transport.matching-channel.type", "CLUSTER",
                "market.transport.matching-channel.cluster.ingress-endpoints", "0=a:9001")), noPersistence,
                new OrderContextStore(), poller, provider(channel), calendar, provider(null));
        assertThat(otherGateway.sources()).hasSize(1);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> otherGateway.cluster().start(() -> { }))
                .as("started, it would need one").hasMessageContaining("market.eod.replay-endpoint");
        config.settlementRecordsCloser(otherGateway, new EodConfiguration.RfqSettlementSource(null)).destroy();
        assertThat(cluster.sources()).extracting(EodConfiguration.Source::records)
                .allMatch(records -> records instanceof ShardSettlementRecords);
        config.settlementRecordsCloser(cluster, new EodConfiguration.RfqSettlementSource(null)).destroy();
    }

    /// T-0599 (Codex's branch review): settlement waits `market.eod.close-timeout`, 30 s when it is not set.
    @Test
    void settlementWaitsTheCloseTimeout() {
        com.soliscode.market.eod.EodProcessor processor = mock(com.soliscode.market.eod.EodProcessor.class);
        EodConfiguration config = new EodConfiguration();

        assertThat(config.eodController(processor, new EodProperties("/tmp/eod", null, null, null, null,
                java.time.Duration.ofMinutes(2))).timeout()).isEqualTo(java.time.Duration.ofMinutes(2));
        assertThat(config.eodController(processor, eod("/tmp/eod")).timeout())
                .isEqualTo(EodProperties.DEFAULT_CLOSE_TIMEOUT);
    }

    /// T-0307: the in-memory RFQ capture listens to the RFQ poller where both exist; nothing otherwise.
    @Test
    void theInMemoryRfqCaptureListensToTheRfqPollerWhereBothExist() {
        EodConfiguration config = new EodConfiguration();
        com.soliscode.market.session.ArtioRfqResponsePoller rfqPoller =
                mock(com.soliscode.market.session.ArtioRfqResponsePoller.class);
        InProcessSettlementCapture capture = new InProcessSettlementCapture(new OrderContextStore());
        com.soliscode.market.eod.BusinessCalendar calendar = new com.soliscode.market.eod.BusinessCalendar();

        config.rfqSettlementCaptureWiring(new EodConfiguration.RfqSettlementSource(null), provider(rfqPoller))
                .afterSingletonsInstantiated();
        config.rfqSettlementCaptureWiring(new EodConfiguration.RfqSettlementSource(new EodConfiguration.Source(
                capture, new RecordDayEnds(capture, calendar))), provider(null)).afterSingletonsInstantiated();
        verifyNoInteractions(rfqPoller);

        config.rfqSettlementCaptureWiring(new EodConfiguration.RfqSettlementSource(new EodConfiguration.Source(
                capture, new RecordDayEnds(capture, calendar))), provider(rfqPoller)).afterSingletonsInstantiated();
        verify(rfqPoller).addTradeListener(any());
    }

    /// T-0617 (ADR 067, section 5): a gateway of RFQ's cluster settles RFQ from RFQ's output, whose latest marker
    /// answers only once caught up; Topology A keeps the in-memory capture; no RFQ, no source. The test reset keeps
    /// the output's source caught up, and the closer closes it.
    @Test
    void rfqsSettlementSourceIsRfqsOutputOnItsCluster() throws Exception {
        EodConfiguration config = new EodConfiguration();
        org.springframework.beans.factory.support.StaticListableBeanFactory beans =
                new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beans.addBean("rfqResponsePoller", mock(com.soliscode.market.session.ArtioRfqResponsePoller.class));
        com.soliscode.market.eod.BusinessCalendar calendar = new com.soliscode.market.eod.BusinessCalendar();
        TestResetService reset = mock(TestResetService.class);

        EodConfiguration.RfqSettlementSource onCluster = config.rfqSettlementSource(beans, new OrderContextStore(),
                calendar, provider(reset), environment(Map.of(RfqClusterSettings.MODE, "LOCAL")),
                provider((RfqClusterSettings) null), provider((com.soliscode.market.cluster.RfqClusterMember) null),
                provider((RfqClientDriver) null));
        assertThat(onCluster.output()).isNotNull();
        assertThat(onCluster.latestMarkerDate()).isEqualTo(RfqSettlementRecords.NOT_CAUGHT_UP);
        verify(reset).addSettlementReset(any());
        config.settlementRecordsCloser(new EodConfiguration.MatchingSources(List.of(), null), onCluster).destroy();

        EodConfiguration.RfqSettlementSource topologyA = config.rfqSettlementSource(beans, new OrderContextStore(),
                calendar, provider(null), environment(Map.of()), provider((RfqClusterSettings) null),
                provider((com.soliscode.market.cluster.RfqClusterMember) null), provider((RfqClientDriver) null));
        assertThat(topologyA.output()).isNull();
        assertThat(topologyA.source()).isNotNull();
        assertThat(topologyA.latestMarkerDate()).as("always caught up").isZero();

        EodConfiguration.RfqSettlementSource none = config.rfqSettlementSource(
                new org.springframework.beans.factory.support.StaticListableBeanFactory(), new OrderContextStore(),
                calendar, provider(null), environment(Map.of()), provider((RfqClusterSettings) null),
                provider((com.soliscode.market.cluster.RfqClusterMember) null), provider((RfqClientDriver) null));
        assertThat(none.source()).isNull();
        assertThat(none.output()).isNull();
    }

    /// T-0617: the matching shards' sources and RFQ's start together; the run is told once every one has caught up.
    @Test
    void theShardsAndRfqsSourcesStartTogether() {
        List<Runnable> told = new java.util.ArrayList<>();
        int[] caughtUp = new int[1];
        EndOfDayConfiguration.startEach(told::add, told::add, () -> caughtUp[0]++);
        assertThat(told).hasSize(2);
        told.get(0).run();
        assertThat(caughtUp[0]).as("one of two").isZero();
        told.get(1).run();
        assertThat(caughtUp[0]).isOne();

        EndOfDayConfiguration.startEach(null, told::add, () -> caughtUp[0]++);
        told.get(2).run();
        assertThat(caughtUp[0]).as("RFQ's alone").isEqualTo(2);
        EndOfDayConfiguration.startEach(null, null, () -> caughtUp[0]++);
        assertThat(caughtUp[0]).as("none to wait for, none told").isEqualTo(2);
    }

    @SuppressWarnings("unchecked")
    private static <T> org.springframework.beans.factory.ObjectProvider<T> provider(final T value) {
        org.springframework.beans.factory.ObjectProvider<T> provider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        org.mockito.Mockito.doAnswer(invocation -> {
            if (value != null) {
                ((java.util.function.Consumer<T>) invocation.getArgument(0)).accept(value);
            }
            return null;
        }).when(provider).ifAvailable(any());
        return provider;
    }

    @Test
    void theRecordsAreKeptForTheLongestLagOfTheContinuouslySettled() {
        Map<Integer, Integer> lags = Map.of(1, 2, 2, 5, 3, 1);

        assertThat(EodConfiguration.maxContinuousLag(lags, Set.of())).isZero();
        assertThat(EodConfiguration.maxContinuousLag(lags, Set.of(1, 3))).isEqualTo(2);
        assertThat(EodConfiguration.maxContinuousLag(lags, Set.of(1, 2, 3))).isEqualTo(5);
    }

    @Test
    void onlyTheInMemoryRecordsAreReleased() {
        InProcessSettlementCapture capture = mock(InProcessSettlementCapture.class);
        SettlementRecords log = mock(SettlementRecords.class);

        EodConfiguration.release(capture, 12L);
        EodConfiguration.release(log, 12L);

        verify(capture).release(12L);
        verifyNoInteractions(log);
    }

    @Test
    void theEndOfDayRunNamesTheVenuesInstruments() {
        assertThat(EndOfDayConfiguration.instrumentIds(new InstrumentsProperties(null))).isEmpty();
        assertThat(EndOfDayConfiguration.instrumentIds(new InstrumentsProperties(List.of(
                new InstrumentsProperties.InstrumentConfig(3, "A", 1, null, null, null, null, null, null, null, 0,
                        "ORDER", null, null, null, null, null, null, null, null, null, null),
                new InstrumentsProperties.InstrumentConfig(1, "B", 1, null, null, null, null, null, null, null, 0,
                        "ORDER", null, null, null, null, null, null, null, null, null, null)))))
                .containsExactly(3, 1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void theRfqCutIsSentWhereTheEngineRuns() {
        Transport<RfqCommand, RfqEvent> rfq = mock(Transport.class);
        when(rfq.send(any())).thenReturn(true, false);

        com.soliscode.market.session.RfqCommandOutbox outbox = new com.soliscode.market.session.RfqCommandOutbox(rfq);
        assertThat(EndOfDayConfiguration.sendRfqCut(null, 20260105L, 1L)).isFalse();
        assertThat(EndOfDayConfiguration.sendRfqCut(outbox, 20260105L, 7L)).isTrue();
        assertThat(EndOfDayConfiguration.sendRfqCut(outbox, 20260106L, 8L)).as("ADR 065: a full queue keeps it")
                .isTrue();
        assertThat(outbox.keptNow()).isEqualTo(1);

        org.mockito.ArgumentCaptor<RfqCommand> sent = org.mockito.ArgumentCaptor.forClass(RfqCommand.class);
        verify(rfq, org.mockito.Mockito.times(2)).send(sent.capture());
        assertThat(sent.getAllValues()).extracting(RfqCommand::commandType)
                .containsOnly(RfqCommandType.EOD_CUT.wireValue());
        assertThat(sent.getAllValues()).extracting(RfqCommand::quantity).containsExactly(20260105L, 20260106L);
        assertThat(sent.getAllValues()).as("T-0617: each with its venue command id").extracting(RfqCommand::rfqId)
                .containsExactly(7L, 8L);
        verify(rfq, never()).poll();
    }

    @Test
    void theStartUpLineNamesTheAdminCutsTime() {
        EodProperties eod = new EodProperties(null, "17:30", null, null, "ADMIN_CUT", null);

        assertThat(EndOfDayConfiguration.cutDescription(eod, EndOfDayRun.Trigger.ADMIN_CUT)).isEqualTo(" at 17:30");
        assertThat(EndOfDayConfiguration.cutDescription(eod, EndOfDayRun.Trigger.SCHEDULE)).isEmpty();
    }
}
